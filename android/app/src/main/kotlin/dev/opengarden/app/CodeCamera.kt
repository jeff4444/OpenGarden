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

package dev.opengarden.app

import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors

/**
 * The camera, looking for a pairing code. Shows what the back camera sees and calls [onCode] with
 * the text of each code it reads (the same code many times a second while it is in view). The
 * pictures never leave this function: they are read here and dropped.
 */
@Composable
fun CodeCamera(modifier: Modifier, onCode: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val report by rememberUpdatedState(onCode)
    val reading = remember { Executors.newSingleThreadExecutor() }
    val main = remember { ContextCompat.getMainExecutor(context) }

    DisposableEffect(Unit) {
        // Debug builds only: a code can be handed to the camera from a computer, as if it had seen
        // it, to test what follows a scan without pointing a phone at a screen. Only senders holding
        // DUMP may (adb's shell has it; apps can't get it):
        //   adb shell am broadcast -a dev.opengarden.DEBUG_CODE --es code '<the code>' -p <app id>
        val handed = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                intent.getStringExtra("code")?.let { report(it) }
            }
        }
        if (me.kavishdevar.librepods.BuildConfig.DEBUG) {
            ContextCompat.registerReceiver(
                context, handed, android.content.IntentFilter(DEBUG_CODE), android.Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED,
            )
        }
        onDispose {
            if (me.kavishdevar.librepods.BuildConfig.DEBUG) runCatching { context.unregisterReceiver(handed) }
            runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() }
            reading.shutdown()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            val view = PreviewView(viewContext).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                // Drawn in the view tree, so it is clipped to the rounded box like anything else.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            }
            val pending = ProcessCameraProvider.getInstance(viewContext)
            pending.addListener({
                // No camera to be had (none at all, or another app holding it): the box stays dark
                // and says what to do; it mustn't take the app down.
                val provider = runCatching { pending.get() }.getOrNull() ?: return@addListener
                val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                            .build(),
                    )
                    .build()
                val reader = MultiFormatReader().apply {
                    setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
                }
                analysis.setAnalyzer(reading) { image ->
                    val text = image.use { read(it, reader) }
                    if (text != null) main.execute { report(text) }
                }
                runCatching {
                    provider.unbindAll()
                    provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                }
            }, main)
            view
        },
    )
}

/** Reads a code from the brightness of one camera picture, or null if there isn't one in it. */
private fun read(image: ImageProxy, reader: MultiFormatReader): String? {
    val plane = image.planes[0]
    val bytes = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
    val stride = plane.rowStride
    // The last row can stop at the picture's edge, short of a full stride.
    val rows = minOf(image.height, (bytes.size + stride - image.width) / stride)
    val source = PlanarYUVLuminanceSource(bytes, stride, rows, 0, 0, image.width, rows, false)
    return try {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (e: NotFoundException) {
        null
    } catch (e: Exception) {
        null
    } finally {
        reader.reset()
    }
}

private const val DEBUG_CODE = "dev.opengarden.DEBUG_CODE"
