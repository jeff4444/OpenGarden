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

package dev.opengarden.app.live

import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A session this phone only listens to: a computer's sound, with no window. It runs under the
 * live notification, which Android needs for sound played in the background.
 */
class SoundWatch(val watch: Watch, private val ended: (String?) -> Unit, private val controlled: (String) -> Unit = {}) {
    private val player = SoundPlayer()
    private val over = AtomicBoolean(false)
    @Volatile private var line: LiveLine? = null

    fun start() {
        watch.onEnd = { stop() }
        watch.control = { json -> thread(isDaemon = true) { runCatching { line?.sendJson(Tracks.CONTROL, json) } } }
        thread(name = "live-listen", isDaemon = true) {
            var why: String? = null
            try {
                val connected = watch.connect()
                line = connected
                if (over.get()) connected.stopAndClose()
                while (!over.get()) {
                    val frame = connected.receive()
                    when (frame.track) {
                        Tracks.AUDIO -> player.frame(frame.flags, frame.pts, frame.payload)
                        Tracks.CONTROL -> {
                            val message = JSONObject(String(frame.payload, Charsets.UTF_8))
                            when (message.optString("t")) {
                                "audio" -> LiveJson.codec(message.optString("codec"))?.let {
                                    player.format(it, message.optInt("rate", 48_000), message.optInt("channels", 2))
                                }
                                "ended" -> {
                                    why = message.optString("why").takeIf { it.isNotBlank() }
                                    break
                                }
                                "hello" -> {}
                                // Anything else, the picture's format included, is the screens' to hear too.
                                else -> controlled(message.toString())
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!over.get()) {
                    Log.i(TAG, "live: the sound's connection ended: ${t.javaClass.simpleName}")
                    why = "The connection to ${watch.sourceName} was lost."
                }
            }
            val mine = !over.getAndSet(true)
            player.stop()
            line?.close()
            if (mine) ended(why)
        }
    }

    fun stop() {
        if (!over.compareAndSet(false, true)) return
        player.stop()
        line?.stopAndClose()
    }

    private companion object {
        const val TAG = "OpenGarden"
    }
}
