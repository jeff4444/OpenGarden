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

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.OverviewSource
import dev.opengarden.core.pages.Playing
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The PC's side panel: its battery (a laptop's), the system disk, which Windows, the network, and
 * what is playing, with play, pause and skip through the system's media controls (the ones the
 * media keys drive). No Ring: only phones ring.
 */
class WindowsOverview(private val native: Native?, private val platform: WindowsPlatform) : OverviewSource {
    private val soon = Executors.newSingleThreadScheduledExecutor { Thread(it, "overview").apply { isDaemon = true } }
    private val waiting = AtomicBoolean(false)
    @Volatile private var changes: Changes? = null
    @Volatile private var last: Overview? = null

    override fun abilities(): Set<String> = if (native != null) setOf(Abilities.MEDIA) else emptySet()

    override fun overview(): Overview {
        val power = native?.ask("power.status")
        val battery = power?.number("battery")
        val disk = File((System.getenv("SystemDrive") ?: "C:") + "\\").takeIf { it.totalSpace > 0 }
        return Overview(
            battery = battery,
            // Plugged in, as the page says it: "100%, plugged in".
            charging = battery?.let { power?.flag("ac") == true || power?.flag("charging") == true },
            storageFree = disk?.usableSpace,
            storageTotal = disk?.totalSpace,
            system = platform.system,
            network = network(),
            playing = native?.ask("media.now")?.let(::playing),
            at = System.currentTimeMillis(),
        )
    }

    override fun media(action: MediaAction) {
        val native = native ?: throw ServiceError(ServiceError.Code.NOT_OFFERED, "${platform.name} can’t be played or paused from here.")
        val done = when (action) {
            // Hand-off's own pause: whatever is playing stops.
            MediaAction.PAUSE -> native.ask("media.pause")
            else -> native.ask("media.control") { put("action", action.name.lowercase()) }
        } != null
        if (!done) {
            throw ServiceError(
                ServiceError.Code.FAILED,
                when (action) {
                    MediaAction.PAUSE -> "Nothing is playing on ${platform.name}."
                    MediaAction.PLAY -> "There’s nothing to play on ${platform.name}."
                    else -> "What is playing on ${platform.name} can’t skip."
                },
            )
        }
        soon()
    }

    /** From now on, a change to the battery or to what is playing is told to [changes]. */
    fun serving(changes: Changes) {
        this.changes = changes
        val native = native ?: return
        native.on("power.changed") { soon() }
        native.on("media.changed") { soon() }
        native.tell("overview.watch")
    }

    /** Half a second after a change (they come in twos and threes), the overview again, told only if it differs. */
    private fun soon() {
        if (changes == null || !waiting.compareAndSet(false, true)) return
        soon.schedule({
            waiting.set(false)
            runCatching {
                val now = overview()
                if (now.copy(at = 0) != last?.copy(at = 0)) {
                    last = now
                    changes?.overviewChanged(now)
                }
            }
        }, 500, TimeUnit.MILLISECONDS)
    }

    /** Wi-Fi or Ethernet: what the PC's first address is on, as the native layer chose it for the garden. */
    private fun network(): Network {
        when (native?.ask("net.addresses")?.text("network")) {
            "wifi" -> return Network.WIFI
            "ethernet" -> return Network.ETHERNET
            "none" -> return Network.NONE
        }
        // Without the native layer: Java names Windows' network adapters by kind ("wlan1", "eth3").
        return runCatching {
            val up = NetworkInterface.networkInterfaces().filter { adapter ->
                adapter.isUp && !adapter.isLoopback && !adapter.isVirtual &&
                    adapter.inetAddresses().anyMatch { it is Inet4Address && it.isSiteLocalAddress } &&
                    VIRTUAL.none { adapter.displayName.orEmpty().lowercase().contains(it) }
            }.map { it.name }.toList()
            when {
                up.any { it.startsWith("wlan") } -> Network.WIFI
                up.any { it.startsWith("eth") } -> Network.ETHERNET
                else -> Network.NONE
            }
        }.getOrDefault(Network.NONE)
    }

    private companion object {
        val VIRTUAL = listOf("virtual", "hyper-v", "vpn", "wsl", "tap-", "vethernet")

        fun JsonObject.text(name: String): String? = this[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        fun JsonObject.number(name: String): Int? = this[name]?.jsonPrimitive?.intOrNull
        fun JsonObject.flag(name: String): Boolean? = this[name]?.jsonPrimitive?.booleanOrNull

        /** What media.now says, as the page shows it: "Focus mix", "Spotify · on its speakers". */
        fun playing(said: JsonObject): Playing? {
            if (said.flag("present") != true) return null
            return Playing(
                title = said.text("title"),
                artist = said.text("artist"),
                app = appName(said.text("app")),
                output = if (said.flag("speakers") == true) "its speakers" else said.text("output"),
                playing = said.flag("playing") == true,
            )
        }

        /** The app as the person knows it. The Start menu names most; a few say only their program's name ("Spotify.exe"). */
        fun appName(said: String?): String? {
            val name = said?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            // A Store app's id the Start menu didn't name ("Publisher.App_8wekyb3d8bbwe!App"): nothing to show.
            if ('!' in name) return null
            return name.removeSuffix(".exe").removeSuffix(".EXE").replaceFirstChar { it.uppercase() }
        }
    }
}
