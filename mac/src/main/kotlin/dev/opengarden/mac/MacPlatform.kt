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

package dev.opengarden.mac

import dev.opengarden.core.DeviceKind
import dev.opengarden.desktop.DesktopPlatform
import dev.opengarden.desktop.Native
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * What the garden needs from this Mac: where to keep the garden, how the Mac describes itself,
 * and announcing it on the network. Everything here asks macOS through its own command-line
 * tools; the native layer (Swift) takes these over as it grows.
 */
class MacPlatform(
    private val native: Native?,
    override val folder: File = File(System.getProperty("opengarden.folder") ?: (System.getProperty("user.home") + "/Library/Application Support/OpenGarden")),
) : DesktopPlatform {

    /** The model as macOS names it ("Mac15,6"); also what picks this Mac's picture. */
    override val model: String = ask("sysctl", "-n", "hw.model") ?: ""

    init {
        folder.mkdirs()
        // Only the person whose Mac this is may look inside, and it stays out of Time Machine:
        // the garden's key is in here, and a restored copy would be a second this-Mac.
        folder.setReadable(false, false); folder.setReadable(true, true)
        folder.setExecutable(false, false); folder.setExecutable(true, true)
        ask("tmutil", "addexclusion", folder.absolutePath)
    }

    override fun describe(id: String, joined: Long) = DeviceRecord(
        id = id,
        kind = DeviceKind.MAC,
        // -Dopengarden.name: a second copy run for testing (a throwaway member beside the real
        // one) needs a name of its own. The signed app takes no such options (mac/launcher).
        name = System.getProperty("opengarden.name") ?: ask("scutil", "--get", "ComputerName") ?: "Mac",
        model = model,
        system = "macOS " + (ask("sw_vers", "-productVersion")?.substringBefore('.') ?: ""),
        details = mapOf("joined" to joined.toString()),
    )

    /**
     * Announces this Mac on the network and listens for the garden's other members, through the
     * native layer's Bonjour. Without the native layer it can only announce (with the system's
     * own tool), which is enough for phones to find it but not for two Macs to find each other.
     */
    override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery {
        val name = "OpenGarden-" + selfId.take(12)
        val native = native ?: return announceOnly(name, gardenId, selfId, port)
        val known = ConcurrentHashMap<String, Pair<List<String>, Int>>()
        native.on("bonjour.found") { message ->
            val txt = message["txt"]?.jsonObject ?: return@on
            val device = txt["d"]?.jsonPrimitive?.content ?: return@on
            // Other gardens on the same network announce themselves the same way.
            if (txt["g"]?.jsonPrimitive?.content != gardenId || device == selfId) return@on
            val hosts = message["hosts"]!!.jsonArray.map { it.jsonPrimitive.content }
            val at = message["port"]!!.jsonPrimitive.int
            known[device] = hosts to at
            found(device, hosts, at)
        }
        native.ask("bonjour.announce") {
            put("name", name)
            put("type", SERVICE)
            put("port", port)
            putJsonObject("txt") {
                put("g", gardenId)
                put("d", selfId)
            }
        }
        native.ask("bonjour.browse") { put("type", SERVICE) }
        // For tests: a member Bonjour can't show, such as a phone emulator behind adb's port
        // forwarding. -Dopengarden.reach=<device id>@<host>:<port>. Never set in a build people use.
        System.getProperty("opengarden.reach")?.let { where ->
            runCatching {
                val device = where.substringBefore('@')
                val hosts = listOf(where.substringAfter('@').substringBeforeLast(':'))
                val at = where.substringAfterLast(':').toInt()
                known[device] = hosts to at
                found(device, hosts, at)
            }
        }
        return object : Member.Discovery {
            override fun known(): Map<String, Pair<List<String>, Int>> = known.toMap()
            override fun close() {
                native.tell("bonjour.stop")
            }
        }
    }

    private fun announceOnly(name: String, gardenId: String, selfId: String, port: Int): Member.Discovery {
        val announcing = runCatching {
            ProcessBuilder("dns-sd", "-R", name, SERVICE, "local", port.toString(), "g=$gardenId", "d=$selfId")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
        }.getOrNull()
        val stop = Thread { announcing?.destroy() }
        Runtime.getRuntime().addShutdownHook(stop)
        return object : Member.Discovery {
            override fun known(): Map<String, Pair<List<String>, Int>> = emptyMap()
            override fun close() {
                announcing?.destroy()
                runCatching { Runtime.getRuntime().removeShutdownHook(stop) }
            }
        }
    }

    /**
     * macOS's own picture of this Mac's model, as a PNG, read once and kept in the garden's folder.
     * Null if macOS won't say, in which case the Mac is drawn as a plain laptop.
     */
    override fun picture(): File? {
        val file = File(folder, "this-mac.png")
        if (file.length() > 0) return file
        val script = """
            ObjC.import('AppKit');
            function run(argv) {
              var image = $.NSImage.imageNamed($.NSImageNameComputer);
              var side = 384;
              var rep = $.NSBitmapImageRep.alloc.initWithBitmapDataPlanesPixelsWidePixelsHighBitsPerSampleSamplesPerPixelHasAlphaIsPlanarColorSpaceNameBytesPerRowBitsPerPixel(null, side, side, 8, 4, true, false, $.NSDeviceRGBColorSpace, 0, 0);
              $.NSGraphicsContext.saveGraphicsState;
              $.NSGraphicsContext.setCurrentContext($.NSGraphicsContext.graphicsContextWithBitmapImageRep(rep));
              image.drawInRectFromRectOperationFraction($.NSMakeRect(0, 0, side, side), $.NSZeroRect, $.NSCompositingOperationSourceOver, 1.0);
              $.NSGraphicsContext.restoreGraphicsState;
              rep.representationUsingTypeProperties($.NSBitmapImageFileTypePNG, $.NSDictionary.dictionary).writeToFileAtomically(argv[0], true);
            }
        """.trimIndent()
        ask("osascript", "-l", "JavaScript", "-e", script, file.absolutePath)
        return file.takeIf { it.length() > 0 }
    }

    private companion object {
        const val SERVICE = "_opengarden._tcp"

        /** Runs one of macOS's own tools and returns what it printed, or null if it failed. */
        fun ask(vararg command: String): String? = runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val said = process.inputStream.bufferedReader().readText().trim()
            if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) said.takeIf { it.isNotEmpty() } ?: "" else null
        }.getOrNull()
    }
}
