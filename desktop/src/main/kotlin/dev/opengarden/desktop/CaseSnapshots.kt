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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.opengarden.ui.CaseMotion
import dev.opengarden.ui.CasePose
import dev.opengarden.ui.CaseScene
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import kotlin.math.roundToInt

/**
 * The phone's case card animation (ui's CaseAnimation) drawn off the phone, to look at:
 *   ./gradlew :mac:snapshots --args="<folder> case"
 * Draws sheets of moments in light and dark, every kind of AirPods at rest, the card at a few
 * sizes, and frames-light/ and frames-dark/ (one every 40 ms through the entrance and one loop)
 * for joining into a moving picture. The card around the animation is a likeness drawn here, after
 * the phone's ProximityCardContent; the animation is the phone's own code.
 */
object CaseSnapshots {
    private class Model(val name: String, val buds: String, val case: String?)

    private val models = listOf(
        Model("AirPods", "img_airpods_2_buds", "img_airpods_2_case"),
        Model("AirPods 3", "img_airpods_3_buds", "img_airpods_3_case"),
        Model("AirPods 4", "img_airpods_4_buds", "img_airpods_4_case"),
        Model("AirPods 4 (ANC)", "img_airpods_4_anc_buds", "img_airpods_4_anc_case"),
        Model("AirPods Pro", "img_airpods_pro_1_buds", "img_airpods_pro_1_case"),
        Model("AirPods Pro 2", "img_airpods_pro_2_buds", "img_airpods_pro_2_case"),
        Model("AirPods Pro 3", "img_airpods_pro_3_buds", "img_airpods_pro_3_case"),
        Model("AirPods Max", "img_airpods_max_1_dark_grey", null),
    )
    private val pro3 = models.first { it.name == "AirPods Pro 3" }

    /** Where the phone app keeps the AirPods pictures, found from wherever this runs in the checkout. */
    private val pictures: File by lazy {
        generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "android/earbuds/src/main/res-apple/drawable-nodpi") }
            .firstOrNull { it.isDirectory } ?: error("run this from inside the OpenGarden checkout")
    }
    private val loaded = HashMap<String, Painter>()
    private fun picture(name: String): Painter = loaded.getOrPut(name) {
        BitmapPainter(Image.makeFromEncoded(File(pictures, "$name.png").readBytes()).toComposeImageBitmap())
    }

    fun draw(folder: File) {
        val moments = listOf(0L, 250L, 380L, 520L, 640L, 780L, 1000L, 1400L) +
            (0..3).map { CaseMotion.LOOP_FROM_MS + CaseMotion.PERIOD_MS * it / 4 }
        for (dark in listOf(false, true)) {
            val mode = if (dark) "dark" else "light"
            write(File(folder, "case-moments-$mode.png"), 2 * 400, 6 * 352 + 20, dark) {
                Sheet(columns = 2, dark = dark) {
                    for (ms in moments) {
                        Labelled("$ms ms", dark) { Card(pro3, dark, 380.dp, pose = CaseMotion.pose(ms)) }
                    }
                }
            }
            write(File(folder, "case-models-$mode.png"), 2 * 400, 4 * 330 + 20, dark) {
                Sheet(columns = 2, dark = dark) {
                    for (model in models) Card(model, dark, 380.dp, pose = CaseMotion.REST)
                }
            }
            // The card's sizes: automatic on a narrow phone, and two the size settings can give.
            write(File(folder, "case-sizes-$mode.png"), 360 + 300 + 440 + 60, 420, dark) {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Card(pro3, dark, 360.dp, pose = CaseMotion.REST)
                    Card(pro3, dark, 300.dp, height = 390.dp, pose = CaseMotion.REST)
                    Card(pro3, dark, 440.dp, height = 250.dp, pose = CaseMotion.REST)
                }
            }
        }
        // A frame every 40 ms (25 a second) through the entrance and one whole loop, in each mode.
        for (dark in listOf(false, true)) {
            val frames = File(folder, if (dark) "frames-dark" else "frames-light").apply { deleteRecursively(); mkdirs() }
            var ms by mutableLongStateOf(0L)
            val scene = ImageComposeScene(600, 525, Density(1.5f)) {
                DesktopLook(dark) {
                    Box(Modifier.fillMaxSize().background(if (dark) Color.Black else Color(0xFFE6E6EB)).padding(10.dp)) { Card(pro3, dark, 380.dp, pose = CaseMotion.pose(ms)) }
                }
            }
            scene.render()
            var index = 0
            while (ms < CaseMotion.LOOP_FROM_MS + CaseMotion.PERIOD_MS) {
                scene.render()
                File(frames, "%03d.png".format(index++)).writeBytes(scene.render().encodeToData(EncodedImageFormat.PNG)!!.bytes)
                ms += 40L
            }
            scene.close()
        }
        println("drew the case card to $folder")
    }

    private fun write(file: File, width: Int, height: Int, dark: Boolean, content: @Composable () -> Unit) {
        val scene = ImageComposeScene(width * 2, height * 2, Density(2f)) {
            DesktopLook(dark) { Box(Modifier.fillMaxSize().background(if (dark) Color(0xFF000000) else Color(0xFFE6E6EB))) { content() } }
        }
        // Twice: the font loads on the first pass.
        scene.render()
        file.writeBytes(scene.render().encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
        println("drew ${file.name}")
    }

    @Composable
    private fun Sheet(columns: Int, dark: Boolean, content: @Composable () -> Unit) {
        Layout(content, Modifier.padding(10.dp)) { measurables, constraints ->
            val gap = 10.dp.roundToPx()
            val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
            val rows = placeables.chunked(columns)
            val cell = placeables.maxOfOrNull { it.width } ?: 0
            val heights = rows.map { row -> row.maxOf { it.height } }
            layout(constraints.maxWidth, constraints.maxHeight) {
                var y = 0
                rows.forEachIndexed { r, row ->
                    row.forEachIndexed { c, it -> it.place(c * (cell + gap), y) }
                    y += heights[r] + gap
                }
            }
        }
    }

    @Composable
    private fun Labelled(label: String, dark: Boolean, content: @Composable () -> Unit) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(label, style = TextStyle(color = if (dark) Color(0xFF9A9AA4) else Color(0xFF5B5B66), fontSize = 11.sp))
            content()
        }
    }

    /**
     * A likeness of the phone's case card: [height] null is its automatic size (as tall as its
     * content), otherwise one the size settings give, laid out as ProximityCardContent does each.
     */
    @Composable
    private fun Card(model: Model, dark: Boolean, width: Dp, height: Dp? = null, pose: CasePose) {
        // The phone's default card colours (OverlayBackgroundColor.Default), and the glow and
        // shadow ProximityCardContent gives the animation on them.
        val background = if (dark) Color(0xFF1C1B1E) else Color.White
        val text = if (dark) Color.White else Color.Black
        val glow = text.copy(alpha = if (dark) 0.16f else 0.07f)
        val shadow = Color.Black.copy(alpha = if (dark) 0.5f else 0.16f)
        val shape = RoundedCornerShape(36.dp)
        val auto = height == null
        Column(
            Modifier.width(width).then(if (auto) Modifier else Modifier.height(height)).clip(shape).background(background)
                .then(if (auto) Modifier.padding(top = 22.dp, bottom = 26.dp) else Modifier.padding(28.dp)),
            verticalArrangement = Arrangement.spacedBy(if (auto) 14.dp else 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(
                model.name,
                Modifier.padding(horizontal = if (auto) 56.dp else 32.dp),
                style = TextStyle(color = text, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
            )
            val scene: @Composable (Modifier) -> Unit = { modifier ->
                CaseScene(picture(model.buds), model.case?.let { picture(it) }, glow, shadow, modifier) { pose }
            }
            val levels: @Composable () -> Unit = {
                val style = TextStyle(color = text, fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
                if (model.case == null) {
                    BasicText("80%", Modifier.fillMaxWidth(), style = style)
                } else if (auto) {
                    AtFractions(listOf(CaseMotion.BUDS_AT, CaseMotion.CASE_AT)) {
                        BasicText("◐ 70%   ◑ 68%", style = style)
                        BasicText("▭ 20%", style = style)
                    }
                } else {
                    Row(Modifier.fillMaxWidth()) {
                        BasicText("70% · 68%", Modifier.weight(1f), style = style)
                        BasicText("20%", Modifier.weight(1f), style = style)
                    }
                }
            }
            if (auto) {
                scene(Modifier.fillMaxWidth())
                levels()
            } else {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(Modifier.widthIn(max = 350.dp).fillMaxWidth().fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { scene(Modifier.fillMaxWidth()) }
                        levels()
                    }
                }
            }
            Box(
                Modifier.then(if (auto) Modifier.padding(horizontal = 24.dp) else Modifier).fillMaxWidth().height(48.dp)
                    .border(1.dp, text.copy(alpha = 0.25f), RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center,
            ) { BasicText("Connect", style = TextStyle(color = text, fontSize = 15.sp)) }
        }
    }

    /** Each child centred at its fraction of the width, as the phone's card places batteries. */
    @Composable
    private fun AtFractions(fractions: List<Float>, content: @Composable () -> Unit) {
        Layout(content, Modifier.fillMaxWidth()) { measurables, constraints ->
            val width = constraints.maxWidth
            val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
            layout(width, placeables.maxOfOrNull { it.height } ?: 0) {
                placeables.forEachIndexed { i, it -> it.place((fractions[i] * width).roundToInt() - it.width / 2, 0) }
            }
        }
    }
}
