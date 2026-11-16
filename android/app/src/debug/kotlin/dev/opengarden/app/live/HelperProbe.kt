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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import dev.opengarden.core.Crypto
import dev.opengarden.core.live.LiveChannel
import dev.opengarden.core.toBase64Url
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Debug builds only: one live session end to end on the phone, with no Mac. PhoneLive sends it
 * as for a real watcher (the real helper captures and encodes, the Relay carries it), and this
 * watches it over core's own encrypted LiveChannel on 127.0.0.1, counting what comes and how
 * late. Logs under HelperProbe; nothing it receives is kept.
 *
 *     adb shell am broadcast -n dev.opengarden.dev/dev.opengarden.app.live.HelperProbe \
 *         --es request '{"kind":"screen","display":"new","app":"com.google.android.deskclock","video":{"maxSide":1280},"control":true}' \
 *         --ei seconds 6 --es taps 0.7,0.96@2
 *
 * (two dashes before es and ei). `request` is core's Request as JSON; `taps` X,Y@SECONDS[;...]
 * go in as touches on the input track.
 */
class HelperProbe : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val done = goAsync()
        val text = intent.getStringExtra("request") ?: """{"kind":"screen","video":{}}"""
        val seconds = intent.getIntExtra("seconds", 6)
        val taps = intent.getStringExtra("taps")
        thread(name = "helper-probe") {
            try {
                probe(context, text, seconds, taps)
            } catch (t: Throwable) {
                say("failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                done.finish()
            }
        }
    }

    private fun probe(context: Context, text: String, seconds: Int, taps: String?) {
        val live = PhoneLive.of(context)
        val request = LiveJson.json.decodeFromString(dev.opengarden.core.live.Request.serializer(), text)
        val session = Crypto.randomBytes(16).toBase64Url()
        val key = Crypto.randomBytes(32)
        val t0 = SystemClock.elapsedRealtime()
        val sending = live.send(session, key, request, "probe")
        say("granted in ${SystemClock.elapsedRealtime() - t0} ms: port ${sending.port}, video ${sending.video}, audio ${sending.audio}")
        val channel = LiveChannel.connect(listOf("127.0.0.1"), sending.port, session, key)
        val delays = ArrayList<Long>()
        var frames = 0
        var keys = 0
        var setups = 0
        var sounds = 0
        var bytes = 0L
        var first = 0L
        var last = 0L
        val reader = thread(name = "helper-probe-read") {
            try {
                while (true) {
                    val f = channel.receive()
                    val now = System.nanoTime()
                    when (f.track) {
                        LiveChannel.Companion.Track.CONTROL -> say("control: ${String(f.payload, Charsets.UTF_8)}")
                        LiveChannel.Companion.Track.VIDEO -> {
                            if (f.flags and LiveChannel.Companion.Flags.CONFIG != 0) {
                                setups++
                            } else {
                                frames++
                                if (f.flags and LiveChannel.Companion.Flags.KEY != 0) keys++
                                bytes += f.payload.size
                                if (first == 0L) first = now
                                last = now
                                synchronized(delays) { delays += now / 1000 - f.pts }
                            }
                        }
                        LiveChannel.Companion.Track.AUDIO -> sounds++
                    }
                }
            } catch (e: Exception) {
                // the session ended
            }
        }
        val start = System.nanoTime()
        taps?.split(';')?.filter { it.isNotBlank() }?.map { it.split('@') }?.sortedBy { it[1].toDouble() }?.forEach { t ->
            val at = start + (t[1].toDouble() * 1e9).toLong()
            while (System.nanoTime() < at) Thread.sleep(10)
            val (x, y) = t[0].split(',').map { it.toDouble() }
            for (a in listOf("down", "up")) {
                channel.sendJson(LiveChannel.Companion.Track.INPUT, JSONObject().put("t", "touch").put("a", a).put("id", 1).put("x", x).put("y", y).toString())
                Thread.sleep(60)
            }
            say("tapped $x,$y")
        }
        while (System.nanoTime() - start < seconds * 1_000_000_000L) Thread.sleep(50)
        live.end(session, null)
        runCatching { channel.close() }
        reader.join(2000)
        val d = synchronized(delays) { delays.sorted() }
        val span = (last - first) / 1e9
        say(String.format(java.util.Locale.US,
            "video: %d frames (%d key, %d setup), %.1f fps, %d kbit/s; picture drawn to here: median %.1f ms, 95%% %.1f, max %.1f; sound packets %d",
            frames, keys, setups, if (span > 0) (frames - 1) / span else 0.0, if (span > 0) (bytes * 8 / span / 1000).toLong() else 0L,
            if (d.isEmpty()) 0.0 else d[d.size / 2] / 1000.0, if (d.isEmpty()) 0.0 else d[(d.size * 0.95).toInt()] / 1000.0,
            if (d.isEmpty()) 0.0 else d.last() / 1000.0, sounds))
    }

    private fun say(line: String) {
        Log.i("HelperProbe", line)
    }
}
