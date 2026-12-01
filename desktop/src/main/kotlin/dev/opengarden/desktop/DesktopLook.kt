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

package dev.opengarden.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import dev.opengarden.ui.PixelBuds
import dev.opengarden.ui.PlainComputer
import dev.opengarden.ui.PlainPhone
import org.jetbrains.skia.Image
import java.util.concurrent.ConcurrentHashMap

// Inter holds every weight in one file; each weight the design uses is asked for by number.
private val inter = FontFamily(
    listOf(400, 500, 600, 700).map { weight ->
        Font(resource = "fonts/inter.ttf", weight = FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))
    },
)

/**
 * OpenGarden's look on a computer: the shared one, with the desktop's way of loading pictures, and
 * the words and window shape of [desktop].
 */
@Composable
fun DesktopLook(
    dark: Boolean,
    ownPicture: Painter? = null,
    ownModel: String = "",
    shared: Map<String, Painter> = emptyMap(),
    desktop: Desktop = LocalDesktop.current,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalDesktop provides desktop) {
        GardenLook(font = inter, dark = dark, pictures = DesktopPictures(ownPicture, desktop.kind, ownModel, shared), content = content)
    }
}

/**
 * The pictures of devices as the desktop apps load them: AirPods from the same files the phone app
 * has, in the app's resources; Pixel Buds and phones drawn, as on the phone. A computer is shown by the picture it gave the garden of itself ([shared], by
 * device). [own] is the system's picture of this computer's model (a Mac has one), which also
 * stands for a computer of the same kind and model that hasn't given one; any other is drawn plain
 * (a laptop, or a desktop for a PC that says it is one) until its picture arrives.
 */
private class DesktopPictures(private val own: Painter?, private val ownKind: DeviceKind, private val ownModel: String, private val shared: Map<String, Painter>) : DevicePictures {

    @Composable
    override fun Draw(of: PictureOf, modifier: Modifier) {
        Box(modifier, contentAlignment = Alignment.Center) {
            when (of.kind) {
                DeviceKind.EARBUDS -> {
                    val buds = DevicePictureFiles.pixelBuds(of)
                    if (buds != null) PixelBuds(buds) else file(DevicePictureFiles.earbuds(of) + ".png")?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                }
                DeviceKind.PHONE -> DevicePictureFiles.fronts[of.model]?.let { PhoneFront(it) } ?: PlainPhone()
                DeviceKind.MAC, DeviceKind.PC -> {
                    val picture = shared[of.id] ?: own.takeIf { of.kind == ownKind && of.model == ownModel }
                    if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) else PlainComputer(of)
                }
            }
        }
    }

    private companion object {
        val loaded = ConcurrentHashMap<String, Painter>()

        fun file(name: String): Painter? = loaded[name] ?: DesktopPictures::class.java.getResourceAsStream("/pictures/$name")?.use { stream ->
            BitmapPainter(Image.makeFromEncoded(stream.readBytes()).toComposeImageBitmap()).also { loaded[name] = it }
        }
    }
}
