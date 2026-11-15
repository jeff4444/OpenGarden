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

package dev.opengarden.mac.pages

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.OverviewSource
import dev.opengarden.core.pages.Playing
import dev.opengarden.core.pages.ServiceError
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.concurrent.thread

/**
 * The side panel's facts for this Mac: its battery (a laptop's), the startup disk, "macOS 27",
 * Wi-Fi or Ethernet, and what is playing. No Ring: a Mac has nothing to find it by.
 *
 * Since macOS 15.4 an app may no longer read what is playing, only that something is (from the
 * sound output): then [Playing.title] is null and the page says "Something is playing". Play and
 * pause still work.
 */
class MacOverview(private val layer: Layer?, private val pages: MacPages) : OverviewSource {
    @Volatile private var last: Overview? = null

    private val media: Boolean by lazy { layer?.ask("media.available", 3)?.bool("available") == true }

    init {
        layer?.let { layer ->
            // macOS's own notices (power, network, sound output); nothing is polled.
            layer.on("device.changed") { thread(name = "pages-overview", isDaemon = true) { changed() } }
            thread(name = "pages-overview", isDaemon = true) { layer.ask("device.watch") }
        }
    }

    override fun abilities(): Set<String> = if (media) setOf(Abilities.MEDIA) else emptySet()

    override fun overview(): Overview = read().also { last = it }

    override fun media(action: MediaAction) {
        if (!media) throw ServiceError(ServiceError.Code.NOT_OFFERED, "${pages.words.device} can't be played or paused from here.")
        val answer = layer?.ask("media.control") {
            put("action", when (action) {
                MediaAction.PLAY -> "play"
                MediaAction.PAUSE -> "pause"
                MediaAction.NEXT -> "next"
                MediaAction.PREVIOUS -> "previous"
            })
        } ?: throw failed(pages.words.noNative())
        if (answer.bool("sent") != true) throw failed(pages.words.wrong())
    }

    private fun changed() {
        val now = runCatching { read() }.getOrNull() ?: return
        val before = last
        last = now
        // The disk's free space moves all the time; only what the person would notice is said.
        if (before == null || before.copy(at = 0, storageFree = null) != now.copy(at = 0, storageFree = null)) pages.changes.overviewChanged(now)
    }

    private fun read(): Overview {
        val info = layer?.ask("device.info", 5)
        val power = info?.obj("power")
        val disk = info?.obj("disk")
        val root = File("/")
        return Overview(
            battery = power?.int("level")?.coerceIn(0, 100),
            // On its power adapter counts as charging, even while macOS holds the battery at 80%.
            charging = power?.let { it.bool("charging") == true || it.bool("plugged") == true },
            storageFree = disk?.long("free") ?: root.usableSpace.takeIf { it > 0 },
            storageTotal = disk?.long("total") ?: root.totalSpace.takeIf { it > 0 },
            system = "macOS " + (info?.int("system")?.toString() ?: System.getProperty("os.version").substringBefore('.')),
            network = when (info?.str("network")) {
                "wifi" -> Network.WIFI
                "ethernet" -> Network.ETHERNET
                "cellular" -> Network.CELLULAR
                "none" -> Network.NONE
                else -> null
            },
            playing = info?.let(::playing),
            at = System.currentTimeMillis(),
        )
    }

    companion object {
        /** Sound that isn't something playing: the system's own, calls' rings, and OpenGarden. */
        private val notPlaying = setOf(
            "com.apple.audio.SystemSoundServer-OSX", "com.apple.systemsoundserverd", "com.apple.coreaudiod",
            "com.apple.controlcenter", "com.apple.notificationcenterui", "com.apple.accessibility.heard",
            "com.apple.CoreSpeech", "com.apple.siri", "dev.opengarden.mac",
        )

        /** What is playing, from what macOS says ([info] is the native layer's "device.info"). */
        internal fun playing(info: JsonObject): Playing? {
            val apps = info.list("apps").mapNotNull { it as? JsonObject }
                .filter { app -> app.str("id")?.let { it !in notPlaying && !it.startsWith("pid ") } ?: false }
            val now = info.obj("nowPlaying")
            val title = now?.str("title")
            val output = info.obj("output")?.let { out -> if (out.bool("builtIn") == true) "its speakers" else out.str("name") }
            val app = apps.firstNotNullOfOrNull { appName(it.str("id")!!, it.str("name")) }
            return when {
                title != null -> Playing(
                    title = title,
                    artist = now.str("artist"),
                    app = app,
                    output = output,
                    playing = (now.double("rate") ?: if (apps.isNotEmpty()) 1.0 else 0.0) > 0,
                )
                apps.isNotEmpty() -> Playing(title = null, app = app, output = output, playing = true)
                else -> null
            }
        }

        /** The app as the person knows it: a browser's helper is the browser. */
        internal fun appName(id: String, name: String?): String? = when {
            id.startsWith("com.apple.WebKit") -> "Safari"
            name == null -> null
            else -> name.replace(Regex(""" Helper( \(.*\))?$"""), "").trim().ifEmpty { null }
        }
    }
}
