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

    // A device's page: its tabs, what moves things, and what the tabs show.
    val Overview = icon(18f, 1.7f) {
        ring(9f, 9f, 6.5f)
        line("M9 8.2v4.3M9 5.7v.1")
    }
    val Folder = icon(18f, 1.6f) { line("M2.5 5.5A1.5 1.5 0 0 1 4 4h3l1.6 1.8H14a1.5 1.5 0 0 1 1.5 1.5v6.2A1.5 1.5 0 0 1 14 15H4a1.5 1.5 0 0 1-1.5-1.5z") }
    val Photos = icon(18f, 1.6f) {
        box(2.5f, 3.5f, 13f, 11f, 2f)
        ring(6.5f, 7.3f, 1.3f)
        line("m3 13 3.8-3.6 2.7 2.4 2-1.8 3.5 3")
    }
    val Messages = icon(18f, 1.6f) { line("M3 4.5A1.5 1.5 0 0 1 4.5 3h9A1.5 1.5 0 0 1 15 4.5V11a1.5 1.5 0 0 1-1.5 1.5H8L4.8 15v-2.5h-.3A1.5 1.5 0 0 1 3 11z") }
    val Contact = icon(18f, 1.6f) {
        ring(9f, 6.5f, 3f)
        line("M3.5 15.5c.8-2.8 3-4.2 5.5-4.2s4.7 1.4 5.5 4.2")
    }
    val Bell = icon(18f, 1.6f) {
        line("M5 12.5V8a4 4 0 0 1 8 0v4.5l1.2 1.5H3.8z")
        line("M7.5 15.5a1.6 1.6 0 0 0 3 0")
    }
    val Send = icon(18f, 1.9f) { line("M9 11.5V3.5M5.5 7 9 3.5 12.5 7M3.5 12v1.5A1.5 1.5 0 0 0 5 15h8a1.5 1.5 0 0 0 1.5-1.5V12") }
    val Save = icon(18f, 1.7f) { line("M9 3v8.5M5.5 8 9 11.5 12.5 8M3.5 12v1.5A1.5 1.5 0 0 0 5 15h8a1.5 1.5 0 0 0 1.5-1.5V12") }
    val Ring = icon(18f, 1.8f) {
        box(6f, 3f, 6f, 12f, 1.6f)
        line("M3.2 7v4M14.8 7v4")
    }
    val Pause = icon(18f, 2.2f) { line("M6.5 4.5v9M11.5 4.5v9") }
    val Play = icon(18f, 1f) { shape("M6 4.2v9.6a.6.6 0 0 0 .9.5l7.6-4.8a.6.6 0 0 0 0-1L6.9 3.7a.6.6 0 0 0-.9.5z") }
    val Previous = icon(18f, 1f) { shape("M5 4h1.8v10H5zM14 4.6v8.8L7.6 9z") }
    val Next = icon(18f, 1f) { shape("M11.2 4H13v10h-1.8zM4 4.6v8.8L10.4 9z") }
    val Cancel = icon(18f, 2.2f) { line("m5 5 8 8M13 5l-8 8") }
    val Away = icon(20f, 1.7f) {
        line("M3 8.2a10 10 0 0 1 14 0M5.6 11a6.2 6.2 0 0 1 8.8 0M8.3 13.8a2.4 2.4 0 0 1 3.4 0")
        line("m3.5 3.5 13 13")
    }
    val Done = icon(18f, 2.4f) { line("m4 9.5 3.2 3.2L14 5.8") }
    val Chevron = icon(18f, 2f) { line("m7 4 5 5-5 5") }
    val Search = icon(18f, 1.8f) {
        ring(8f, 8f, 4.8f)
        line("m11.6 11.6 3.2 3.2")
    }
    val File = icon(18f, 1.6f) {
        line("M10.5 2.5H5A1.5 1.5 0 0 0 3.5 4v10A1.5 1.5 0 0 0 5 15.5h8a1.5 1.5 0 0 0 1.5-1.5V6.5z")
        line("M10.5 2.5v4h4")
    }
    val Document = icon(18f, 1.6f) {
        line("M10.5 2.5H5A1.5 1.5 0 0 0 3.5 4v10A1.5 1.5 0 0 0 5 15.5h8a1.5 1.5 0 0 0 1.5-1.5V6.5z")
        line("M6.5 9.5h5M6.5 12h3.5")
    }
    val Package = icon(18f, 1.6f) {
        box(3f, 3f, 12f, 12f, 3f)
        line("M6.5 7.5 9 10l2.5-2.5")
    }
    val Sound = icon(18f, 1.7f) { line("M4 7.5v3M7 5v8M10 6.5v5M13 4v10") }
    val Write = icon(18f, 1.8f) { line("M11.8 3.4 14.6 6.2 7 13.8l-3.6.8.8-3.6z") }
    val Group = icon(20f, 1.6f) {
        ring(7.5f, 7f, 2.6f); ring(13.6f, 7.8f, 2.1f)
        line("M2.8 16c.6-2.6 2.5-4 4.7-4s4.1 1.4 4.7 4M12.6 12.2c2.2-.2 4 .9 4.6 3.4")
    }
    val Up = icon(18f, 2f) { line("M9 14.5v-11M4.5 8 9 3.5 13.5 8") }
    val Globe = icon(20f, 1.6f) {
        ring(10f, 10f, 7f)
        line("M3 10h14M10 3c2 2.2 2.8 4.5 2.8 7s-.8 4.8-2.8 7M10 3C8 5.2 7.2 7.5 7.2 10s.8 4.8 2.8 7")
    }

    // Live sessions: a phone's screen, and a computer's.
    val PhoneScreen = icon(18f, 1.7f) {
        box(5.5f, 2.5f, 7f, 13f, 1.6f)
        line("M8 13h2")
    }
    val Display = icon(20f, 1.6f) {
        box(2.5f, 4f, 15f, 10f, 1.5f)
        line("M7 17h6M10 14v3")
    }

    // The Camera feature: its tab, the torch, and turning the picture.
    val Camera = icon(18f, 1.6f) {
        box(2.5f, 5f, 13f, 9.5f, 2f)
        line("M6.5 5l1.2-1.8h2.6L11.5 5")
        ring(9f, 9.7f, 2.6f)
    }
    val Torch = icon(18f, 1.7f) { line("M6 2.5h6l-1.5 4v8a1.5 1.5 0 0 1-3 0v-8zM9 9.5v1.5") }
    val Rotate = icon(18f, 1.7f) { line("M14.5 9a5.5 5.5 0 1 1-1.6-3.9M13.5 2.5v3h-3") }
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
