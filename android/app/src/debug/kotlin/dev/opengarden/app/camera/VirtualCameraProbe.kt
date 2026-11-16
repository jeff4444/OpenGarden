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
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Debug builds only: the other side of VirtualCameraTest (the helper's virtual camera
 * experiment), as an ordinary app: this one. Logs under the tag VirtualCameraProbe.
 *
 *     adb shell am start -n dev.opengarden.dev/dev.opengarden.app.camera.VirtualCameraProbe --es what list
 *       the camera ids this app sees, with what each says it is
 *     ... --es what grab --es id <id> [--ez injected true]
 *       opens the camera, takes frames and checks the 20th against VirtualCameraTest's test picture
 *     ... --es what hold --es id <id> --ei seconds 20
 *       opens the camera and keeps it open, counting frames (never looking at them)
 *
 * (two dashes before es, ei and ez). It shows over the lock screen, as the app open on the phone.
 *
 * Pixels are read only from a camera that is the helper's own virtual one (an id starting "v",
 * facing "external", or any camera while this app is on the helper's virtual device, started
 * there with `am start --display <its display>`, where the phone's own cameras aren't listed),
 * or with injected=true, given only once the helper has seen the camera service ask its virtual
 * camera for this very session's frames. A phone's own camera is never looked at: its frames
 * are counted and dropped.
 */
class VirtualCameraProbe : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        if (savedInstanceState != null) return finish()
        val what = intent.getStringExtra("what") ?: "list"
        val id = intent.getStringExtra("id")
        val seconds = intent.getIntExtra("seconds", 20)
        val injected = intent.getBooleanExtra("injected", false)
        thread(name = "vcam-probe") {
            try {
                when (what) {
                    "list" -> list()
                    "grab" -> open(id ?: return@thread say("grab: no id"), hold = 0, injected = injected)
                    "hold" -> open(id ?: return@thread say("hold: no id"), hold = seconds.coerceIn(3, 120), injected = false)
                    else -> say("what: list, grab or hold")
                }
            } catch (t: Throwable) {
                say("$what: ${t.javaClass.name}: ${t.message}")
                Log.w(TAG, t)
            } finally {
                say("$what: done")
                runOnUiThread { finish() }
            }
        }
    }

    private val cameras get() = getSystemService(CameraManager::class.java)

    private fun list() {
        val cm = cameras
        val ids = cm.cameraIdList
        say("list: this app (device $deviceId) sees ${ids.size} cameras: ${ids.joinToString()}")
        for (id in ids) {
            val cc = cm.getCameraCharacteristics(id)
            val map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.take(6)?.joinToString { "${it.width}x${it.height}" }
            say(
                "  $id: facing ${facing(cc.get(CameraCharacteristics.LENS_FACING))}, " +
                    "hardware level ${cc.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}, " +
                    "orientation ${cc.get(CameraCharacteristics.SENSOR_ORIENTATION)}, " +
                    "fps ${cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString()}, " +
                    "yuv $sizes",
            )
        }
    }

    /** Opens [id]; [hold] > 0 keeps it that many seconds, else takes 20 frames and checks the last. */
    private fun open(id: String, hold: Int, injected: Boolean) {
        val cm = cameras
        val cc = cm.getCameraCharacteristics(id)
        val facing = cc.get(CameraCharacteristics.LENS_FACING)
        // The helper's own: an external virtual camera ("v..."), or any camera this app sees while
        // it is on the helper's virtual device (whose camera policy shows it only that device's).
        val onVirtualDevice = deviceId != Context.DEVICE_ID_DEFAULT && cm.cameraIdList.none { other ->
            cm.getCameraCharacteristics(other).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        val helpers = (id.startsWith("v") && facing == CameraCharacteristics.LENS_FACING_EXTERNAL) || onVirtualDevice
        val mayRead = hold == 0 && (helpers || injected)
        val map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return say("open $id: no stream map")
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888).toList()
        val size = sizes.firstOrNull { it.width == 1280 && it.height == 720 }
            ?: sizes.filter { it.width * it.height <= 1280 * 720 }.maxByOrNull { it.width * it.height }
            ?: sizes.first()
        say("open $id: facing ${facing(facing)}, device $deviceId, ${size.width}x${size.height}; ${if (mayRead) "will check the test picture" else "pixels won't be read"}")

        val handlerThread = HandlerThread("vcam-probe-camera").apply { start() }
        val handler = Handler(handlerThread.looper)
        val executor = Executor { handler.post(it) }
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
        val frames = AtomicInteger()
        val checked = CountDownLatch(1)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val n = frames.incrementAndGet()
                if (n == 1) say("open $id: first frame ${image.width}x${image.height}, format ${image.format}")
                if (hold == 0 && n == 20) {
                    if (mayRead) check(image) else say("open $id: frame 20 arrived; not looked at (a phone camera)")
                    checked.countDown()
                }
            } finally {
                image.close()
            }
        }, handler)

        val opened = CountDownLatch(1)
        var device: CameraDevice? = null
        cm.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                say("open $id: opened")
                opened.countDown()
            }

            override fun onDisconnected(camera: CameraDevice) {
                say("open $id: disconnected")
                opened.countDown()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                say("open $id: error $error")
                opened.countDown()
            }

            override fun onClosed(camera: CameraDevice) {
                say("open $id: closed")
            }
        })
        if (!opened.await(10, TimeUnit.SECONDS)) say("open $id: no answer in 10 s")
        val camera = device ?: run {
            reader.close()
            handlerThread.quitSafely()
            return
        }
        var session: CameraCaptureSession? = null
        try {
            val configured = CountDownLatch(1)
            camera.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(reader.surface)),
                    executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(reader.surface) }.build()
                            s.setRepeatingRequest(request, null, handler)
                            say("open $id: session configured, repeating")
                            configured.countDown()
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            say("open $id: session configuration failed")
                            configured.countDown()
                        }
                    },
                ),
            )
            configured.await(10, TimeUnit.SECONDS)
            if (hold > 0) {
                for (t in 1..hold) {
                    Thread.sleep(1000)
                    if (t % 2 == 0 || t == hold) say("open $id: held ${t}s, ${frames.get()} frames")
                }
            } else if (!checked.await(10, TimeUnit.SECONDS)) {
                say("open $id: only ${frames.get()} frames in 10 s")
            }
        } finally {
            runCatching { session?.close() }
            camera.close()
            Thread.sleep(300)
            reader.close()
            handlerThread.quitSafely()
            say("open $id: ${frames.get()} frames in all")
        }
    }

    /** The frame against the test picture: the colour in the middle of each of its ten patches. */
    private fun check(image: Image) {
        val w = image.width
        val h = image.height
        val expected = listOf(
            "top left" to Triple(255, 0, 255),
            "top right" to Triple(0, 0, 255),
        ) + listOf(
            "white" to Triple(255, 255, 255), "yellow" to Triple(255, 255, 0), "cyan" to Triple(0, 255, 255),
            "green" to Triple(0, 255, 0), "magenta" to Triple(255, 0, 255), "red" to Triple(255, 0, 0),
            "blue" to Triple(0, 0, 255), "black" to Triple(0, 0, 0),
        )
        val centres = listOf(w / 4 to h / 4, 3 * w / 4 to h / 4) + (0 until 8).map { ((2 * it + 1) * w / 16) to 3 * h / 4 }
        var matches = 0
        for ((i, e) in expected.withIndex()) {
            val (x, y) = centres[i]
            val rgb = average(image, x, y, 8)
            val ok = abs(rgb.first - e.second.first) < 64 && abs(rgb.second - e.second.second) < 64 && abs(rgb.third - e.second.third) < 64
            if (ok) matches++
            say("  ${e.first}: read ${rgb.toList()}, drawn ${e.second.toList()} ${if (ok) "match" else "MISMATCH"}")
        }
        say("check: the test picture ${if (matches == expected.size) "matches" else "doesn't match"} ($matches of ${expected.size} patches)")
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

    private fun facing(f: Int?) = when (f) {
        CameraCharacteristics.LENS_FACING_FRONT -> "front"
        CameraCharacteristics.LENS_FACING_BACK -> "back"
        CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
        else -> "$f"
    }

    companion object {
        private const val TAG = "VirtualCameraProbe"

        fun say(line: String) {
            Log.i(TAG, line)
        }
    }
}
