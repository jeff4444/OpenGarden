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

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.opengarden.app.live.LiveJson
import dev.opengarden.app.live.PhoneLive
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.VideoWant
import me.kavishdevar.librepods.LibrePodsApplication
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Debug builds only: the app's own camera (no helper) sent to a watcher with no garden around it,
 * from adb, through [PhoneLive.send] as the garden would ask. Logs under the tag CameraProbe. A
 * watcher then connects to the port it logs (CameraWatchProbe, in the app's unit tests, over
 * `adb forward`).
 *
 *     adb shell am start -n dev.opengarden.dev/dev.opengarden.app.camera.CameraProbe --es what start \
 *         --es session <16 bytes, base64url> --es key <32 bytes, base64url> \
 *         [--es camera 0] [--ei maxSide 1280] [--ei fps 30] [--ei exactWidth 1280 --ei exactHeight 720] [--es codec h265]
 *     ... --es what end --es session <id>
 *     ... --es what background <the same as start>   asked 3 s after this screen has gone: refused
 *     ... --es what cameras                           what the app would offer
 *
 * (two dashes before es and ei). It shows over the lock screen, as OpenGarden open on the phone.
 * Photos the watcher asks for are counted and dropped: never kept, never sent anywhere.
 */
class CameraProbe : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        if (savedInstanceState != null) return finish()
        val what = intent.getStringExtra("what") ?: "start"
        val live = PhoneLive.of(this)
        val camera = (application as LibrePodsApplication).garden.appCamera
        when (what) {
            "cameras" -> {
                for (c in camera.cameras()) say("camera ${c.id} ${c.facing} lens=${c.lens} formats=${c.formats.size} zoom=${c.zoom} torch=${c.torch} focus=${c.focus}")
                say("offer: sends=${live.offer().sends} cameras=${live.offer().cameras.size} helper sends camera=${live.helperSends(Kind.CAMERA)}")
                finish()
            }
            "end" -> {
                intent.getStringExtra("session")?.let { live.end(it, null) }
                say("ended")
                finish()
            }
            "start" -> {
                dry(camera)
                // Asked once the app counts as open (its first screen started), off the main thread.
                thread(name = "camera-probe") {
                    val until = System.currentTimeMillis() + 3000
                    while (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && System.currentTimeMillis() < until) Thread.sleep(50)
                    start(live)
                    Handler(Looper.getMainLooper()).postDelayed({ finish() }, 2000)
                }
            }
            "background" -> {
                finish()
                Handler(Looper.getMainLooper()).postDelayed({ thread(name = "camera-probe") { start(live) } }, 3000)
            }
            else -> {
                say("what: start, end, background or cameras")
                finish()
            }
        }
    }

    private fun start(live: PhoneLive) {
        val session = intent.getStringExtra("session") ?: return say("no session")
        val key = runCatching { Base64.getUrlDecoder().decode(intent.getStringExtra("key")) }.getOrNull() ?: return say("no key")
        val exactWidth = intent.getIntExtra("exactWidth", 0)
        val exactHeight = intent.getIntExtra("exactHeight", 0)
        val fps = intent.getIntExtra("fps", 30)
        val codec = LiveJson.codec(intent.getStringExtra("codec") ?: "h264")
        val video = VideoWant(
            maxSide = intent.getIntExtra("maxSide", 1280),
            fps = fps,
            codecs = listOfNotNull(codec) + VideoWant().codecs.filter { it != codec },
            exact = if (exactWidth > 0 && exactHeight > 0) Format(exactWidth, exactHeight, fps) else null,
        )
        val request = Request(kind = Kind.CAMERA, camera = intent.getStringExtra("camera"), video = video, audio = null)
        try {
            val sending = live.send(session, key, request, WATCHER)
            say("sending: port=${sending.port} video=${sending.video} audio=${sending.audio}")
        } catch (e: LiveError) {
            say("refused: ${e.code}: ${e.words}")
        } catch (t: Throwable) {
            say("failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Photos for the probe's watcher are counted and dropped; anyone else's go as they would. */
    private fun dry(camera: AppCamera) {
        val real = camera.deliver
        if (real is Dry) return
        camera.deliver = Dry(real)
    }

    private class Dry(val real: (String, ByteArray, dev.opengarden.core.pages.Destination) -> String) :
        (String, ByteArray, dev.opengarden.core.pages.Destination) -> String {
        private val count = AtomicInteger()
        override fun invoke(watcher: String, jpeg: ByteArray, to: dev.opengarden.core.pages.Destination): String {
            if (watcher != WATCHER) return real(watcher, jpeg, to)
            val n = count.incrementAndGet()
            say("photo $n: ${jpeg.size} bytes, to ${to.name.lowercase()}; dropped")
            return "probe-photo-$n"
        }
    }

    companion object {
        private const val TAG = "CameraProbe"

        /** The watcher the probe's sessions are for: no device in any garden. */
        const val WATCHER = "camera-probe"

        fun say(line: String) {
            Log.i(TAG, line)
        }
    }
}
