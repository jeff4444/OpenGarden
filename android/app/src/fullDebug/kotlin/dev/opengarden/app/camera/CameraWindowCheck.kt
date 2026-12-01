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
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Debug builds only: an ordinary app with a camera, for the camera window to open (see
 * CameraWindowProbe, which starts it there). Logs under CameraWindowCheck: the cameras it sees,
 * then two rounds on its front camera, 1280x720 for 8 s and 1920x1080 for 5 s, counting frames
 * and checking one against the test picture; touches on it, and Back (which closes it, and so
 * the window), and a text field for the keyboard.
 *
 * Pixels are read only from the camera window's own camera: when this runs on a virtual device
 * (not the phone's own) that lists no back camera. Anywhere else nothing is opened at all.
 *
 * The test picture (window-test.h264): the top left quarter magenta, the top right blue, the
 * bottom half eight bars, white, yellow, cyan, green, magenta, red, blue, black.
 */
class CameraWindowCheck : Activity() {

    private lateinit var text: TextView
    private val lines = ArrayList<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = TextView(this).apply {
            setBackgroundColor(Color.rgb(16, 77, 42))
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(40, 40, 40, 40)
        }
        // A text field, for the keyboard on the window's display.
        val field = android.widget.EditText(this).apply {
            hint = "Type here"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    Log.i(TAG, "typed: ${s?.length ?: 0} characters")
                }
            })
        }
        setContentView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 77, 42))
            setPadding(40, 160, 40, 40)
            addView(field, android.widget.LinearLayout.LayoutParams(-1, -2))
            addView(text, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        })
        show("Camera check, on device $deviceId, display ${display?.displayId}")
        thread(name = "window-check", isDaemon = true) {
            try {
                run()
            } catch (t: Throwable) {
                show("failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun run() {
        val cm = getSystemService(CameraManager::class.java)
        val ids = cm.cameraIdList
        show("cameras: " + ids.joinToString { "$it ${facing(cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING))}" })
        val virtual = deviceId != Context.DEVICE_ID_DEFAULT && ids.none { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        if (!virtual) return show("not on the camera window's device: nothing opened")
        val front = ids.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT }
            ?: return show("no front camera")
        round(cm, front, 1280, 720, 8)
        Thread.sleep(3000)
        round(cm, front, 1920, 1080, 5)
        show("done; Back closes this")
    }

    private fun round(cm: CameraManager, id: String, width: Int, height: Int, seconds: Int) {
        val handlerThread = HandlerThread("window-check-camera").apply { start() }
        val handler = Handler(handlerThread.looper)
        val executor = Executor { handler.post(it) }
        val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 4)
        val frames = AtomicInteger()
        val first = AtomicLong()
        val lastAt = AtomicLong()
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val n = frames.incrementAndGet()
                val now = SystemClock.elapsedRealtime()
                if (n == 1) first.set(now)
                lastAt.set(now)
                if (n == 30) check(image)
            } finally {
                image.close()
            }
        }, handler)
        val opened = CountDownLatch(1)
        var device: CameraDevice? = null
        val asked = SystemClock.elapsedRealtime()
        cm.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                opened.countDown()
            }

            override fun onDisconnected(camera: CameraDevice) {
                show("camera $id disconnected")
                opened.countDown()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                show("camera $id error $error")
                opened.countDown()
            }
        })
        opened.await(10, TimeUnit.SECONDS)
        val camera = device ?: run {
            reader.close()
            handlerThread.quitSafely()
            return show("camera $id didn't open")
        }
        var session: CameraCaptureSession? = null
        try {
            val configured = CountDownLatch(1)
            camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(reader.surface)), executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        s.setRepeatingRequest(camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(reader.surface) }.build(), null, handler)
                        configured.countDown()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        show("session failed")
                        configured.countDown()
                    }
                }))
            configured.await(10, TimeUnit.SECONDS)
            Thread.sleep(seconds * 1000L)
        } finally {
            runCatching { session?.close() }
            camera.close()
            Thread.sleep(300)
            reader.close()
            handlerThread.quitSafely()
        }
        val n = frames.get()
        val span = (lastAt.get() - first.get()).coerceAtLeast(1)
        val fps = if (n > 1) (n - 1) * 1000.0 / span else 0.0
        show("${width}x$height: $n frames, first after ${if (n > 0) first.get() - asked else -1} ms, ${"%.1f".format(fps)} fps")
    }

    /** The frame against the test picture: the colour in the middle of each of its ten patches. */
    private fun check(image: Image) {
        val w = image.width
        val h = image.height
        val expected = listOf(
            Triple(255, 0, 255), Triple(0, 0, 255),
            Triple(255, 255, 255), Triple(255, 255, 0), Triple(0, 255, 255), Triple(0, 255, 0),
            Triple(255, 0, 255), Triple(255, 0, 0), Triple(0, 0, 255), Triple(0, 0, 0),
        )
        val centres = listOf(w / 4 to h / 4, 3 * w / 4 to h / 4) + (0 until 8).map { ((2 * it + 1) * w / 16) to 3 * h / 4 }
        var matches = 0
        val read = ArrayList<String>()
        for ((i, e) in expected.withIndex()) {
            val (x, y) = centres[i]
            val rgb = average(image, x, y, 6)
            if (abs(rgb.first - e.first) < 64 && abs(rgb.second - e.second) < 64 && abs(rgb.third - e.third) < 64) matches++
            read += "${rgb.first},${rgb.second},${rgb.third}"
        }
        show("${w}x$h frame 30: the test picture ${if (matches == expected.size) "matches" else "doesn't match"} ($matches of ${expected.size} patches)")
        Log.i(TAG, "patches read: ${read.joinToString(" | ")}")
    }

    /** RGB (BT.601, full range) averaged over a square of side 2r around (x, y). */
    private fun average(image: Image, x: Int, y: Int, r: Int): Triple<Int, Int, Int> {
        val (yp, up, vp) = image.planes
        var ys = 0L
        var us = 0L
        var vs = 0L
        var n = 0
        for (j in (y - r) until (y + r)) for (i in (x - r) until (x + r)) {
            ys += yp.buffer.get(j * yp.rowStride + i * yp.pixelStride).toInt() and 0xff
            us += up.buffer.get((j / 2) * up.rowStride + (i / 2) * up.pixelStride).toInt() and 0xff
            vs += vp.buffer.get((j / 2) * vp.rowStride + (i / 2) * vp.pixelStride).toInt() and 0xff
            n++
        }
        val yy = ys.toDouble() / n
        val u = us.toDouble() / n - 128
        val v = vs.toDouble() / n - 128
        fun clamp(d: Double) = d.roundToInt().coerceIn(0, 255)
        return Triple(clamp(yy + 1.402 * v), clamp(yy - 0.344136 * u - 0.714136 * v), clamp(yy + 1.772 * u))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
            show("touch ${if (event.actionMasked == MotionEvent.ACTION_DOWN) "down" else "up"} at ${event.x.roundToInt()},${event.y.roundToInt()} (${width()}x${height()})")
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) show("back")
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        show("back: closing")
        finish()
    }

    private fun width() = window.decorView.width
    private fun height() = window.decorView.height

    private fun show(line: String) {
        Log.i(TAG, line)
        runOnUiThread {
            lines += line
            text.text = lines.takeLast(8).joinToString("\n")
        }
    }

    private fun facing(f: Int?) = when (f) {
        CameraCharacteristics.LENS_FACING_FRONT -> "front"
        CameraCharacteristics.LENS_FACING_BACK -> "back"
        CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
        else -> "$f"
    }

    private companion object {
        const val TAG = "CameraWindowCheck"
    }
}
