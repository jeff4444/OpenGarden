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

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import dev.opengarden.helper.daemon.CameraCapture
import dev.opengarden.helper.daemon.CameraInfo
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One photo, JPEG, from a camera nobody else has open: opened, let settle (focus and exposure,
 * the flash measured if asked), taken, closed. For `camera.photo`: the live camera, the app's own
 * ([CameraCast]) or the helper's (CameraSession), lets go of the camera for the moment it takes.
 *
 * CameraCapture has one output, the encoder's; so the picture stands still for about two seconds
 * while a photo is taken.
 */
internal object CameraStill {

    /** Why it couldn't, in words for the person. */
    class Failed(words: String, cause: Throwable? = null) : Exception(words, cause)

    /**
     * Takes one photo with [device] (a Camera2 id: a lens reached by zoom is its logical camera at
     * [zoom]), turned by [orientation] degrees to stand upright with the phone upright.
     */
    fun take(context: Context, device: String, zoom: Float, full: Boolean, flash: Boolean, orientation: Int, longSide: Int): ByteArray {
        // CameraInfo's manager: in the helper Android's own says "android", and the camera service
        // takes the camera back from that the moment it starts streaming (uid 2000 isn't "android").
        val manager = try {
            CameraInfo.manager(context)
        } catch (e: CameraCapture.Failure) {
            throw Failed(e.message ?: "The camera isn’t available right now.", e)
        }
        val cc = try {
            manager.getCameraCharacteristics(device)
        } catch (e: Exception) {
            throw Failed("The camera isn’t available right now.", e)
        }
        val map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: throw Failed("This camera can’t take photos.")
        val jpegs = map.getOutputSizes(ImageFormat.JPEG)?.map { it.width to it.height }.orEmpty()
        val size = CameraChoices.stillSize(jpegs, full, longSide) ?: throw Failed("This camera can’t take photos.")
        val settle = CameraChoices.settleSize(map.getOutputSizes(ImageFormat.YUV_420_888)?.map { it.width to it.height }.orEmpty(), size)
            ?: throw Failed("This camera can’t take photos.")
        val zoomRange = cc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val afModes = cc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty()
        val hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val useFlash = flash && hasFlash

        val thread = HandlerThread("camera-still").apply { start() }
        val handler = Handler(thread.looper)
        val executor = java.util.concurrent.Executor { if (!handler.post(it)) throw java.util.concurrent.RejectedExecutionException() }
        val photo = ImageReader.newInstance(size.first, size.second, ImageFormat.JPEG, 1)
        val frames = ImageReader.newInstance(settle.first, settle.second, ImageFormat.YUV_420_888, 2)
        val shot = CompletableFuture<ByteArray>()
        val settled = CompletableFuture<Unit>()
        frames.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
        photo.setOnImageAvailableListener({ reader ->
            reader.acquireNextImage()?.use { image ->
                val buffer = image.planes[0].buffer
                shot.complete(ByteArray(buffer.remaining()).also { buffer.get(it) })
            }
        }, handler)
        var camera: CameraDevice? = null
        try {
            val opened = CompletableFuture<CameraDevice>()
            handler.post {
                try {
                    manager.openCamera(device, object : CameraDevice.StateCallback() {
                        override fun onOpened(d: CameraDevice) {
                            if (!opened.complete(d)) d.close()
                        }

                        override fun onDisconnected(d: CameraDevice) {
                            d.close()
                            broke(Failed("Another app on the phone took the camera."))
                        }

                        override fun onError(d: CameraDevice, error: Int) {
                            d.close()
                            broke(Failed(if (error == CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) "The phone doesn’t allow the camera right now." else "The camera stopped working."))
                        }

                        // Whatever is being waited for hears it, rather than running out of time.
                        fun broke(why: Failed) {
                            opened.completeExceptionally(why)
                            settled.completeExceptionally(why)
                            shot.completeExceptionally(why)
                        }
                    }, handler)
                } catch (e: CameraAccessException) {
                    opened.completeExceptionally(Failed("The camera isn’t available right now.", e))
                } catch (e: SecurityException) {
                    opened.completeExceptionally(Failed("OpenGarden isn’t allowed to use the camera.", e))
                }
            }
            val d = wait(opened, 5000, "The camera didn’t open.")
            camera = d
            val configured = CompletableFuture<CameraCaptureSession>()
            d.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(frames.surface), OutputConfiguration(photo.surface)), executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            configured.complete(s)
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            configured.completeExceptionally(Failed("The camera couldn’t take a photo at ${size.first}×${size.second}."))
                        }
                    }),
            )
            val session = wait(configured, 5000, "The camera didn’t start.")

            fun CaptureRequest.Builder.common(): CaptureRequest.Builder = apply {
                if (zoomRange != null && zoomRange.upper > zoomRange.lower) set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(zoomRange.lower, zoomRange.upper))
                if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, if (useFlash) CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CameraMetadata.CONTROL_AE_MODE_ON)
            }

            // Settling: frames until exposure has converged and focus has stopped hunting, at most 1.5 s.
            var seen = 0
            val started = SystemClock.elapsedRealtime()
            val watching = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    seen++
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    val af = result.get(CaptureResult.CONTROL_AF_STATE)
                    val aeDone = ae == null || ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED || ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED ||
                        ae == CameraMetadata.CONTROL_AE_STATE_LOCKED
                    val afDone = af == null || af != CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN && af != CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN
                    if (seen >= 5 && aeDone && afDone || SystemClock.elapsedRealtime() - started > 1500) settled.complete(Unit)
                }
            }
            val preview = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(frames.surface) }.common()
            session.setRepeatingRequest(preview.build(), watching, handler)
            wait(settled, 3000, "The camera didn’t settle.")
            if (useFlash) {
                // The flash is measured first (a pre-flash), as a camera app does.
                val measured = CompletableFuture<Unit>()
                var through = false
                preview.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                session.capture(preview.build(), object : CameraCaptureSession.CaptureCallback() {}, handler)
                preview.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                session.setRepeatingRequest(preview.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                        if (ae == CameraMetadata.CONTROL_AE_STATE_PRECAPTURE) through = true
                        else if (through || ae == null) measured.complete(Unit)
                    }
                }, handler)
                runCatching { measured.get(1500, TimeUnit.MILLISECONDS) }
            }
            val still = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(photo.surface)
                set(CaptureRequest.JPEG_ORIENTATION, ((orientation % 360) + 360) % 360)
                set(CaptureRequest.JPEG_QUALITY, 92.toByte())
            }.common()
            session.capture(still.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                    shot.completeExceptionally(Failed("The camera couldn’t take the photo."))
                }
            }, handler)
            return wait(shot, 5000, "The camera didn’t take the photo.")
        } catch (e: CameraAccessException) {
            throw Failed("The camera isn’t available right now.", e)
        } catch (e: IllegalStateException) {
            throw Failed("The camera closed while taking the photo.", e)
        } finally {
            // On the camera's thread, after anything it was doing; then the thread goes.
            val done = CompletableFuture<Unit>()
            if (handler.post {
                    runCatching { camera?.close() }
                    runCatching { frames.close() }
                    runCatching { photo.close() }
                    done.complete(Unit)
                }) {
                runCatching { done.get(2, TimeUnit.SECONDS) }
            }
            thread.quitSafely()
        }
    }

    private fun <T> wait(future: CompletableFuture<T>, ms: Long, words: String): T = try {
        future.get(ms, TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
        throw Failed(words, e)
    } catch (e: ExecutionException) {
        throw (e.cause as? Failed) ?: Failed(words, e.cause)
    }
}
