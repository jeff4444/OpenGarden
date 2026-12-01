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

package dev.opengarden.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.graphics.drawscope.Stroke
import dev.opengarden.core.DeviceKind
import kotlin.math.max
import kotlin.math.min

/**
 * How each device is pictured: which picture file shows a pair of AirPods, and the measurements
 * each Pixel's front is drawn from. The files themselves are loaded by each platform (they are
 * packaged differently on a phone and a Mac); what is decided here is the same on both, so a
 * device looks the same wherever it is seen. Pixel Buds and phones are drawn in code
 * ([pixelBuds], [phoneFront]); only AirPods are pictures.
 */
object DevicePictureFiles {

    /** The colour to draw these earbuds in when they are Pixel Buds (colour codes are Google's, carried as "colour"); null for AirPods. */
    fun pixelBuds(of: PictureOf): BudsColour? =
        if (of.model.startsWith("Pixel Buds")) BudsColour.of(of.details["colour"]?.toIntOrNull()) else null

    /** The file (without its ending) that shows these AirPods. */
    fun earbuds(of: PictureOf): String = airPods[of.model] ?: "img_airpods_pro_3_buds"

    /** By the model names the earbuds code gives AirPods. */
    private val airPods = mapOf(
        "AirPods 1" to "img_airpods_1_buds",
        "AirPods 2" to "img_airpods_2_buds",
        "AirPods 3" to "img_airpods_3_buds",
        "AirPods 4" to "img_airpods_4_buds",
        "AirPods 4 (ANC)" to "img_airpods_4_anc_buds",
        "AirPods 5" to "img_airpods_5_buds",
        "AirPods 5 with Wireless Charging Case" to "img_airpods_5_wireless_buds",
        "AirPods Pro 1" to "img_airpods_pro_1_buds",
        "AirPods Pro 2 with Magsafe Charging Case (Lightning)" to "img_airpods_pro_2_buds",
        "AirPods Pro 2 with Magsafe Charging Case (USB-C)" to "img_airpods_pro_2_buds",
        "AirPods Pro 3" to "img_airpods_pro_3_buds",
        "AirPods Max (Lightning)" to "img_airpods_max_1_dark_grey",
        "AirPods Max (USB-C)" to "img_airpods_max_1_dark_grey",
        "AirPods Max 2" to "img_airpods_max_2_black",
        "Unknown AirPods" to "img_airpods_pro_2_buds",
    )

    /**
     * A phone's front as measured: its [shape] (width over height), where its screen is (as
     * fractions of the front's width and height) and the screen's [corner] (a fraction of the
     * screen's width). The frame and camera are drawn around it ([phoneFront]).
     */
    class Front(val shape: Float, val left: Float, val top: Float, val width: Float, val height: Float, val corner: Float)

    /** The phones there are fronts for, by model name. */
    val fronts: Map<String, Front> = mapOf(
        "Pixel 6" to Front(1209f / 2553f, 0.0496f, 0.0270f, 0.8933f, 0.9401f, 0.070f),
        "Pixel 6 Pro" to Front(1527f / 3289f, 0.0269f, 0.0219f, 0.9430f, 0.9486f, 0.070f),
        "Pixel 6a" to Front(1207f / 2555f, 0.0472f, 0.0270f, 0.8948f, 0.9393f, 0.070f),
        "Pixel 7" to Front(1200f / 2541f, 0.0492f, 0.0228f, 0.9000f, 0.9445f, 0.070f),
        "Pixel 7 Pro" to Front(1547f / 3272f, 0.0310f, 0.0202f, 0.9308f, 0.9535f, 0.070f),
        "Pixel 7a" to Front(1226f / 2559f, 0.0563f, 0.0270f, 0.8809f, 0.9379f, 0.070f),
        "Pixel 8" to Front(1187f / 2513f, 0.0413f, 0.0219f, 0.9099f, 0.9550f, 0.070f),
        "Pixel 8 Pro" to Front(1469f / 3104f, 0.0395f, 0.0187f, 0.9149f, 0.9639f, 0.070f),
        "Pixel 8a" to Front(1198f / 2539f, 0.0476f, 0.0224f, 0.9015f, 0.9453f, 0.070f),
        "Pixel 9" to Front(1198f / 2531f, 0.0459f, 0.0229f, 0.9015f, 0.9577f, 0.081f),
        "Pixel 9 Pro" to Front(1408f / 2974f, 0.0426f, 0.0205f, 0.9091f, 0.9603f, 0.085f),
        "Pixel 9 Pro XL" to Front(1466f / 3101f, 0.0389f, 0.0181f, 0.9168f, 0.9649f, 0.080f),
        "Pixel 9a" to Front(1224f / 2570f, 0.0564f, 0.0284f, 0.8824f, 0.9432f, 0.081f),
        "Pixel 10" to Front(1198f / 2531f, 0.0492f, 0.0217f, 0.9015f, 0.9577f, 0.081f),
        "Pixel 10 Pro" to Front(1408f / 2965f, 0.0419f, 0.0202f, 0.9091f, 0.9632f, 0.077f),
        "Pixel 10 Pro XL" to Front(1466f / 3101f, 0.0409f, 0.0177f, 0.9168f, 0.9649f, 0.080f),
        "Pixel 10a" to Front(1218f / 2553f, 0.0534f, 0.0251f, 0.8867f, 0.9495f, 0.081f),
    )
}

private fun DrawScope.screen(look: Palette, at: Offset, size: Size, corner: Float) =
    drawRoundRect(Brush.verticalGradient(listOf(look.screenTop, look.screenBottom), startY = at.y, endY = at.y + size.height), at, size, CornerRadius(corner))

/** A phone there is a front for, drawn from its measurements and kept to its shape. */
@Composable
fun PhoneFront(front: DevicePictureFiles.Front, modifier: Modifier = Modifier) {
    val colors = look.colors
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.aspectRatio(front.shape, matchHeightConstraintsFirst = true)) { phoneFront(colors, front) }
    }
}

/** A phone there is no picture of. */
@Composable
fun PlainPhone(modifier: Modifier = Modifier) {
    val colors = look.colors
    Canvas(modifier.fillMaxSize()) { plainPhone(colors) }
}

/**
 * A laptop. A Mac's own picture belongs to the Mac: the Mac app reads the system's picture of its
 * model. Where there isn't one to show, this is what a Mac looks like.
 */
@Composable
fun PlainLaptop(modifier: Modifier = Modifier) {
    val colors = look.colors
    Canvas(modifier.fillMaxSize()) { plainLaptop(colors) }
}

/**
 * A computer there is no picture of, as its record describes it: a desktop when the PC says it is
 * one ("form" in its details), otherwise a laptop.
 */
@Composable
fun PlainComputer(of: PictureOf, modifier: Modifier = Modifier) {
    if (of.kind == DeviceKind.PC && of.details["form"] == "desktop") PlainDesktop(modifier) else PlainLaptop(modifier)
}

/** A desktop computer's display on its stand. */
@Composable
fun PlainDesktop(modifier: Modifier = Modifier) {
    val colors = look.colors
    Canvas(modifier.fillMaxSize()) { plainDesktop(colors) }
}

/*
 * The drawings themselves, for any canvas: the composables above, and a picture drawn off screen
 * (a device in Android's share sheet).
 */

/** A phone's screen where [front] says it is, in the area drawn. */
fun DrawScope.phoneScreen(colors: Palette, front: DevicePictureFiles.Front) {
    val w = size.width * front.width
    screen(colors, Offset(size.width * front.left, size.height * front.top), Size(w, size.height * front.height), w * front.corner)
}

/**
 * A phone's front as [front] measures it, filling the area drawn (which has the phone's shape):
 * black glass inside a thin dark frame that catches the light along its top and left, the screen,
 * and the front camera's punch hole centred near the top.
 */
fun DrawScope.phoneFront(colors: Palette, front: DevicePictureFiles.Front) {
    val w = size.width
    val h = size.height
    val screenAt = Offset(w * front.left, h * front.top)
    val screenSize = Size(w * front.width, h * front.height)
    // The frame follows the screen's corner, a bezel further out.
    val bezel = min(screenAt.x, screenAt.y)
    val outer = CornerRadius(screenSize.width * front.corner + bezel)
    drawRoundRect(Color(0xFF0B0B0D), size = size, cornerRadius = outer)
    val edge = max(1f, bezel * 0.42f)
    drawRoundRect(
        Brush.linearGradient(
            0f to Color(0xFF8C8F97),
            0.3f to Color(0xFF4C4E54),
            0.65f to Color(0xFF2A2C30),
            1f to Color(0xFF55585F),
            start = Offset.Zero,
            end = Offset(w, h),
        ),
        topLeft = Offset(edge / 2, edge / 2),
        size = Size(w - edge, h - edge),
        cornerRadius = CornerRadius(outer.x - edge / 2),
        style = Stroke(edge),
    )
    phoneScreen(colors, front)
    // The front camera: a dark lens in a black ring, with a glint.
    val hole = screenSize.width * 0.036f
    val camera = Offset(w / 2, screenAt.y + max(hole * 1.8f, screenSize.height * 0.036f))
    drawCircle(Color(0xFF030304), hole, camera)
    drawCircle(
        Brush.radialGradient(listOf(Color(0xFF2B3345), Color(0xFF07080A)), center = camera + Offset(-hole * 0.2f, -hole * 0.2f), radius = hole * 0.7f),
        radius = hole * 0.58f,
        center = camera,
    )
    drawCircle(Color.White.copy(alpha = 0.4f), hole * 0.15f, camera + Offset(-hole * 0.22f, -hole * 0.24f))
    // A faint sheen across the glass, from the top left.
    drawRoundRect(
        Brush.linearGradient(
            0f to Color.White.copy(alpha = 0.1f),
            0.45f to Color.White.copy(alpha = 0f),
            start = Offset.Zero,
            end = Offset(w * 0.9f, h * 0.55f),
        ),
        size = size,
        cornerRadius = outer,
    )
}

/** A phone there is no picture of, centred in the area drawn. */
fun DrawScope.plainPhone(colors: Palette) {
    val h = size.height
    val w = h * 0.47f
    val x = (size.width - w) / 2
    drawRoundRect(Color(0xFF8E9096), Offset(x, 0f), Size(w, h), CornerRadius(w * 0.16f))
    val edge = w * 0.045f
    screen(colors, Offset(x + edge, edge), Size(w - 2 * edge, h - 2 * edge), w * 0.13f)
    drawCircle(Color(0xFF3A3A3E), w * 0.035f, Offset(size.width / 2, edge + w * 0.09f))
}

/** A laptop, centred in the area drawn. */
fun DrawScope.plainLaptop(colors: Palette) {
    val w = size.width
    val lidW = w * 0.78f
    val lidH = lidW * 0.66f
    val baseH = w * 0.045f
    val top = (size.height - lidH - baseH) / 2
    val lidX = (w - lidW) / 2
    drawRoundRect(Color(0xFFB9BCC2), Offset(lidX, top), Size(lidW, lidH), CornerRadius(lidW * 0.045f))
    val edge = lidW * 0.022f
    screen(colors, Offset(lidX + edge, top + edge), Size(lidW - 2 * edge, lidH - edge * 1.6f), lidW * 0.03f)
    drawRoundRect(Color(0xFF0E0E10), Offset(w / 2 - lidW * 0.07f, top + edge), Size(lidW * 0.14f, lidH * 0.035f), CornerRadius(lidH * 0.02f))
    val baseW = w * 0.98f
    drawRoundRect(Color(0xFFCDD0D5), Offset((w - baseW) / 2, top + lidH), Size(baseW, baseH), CornerRadius(baseH * 0.5f))
    drawRoundRect(Color(0xFFA7AAB0), Offset(w / 2 - baseW * 0.07f, top + lidH), Size(baseW * 0.14f, baseH * 0.38f), CornerRadius(baseH * 0.2f))
}

/** A desktop computer's display on its stand, centred in the area drawn. */
fun DrawScope.plainDesktop(colors: Palette) {
    val w = size.width
    val screenW = w * 0.82f
    val screenH = screenW * 0.6f
    val neckH = screenH * 0.2f
    val footH = w * 0.035f
    val top = (size.height - screenH - neckH - footH) / 2
    val x = (w - screenW) / 2
    drawRoundRect(Color(0xFF2E3034), Offset(x, top), Size(screenW, screenH), CornerRadius(screenW * 0.03f))
    val edge = screenW * 0.025f
    screen(colors, Offset(x + edge, top + edge), Size(screenW - 2 * edge, screenH - 2 * edge), screenW * 0.015f)
    val neckW = screenW * 0.12f
    drawRect(Color(0xFFA7AAB0), Offset(w / 2 - neckW / 2, top + screenH), Size(neckW, neckH))
    val footW = screenW * 0.42f
    drawRoundRect(Color(0xFFB9BCC2), Offset(w / 2 - footW / 2, top + screenH + neckH), Size(footW, footH), CornerRadius(footH * 0.5f))
}

/** A computer as its record describes it: a desktop when the PC says it is one, otherwise a laptop. */
fun DrawScope.plainComputer(of: PictureOf, colors: Palette) {
    if (of.kind == DeviceKind.PC && of.details["form"] == "desktop") plainDesktop(colors) else plainLaptop(colors)
}
