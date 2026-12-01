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

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.ui.BudsColour
import dev.opengarden.ui.BudsPart
import dev.opengarden.ui.DevicePicture
import dev.opengarden.ui.DevicePictureFiles
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.PhoneFront
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.PixelBuds
import dev.opengarden.ui.PlainPhone
import dev.opengarden.ui.budsFitting
import dev.opengarden.ui.budsTakingOut
import dev.opengarden.ui.budsOpenCase
import dev.opengarden.ui.headGesture

/**
 * The drawn devices on their own, at the sizes the screens use them and larger, in every colour,
 * and the animations at moments through their loops: for looking at the drawings themselves,
 * beside the AirPods pictures they share the lists with.
 */
internal object ArtSamples {

    fun all(): List<Sample> = listOf(false, true).flatMap { dark ->
        val end = if (dark) "-dark" else ""
        listOf(
            Sample("art-buds$end", 1180, 900, dark) { Buds() },
            Sample("art-phones$end", 1180, 640, dark) { Phones() },
            Sample("art-motion$end", 1180, 1040, dark) { Motion() },
        )
    } + Sample("art-case-compare", 471, 584, false) { OpenCaseAsPhotographed() }

    /**
     * The open case framed as the reference photo of the real one is (471 by 584, the case 361
     * wide, centred at 243.5 with its foot at 542), on the photo's grey, to lay the two side by side.
     */
    @Composable
    private fun OpenCaseAsPhotographed() {
        val colors = LocalLook.current.colors
        Canvas(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFFF2F2F2))) {
            val k = size.width / 471f
            budsOpenCase(BudsColour.PORCELAIN, colors, 361f * k, 243.5f * k, 542f * k)
        }
    }

    private val colours = BudsColour.entries

    private fun pixelBuds(colour: BudsColour) = PictureOf(DeviceKind.EARBUDS, "Pixel Buds Pro 2", mapOf("colour" to code(colour)))

    private fun code(colour: BudsColour) = when (colour) {
        BudsColour.PORCELAIN -> "6"
        BudsColour.MOJITO -> "12"
        BudsColour.RASPBERRY -> "11"
        BudsColour.STERLING -> "17"
        BudsColour.HAZEL -> "10"
    }

    @Composable
    private fun Sheet(content: @Composable () -> Unit) {
        val colors = LocalLook.current.colors
        Box(Modifier.fillMaxSize().background(colors.ground).padding(24.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { content() }
        }
    }

    @Composable
    private fun Label(text: String) {
        val look = LocalLook.current
        BasicText(text, style = look.type.label.copy(color = look.colors.quiet))
    }

    /** A card the size the garden's tiles give a picture, with [content] in it. */
    @Composable
    private fun Tile(width: Dp, height: Dp, content: @Composable () -> Unit) {
        val colors = LocalLook.current.colors
        Box(Modifier.clip(RoundedCornerShape(14.dp)).background(colors.card).padding(10.dp)) {
            Box(Modifier.size(width, height), contentAlignment = Alignment.Center) { content() }
        }
    }

    @Composable
    private fun Buds() = Sheet {
        Label("Garden tiles (84 × 72), beside AirPods Pro 3")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile(84.dp, 72.dp) { DevicePicture(PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), Modifier.size(84.dp, 72.dp)) }
            for (c in colours) Tile(84.dp, 72.dp) { DevicePicture(pixelBuds(c), Modifier.size(84.dp, 72.dp)) }
        }
        Label("Lists and menus (56, 48 × 40, 32)")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            for (c in colours) Tile(56.dp, 56.dp) { DevicePicture(pixelBuds(c), Modifier.size(56.dp)) }
            Tile(48.dp, 40.dp) { DevicePicture(pixelBuds(BudsColour.HAZEL), Modifier.size(48.dp, 40.dp)) }
            Tile(32.dp, 32.dp) { DevicePicture(pixelBuds(BudsColour.PORCELAIN), Modifier.size(32.dp)) }
        }
        Label("Large")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (c in colours) Tile(190.dp, 142.dp) { PixelBuds(c, Modifier.size(190.dp, 142.dp)) }
        }
        Label("Each bud and the case, as the earbuds screen shows them (120 high)")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (c in listOf(BudsColour.HAZEL, BudsColour.PORCELAIN)) {
                Tile(110.dp, 120.dp) { PixelBuds(c, Modifier.size(110.dp, 120.dp), BudsPart.LEFT) }
                Tile(110.dp, 120.dp) { PixelBuds(c, Modifier.size(110.dp, 120.dp), BudsPart.RIGHT) }
            }
            for (c in colours.take(3)) Tile(110.dp, 120.dp) { PixelBuds(c, Modifier.size(110.dp, 120.dp), BudsPart.CASE) }
        }
    }

    @Composable
    private fun Phones() = Sheet {
        Label("Every Pixel there is a front for, at the garden's size (56 high), then a phone without one")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((_, front) in DevicePictureFiles.fronts) Tile(30.dp, 56.dp) { PhoneFront(front, Modifier.size(30.dp, 56.dp)) }
            Tile(30.dp, 56.dp) { PlainPhone(Modifier.size(30.dp, 56.dp)) }
        }
        Label("Large: Pixel 6a, 8 Pro, 9, 10 Pro, 10a")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (model in listOf("Pixel 6a", "Pixel 8 Pro", "Pixel 9", "Pixel 10 Pro", "Pixel 10a")) {
                Tile(150.dp, 330.dp) { PhoneFront(DevicePictureFiles.fronts.getValue(model), Modifier.size(150.dp, 330.dp)) }
            }
        }
    }

    @Composable
    private fun Motion() = Sheet {
        val colors = LocalLook.current.colors
        Label("The case card: the buds coming out (moments 0, 0.18, 0.26, 0.34, 0.6, 0.93)")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (t in listOf(0f, 0.18f, 0.26f, 0.34f, 0.6f, 0.93f)) Frame(160.dp, 90.dp) { budsTakingOut(t, BudsColour.HAZEL, colors) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Frame(320.dp, 180.dp) { budsTakingOut(0.6f, BudsColour.PORCELAIN, colors) }
            Frame(320.dp, 180.dp) { budsTakingOut(0.3f, BudsColour.MOJITO, colors) }
            Frame(320.dp, 180.dp) { budsTakingOut(0.0f, BudsColour.RASPBERRY, colors) }
        }
        Label("Head gestures: a nod and a shake, at rest and either way")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (t in listOf(0f, 0.14f, 0.27f)) Frame(165.dp, 120.dp) { headGesture(t, true, BudsColour.HAZEL, colors) }
            for (t in listOf(0.14f, 0.27f)) Frame(165.dp, 120.dp) { headGesture(t, false, BudsColour.HAZEL, colors) }
        }
        Label("Fitting a bud: coming in, slanted, twisting, sealed and listening")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (t in listOf(0.12f, 0.33f, 0.46f, 0.66f, 0.8f)) Frame(200.dp, 112.dp) { budsFitting(t, BudsColour.HAZEL, colors) }
        }
    }

    @Composable
    private fun Frame(width: Dp, height: Dp, draw: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit) {
        val colors = LocalLook.current.colors
        Box(Modifier.clip(RoundedCornerShape(14.dp)).background(colors.card)) {
            Canvas(Modifier.size(width, height)) { draw() }
        }
    }
}
