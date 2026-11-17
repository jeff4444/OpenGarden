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

package dev.opengarden.windows

import dev.opengarden.core.DeviceText
import dev.opengarden.desktop.DesktopShare
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.concurrent.thread

/**
 * OpenGarden in Explorer's Send to: each of the garden's devices that takes files, as its own
 * entry, with its picture. Choosing one starts OpenGarden.exe with `--send-to <device>` and the
 * files; a copy already running is handed them (see [WindowsHost.claim]) and sends them through
 * the same transfers as a device's page, at once or when the device is back.
 *
 * (Explorer's newer Share sheet takes only packaged apps, which OpenGarden isn't; Send to is
 * where an ordinary app goes. On Windows 11 it is under "Show more options".)
 *
 * The entries are shortcuts in the person's Send to folder. Only those this app made are ever
 * changed or taken away: their names are kept in the app's folder.
 */
internal class WindowsSendTo(
    private val share: DesktopShare,
    /** OpenGarden.exe: what the entries start. */
    private val app: File,
    appFolder: File,
    private val sendTo: File = File(System.getenv("APPDATA") ?: (System.getProperty("user.home") + "\\AppData\\Roaming"), "Microsoft\\Windows\\SendTo"),
) {
    private val icons = File(appFolder, "send-to")
    private val made = File(appFolder, "send-to.txt")

    /** What the entries say now, so they are written again only when that changes. */
    @Volatile private var shown: List<Triple<String, String, Int>>? = null

    fun start() {
        thread(name = "send-to", isDaemon = true) {
            // The garden changes rarely: a look every so often is enough, and costs nothing.
            while (true) {
                runCatching { update() }
                Thread.sleep(15_000)
            }
        }
    }

    private fun update() {
        if (!sendTo.isDirectory) return
        val targets = share.targets()
        val wanted = targets.map { Triple(it.id, it.name, it.picture.hashCode()) }
        if (wanted == shown) return
        val before = runCatching { made.readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
        icons.mkdirs()
        val shortcuts = mutableListOf<Shortcut>()
        val names = mutableListOf<String>()
        val taken = HashSet<String>()
        for (target in targets) {
            // It goes into the entry's arguments and an icon's file name: only an id as devices make them.
            if (!idFits(target.id)) continue
            var name = fileName(target.name)
            var n = 2
            while (!taken.add(name.lowercase())) name = "${fileName(target.name)} ${n++}"
            val link = File(sendTo, "$name.lnk")
            // Someone else's entry of that name stays theirs.
            if (link.exists() && "$name.lnk" !in before) continue
            val icon = File(icons, "${target.id.take(16)}.ico")
            share.picture(target, dark = false)?.let { png -> runCatching { icon.writeBytes(ico(png)) } }
            shortcuts += Shortcut(link.absolutePath, app.absolutePath, "--send-to ${target.id}", if (icon.isFile) icon.absolutePath else app.absolutePath, description(target.name))
            names += "$name.lnk"
        }
        for (old in before - names.toSet()) File(sendTo, old).takeIf { it.name.endsWith(".lnk") }?.delete()
        if (shortcuts.isNotEmpty() && !write(shortcuts)) return
        made.writeText(names.joinToString("\n", postfix = "\n"))
        shown = wanted
    }

    /** One entry: where its shortcut goes, what it starts and with what, its icon and its tooltip. */
    internal data class Shortcut(val link: String, val target: String, val arguments: String, val icon: String, val description: String)

    /**
     * Makes the shortcuts, through Windows' own scripting (one PowerShell for them all). They go
     * to it as JSON, so nothing in a device's name can become another field or another shortcut.
     */
    private fun write(shortcuts: List<Shortcut>): Boolean {
        val list = File.createTempFile("opengarden-send-to", ".json")
        return try {
            list.writeText(json(shortcuts).toString(), Charsets.UTF_8)
            val script = """
                ${'$'}shell = New-Object -ComObject WScript.Shell
                ${'$'}list = Get-Content -LiteralPath ${'$'}env:OG_SEND_TO -Raw -Encoding UTF8 | ConvertFrom-Json
                foreach (${'$'}e in ${'$'}list) {
                    ${'$'}s = ${'$'}shell.CreateShortcut([string] ${'$'}e.link)
                    ${'$'}s.TargetPath = [string] ${'$'}e.target
                    ${'$'}s.Arguments = [string] ${'$'}e.arguments
                    ${'$'}s.IconLocation = [string] ${'$'}e.icon + ",0"
                    ${'$'}s.Description = [string] ${'$'}e.description
                    ${'$'}s.Save()
                }
            """.trimIndent()
            val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
            val process = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-EncodedCommand", encoded)
                .redirectErrorStream(true)
                .apply { environment()["OG_SEND_TO"] = list.absolutePath }
                .start()
            process.inputStream.readBytes()
            process.waitFor() == 0
        } catch (e: Exception) {
            false
        } finally {
            list.delete()
        }
    }

    companion object {
        /** Whether [id] is a device id as devices make them, fit for a command line and a file name. */
        fun idFits(id: String): Boolean = Regex("[0-9A-Za-z_-]{1,64}").matches(id)

        /** An entry's tooltip: one line, whatever the device calls itself. */
        fun description(name: String): String = "Send with OpenGarden to " + DeviceText.clean(name, DeviceText.NAME)

        /** What the PowerShell that makes the entries reads. */
        internal fun json(shortcuts: List<Shortcut>): JsonArray = buildJsonArray {
            for (s in shortcuts) add(
                buildJsonObject {
                    put("link", JsonPrimitive(s.link))
                    put("target", JsonPrimitive(s.target))
                    put("arguments", JsonPrimitive(s.arguments))
                    put("icon", JsonPrimitive(s.icon))
                    put("description", JsonPrimitive(s.description))
                },
            )
        }

        /** A name Windows allows for a file: the device's, without the characters it refuses. */
        fun fileName(name: String): String =
            DeviceText.clean(name, 200).replace(Regex("[\\\\/:*?\"<>|]"), "").trim().trimEnd('.').take(80).trim().ifEmpty { "Device" }

        /** An icon file holding [png] as it is (Windows reads PNG inside .ico since Vista). */
        fun ico(png: ByteArray): ByteArray {
            val width = ByteBuffer.wrap(png, 16, 4).int
            val height = ByteBuffer.wrap(png, 20, 4).int
            val out = ByteArrayOutputStream()
            val header = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
            header.putShort(0).putShort(1).putShort(1)
            header.put((if (width >= 256) 0 else width).toByte()).put((if (height >= 256) 0 else height).toByte())
            header.put(0).put(0).putShort(1).putShort(32).putInt(png.size).putInt(22)
            out.write(header.array())
            out.write(png)
            return out.toByteArray()
        }

        /** What `--send-to <device> <files…>` asks: the device, and the files. Null when it isn't that. */
        fun asked(args: List<String>): Pair<String, List<File>>? {
            val at = args.indexOf("--send-to")
            if (at < 0 || at + 1 >= args.size) return null
            return args[at + 1] to args.drop(at + 2).filter { !it.startsWith("--") }.map(::File)
        }
    }
}
