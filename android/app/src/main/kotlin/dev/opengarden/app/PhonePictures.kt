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

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import dev.opengarden.core.DeviceKind
import dev.opengarden.ui.DevicePictures
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.PictureOf
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs

/**
 * The pictures of devices this phone can draw: the earbuds renders the app already has, and each
 * Pixel's own front (see THIRD_PARTY_NOTICES.md for where they come from). A device it has no
 * picture of gets a plain drawing of its kind, never another model's picture.
 */
object PhonePictures : DevicePictures {

    @Composable
    override fun Draw(of: PictureOf, modifier: Modifier) {
        Box(modifier, contentAlignment = Alignment.Center) {
            when (of.kind) {
                DeviceKind.EARBUDS -> Image(painterResource(earbuds(of)), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                DeviceKind.PHONE -> frames[of.model]?.let { Phone(it) } ?: PlainPhone()
                DeviceKind.MAC -> PlainLaptop()
            }
        }
    }

    /** Colour codes are Google's (see PixelBudsArt); a record carries one as "colour". */
    @DrawableRes
    private fun earbuds(of: PictureOf): Int {
        if (of.model.startsWith("Pixel Buds")) {
            return when (of.details["colour"]?.toIntOrNull()) {
                6 -> R.drawable.img_pixel_buds_pro_2_porcelain_white
                12 -> R.drawable.img_pixel_buds_pro_2_mojito
                11 -> R.drawable.img_pixel_buds_pro_2_raspberry
                17 -> R.drawable.img_pixel_buds_pro_2_sterling
                else -> R.drawable.img_pixel_buds_pro_2_dark_haze
            }
        }
        val spec = AirPodsModel.entries.map(AirPodsSpecs::getSpec).firstOrNull { it.name == of.model }
        return spec?.primaryImageRes ?: me.kavishdevar.librepods.core.R.drawable.img_airpods_pro_3_buds
    }

    /** A phone's front: [image] is its frame with a clear screen, the rest says where the screen is. */
    private class Frame(@DrawableRes val image: Int, val shape: Float, val left: Float, val top: Float, val width: Float, val height: Float, val corner: Float)

    /** A device's screen: the design's flat dark by day, lit a little from the top after dark. */
    private val screen: List<Color>
        @Composable get() = LocalLook.current.colors.let { listOf(it.screenTop, it.screenBottom) }

    private fun DrawScope.screen(colors: List<Color>, at: Offset, size: Size, corner: Float) =
        drawRoundRect(Brush.verticalGradient(colors, startY = at.y, endY = at.y + size.height), at, size, CornerRadius(corner))

    @Composable
    private fun Phone(frame: Frame) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val screen = screen
            Box(Modifier.aspectRatio(frame.shape, matchHeightConstraintsFirst = true)) {
                Canvas(Modifier.fillMaxSize()) {
                    val w = size.width * frame.width
                    screen(screen, Offset(size.width * frame.left, size.height * frame.top), Size(w, size.height * frame.height), w * frame.corner)
                }
                Image(painterResource(frame.image), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            }
        }
    }

    /** A phone this app has no picture of. */
    @Composable
    private fun PlainPhone() {
        val screen = screen
        Canvas(Modifier.fillMaxSize()) {
            val h = size.height
            val w = h * 0.47f
            val x = (size.width - w) / 2
            drawRoundRect(Color(0xFF8E9096), Offset(x, 0f), Size(w, h), CornerRadius(w * 0.16f))
            val edge = w * 0.045f
            screen(screen, Offset(x + edge, edge), Size(w - 2 * edge, h - 2 * edge), w * 0.13f)
            drawCircle(Color(0xFF3A3A3E), w * 0.035f, Offset(size.width / 2, edge + w * 0.09f))
        }
    }

    /**
     * A laptop. A Mac's own picture belongs to the Mac: the Mac app reads the system's picture of
     * its model and shares it with the garden. Until one has, this is what a Mac looks like here.
     */
    @Composable
    private fun PlainLaptop() {
        val screen = screen
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val lidW = w * 0.78f
            val lidH = lidW * 0.66f
            val baseH = w * 0.045f
            val top = (size.height - lidH - baseH) / 2
            val lidX = (w - lidW) / 2
            drawRoundRect(Color(0xFFB9BCC2), Offset(lidX, top), Size(lidW, lidH), CornerRadius(lidW * 0.045f))
            val edge = lidW * 0.022f
            screen(screen, Offset(lidX + edge, top + edge), Size(lidW - 2 * edge, lidH - edge * 1.6f), lidW * 0.03f)
            drawRoundRect(Color(0xFF0E0E10), Offset(w / 2 - lidW * 0.07f, top + edge), Size(lidW * 0.14f, lidH * 0.035f), CornerRadius(lidH * 0.02f))
            val baseW = w * 0.98f
            drawRoundRect(Color(0xFFCDD0D5), Offset((w - baseW) / 2, top + lidH), Size(baseW, baseH), CornerRadius(baseH * 0.5f))
            drawRoundRect(Color(0xFFA7AAB0), Offset(w / 2 - baseW * 0.07f, top + lidH), Size(baseW * 0.14f, baseH * 0.38f), CornerRadius(baseH * 0.2f))
        }
    }

    private val frames: Map<String, Frame> = mapOf(
        "Pixel 6" to Frame(R.drawable.img_phone_pixel_6, 1209f / 2553f, 0.0496f, 0.0270f, 0.8933f, 0.9401f, 0.070f),
        "Pixel 6 Pro" to Frame(R.drawable.img_phone_pixel_6_pro, 1527f / 3289f, 0.0269f, 0.0219f, 0.9430f, 0.9486f, 0.070f),
        "Pixel 6a" to Frame(R.drawable.img_phone_pixel_6a, 1207f / 2555f, 0.0472f, 0.0270f, 0.8948f, 0.9393f, 0.070f),
        "Pixel 7" to Frame(R.drawable.img_phone_pixel_7, 1200f / 2541f, 0.0492f, 0.0228f, 0.9000f, 0.9445f, 0.070f),
        "Pixel 7 Pro" to Frame(R.drawable.img_phone_pixel_7_pro, 1547f / 3272f, 0.0310f, 0.0202f, 0.9308f, 0.9535f, 0.070f),
        "Pixel 7a" to Frame(R.drawable.img_phone_pixel_7a, 1226f / 2559f, 0.0563f, 0.0270f, 0.8809f, 0.9379f, 0.070f),
        "Pixel 8" to Frame(R.drawable.img_phone_pixel_8, 1187f / 2513f, 0.0413f, 0.0219f, 0.9099f, 0.9550f, 0.070f),
        "Pixel 8 Pro" to Frame(R.drawable.img_phone_pixel_8_pro, 1469f / 3104f, 0.0395f, 0.0187f, 0.9149f, 0.9639f, 0.070f),
        "Pixel 8a" to Frame(R.drawable.img_phone_pixel_8a, 1198f / 2539f, 0.0476f, 0.0224f, 0.9015f, 0.9453f, 0.070f),
        "Pixel 9" to Frame(R.drawable.img_phone_pixel_9, 1198f / 2531f, 0.0459f, 0.0229f, 0.9015f, 0.9577f, 0.081f),
        "Pixel 9 Pro" to Frame(R.drawable.img_phone_pixel_9_pro, 1408f / 2974f, 0.0426f, 0.0205f, 0.9091f, 0.9603f, 0.085f),
        "Pixel 9 Pro XL" to Frame(R.drawable.img_phone_pixel_9_pro_xl, 1466f / 3101f, 0.0389f, 0.0181f, 0.9168f, 0.9649f, 0.080f),
        "Pixel 9a" to Frame(R.drawable.img_phone_pixel_9a, 1224f / 2570f, 0.0564f, 0.0284f, 0.8824f, 0.9432f, 0.081f),
        "Pixel 10" to Frame(R.drawable.img_phone_pixel_10, 1198f / 2531f, 0.0492f, 0.0217f, 0.9015f, 0.9577f, 0.081f),
        "Pixel 10 Pro" to Frame(R.drawable.img_phone_pixel_10_pro, 1408f / 2965f, 0.0419f, 0.0202f, 0.9091f, 0.9632f, 0.077f),
        "Pixel 10 Pro XL" to Frame(R.drawable.img_phone_pixel_10_pro_xl, 1466f / 3101f, 0.0409f, 0.0177f, 0.9168f, 0.9649f, 0.080f),
        "Pixel 10a" to Frame(R.drawable.img_phone_pixel_10a, 1218f / 2553f, 0.0534f, 0.0251f, 0.8867f, 0.9495f, 0.081f),
    )
}
