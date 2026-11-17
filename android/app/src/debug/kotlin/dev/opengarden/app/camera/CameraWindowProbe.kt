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
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.opengarden.app.live.FileLine
import dev.opengarden.app.live.PhoneLive
import dev.opengarden.app.live.TestStream
import dev.opengarden.app.live.Watch
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Facing
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Output
import dev.opengarden.ui.WindowCamera
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * Debug builds only: the camera window with no other device, from adb. The picture is a test
 * file (H.264, Annex-B, as LiveProbe takes them) played as if a device sent it, through PhoneLive's
 * own WEBCAM path ([dev.opengarden.app.live.WebcamTarget]) into the helper's virtual camera. Logs
 * under CameraWindowProbe; the window itself logs under OpenGarden.
 *
 *     adb shell "cat /data/local/tmp/window-test.h264 | run-as dev.opengarden.dev sh -c 'cat > files/window-test.h264'"
 *     adb shell am start -n dev.opengarden.dev/dev.opengarden.app.camera.CameraWindowProbe --es what open
 *         opens the window with the test picture as its camera, and in it CameraWindowCheck (this
 *         app's own camera check, as the app in the window) (--es file <name in files/>,
 *         --es app <package> to open another app's launcher instead, --es mode window to skip
 *         trying the system-wide camera)
 *     ... --es what show      brings the window's screen back (after Home)
 *     ... --es what state     the window's state
 *     ... --es what close     closes it, as its Close does
 *
 * (two dashes before es). It never opens any of the phone's own cameras.
 */
class CameraWindowProbe : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        val window = CameraWindow.of(this)
        when (intent.getStringExtra("what") ?: "state") {
            "open" -> {
                // A name in files/, never a path out of it.
                val file = File(filesDir, File(intent.getStringExtra("file") ?: "window-test.h264").name)
                if (!file.exists()) {
                    say("no ${file.name} in files/: see CameraWindowProbe for how to put one there")
                } else {
                    window.feed = TestFeed(file)
                    window.askMode = intent.getStringExtra("mode")
                    val app = intent.getStringExtra("app")
                    val camera = Camera("probe", "Test picture", Facing.FRONT, formats = listOf(Format(1280, 720, 30), Format(1920, 1080, 30)))
                    val choice = WindowCamera("probe", "Test source", camera, "Test source", "Test picture · Connected")
                    if (app == null) window.open(choice, packageName, "the check", CameraWindowCheck::class.java.name)
                    else window.open(choice, app, app)
                    startActivity(Intent(this, CameraWindowActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    say("opening the window with the test picture (${file.length()} bytes)")
                }
            }
            "show" -> startActivity(Intent(this, CameraWindowActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "close" -> {
                window.close()
                say("closed")
            }
            else -> say("state: ${window.state.value}")
        }
        finish()
    }

    /** The test file, played as a device's camera would come, for as long as the session lasts. */
    private class TestFeed(private val file: File) : CameraWindow.Feed {
        override fun start(context: Context, camera: WindowCamera, width: Int, height: Int): CompletableFuture<String> {
            val stream = TestStream(file, "h264", 30, false)
            val session = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) })
            val request = CameraWindowSizes.request(camera.camera.id, width, height)
            say("feed: the app asked for ${width}x$height; playing ${stream.width}x${stream.height} (${stream.frames.size} pictures) as session ${session.take(6)}")
            PhoneLive.of(context).show(Watch(session, "probe", "Test source", DeviceKind.MAC, request, Output.WEBCAM) { FileLine(stream) })
            return CompletableFuture.completedFuture(session)
        }

        override fun stop(context: Context, session: String) {
            say("feed: stopping ${session.take(6)}")
            PhoneLive.of(context).end(session, null)
        }
    }

    companion object {
        const val TAG = "CameraWindowProbe"

        fun say(line: String) {
            Log.i(TAG, line)
        }
    }
}
