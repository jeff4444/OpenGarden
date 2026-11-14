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

package dev.opengarden.mac

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import dev.opengarden.core.DeviceKind
import dev.opengarden.ui.DevicePictureFiles
import dev.opengarden.ui.DevicePictures
import dev.opengarden.ui.GardenLook
import dev.opengarden.ui.PhoneFront
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.PlainLaptop
import dev.opengarden.ui.PlainPhone
import org.jetbrains.skia.Image
import java.util.concurrent.ConcurrentHashMap

// Inter holds every weight in one file; each weight the design uses is asked for by number.
private val inter = FontFamily(
    listOf(400, 500, 600, 700).map { weight ->
        Font(resource = "fonts/inter.ttf", weight = FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))
    },
)

/** OpenGarden's look on the Mac: the shared one, with the Mac's way of loading pictures. */
@Composable
fun MacLook(dark: Boolean, ownPicture: Painter? = null, ownModel: String = "", content: @Composable () -> Unit) {
    GardenLook(font = inter, dark = dark, pictures = MacPictures(ownPicture, ownModel), content = content)
}

/** OpenGarden's mark for the menu bar: black, which macOS turns white on a dark menu bar. */
object MenuBarMark : Painter() {
    override val intrinsicSize = Size(22f, 22f)

    override fun DrawScope.onDraw() {
        val unit = size.width / 20f
        fun at(x: Float, y: Float) = Offset(x * unit, y * unit)
        val pen = 1.7f * unit
        drawLine(Color.Black, at(10f, 5.2f), at(5.4f, 13.4f), pen, StrokeCap.Round)
        drawLine(Color.Black, at(10f, 5.2f), at(14.6f, 13.4f), pen, StrokeCap.Round)
        drawLine(Color.Black, at(5.4f, 13.4f), at(14.6f, 13.4f), pen, StrokeCap.Round)
        for ((x, y) in listOf(10f to 5f, 5f to 14f, 15f to 14f)) drawCircle(Color.Black, 2.4f * unit, at(x, y))
    }
}

/**
 * The pictures of devices as the Mac app loads them: the same files the phone app has, from the
 * app's resources. [own] is macOS's picture of this Mac's model, so it shows this Mac and any
 * other Mac of the same model; a Mac of another model is a plain laptop until Macs share their
 * pictures with the garden.
 */
private class MacPictures(private val own: Painter?, private val ownModel: String) : DevicePictures {

    @Composable
    override fun Draw(of: PictureOf, modifier: Modifier) {
        Box(modifier, contentAlignment = Alignment.Center) {
            when (of.kind) {
                DeviceKind.EARBUDS -> file(DevicePictureFiles.earbuds(of) + ".png")?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                DeviceKind.PHONE -> {
                    val front = DevicePictureFiles.fronts[of.model]
                    val frame = front?.let { file(it.file + ".webp") }
                    if (front != null && frame != null) PhoneFront(front, frame) else PlainPhone()
                }
                DeviceKind.MAC -> if (own != null && of.model == ownModel) Image(own, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) else PlainLaptop()
            }
        }
    }

    private companion object {
        val loaded = ConcurrentHashMap<String, Painter>()

        fun file(name: String): Painter? = loaded[name] ?: MacPictures::class.java.getResourceAsStream("/pictures/$name")?.use { stream ->
            BitmapPainter(Image.makeFromEncoded(stream.readBytes()).toComposeImageBitmap()).also { loaded[name] = it }
        }
    }
}
