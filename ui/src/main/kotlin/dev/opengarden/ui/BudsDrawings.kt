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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/*
 * Pixel Buds, drawn here rather than shown from pictures, so the phone, the Mac and the PC draw the
 * same thing and nothing of Google's artwork ships. The drawing is OpenGarden's own: a round,
 * pebble-like bud with a domed face, a soft ear tip and a plain face (no maker's mark), and an
 * egg-shaped case that opens. Only the colours follow the real colourways.
 */

/**
 * The colours Pixel Buds come in, by the colour code they report (carried as "colour" in a
 * record's details, and as the SKU in the earbuds code). [shell] is the bud and case; [tip] the ear tip.
 */
enum class BudsColour(val shell: Color, val tip: Color) {
    HAZEL(Color(0xFF5A5D55), Color(0xFF232426)),
    PORCELAIN(Color(0xFFE7E1D7), Color(0xFFC8C1B5)),
    MOJITO(Color(0xFFB2E2B8), Color(0xFF2A2D2B)),
    RASPBERRY(Color(0xFFEA5A72), Color(0xFF4C1D27)),
    STERLING(Color(0xFF64676F), Color(0xFF25262A));

    companion object {
        /** The codes the buds give: anything unknown (10, or not read yet) is drawn Hazel, as Google's app does. */
        fun of(code: Int?): BudsColour = when (code) {
            6 -> PORCELAIN
            12 -> MOJITO
            11 -> RASPBERRY
            17 -> STERLING
            else -> HAZEL
        }
    }
}

/** Which part of a pair of Pixel Buds to draw, and the shape of the area it fills best. */
enum class BudsPart(val shape: Size) {
    PAIR(Size(400f, 300f)),
    LEFT(Size(400f, 300f)),
    RIGHT(Size(400f, 300f)),
    CASE(Size(320f, 380f)),
}

/** Pixel Buds in their colour, drawn to fit inside [modifier]'s bounds (the pair, unless [part] says). */
@Composable
fun PixelBuds(colour: BudsColour, modifier: Modifier = Modifier, part: BudsPart = BudsPart.PAIR) {
    val colors = look.colors
    Canvas(modifier.fillMaxSize()) { pixelBuds(part, colour, colors) }
}

/**
 * The same drawing as a [Painter], for screens that take pictures as painters (the phone's
 * earbuds screens and overlays, which aren't inside the garden's look and so say which [colors]).
 */
class BudsPicture(private val part: BudsPart, private val colour: BudsColour, private val colors: Palette) : Painter() {
    override val intrinsicSize: Size get() = part.shape
    override fun DrawScope.onDraw() = pixelBuds(part, colour, colors)
}

/** [part] of a pair of Pixel Buds, centred in the area drawn and as large as fits. */
fun DrawScope.pixelBuds(part: BudsPart, colour: BudsColour, colors: Palette) = when (part) {
    BudsPart.PAIR -> budsPair(colour, colors)
    BudsPart.LEFT -> oneBud(colour, colors, left = true)
    BudsPart.RIGHT -> oneBud(colour, colors, left = false)
    BudsPart.CASE -> budsCase(colour, colors)
}

/** Whether these colours are the after-dark ones: shadows deepen and edges catch more light, or dark buds would sink into the card. */
internal val Palette.isDark: Boolean get() = card.luminance() < 0.5f

/** The largest rectangle of [aspect] (width over height) centred in the area drawn. */
internal fun DrawScope.fitted(aspect: Float): Rect {
    val w = min(size.width, size.height * aspect)
    val h = w / aspect
    return Rect(Offset((size.width - w) / 2, (size.height - h) / 2), Size(w, h))
}

/** Both buds: the left one a little behind and above, the right one in front, each tip pointing outwards. */
fun DrawScope.budsPair(colour: BudsColour, colors: Palette) {
    val box = fitted(4f / 3f)
    // The pair spans about 4.4 face radii across and 2.7 down, shadows included.
    val r = min(box.width / 4.5f, box.height / 2.75f)
    val mid = Offset(box.center.x + 0.06f * r, box.center.y - 0.12f * r)
    val dark = colors.isDark
    bud(colour, dark, Offset(mid.x - 0.8f * r, mid.y - 0.3f * r), 0.88f * r, side = -1f)
    bud(colour, dark, Offset(mid.x + 0.76f * r, mid.y + 0.18f * r), r, side = 1f)
}

/** One bud on its own, its tip outwards (to the left for the left bud). */
fun DrawScope.oneBud(colour: BudsColour, colors: Palette, left: Boolean) {
    val box = fitted(4f / 3f)
    val side = if (left) -1f else 1f
    val r = min(box.width / 3.2f, box.height / 2.5f)
    // The tip reaches further than the face, so the bud sits a little off the middle.
    bud(colour, colors.isDark, Offset(box.center.x - side * 0.24f * r, box.center.y - 0.1f * r), r, side)
}

/** The case, shut, as it stands on a table. */
fun DrawScope.budsCase(colour: BudsColour, colors: Palette) {
    val box = fitted(BudsPart.CASE.shape.width / BudsPart.CASE.shape.height)
    // The case is CASE_HEIGHT of its width tall, its shadow a little more.
    val w = min(box.width * 0.92f, box.height / (CASE_HEIGHT + 0.08f))
    closedCase(colour, colors.isDark, box.center.x, box.center.y + CASE_HEIGHT / 2 * w, w)
}

/** The case, open, for a picture of it alone (the samples). */
fun DrawScope.budsOpenCase(colour: BudsColour, colors: Palette, w: Float, cx: Float, foot: Float) =
    openCase(colour, colors.isDark, cx, foot, w)

/** Draws [content] as one layer at [alpha], so overlapping parts fade together rather than showing through each other. */
internal inline fun DrawScope.faded(alpha: Float, content: DrawScope.() -> Unit) {
    if (alpha >= 0.999f) return content()
    if (alpha <= 0.001f) return
    drawIntoCanvas { it.saveLayer(Rect(Offset.Zero, size), Paint().apply { this.alpha = alpha }) }
    content()
    drawIntoCanvas { it.restore() }
}

/** A soft round glow or shadow, [rx] across and [ry] down from [center], fading out from [color]. */
internal fun DrawScope.softOval(center: Offset, rx: Float, ry: Float, color: Color) {
    if (rx <= 0f || ry <= 0f || color.alpha <= 0f) return
    scale(1f, ry / rx, center) {
        drawCircle(
            Brush.radialGradient(
                0f to color,
                0.4f to color.copy(alpha = color.alpha * 0.62f),
                1f to color.copy(alpha = 0f),
                center = center,
                radius = rx,
            ),
            radius = rx,
            center = center,
        )
    }
}

/**
 * One bud, seen from outside the ear: its face, [r] in radius about [c], is a shallow dome lit
 * from the upper left; the housing behind it shows as a crescent, and the ear tip pokes out on
 * [side] (1 right, -1 left). [shadow] is how much of its shadow falls on the ground below; [lying]
 * below 1 lays it back as it lies in its case, seen from above, and [tip] fades the ear tip and
 * housing in (none shows while the bud sits in its case).
 */
internal fun DrawScope.bud(colour: BudsColour, dark: Boolean, c: Offset, r: Float, side: Float, shadow: Float = 1f, lying: Float = 1f, tip: Float = 1f) {
    val shell = colour.shell
    val tipColour = colour.tip
    if (shadow > 0f) {
        softOval(Offset(c.x + side * 0.22f * r, c.y + 1.07f * r * lying), 1.32f * r, 0.21f * r, Color.Black.copy(alpha = (if (dark) 0.5f else 0.24f) * shadow))
    }
    scale(1f, lying, c) {
        if (tip > 0f) {
            // The ear tip: soft silicone, behind the bud and angled towards its side.
            val tc = Offset(c.x + side * 0.98f * r, c.y + 0.16f * r)
            rotate(side * 18f, tc) {
                drawOval(
                    Brush.radialGradient(
                        0f to lerp(tipColour, Color.White, 0.3f),
                        0.45f to tipColour,
                        1f to lerp(tipColour, Color.Black, 0.5f),
                        center = Offset(tc.x - 0.16f * r, tc.y - 0.3f * r),
                        radius = 0.9f * r,
                    ),
                    topLeft = Offset(tc.x - 0.5f * r, tc.y - 0.64f * r),
                    size = Size(r, 1.28f * r),
                    alpha = tip,
                )
                // Silicone has a soft sheen along its top, and its far edge catches a little light
                // (more after dark, where a dark tip would otherwise vanish).
                softOval(Offset(tc.x - 0.04f * r, tc.y - 0.36f * r), 0.3f * r, 0.12f * r, Color.White.copy(alpha = 0.16f * tip))
                drawArc(
                    Color.White.copy(alpha = (if (dark) 0.3f else 0.12f) * tip),
                    startAngle = if (side > 0) -60f else 150f,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(tc.x - 0.48f * r, tc.y - 0.62f * r),
                    size = Size(0.96f * r, 1.24f * r),
                    style = Stroke(0.04f * r),
                )
            }
            // The housing behind the face, its side wall turned towards the tip.
            val hc = Offset(c.x + side * 0.17f * r, c.y + 0.08f * r)
            drawOval(
                Brush.linearGradient(
                    0f to lerp(shell, Color.Black, 0.1f),
                    1f to lerp(shell, Color.Black, 0.45f),
                    start = Offset(c.x - side * 0.6f * r, c.y - 0.8f * r),
                    end = Offset(hc.x + side * r, hc.y + r),
                ),
                topLeft = Offset(hc.x - 1.03f * r, hc.y - 1.01f * r),
                size = Size(2.06f * r, 2.02f * r),
                alpha = tip,
            )
            // Its far edge catches a little light from behind (more after dark, where it would vanish).
            drawArc(
                Color.White.copy(alpha = (if (dark) 0.22f else 0.12f) * tip),
                startAngle = if (side > 0) -40f else 130f,
                sweepAngle = 90f,
                useCenter = false,
                topLeft = Offset(hc.x - 1.0f * r, hc.y - 0.98f * r),
                size = Size(2.0f * r, 1.96f * r),
                style = Stroke(0.035f * r),
            )
        }
        // The face: a shallow dome, lit from the upper left.
        drawCircle(
            Brush.radialGradient(
                0f to lerp(shell, Color.White, 0.36f),
                0.48f to shell,
                1f to lerp(shell, Color.Black, 0.22f),
                center = Offset(c.x - 0.42f * r, c.y - 0.46f * r),
                radius = 1.75f * r,
            ),
            radius = r,
            center = c,
        )
        // Its rounded edge: catching the light above, falling into shade below.
        drawCircle(
            Brush.linearGradient(
                0f to Color.White.copy(alpha = 0.5f),
                0.42f to Color.White.copy(alpha = 0f),
                0.62f to Color.Black.copy(alpha = 0f),
                1f to Color.Black.copy(alpha = 0.2f),
                start = Offset(c.x - 0.72f * r, c.y - 0.72f * r),
                end = Offset(c.x + 0.72f * r, c.y + 0.72f * r),
            ),
            radius = 0.972f * r,
            center = c,
            style = Stroke(0.056f * r),
        )
        // The touch surface: a faint groove around the middle, shaded the other way round from the edge.
        drawCircle(
            Brush.linearGradient(
                0f to Color.Black.copy(alpha = 0.09f),
                1f to Color.White.copy(alpha = 0.2f),
                start = Offset(c.x - 0.5f * r, c.y - 0.5f * r),
                end = Offset(c.x + 0.5f * r, c.y + 0.5f * r),
            ),
            radius = 0.6f * r,
            center = c,
            style = Stroke(0.024f * r),
        )
        // A microphone slit near the top, towards the tip.
        rotate(side * 34f, c) {
            drawRoundRect(
                lerp(shell, Color.Black, 0.5f).copy(alpha = 0.7f),
                topLeft = Offset(c.x - 0.11f * r, c.y - 0.855f * r),
                size = Size(0.22f * r, 0.052f * r),
                cornerRadius = CornerRadius(0.026f * r),
            )
            drawRoundRect(
                Color.White.copy(alpha = 0.18f),
                topLeft = Offset(c.x - 0.1f * r, c.y - 0.8f * r),
                size = Size(0.2f * r, 0.018f * r),
                cornerRadius = CornerRadius(0.009f * r),
            )
        }
        // The highlight: broader and softer on a light shell, brighter on a dark one.
        val glow = Offset(c.x - 0.36f * r, c.y - 0.5f * r)
        rotate(-32f, glow) {
            softOval(glow, 0.4f * r, 0.2f * r, Color.White.copy(alpha = 0.3f + 0.25f * (1f - shell.luminance())))
        }
    }
}

/**
 * The case's outline, shut, [w] across with its foot at [foot]: an egg standing up, 1.17 times as
 * tall as it is wide and as round below as above, a little fuller than an ellipse (measured off a
 * photo of the real one; Google's 63.3 by 49.9 mm counts its hinge).
 */
private fun pebble(cx: Float, foot: Float, w: Float): RoundRect {
    val h = CASE_HEIGHT * w
    val half = w / 2
    return RoundRect(
        Rect(cx - half, foot - h, cx + half, foot),
        topLeft = CornerRadius(half, 0.42f * h),
        topRight = CornerRadius(half, 0.42f * h),
        bottomRight = CornerRadius(half, 0.42f * h),
        bottomLeft = CornerRadius(half, 0.42f * h),
    )
}

/** How tall the case is for its width, and how far down its seam is. */
private const val CASE_HEIGHT = 1.17f
private const val SEAM = 0.35f

/** Shades [shape] as the case's shell: lit from the upper left, turning into shade below, with light bounced up from the table. */
private fun DrawScope.shell(shape: Path, colour: BudsColour, dark: Boolean, cx: Float, top: Float, foot: Float, w: Float) {
    val shell = colour.shell
    drawPath(
        shape,
        Brush.radialGradient(
            0f to lerp(shell, Color.White, 0.34f),
            0.5f to shell,
            1f to lerp(shell, Color.Black, 0.32f),
            center = Offset(cx - 0.22f * w, top + 0.1f * w),
            radius = 1.05f * w,
        ),
    )
    drawPath(
        shape,
        Brush.verticalGradient(
            0f to Color.Transparent,
            0.55f to Color.Transparent,
            1f to Color.Black.copy(alpha = 0.2f),
            startY = top,
            endY = foot,
        ),
    )
    clipPath(shape) {
        softOval(Offset(cx + 0.05f * w, foot + 0.03f * w), 0.42f * w, 0.07f * w, Color.White.copy(alpha = if (dark) 0.1f else 0.16f))
        // After dark, the far edge catches a little light, or a dark case would sink into the card.
        if (dark) drawPath(shape, Brush.linearGradient(0.6f to Color.Transparent, 1f to Color.White.copy(alpha = 0.2f), start = Offset(cx - 0.5f * w, top), end = Offset(cx + 0.5f * w, foot)), style = Stroke(0.02f * w))
    }
}

/** The status light on the case's front, a little below its seam. */
private fun DrawScope.statusLight(at: Offset, w: Float) {
    softOval(at, 0.045f * w, 0.045f * w, Color.White.copy(alpha = 0.3f))
    drawCircle(Color.White.copy(alpha = 0.9f), 0.011f * w, at)
}

/**
 * The case, shut, [w] across with its foot at [foot] and centred on [cx]: a smooth pebble, its
 * seam a third of the way down (seen a little from above, so it bows down slightly), and
 * the status light under it.
 */
internal fun DrawScope.closedCase(colour: BudsColour, dark: Boolean, cx: Float, foot: Float, w: Float) {
    val h = CASE_HEIGHT * w
    val top = foot - h
    softOval(Offset(cx, foot - 0.01f * w), 0.54f * w, 0.07f * w, Color.Black.copy(alpha = if (dark) 0.55f else 0.26f))
    val shape = Path().apply { addRoundRect(pebble(cx, foot, w)) }
    shell(shape, colour, dark, cx, top, foot, w)
    val seam = top + SEAM * h
    val ring = Rect(cx - 0.52f * w, seam - 0.03f * h, cx + 0.52f * w, seam + 0.03f * h)
    clipPath(shape) {
        drawArc(lerp(colour.shell, Color.Black, 0.5f).copy(alpha = 0.75f), 0f, 180f, false, ring.topLeft, ring.size, style = Stroke(0.012f * w))
        drawArc(Color.White.copy(alpha = 0.35f), 0f, 180f, false, ring.topLeft.copy(y = ring.top + 0.014f * w), ring.size, style = Stroke(0.006f * w))
    }
    // A broad soft highlight on the lid.
    rotate(-12f, Offset(cx - 0.2f * w, top + 0.17f * h)) {
        softOval(Offset(cx - 0.2f * w, top + 0.17f * h), 0.22f * w, 0.08f * w, Color.White.copy(alpha = 0.3f + 0.2f * (1f - colour.shell.luminance())))
    }
    statusLight(Offset(cx, seam + 0.09f * h), w)
}

/*
 * The open case, measured off a photo of the real one seen from the front and a little above
 * (all in widths of the case, w, from its foot):
 * - the opening (the tray the buds sit in) is a squarish ellipse centred OPEN_TRAY up, as wide as the
 *   case and 0.19 of it deep, seen from above; its two hollows sit at 0.235 either side;
 * - the lid stands up behind it, 0.93 wide, its top 0.53 above the opening's centre, and is nearly
 *   all two deep cups (where the buds' backs go when it's shut), 0.37 across at 0.233 either side,
 *   with a narrow ridge between them;
 * - the front wall is the shut case's lower part: straight sides, then the same round bottom.
 */
private const val OPEN_TRAY = 0.837f

/**
 * The case, open, [w] across with its foot at [foot] and centred on [cx]: the lid standing up
 * behind, its inside towards us, and the tray with the buds' two hollows. [inside] draws what sits
 * in the hollows ([budInCase] says where they are); the front wall is drawn after it, hiding
 * whatever is low enough.
 */
internal fun DrawScope.openCase(colour: BudsColour, dark: Boolean, cx: Float, foot: Float, w: Float, inside: DrawScope.() -> Unit = {}) {
    val shell = colour.shell
    val half = w / 2
    val tray = foot - OPEN_TRAY * w
    // Inside, the case is a dark grey whatever its colour, as the real one is.
    val face = lerp(lerp(shell, Color(0xFF6E6E6C), 0.75f), Color.Black, 0.25f)
    val deep = Color(0xFF151516)

    softOval(Offset(cx, foot - 0.01f * w), 0.54f * w, 0.07f * w, Color.Black.copy(alpha = if (dark) 0.55f else 0.26f))

    // The lid: its edge in the shell's colour around a dark face. Widest 0.305 above the
    // opening's centre, fuller than an ellipse (as measured: rounder below than above).
    val lidMid = Offset(cx, tray - 0.305f * w)
    val lidTop = lidMid.y - 0.227f * w
    val lidPath = superEllipse(lidMid, 0.465f * w, 0.227f * w, 0.305f * w, 2.5f, 2.2f)
    drawPath(lidPath, Brush.verticalGradient(0f to lerp(shell, Color.White, 0.16f), 1f to lerp(shell, Color.Black, 0.1f), startY = lidTop, endY = tray))
    if (dark) drawPath(lidPath, Color.White.copy(alpha = 0.18f), style = Stroke(0.008f * w))
    val rim = 0.034f * w
    val facePath = superEllipse(lidMid, 0.465f * w - rim, 0.227f * w - 0.85f * rim, 0.305f * w, 2.5f, 2.2f)
    drawPath(facePath, Brush.verticalGradient(0f to lerp(face, Color.Black, 0.2f), 1f to lerp(face, Color.White, 0.08f), startY = lidTop, endY = tray))
    clipPath(facePath) {
        // The ridge between the cups catches the light.
        softOval(Offset(cx, tray - 0.3f * w), 0.035f * w, 0.2f * w, Color.White.copy(alpha = 0.16f))
        for (s in listOf(-1f, 1f)) cup(Offset(cx + s * 0.233f * w, tray - 0.31f * w), 0.19f * w, 0.183f * w, face, deep)
    }

    // The tray: the top of the wall in the shell's colour, around the dark inside. Squarer than an
    // ellipse, as measured: it stays wide well towards its back and front.
    val trayRy = 0.1f * w
    val openingPath = superEllipse(Offset(cx, tray), half, trayRy, 1.1f * trayRy, TRAY_BACK, TRAY_FRONT)
    drawPath(openingPath, lerp(shell, Color.White, 0.2f))
    val inner = Rect(cx - 0.488f * w, tray - 0.092f * w, cx + 0.488f * w, tray + 0.092f * w)
    val innerPath = superEllipse(Offset(cx, tray), 0.488f * w, 0.092f * w, 0.102f * w, TRAY_BACK, TRAY_FRONT)
    drawPath(innerPath, Brush.verticalGradient(0f to lerp(face, Color.Black, 0.15f), 0.6f to face, 1f to lerp(face, Color.Black, 0.3f), startY = inner.top, endY = inner.bottom))
    clipPath(innerPath) {
        // The raised point between the hollows, at the back.
        val bridge = Path().apply {
            moveTo(cx - 0.05f * w, inner.top)
            lineTo(cx + 0.05f * w, inner.top)
            lineTo(cx, tray - 0.01f * w)
            close()
        }
        drawPath(bridge, lerp(face, Color.White, 0.12f))
        for (s in listOf(-1f, 1f)) {
            val hollow = Rect(Offset(cx + s * 0.235f * w - 0.18f * w, tray - 0.008f * w - 0.066f * w), Size(0.36f * w, 0.132f * w))
            // A deep hollow: dark, with only its back wall (facing up and towards us) lit.
            drawOval(
                Brush.verticalGradient(0f to lerp(face, Color.White, 0.1f), 0.35f to lerp(face, deep, 0.45f), 1f to deep, startY = hollow.top, endY = hollow.bottom),
                hollow.topLeft,
                hollow.size,
            )
            drawArc(Color.White.copy(alpha = 0.1f), 195f, 150f, false, hollow.topLeft, hollow.size, style = Stroke(0.008f * w))
        }
        // The inside of the front wall, seen from above: a dark band along the front.
        val band = Path.combine(PathOperation.Difference, innerPath, superEllipse(Offset(cx, tray - 0.024f * w), 0.488f * w, 0.092f * w, 0.102f * w, TRAY_BACK, TRAY_FRONT))
        drawPath(band, deep.copy(alpha = 0.85f))
    }

    inside()

    // The front wall: the shut case's lower part, below the opening, with the same round bottom.
    val base = Path().apply {
        addRoundRect(
            RoundRect(
                Rect(cx - half, tray, cx + half, foot),
                topLeft = CornerRadius.Zero,
                topRight = CornerRadius.Zero,
                bottomRight = CornerRadius(half, 0.5f * w),
                bottomLeft = CornerRadius(half, 0.5f * w),
            ),
        )
    }
    val front = Path.combine(PathOperation.Difference, base, openingPath)
    shell(front, colour, dark, cx, tray, foot, w)
    // The rounded lip along the top of the wall.
    drawPath(superEllipse(Offset(cx, tray), half, trayRy, 1.1f * trayRy, TRAY_BACK, TRAY_FRONT, frontOnly = true), Color.White.copy(alpha = 0.4f), style = Stroke(0.01f * w))
}

/** How square the tray's opening is behind and in front (as measured): 2 would be an ellipse. */
private const val TRAY_BACK = 3.5f
private const val TRAY_FRONT = 3.4f

/**
 * A rounded shape centred on [c], [rx] either side, [up] above and [down] below, each half as
 * full as its power says ([nUp], [nDown]: 2 is an ellipse, more is squarer). [frontOnly]: only
 * its lower edge, as a line.
 */
private fun superEllipse(c: Offset, rx: Float, up: Float, down: Float, nUp: Float, nDown: Float, frontOnly: Boolean = false): Path {
    val steps = 72
    val path = Path()
    val range = if (frontOnly) 0..steps / 2 else 0 until steps
    for (i in range) {
        val t = 2 * PI * i / steps
        val cos = cos(t)
        val sin = sin(t)
        val e = 2.0 / (if (sin > 0) nDown else nUp)
        val x = c.x + (rx * sign(cos) * abs(cos).pow(e)).toFloat()
        val y = c.y + ((if (sin > 0) down else up) * sign(sin) * abs(sin).pow(e)).toFloat()
        if (i == range.first) path.moveTo(x, y) else path.lineTo(x, y)
    }
    if (!frontOnly) path.close()
    return path
}

/** One of the lid's cups at [c]: a deep round hollow, its rim darkest, its far wall lit from above. */
private fun DrawScope.cup(c: Offset, rx: Float, ry: Float, face: Color, deep: Color) {
    val rect = Rect(c.x - rx, c.y - ry, c.x + rx, c.y + ry)
    drawOval(
        Brush.radialGradient(
            0f to lerp(face, Color.White, 0.05f),
            0.55f to lerp(face, deep, 0.55f),
            1f to deep,
            center = Offset(c.x + 0.05f * rx, c.y + 0.3f * ry),
            radius = 1.15f * rx,
        ),
        rect.topLeft,
        rect.size,
    )
    // The lit far wall, low in the cup, and a glint on its rim.
    drawArc(Color.White.copy(alpha = 0.12f), 25f, 130f, false, Offset(rect.left + 0.12f * rx, rect.top + 0.12f * ry), Size(1.76f * rx, 1.76f * ry), style = Stroke(0.12f * rx))
    drawArc(Color.White.copy(alpha = 0.22f), 215f, 70f, false, rect.topLeft, rect.size, style = Stroke(0.03f * rx))
}

/** Where a bud sits in the open case's hollow on [side] (-1 left, 1 right), and how big it is there. */
internal fun budInCase(cx: Float, foot: Float, w: Float, side: Float): Pair<Offset, Float> =
    Offset(cx + side * 0.235f * w, foot - OPEN_TRAY * w - 0.012f * w) to 0.145f * w
