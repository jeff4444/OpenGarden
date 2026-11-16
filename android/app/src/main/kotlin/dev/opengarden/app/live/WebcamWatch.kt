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
import android.view.Surface
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Where a session watched as this phone's camera ([dev.opengarden.core.live.Output.WEBCAM]) goes:
 * the Camera feature's camera window, which hands over the helper's virtual camera as a Surface.
 * Set on [PhoneLive.setWebcam]; while one is set, this phone shows cameras.
 */
interface WebcamTarget {
    /**
     * Where [session]'s picture is decoded to, at exactly [width] by [height] (the request's
     * `video.exact`). Null refuses it, and the session ends.
     */
    fun surface(session: String, width: Int, height: Int): Surface?

    /** That session ended, at either end. */
    fun ended(session: String, why: String?)
}

/**
 * A session watched as this phone's camera: its picture decoded straight into [surface], with no
 * window and no sound. The source sends it upright and unmirrored at the size asked for, so the
 * picture goes in as it comes. The newest picture wins, as in the viewer.
 */
class WebcamWatch(
    val watch: Watch,
    private val surface: Surface,
    private val ended: (String?) -> Unit,
    private val controlled: (String) -> Unit = {},
) {
    private val over = AtomicBoolean(false)
    @Volatile private var line: LiveLine? = null
    private val decoder = VideoDecoder(askKeyFrame = { send(LiveJson.message("keyframe")) })

    private fun send(message: JSONObject) {
        thread(isDaemon = true) { runCatching { line?.sendJson(Tracks.CONTROL, message.toString()) } }
    }

    fun start() {
        watch.onEnd = { stop() }
        watch.control = { json -> thread(isDaemon = true) { runCatching { line?.sendJson(Tracks.CONTROL, json) } } }
        decoder.surface(surface)
        thread(name = "live-webcam", isDaemon = true) {
            var why: String? = null
            try {
                val connected = watch.connect()
                line = connected
                if (over.get()) connected.stopAndClose()
                // A picture to start from at once: an app opening the camera shouldn't wait for one.
                send(LiveJson.message("keyframe"))
                while (!over.get()) {
                    val frame = connected.receive()
                    when (frame.track) {
                        Tracks.VIDEO -> decoder.frame(frame.flags, frame.pts, frame.payload)
                        Tracks.CONTROL -> {
                            val message = JSONObject(String(frame.payload, Charsets.UTF_8))
                            when (message.optString("t")) {
                                "format" -> {
                                    LiveJson.codec(message.optString("codec"))?.let { codec ->
                                        decoder.format(codec, message.optInt("width"), message.optInt("height"), message.optInt("fps", 30).coerceIn(1, 240))
                                    }
                                    controlled(message.toString())
                                }
                                "ended" -> {
                                    why = message.optString("why").takeIf { it.isNotBlank() }
                                    break
                                }
                                "hello" -> {}
                                // camera.state, camera.taken: the screens' to hear.
                                else -> controlled(message.toString())
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!over.get()) {
                    Log.i(TAG, "live: the camera's connection ended: ${t.javaClass.simpleName}")
                    why = "The connection to ${watch.sourceName} was lost."
                }
            }
            val mine = !over.getAndSet(true)
            decoder.stop()
            line?.close()
            if (mine) ended(why)
        }
    }

    fun stop() {
        if (!over.compareAndSet(false, true)) return
        decoder.stop()
        line?.stopAndClose()
    }

    private companion object {
        const val TAG = "OpenGarden"
    }
}
