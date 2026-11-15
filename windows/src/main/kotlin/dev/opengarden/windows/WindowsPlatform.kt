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

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import dev.opengarden.desktop.DesktopPlatform
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Where the garden is kept: in the person's own local app data, which Windows never roams to another PC. */
fun gardenFolder(): File = File(
    System.getProperty("opengarden.folder")
        ?: ((System.getenv("LOCALAPPDATA") ?: (System.getProperty("user.home") + "\\AppData\\Local")) + "\\OpenGarden"),
)

/**
 * What the garden needs from this PC: where to keep the garden, how the PC describes itself, its
 * addresses, and finding the garden's other members on the network. The native layer answers.
 */
class WindowsPlatform(private val native: Native?, override val folder: File = gardenFolder()) : DesktopPlatform {

    /** What Windows says about this PC: its name, model, which Windows, laptop or desktop. */
    private val info: JsonObject? = native?.ask("system.info")

    private fun said(name: String): String? = info?.get(name)?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

    override val model: String = said("model") ?: ""

    /** What the PC is called: what its page and its words say ("Nothing is playing on Jeff’s Zephyrus"). */
    val name: String get() = said("name") ?: System.getenv("COMPUTERNAME") ?: "PC"

    /** "Windows 11", "Windows 10". */
    val system: String = said("system") ?: System.getProperty("os.name")?.takeIf { it.startsWith("Windows") } ?: "Windows"

    init {
        folder.mkdirs()
    }

    override fun describe(id: String, joined: Long) = DeviceRecord(
        id = id,
        kind = DeviceKind.PC,
        name = name,
        model = model,
        system = said("system") ?: "Windows",
        details = mapOf("joined" to joined.toString(), "form" to (said("form") ?: "laptop")),
    )

    /**
     * This PC's addresses on its real networks, Wi-Fi first. Windows also has addresses on virtual
     * networks (WSL, Hyper-V, VPNs) that a phone can't reach; a code or an invite that offered one
     * of those first would only slow the phone down.
     */
    override fun addresses(): List<String> =
        native?.ask("net.addresses")?.get("addresses")?.jsonArray?.map { it.jsonPrimitive.content }?.takeIf { it.isNotEmpty() }
            ?: Member.localAddresses().filterNot { it.startsWith("172.") }.ifEmpty { Member.localAddresses() }

    /** Announces this PC on the network and listens for the garden's other members, through Windows' own mDNS. */
    override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery? {
        val native = native ?: return null
        val name = "OpenGarden-" + selfId.take(12)
        val known = ConcurrentHashMap<String, Pair<List<String>, Int>>()
        native.on("bonjour.found") { message ->
            val txt = message["txt"]?.jsonObject ?: return@on
            val device = txt["d"]?.jsonPrimitive?.content ?: return@on
            // Other gardens on the same network announce themselves the same way.
            if (txt["g"]?.jsonPrimitive?.content != gardenId || device == selfId) return@on
            val hosts = message["hosts"]!!.jsonArray.map { it.jsonPrimitive.content }
            val at = message["port"]!!.jsonPrimitive.int
            if (known[device] == hosts to at) return@on
            known[device] = hosts to at
            found(device, hosts, at)
        }
        fun announce() = native.ask("bonjour.announce") {
            put("name", name)
            put("type", SERVICE)
            put("port", port)
            putJsonObject("txt") {
                put("g", gardenId)
                put("d", selfId)
            }
        }
        announce()
        native.ask("bonjour.browse") { put("type", SERVICE) }
        // For tests: a member mDNS can't show, such as a phone emulator behind adb's port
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
        // A laptop moves between networks: on a new one it announces itself again, with its new address.
        val open = java.util.concurrent.atomic.AtomicBoolean(true)
        thread(name = "announce-again", isDaemon = true) {
            var before = addresses()
            while (open.get()) {
                Thread.sleep(15_000)
                val now = addresses()
                if (open.get() && now != before && now.isNotEmpty()) announce()
                before = now
            }
        }
        return object : Member.Discovery {
            override fun known(): Map<String, Pair<List<String>, Int>> = known.toMap()
            override fun close() {
                open.set(false)
                native.tell("bonjour.stop")
            }
        }
    }

    private companion object {
        const val SERVICE = "_opengarden._tcp"
    }
}
