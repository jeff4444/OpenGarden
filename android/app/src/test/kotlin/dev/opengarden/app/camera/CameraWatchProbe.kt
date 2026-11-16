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

package dev.opengarden.app.camera

import dev.opengarden.core.live.LiveChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A watcher for a phone's own camera (CameraProbe on the phone), run by hand: skipped unless
 * OG_CAMERA_PORT is set. Counts what comes (pictures, key frames, setups, `format`, `camera.*`),
 * never looks at a picture, and writes the counts to OG_CAMERA_OUT.
 *
 *     adb forward tcp:<port> tcp:<port>
 *     OG_CAMERA_PORT=<port> OG_CAMERA_SESSION=<id> OG_CAMERA_KEY=<key> OG_CAMERA_OUT=/path/counts.txt \
 *         ./gradlew :android:app:testDebugUnitTest --tests '*CameraWatchProbe' --rerun
 *
 * Steps: watch; `switch {maxSide: 640}`; `camera.zoom {ratio: 2}`; `keyframe`; `bitrate`;
 * `switch {exact: 1280x720}`; `camera.photo` (the probe drops it); `stop`.
 */
class CameraWatchProbe {

    private class Counts {
        val pictures = AtomicInteger()
        val keys = AtomicInteger()
        val setups = AtomicInteger()
        val bytes = java.util.concurrent.atomic.AtomicLong()
        val messages = ConcurrentLinkedQueue<JsonObject>()

        fun line(): String = "pictures=${pictures.get()} key=${keys.get()} setup=${setups.get()} kbytes=${bytes.get() / 1024}"
    }

    @Test
    fun watch() {
        val port = System.getenv("OG_CAMERA_PORT")?.toIntOrNull() ?: return
        val session = System.getenv("OG_CAMERA_SESSION")!!
        val key = Base64.getUrlDecoder().decode(System.getenv("OG_CAMERA_KEY")!!)
        val out = StringBuilder()
        fun note(s: String) {
            out.appendLine(s)
            println(s)
        }

        val started = System.currentTimeMillis()
        val channel = LiveChannel.connect(listOf("127.0.0.1"), port, session, key)
        note("connected in ${System.currentTimeMillis() - started} ms")
        val now = java.util.concurrent.atomic.AtomicReference(Counts())
        val all = Counts()
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        val reader = thread(name = "watch") {
            try {
                while (true) {
                    val f = channel.receive()
                    when (f.track) {
                        LiveChannel.Companion.Track.VIDEO -> for (c in listOf(now.get(), all)) {
                            if (f.flags and LiveChannel.Companion.Flags.CONFIG != 0) c.setups.incrementAndGet()
                            else {
                                c.pictures.incrementAndGet()
                                if (f.flags and LiveChannel.Companion.Flags.KEY != 0) c.keys.incrementAndGet()
                                c.bytes.addAndGet(f.payload.size.toLong())
                            }
                        }
                        LiveChannel.Companion.Track.CONTROL -> {
                            val m = Json.parseToJsonElement(String(f.payload, Charsets.UTF_8)).jsonObject
                            now.get().messages += m
                            all.messages += m
                        }
                    }
                }
            } catch (e: Exception) {
                closed.set(true)
            }
        }

        fun send(json: String) = channel.sendJson(LiveChannel.Companion.Track.CONTROL, json)
        fun t(m: JsonObject) = m["t"]?.jsonPrimitive?.content
        fun phase(name: String, ms: Long) {
            now.set(Counts())
            Thread.sleep(ms)
            val c = now.get()
            val said = c.messages.map { m ->
                when (t(m)) {
                    // A format's fields are sizes and names, not pictures.
                    "format" -> "format ${m["width"]}x${m["height"]} rot=${m["rotation"]} mirrored=${m["mirrored"]} ${m["codec"]} ${m["fps"]}fps"
                    else -> m.toString()
                }
            }
            note("$name (${ms / 1000} s): ${c.line()} ${"%.1f".format(c.pictures.get() * 1000.0 / ms)} fps; said: $said")
        }

        phase("start", 6000)
        send("""{"t":"switch","maxSide":640}""")
        phase("switch maxSide 640", 4000)
        send("""{"t":"camera.zoom","ratio":2.0}""")
        phase("zoom 2", 1500)
        send("""{"t":"keyframe"}""")
        phase("keyframe", 1500)
        send("""{"t":"bitrate","bps":1000000}""")
        phase("bitrate 1 Mbit/s", 3000)
        send("""{"t":"switch","exact":{"width":1280,"height":720,"fps":30}}""")
        phase("switch exact 1280x720", 4000)
        send("""{"t":"camera.photo","id":"p1","full":false,"flash":false,"format":"jpeg","to":"downloads"}""")
        phase("photo", 8000)
        send("""{"t":"stop"}""")
        reader.join(5000)
        note("stop: connection closed=${closed.get()}; ended said=${all.messages.any { t(it) == "ended" }}")
        note("all: ${all.line()} formats=${all.messages.count { t(it) == "format" }} states=${all.messages.count { t(it) == "camera.state" }} taken=${all.messages.filter { t(it) == "camera.taken" }}")
        runCatching { channel.close() }
        System.getenv("OG_CAMERA_OUT")?.let { File(it).writeText(out.toString()) }
        assertTrue(all.pictures.get() > 0, "no pictures came")
    }
}
