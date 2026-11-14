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

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The few line drawings the screens use, exactly as in the agreed design. */
object Icons {
    /** OpenGarden's mark: an open courtyard wall and an emerging leaf. */
    val Mark = icon(100f, 9.4f) {
        line("M77.84 57.74A30.0 30.0 0 1 1 42.26 22.16")
        shape(
            "M47.02 49.44L62.79 33.67A2.5 2.5 0 0 1 66.33 37.21L50.56 52.98" +
                "C49.00 54.53 50.49 56.30 54.02 57.01C59.26 58.00 67.39 55.24 73.54 47.96" +
                "C80.40 39.96 83.65 26.95 84.36 15.64C73.05 16.35 60.04 19.60 52.04 26.46" +
                "C44.76 32.61 42.00 40.74 42.99 45.98C43.70 49.51 45.47 51.00 47.02 49.44Z",
        )
    }
    val Settings = icon(20f, 1.6f) {
        line("M3 6h9M16 6h1M3 14h2M9 14h8")
        ring(14f, 6f, 2f); ring(7f, 14f, 2f)
    }
    val Forward = icon(18f, 1.8f) { line("m7 4 5 5-5 5") }
    val Back = icon(20f, 1.8f) { line("M12 4.5 6.5 10l5.5 5.5") }
    val Close = icon(20f, 1.8f) { line("m5.5 5.5 9 9M14.5 5.5l-9 9") }
    val Plus = icon(18f, 2f) { line("M9 3.5v11M3.5 9h11") }
    val Check = icon(18f, 2.2f) { line("m4.5 9.5 3 3 6-7") }
    val Lock = icon(20f, 1.6f) {
        box(4.5f, 9f, 11f, 8f, 2f)
        line("M7 9V6.5a3 3 0 0 1 6 0V9")
    }
    val Clipboard = icon(20f, 1.6f) {
        box(4.5f, 4f, 11f, 13f, 2f)
        line("M7.5 4V3h5v1M7.5 9h5M7.5 12.5h3")
    }
    val Earbuds = icon(26f, 1.7f) {
        line("M9.5 4.5a4 4 0 0 0-4 4c0 2 1.4 3.4 3 3.8V20a1.5 1.5 0 0 0 3 0V8.5a4 4 0 0 0-2-4Z")
        line("M16.5 4.5a4 4 0 0 1 4 4c0 2-1.4 3.4-3 3.8V20a1.5 1.5 0 0 1-3 0V8.5a4 4 0 0 1 2-4Z")
    }
    /** The garden as a whole, in a list of places to go. */
    val Garden = icon(18f, 1.7f) {
        box(2.5f, 2.5f, 5.5f, 5.5f, 1.5f); box(10f, 2.5f, 5.5f, 5.5f, 1.5f)
        box(2.5f, 10f, 5.5f, 5.5f, 1.5f); box(10f, 10f, 5.5f, 5.5f, 1.5f)
    }
    val Clock = icon(20f, 1.6f) {
        ring(10f, 10f, 6.5f)
        line("M10 6.5V10l2.5 1.5")
    }

    private class Drawing(val builder: ImageVector.Builder, val stroke: Float) {
        private val ink = SolidColor(Color.Black)

        fun line(path: String) {
            builder.addPath(
                pathData = addPathNodes(path),
                stroke = ink,
                strokeLineWidth = stroke,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }

        fun ring(x: Float, y: Float, r: Float) = line(circle(x, y, r))

        fun shape(path: String) {
            builder.addPath(pathData = addPathNodes(path), fill = ink)
        }

        fun dot(x: Float, y: Float, r: Float) {
            builder.addPath(pathData = addPathNodes(circle(x, y, r)), fill = ink, stroke = ink, strokeLineWidth = stroke)
        }

        fun box(x: Float, y: Float, w: Float, h: Float, r: Float) = line(
            "M${x + r} ${y}h${w - 2 * r}a$r $r 0 0 1 $r ${r}v${h - 2 * r}a$r $r 0 0 1 -$r ${r}h-${w - 2 * r}" +
                "a$r $r 0 0 1 -$r -${r}v-${h - 2 * r}a$r $r 0 0 1 $r -${r}z",
        )

        private fun circle(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 -${2 * r} 0z"
    }

    private fun icon(box: Float, stroke: Float, draw: Drawing.() -> Unit): ImageVector {
        val builder = ImageVector.Builder(defaultWidth = box.dp, defaultHeight = box.dp, viewportWidth = box, viewportHeight = box)
        Drawing(builder, stroke).draw()
        return builder.build()
    }
}

@Composable
fun Icon(icon: ImageVector, tint: Color, size: Dp, modifier: Modifier = Modifier) {
    Image(
        painter = rememberVectorPainter(icon),
        contentDescription = null,
        modifier = modifier.size(size),
        colorFilter = ColorFilter.tint(tint),
    )
}
