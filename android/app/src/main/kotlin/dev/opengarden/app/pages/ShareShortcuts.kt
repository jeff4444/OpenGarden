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

package dev.opengarden.app.pages

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import dev.opengarden.app.PhonePictures
import dev.opengarden.core.DeviceKind
import dev.opengarden.ui.DevicePictureFiles
import dev.opengarden.ui.Palette
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.ShareTarget
import dev.opengarden.ui.phoneScreen
import dev.opengarden.ui.plainComputer
import dev.opengarden.ui.plainPhone
import kotlin.math.roundToInt

/**
 * Each device in the garden that takes files, as its own target at the top of Android's share
 * sheet (sharing shortcuts, "Direct Share"): its picture and its name, and "(away)" with a paler
 * picture when it isn't here. Choosing one sends straight to it ([ShareActivity] sees the
 * shortcut and opens no screen). Kept in step with the garden a moment after anything changes.
 * They are on the home screen's long press of OpenGarden too (Android 17 drops a share target
 * kept off it): there, one opens the file chooser, and what is chosen goes to that device.
 */
internal class ShareShortcuts(private val context: Context, private val targets: () -> List<ShareTarget>) {

    private val manager = context.getSystemService(ShortcutManager::class.java)
    private val handler = Handler(HandlerThread("share-shortcuts").apply { start() }.looper)

    /** What each published shortcut shows, so one is pushed again only when that changes. */
    private var published: Map<String, Shown>? = null

    private data class Shown(val name: String, val here: Boolean, val picture: PictureOf, val rank: Int)

    private val update = Runnable {
        runCatching { publish() }.onFailure { Log.i(TAG, "share shortcuts: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /** Something about the garden changed: the shortcuts follow shortly (changes come in bursts). */
    fun changed() {
        handler.removeCallbacks(update)
        handler.postDelayed(update, 1_500)
    }

    private fun publish() {
        val manager = manager ?: return
        val wanted = targets().mapIndexed { rank, target -> target to Shown(target.name, target.here, target.picture, rank) }
        val ids = wanted.map { (target, _) -> ID + target.id }.toSet()
        // The first time after starting: whatever an earlier run left.
        val before = published ?: manager.dynamicShortcuts.filter { it.id.startsWith(ID) }.associate { it.id to Shown("", false, PictureOf(DeviceKind.PHONE), -1) }
        val gone = (before.keys - ids).toList()
        if (gone.isNotEmpty()) {
            manager.removeDynamicShortcuts(gone)
            runCatching { manager.removeLongLivedShortcuts(gone) }
        }
        for ((target, shown) in wanted) {
            if (before[ID + target.id] == shown) continue
            manager.pushDynamicShortcut(shortcut(target, shown.rank))
        }
        published = wanted.associate { (target, shown) -> ID + target.id to shown }
        if (gone.isNotEmpty() || wanted.any { (target, shown) -> before[ID + target.id] != shown }) {
            Log.i(TAG, "share shortcuts: ${wanted.size} device(s), ${wanted.count { it.first.here }} here")
        }
    }

    private fun shortcut(target: ShareTarget, rank: Int): ShortcutInfo {
        // The sheet shows the long label under the picture, in two short lines: the name, and nothing else to crowd it.
        val label = if (target.here) target.name else "${target.name} (away)"
        return ShortcutInfo.Builder(context, ID + target.id)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(Icon.createWithAdaptiveBitmap(ShareIcons.icon(context, target)))
            .setCategories(setOf(CATEGORY))
            .setLongLived(true)
            .setRank(rank)
            // From the home screen's long press on OpenGarden: choose files, and they go to this device.
            .setIntent(Intent(ShareActivity.PICK).setClass(context, ShareActivity::class.java).putExtra(ShareActivity.DEVICE, target.id))
            .build()
    }

    companion object {
        private const val TAG = "OpenGarden"

        /** Every one of these shortcuts' ids starts so; the rest is the device's id. */
        const val ID = "send:"

        /** The category res/xml/shortcuts.xml ties to [ShareActivity]. */
        const val CATEGORY = "dev.opengarden.category.SEND_TO_DEVICE"

        /** The device a shortcut sends to, from its id; null for anything else. */
        fun device(shortcutId: String?): String? = shortcutId?.takeIf { it.startsWith(ID) }?.removePrefix(ID)?.takeIf { it.isNotEmpty() }
    }
}

/**
 * A device's picture as an adaptive icon: drawn as the app draws it (the phone's own front, or
 * the computer drawn as in the app), on the garden's green when it is here and grey when away.
 */
internal object ShareIcons {

    fun icon(context: Context, target: ShareTarget): Bitmap {
        val side = (108 * context.resources.displayMetrics.density).roundToInt().coerceIn(108, 432)
        val image = ImageBitmap(side, side)
        val canvas = Canvas(image)
        val colors = Palette.Light
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(side.toFloat(), side.toFloat())) {
            drawRect(if (target.here) colors.tint else androidx.compose.ui.graphics.Color(0xFFE9E9EE))
            // Inside the part every launcher shape keeps (the middle 72 of 108).
            val box = side * 0.46f
            val left = (side - box) / 2
            val picture = picture(context, target.picture, box.roundToInt())
            drawImage(picture, dstOffset = IntOffset(left.roundToInt(), left.roundToInt()), dstSize = IntSize(box.roundToInt(), box.roundToInt()), alpha = if (target.here) 1f else 0.55f)
        }
        return image.asAndroidBitmap()
    }

    /** The device drawn into a square of [side] pixels, keeping its shape. */
    private fun picture(context: Context, of: PictureOf, side: Int): ImageBitmap {
        val image = ImageBitmap(side, side)
        val canvas = Canvas(image)
        val colors = Palette.Light
        val size = Size(side.toFloat(), side.toFloat())
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, size) {
            when (of.kind) {
                DeviceKind.PHONE -> {
                    val front = DevicePictureFiles.fronts[of.model]
                    val frame = front?.let { PhonePictures.fronts[it.file] }?.let { frame(context, it, side) }
                    if (front != null && frame != null) {
                        val w = side * front.shape
                        val x = (side - w) / 2
                        inset(x, 0f, x, 0f) { phoneScreen(colors, front) }
                        drawImage(frame, dstOffset = IntOffset(x.roundToInt(), 0), dstSize = IntSize(w.roundToInt(), side))
                    } else {
                        plainPhone(colors)
                    }
                }
                else -> plainComputer(of, colors)
            }
        }
        return image
    }

    /** A phone's frame picture, decoded no larger than needed. */
    private fun frame(context: Context, resource: Int, height: Int): ImageBitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(context.resources, resource, bounds)
        var sample = 1
        while (bounds.outHeight / (sample * 2) >= height) sample *= 2
        BitmapFactory.decodeResource(context.resources, resource, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }.getOrNull()

}
