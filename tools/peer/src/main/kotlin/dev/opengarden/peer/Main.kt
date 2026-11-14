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
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Garden
import dev.opengarden.core.Invite
import dev.opengarden.core.Join
import dev.opengarden.core.JoinRequest
import dev.opengarden.core.Node
import dev.opengarden.core.Qr
import dev.opengarden.core.Registry
import java.awt.image.BufferedImage
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.imageio.ImageIO
import kotlin.system.exitProcess

private const val USAGE = """A garden member in a terminal, for testing.

  start   --qr FILE                         Start a garden and show the code a phone scans to
                                            join it (written to FILE as a picture).
  join    --code TEXT | --screenshot FILE   Join the garden whose code this is, as a new device.
  request --qr FILE                         Show a code as a new Mac would (written to FILE as a
                                            picture) and wait for a member to scan it.
  resume                                    Open the garden saved by an earlier run.

Options:
  --state FILE     Where to keep this member's garden between runs (default: none, start fresh).
  --name NAME      What to call this device (default "Test Mac").
  --kind MAC|PHONE What kind of device to say it is (default MAC).
  --to HOST:PORT   Connect here instead of to the address in the code (for an emulator behind
                   'adb forward').
  --for SECONDS    How long to stay linked before stopping (default 30).
  --admit CODE     Let in the device that shows this code (a Mac waiting to join), as a phone
                   that scanned it would.
  --remove NAME    Once linked, take the device with this name out of the garden.
  --leave          Before stopping, take this device out of the garden.
"""

fun main(args: Array<String>) {
    if (args.isEmpty()) fail(USAGE)
    val options = HashMap<String, String>()
    var i = 1
    while (i < args.size) {
        val name = args[i]
        if (!name.startsWith("--")) fail("didn't expect '$name'\n\n$USAGE")
        if (name == "--leave") { options[name] = "yes"; i += 1 } else { options[name] = args.getOrNull(i + 1) ?: fail("$name needs a value"); i += 2 }
    }
    val state = options["--state"]?.let(::File)
    val self = DeviceRecord(
        id = Registry.newDeviceId(),
        kind = DeviceKind.valueOf(options["--kind"] ?: "MAC"),
        name = options["--name"] ?: "Test Mac",
        model = "Test",
        system = System.getProperty("os.name") + " " + System.getProperty("os.version"),
        details = mapOf("joined" to System.currentTimeMillis().toString()),
    )
    val to = options["--to"]?.let { listOf(it.substringBeforeLast(':')) to it.substringAfterLast(':').toInt() }

    var member: Pair<List<String>, Int>? = null
    val garden: Garden = when (args[0]) {
        "start" -> Garden.start(self)
        "join" -> {
            val text = options["--code"] ?: options["--screenshot"]?.let { readCode(File(it)) } ?: fail("join needs --code or --screenshot")
            val invite = Invite.decode(text) ?: fail("that isn't an invite: $text")
            println("Read an invite from ${invite.fromName} at ${invite.hosts}:${invite.port} (${text.length} characters).")
            member = invite.hosts to invite.port
            Garden.join(invite, self)
        }
        "request" -> {
            val waiting = Join.wait(self, addresses())
            val code = waiting.request.encode()
            options["--qr"]?.let { draw(Qr.encode(code), File(it)) }
            println("Waiting to be let in. Code (${code.length} characters)${options["--qr"]?.let { ", drawn in $it" } ?: ""}:\n$code")
            val joined = waiting.await()
            println("Let in by a member at ${joined.memberHost}:${joined.memberPort}.")
            member = listOf(joined.memberHost) to joined.memberPort
            joined.garden
        }
        "resume" -> Garden.load(state?.takeIf { it.exists() }?.readText() ?: fail("resume needs --state with a saved garden")) ?: fail("couldn't read the saved garden")
        else -> fail(USAGE)
    }
    state?.writeText(garden.save())

    val names = { id: String -> garden.registry.find(id)?.name ?: id.take(8) }
    fun list() = garden.registry.devices().joinToString("\n") { "    ${it.kind.name.padEnd(8)} ${it.name}${if (it.id == garden.selfId) "  (this device)" else ""}" }
    val node = Node(garden, object : Node.Events {
        override fun linksChanged(linked: Set<String>) = println("Linked to: ${linked.map(names).ifEmpty { listOf("nobody") }.joinToString()}")
        override fun devicesChanged(changed: List<DeviceRecord>) {
            state?.writeText(garden.save())
            println("The device list changed (${changed.joinToString { it.name + if (it.removed) " removed" else "" }}):\n${list()}")
            if (garden.registry.removed(garden.selfId)) {
                println("This device was removed from the garden.")
                state?.delete()
                exitProcess(0)
            }
        }
    })
    node.start()
    println("In garden ${garden.key.id} as ${self.name.takeIf { args[0] != "resume" } ?: garden.self?.name}, listening on port ${node.port}.\n${list()}")

    if (args[0] == "start") {
        val code = Invite.create(garden.key, garden.self!!, addresses(), node.port).encode()
        options["--qr"]?.let { draw(Qr.encode(code), File(it)) }
        println("Invite (${code.length} characters)${options["--qr"]?.let { ", drawn in $it" } ?: ""}:\n$code")
    }

    (to ?: member)?.let { (hosts, port) ->
        println(if (node.connect(hosts, port)) "Connected." else "Couldn't connect to $hosts:$port.")
    }

    options["--admit"]?.let { code ->
        val request = JoinRequest.decode(code) ?: fail("that isn't a join request: $code")
        val record = Join.admit(request, garden, node.port)
        node.announce(listOf(record))
        state?.writeText(garden.save())
        println("Let ${record.name} in.")
    }

    val seconds = options["--for"]?.toLong() ?: 30
    val until = System.currentTimeMillis() + seconds * 1000
    var removed = options["--remove"] == null
    while (System.currentTimeMillis() < until) {
        Thread.sleep(500)
        if (!removed) {
            val target = garden.registry.devices().firstOrNull { it.name == options["--remove"] }
            if (target != null && node.linked().isNotEmpty()) {
                node.announce(listOf(garden.registry.remove(target.id)!!))
                println("Removed ${target.name}.")
                removed = true
            }
        }
    }
    if (options["--leave"] != null) {
        garden.registry.remove(garden.selfId)?.let { node.announce(listOf(it)) }
        Thread.sleep(500)
        state?.delete()
        println("Left the garden.")
    } else {
        state?.writeText(garden.save())
    }
    node.close()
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

private fun addresses(): List<String> = NetworkInterface.getNetworkInterfaces().toList()
    .filter { it.isUp && !it.isLoopback }
    .flatMap { it.inetAddresses.toList() }
    .filter { it is Inet4Address && it.isSiteLocalAddress }
    .mapNotNull { it.hostAddress }
