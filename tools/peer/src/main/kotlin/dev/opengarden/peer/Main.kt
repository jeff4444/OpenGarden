/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package dev.opengarden.peer

import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.opengarden.core.Clipboard
import dev.opengarden.core.ClipboardSync
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Invite
import dev.opengarden.core.JoinRequest
import dev.opengarden.core.Member
import dev.opengarden.core.Qr
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.system.exitProcess

private const val USAGE = """A garden member in a terminal, for testing. It is the same Member the apps run.

  start   [--qr FILE]                       Start a garden and show the code a phone scans to join
                                            it (also written to FILE as a picture).
  join    --code TEXT | --screenshot FILE   Join the garden whose code this is, as a new device.
  request [--qr FILE]                       Show a code as a new Mac would and wait to be let in.
  resume                                    Open the garden kept in --folder by an earlier run.

Options:
  --folder DIR     Where this member keeps its garden (default: a new folder, deleted at the end).
  --name NAME      What to call this device (default "Test Mac").
  --kind MAC|PHONE What kind of device to say it is (default MAC).
  --to HOST:PORT   Where to reach a member, instead of the address in a code or finding it (for an
                   emulator behind 'adb forward').
  --for SECONDS    How long to stay before stopping (default 30).
  --admit CODE     Let in the device that shows this code, as a phone that scanned it would.
  --remove NAME    Once linked, take the device with this name out of the garden.
  --leave          Before stopping, take this device out of the garden.
  --copy TEXT      Once linked, copy this text, as if on this device's clipboard.
  --copy-file FILE Once linked, copy this file (a .png or .jpg counts as an image).
  --invite         Print a code another device can join with.
  --asleep         Say this device is asleep (a phone with its screen off) until --wake-after.
  --wake-after S   Wake after this many seconds.
  --fake-pages     Serve made-up device pages: a phone's overview, files, photos, contacts,
                   notifications and texts, as in the drawings (use with --kind PHONE --name
                   "Pixel 10 Pro"). Files sent to it land in --folder.
  --fake-needs C   With --fake-pages, say these categories (comma-separated: files, photos,
                   contacts, notifications, messages) still need a permission here.
  --look           Once linked, look at each linked device's pages once, as a page would, and
                   print counts, sizes and timings only (never contents), then fetch its smallest
                   file. Safe to point at a real phone.

Whatever other members copy is printed as it arrives: its kind, size and a short hash.
"""

fun main(args: Array<String>) {
    if (args.isEmpty()) fail(USAGE)
    val options = HashMap<String, String>()
    var i = 1
    while (i < args.size) {
        val name = args[i]
        if (!name.startsWith("--")) fail("didn't expect '$name'\n\n$USAGE")
        if (name == "--leave" || name == "--asleep" || name == "--invite" || name == "--fake-pages" || name == "--look") { options[name] = "yes"; i += 1 } else { options[name] = args.getOrNull(i + 1) ?: fail("$name needs a value"); i += 2 }
    }
    val temporary = options["--folder"] == null
    val folder = options["--folder"]?.let(::File) ?: Files.createTempDirectory("peer").toFile()
    val to = options["--to"]?.let { listOf(it.substringBeforeLast(':')) to it.substringAfterLast(':').toInt() }

    val platform = object : Member.Platform, ClipboardSync.Local {
        override val folder = folder
        override val clips = File(folder, "clips")

        override fun describe(id: String, joined: Long) = DeviceRecord(
            id = id,
            kind = DeviceKind.valueOf(options["--kind"] ?: "MAC"),
            name = options["--name"] ?: "Test Mac",
            model = "Test",
            system = "test",
            details = mapOf("joined" to joined.toString()),
        )

        // It announces itself the way the apps do (with macOS's own tool), so they find it; it
        // doesn't look for them. With --to it reaches a member at that address instead.
        override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery? {
            val where = to ?: run {
                val announcing = runCatching {
                    ProcessBuilder("dns-sd", "-R", "OpenGarden-" + selfId.take(12), "_opengarden._tcp", "local", port.toString(), "g=$gardenId", "d=$selfId")
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                }.getOrNull()
                Runtime.getRuntime().addShutdownHook(Thread { announcing?.destroy() })
                return object : Member.Discovery {
                    override fun known() = emptyMap<String, Pair<List<String>, Int>>()
                    override fun close() { announcing?.destroy() }
                }
            }
            found("somewhere", where.first, where.second)
            return object : Member.Discovery {
                override fun known() = mapOf("somewhere" to where)
                override fun close() {}
            }
        }

        override fun write(clip: Clipboard.Clip, files: List<File>): Boolean {
            clip.items.forEachIndexed { index, item ->
                val hash = MessageDigest.getInstance("SHA-256").digest(files[index].readBytes()).joinToString("") { "%02x".format(it) }.take(16)
                val shown = if (item.kind == Clipboard.Kind.TEXT && !clip.sensitive) " \"" + files[index].readText().take(60) + "\"" else ""
                println("Clipboard: ${item.kind} ${item.mime} ${item.name} ${files[index].length()} bytes sha16=$hash${if (clip.sensitive) " SENSITIVE" else ""}$shown")
            }
            return true
        }
    }

    var member: Member? = null
    fun list(state: Member.State) = state.devices.joinToString("\n") { "    ${it.kind.name.padEnd(8)} ${it.name}${if (it.id == state.selfId) "  (this device)" else ""}" }
    var before = Member.State()
    member = Member(platform) { state ->
        val names = { id: String -> state.devices.firstOrNull { it.id == id }?.name ?: id.take(8) }
        if (state.linked != before.linked) println("Linked to: ${state.linked.map(names).ifEmpty { listOf("nobody") }.joinToString()}")
        if (state.devices.map { it.id to it.name } != before.devices.map { it.id to it.name }) println("Devices:\n${list(state)}")
        if (before.inGarden == true && state.inGarden == false) println("This device is no longer in the garden.")
        before = state
    }
    val clipboard = ClipboardSync(member, platform).also(member::add)
    // Pictures of devices are passed on like any member would, and said as they arrive.
    dev.opengarden.core.PictureShare(member, File(platform.folder, "pictures")).also { share ->
        share.onPicture = { device -> println("PICTURE $device ${share.file(device)?.length()}") }
        member.add(share)
    }
    clipboard.onShared = { if (it.from == null) println("Copied here and shared.") }
    // Made-up device pages, with --fake-pages: the apps can be tried against a phone that isn't real.
    // With --look alone it serves nothing and only looks.
    val services = (options["--fake-pages"] ?: options["--look"])?.let {
        val needs = options["--fake-needs"].orEmpty().split(',').mapNotNull { word -> dev.opengarden.core.pages.Category.entries.firstOrNull { it.name.equals(word.trim(), ignoreCase = true) } }.toSet()
        val fake = options["--fake-pages"]?.let { FakePages(File(platform.folder, "fake"), options["--name"] ?: "Test Mac", needs) }
        val services = dev.opengarden.core.pages.DeviceServices(member, fake?.sources() ?: dev.opengarden.core.pages.Sources.NONE, File(platform.folder, "pages"))
        fake?.changes = services.changes
        services.downloads = File(platform.folder, "fake/storage/Download")
        services.pages.listen(object : dev.opengarden.core.pages.PageListener {
            override fun catalogueChanged(device: String, catalogue: dev.opengarden.core.pages.Catalogue?) {
                val name = member.state.devices.firstOrNull { it.id == device }?.name ?: device.take(8)
                println("PAGES $name offers: ${catalogue?.offers?.joinToString { it.category.name.lowercase() + if (it.readiness != dev.opengarden.core.pages.Readiness.READY) " (needs permission)" else "" }.orEmpty().ifEmpty { "nothing" }}")
            }
        })
        member.add(services)
        if (fake != null) println("Serving made-up device pages.")
        services
    }
    val looked = HashSet<String>()
    if (options["--asleep"] != null) clipboard.awake = false

    fun waitFor(what: String, seconds: Int = 10, check: () -> Boolean) {
        val until = System.currentTimeMillis() + seconds * 1000
        while (!check()) {
            if (System.currentTimeMillis() > until) fail("gave up waiting for $what")
            Thread.sleep(50)
        }
    }
    waitFor("the saved garden to be read") { member.state.inGarden != null }

    when (args[0]) {
        "start" -> {
            member.start()
            val code = member.invite() ?: fail("this device has no address to put in a code")
            options["--qr"]?.let { draw(Qr.encode(code), File(it)) }
            println("Invite (${code.length} characters)${options["--qr"]?.let { ", drawn in $it" } ?: ""}:\n$code")
        }
        "join" -> {
            val text = options["--code"] ?: options["--screenshot"]?.let { readCode(File(it)) } ?: fail("join needs --code or --screenshot")
            val invite = Invite.decode(text) ?: fail("that isn't an invite: $text")
            println("Read an invite from ${invite.fromName} at ${invite.hosts}:${invite.port} (${text.length} characters).")
            member.join(if (to != null) invite.copy(hosts = to.first, port = to.second) else invite)
        }
        "request" -> {
            val code = member.request()
            options["--qr"]?.let { draw(Qr.encode(code), File(it)) }
            println("Waiting to be let in. Code (${code.length} characters)${options["--qr"]?.let { ", drawn in $it" } ?: ""}:\n$code")
            waitFor("a member to scan the code", seconds = 600) { member.state.inGarden == true }
            println("Let in.")
        }
        "resume" -> if (member.state.inGarden != true) fail("there is no garden in $folder")
        else -> fail(USAGE)
    }
    println("In the garden as ${member.state.self?.name}.")

    if (options["--invite"] != null) println("Invite: " + (member.invite() ?: "none: no address"))

    options["--admit"]?.let { code ->
        val request = JoinRequest.decode(code) ?: fail("that isn't a join request: $code")
        println("Let ${member.admit(request).name} in.")
    }

    val started = System.currentTimeMillis()
    val until = started + (options["--for"]?.toLong() ?: 30) * 1000
    var removed = options["--remove"] == null
    var copied = options["--copy"] == null && options["--copy-file"] == null
    var woken = options["--wake-after"] == null
    while (System.currentTimeMillis() < until && member.state.inGarden == true) {
        Thread.sleep(200)
        val linked = member.state.linked.isNotEmpty()
        if (!woken && System.currentTimeMillis() - started > options["--wake-after"]!!.toLong() * 1000) {
            clipboard.awake = true
            println("Woke.")
            woken = true
        }
        if (options["--look"] != null && services != null) {
            for (device in member.state.linked - looked) {
                if (services.pages.catalogue(device) == null) continue
                looked += device
                look(services.pages, device, member.state.devices.firstOrNull { it.id == device }?.name ?: device.take(8), File(platform.folder, "looked"))
            }
        }
        if (!removed && linked) {
            member.state.devices.firstOrNull { it.name == options["--remove"] }?.let {
                member.remove(it.id)
                println("Removed ${it.name}.")
                removed = true
            }
        }
        if (!copied && linked && System.currentTimeMillis() - started > 2_000) {
            copied = true
            File(platform.clips, "copied").let { out ->
                platform.clips.mkdirs()
                val file = options["--copy-file"]?.let(::File)
                val item = if (file != null) {
                    file.copyTo(out, overwrite = true)
                    val mime = when (file.extension.lowercase()) { "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "txt" -> "text/plain"; else -> "application/octet-stream" }
                    Clipboard.Item(Clipboard.Kind.FILE, mime, file.name)
                } else {
                    out.writeText(options["--copy"]!!)
                    Clipboard.Item(Clipboard.Kind.TEXT, "text/plain")
                }
                clipboard.copied(listOf(item), listOf(out), sensitive = false)
            }
        }
    }
    if (options["--leave"] != null && member.state.inGarden == true) {
        member.leave()
        println("Left the garden.")
    }
    services?.close()
    member.close()
    if (temporary) folder.deleteRecursively()
    exitProcess(0)
}

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(2)
}

/** Reads the pairing code in a picture, such as a screenshot of a phone showing one. */
private fun readCode(file: File): String {
    val image = ImageIO.read(file) ?: fail("couldn't open $file as a picture")
    val source = object : LuminanceSource(image.width, image.height) {
        private val grey = ByteArray(width * height).also { out ->
            val rgb = image.getRGB(0, 0, width, height, null, 0, width)
            for (i in rgb.indices) {
                val p = rgb[i]
                out[i] = (((p shr 16 and 0xFF) * 299 + (p shr 8 and 0xFF) * 587 + (p and 0xFF) * 114) / 1000).toByte()
            }
        }
        override fun getRow(y: Int, row: ByteArray?): ByteArray = (row?.takeIf { it.size >= width } ?: ByteArray(width)).also { System.arraycopy(grey, y * width, it, 0, width) }
        override fun getMatrix(): ByteArray = grey
    }
    return runCatching { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text }.getOrElse { fail("found no code in $file") }
}

/** Draws a code as a picture with a white border, for a screen to show. */
private fun draw(qr: Qr, file: File) {
    val scale = 12
    val border = 4 * scale
    val side = qr.size * scale + 2 * border
    val image = BufferedImage(side, side, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until side) for (x in 0 until side) {
        val mx = (x - border).floorDiv(scale)
        val my = (y - border).floorDiv(scale)
        val dark = mx in 0 until qr.size && my in 0 until qr.size && qr[mx, my]
        image.setRGB(x, y, if (dark) 0x111113 else 0xFFFFFF)
    }
    ImageIO.write(image, "png", file)
}
