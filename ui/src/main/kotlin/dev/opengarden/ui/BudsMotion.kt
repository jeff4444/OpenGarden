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

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/*
 * The Pixel Buds animations: the buds coming out of their case (the case card), a head nodding or
 * shaking (head gestures) and a bud twisted into an ear (the seal check). Each is a drawing of a
 * moment [t] (0 to 1 through one loop), so a picture of any moment can be drawn off screen, and a
 * composable that plays it round and round.
 */

/** How the card's animation is laid out, for the batteries under it: the buds end up at 28% across, the case stands at 71%. */
const val TAKING_OUT_ASPECT = 16f / 9f

/** The buds lifting out of their open case and settling beside it, over and over. */
@Composable
fun BudsTakingOut(colour: BudsColour, colors: Palette, modifier: Modifier = Modifier) {
    val t = loop(6400)
    Canvas(modifier.aspectRatio(TAKING_OUT_ASPECT)) { budsTakingOut(t, colour, colors) }
}

/** A head nodding ([nod]) or shaking, with the buds in its ears. */
@Composable
fun HeadGesture(nod: Boolean, colour: BudsColour, colors: Palette, modifier: Modifier = Modifier) {
    val t = loop(2600)
    Canvas(modifier.aspectRatio(412f / 300f)) { headGesture(t, nod, colour, colors) }
}

/** A bud going into an ear and being twisted until it seals, the seal check listening after. */
@Composable
fun BudsFitting(colour: BudsColour, colors: Palette, modifier: Modifier = Modifier) {
    val t = loop(5200)
    Canvas(modifier.aspectRatio(16f / 9f)) { budsFitting(t, colour, colors) }
}

/** 0 to 1 over [millis], again and again. */
@Composable
private fun loop(millis: Int): Float {
    val t by rememberInfiniteTransition(label = "buds").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(millis, easing = LinearEasing)),
        label = "loop",
    )
    return t
}

/** How far through [from]..[to] [t] is, held at 0 before and 1 after. */
private fun span(t: Float, from: Float, to: Float) = ((t - from) / (to - from)).coerceIn(0f, 1f)

/** Gentle at both ends. */
private fun ease(x: Float) = x * x * (3 - 2 * x)

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun mix(a: Offset, b: Offset, t: Float) = Offset(mix(a.x, b.x, t), mix(a.y, b.y, t))

/**
 * The buds taking themselves out of the case, at [t]: they sit in it, lift out one after the
 * other, arc over to the left and settle side by side, float there a while, and are back in the
 * case as the loop begins again.
 */
fun DrawScope.budsTakingOut(t: Float, colour: BudsColour, colors: Palette) {
    val box = fitted(TAKING_OUT_ASPECT)
    val w = box.width
    val h = box.height
    val dark = colors.isDark
    // The case, standing at 71% across with its foot a little above the bottom.
    val caseW = 0.31f * w
    val cx = box.left + 0.71f * w
    val foot = box.top + 0.88f * h
    // Where the buds end up: the pair as it is drawn on its own, about 28% across.
    val r = 0.092f * w
    val restMid = Offset(box.left + 0.28f * w + 0.06f * r, box.top + 0.52f * h)
    val rest = listOf(Offset(restMid.x - 0.8f * r, restMid.y - 0.3f * r) to 0.88f * r, Offset(restMid.x + 0.76f * r, restMid.y + 0.18f * r) to r)
    val inCase = listOf(budInCase(cx, foot, caseW, -1f), budInCase(cx, foot, caseW, 1f))

    // Out of the case, one after the other; a slow bob while they wait; back as the loop closes.
    val out = listOf(span(t, 0.1f, 0.42f), span(t, 0.16f, 0.48f))
    val bob = sin(2 * PI.toFloat() * span(t, 0.48f, 0.88f)) * 0.012f * h
    val leaving = 1f - span(t, 0.86f, 0.96f)
    val returning = span(t, 0.9f, 1f)

    // Drawn back to front: the left bud first, as it is behind in the pair.
    fun budAt(i: Int, u: Float) {
        val e = ease(u)
        val (end, endR) = rest[i]
        val (start, startR) = inCase[i]
        val at = mix(start, end.copy(y = end.y + bob * e), e)
        // Up and over: highest a little past halfway.
        val lift = sin(PI.toFloat() * min(1f, u * 1.15f)) * 0.16f * h
        bud(
            colour, dark,
            Offset(at.x, at.y - lift),
            mix(startR, endR, e),
            side = if (i == 0) -1f else 1f,
            shadow = span(u, 0.7f, 1f),
            lying = mix(0.4f, 1f, ease(span(u, 0f, 0.6f))),
            tip = span(u, 0.08f, 0.45f),
        )
    }
    openCase(colour, dark, cx, foot, caseW) {
        for (i in 0..1) {
            if (out[i] > 0f) {
                faded(leaving) { budAt(i, out[i]) }
                // On its way back: already sitting in the case, appearing as the one outside fades.
                if (t > 0.9f) faded(returning) { budAt(i, 0f) }
            } else {
                budAt(i, 0f)
            }
        }
    }
}

/**
 * A head, from the front, nodding ([nod]) or shaking at [t], a bud in each ear. The head turns as
 * a ball would, so its face and ears move round it; twice through the motion, then still.
 */
fun DrawScope.headGesture(t: Float, nod: Boolean, colour: BudsColour, colors: Palette) {
    val box = fitted(412f / 300f)
    val dark = colors.isDark
    val skin = if (dark) lerp(colors.track, colors.faint, 0.35f) else lerp(colors.track, colors.card, 0.25f)
    val skinShade = lerp(skin, Color.Black, if (dark) 0.35f else 0.16f)
    val feature = if (dark) colors.ink else colors.quiet

    // Twice through the motion, easing in and out of it, then a rest.
    val move = span(t, 0.08f, 0.78f)
    val swing = sin(2 * PI.toFloat() * 2 * move) * ease(min(1f, min(move, 1f - move) * 6f))
    val pitch = if (nod) 0.34f * swing else 0f
    val yaw = if (nod) 0f else 0.6f * swing

    val R = 0.23f * box.height
    val tall = 1.14f
    val c = Offset(box.center.x, box.top + 0.47f * box.height + 0.1f * R * (pitch / 0.34f))

    // Where a point of the head (x right, y up, z towards us, on a unit ball) is after turning.
    fun place(x: Float, y: Float, z: Float): Triple<Offset, Float, Float> {
        val y1 = y * cos(pitch) - z * sin(pitch)
        val z1 = y * sin(pitch) + z * cos(pitch)
        val x2 = x * cos(yaw) + z1 * sin(yaw)
        val z2 = -x * sin(yaw) + z1 * cos(yaw)
        return Triple(Offset(c.x + R * x2, c.y - R * tall * y1), z2, x2)
    }

    // Shoulders and neck, which don't move.
    val shoulders = Path().apply {
        val bottom = box.bottom
        moveTo(box.center.x - 1.9f * R, bottom)
        cubicTo(box.center.x - 1.85f * R, bottom - 0.75f * R, box.center.x - 1.2f * R, bottom - 0.95f * R, box.center.x - 0.42f * R, bottom - 1.0f * R)
        lineTo(box.center.x + 0.42f * R, bottom - 1.0f * R)
        cubicTo(box.center.x + 1.2f * R, bottom - 0.95f * R, box.center.x + 1.85f * R, bottom - 0.75f * R, box.center.x + 1.9f * R, bottom)
        close()
    }
    drawPath(shoulders, Brush.verticalGradient(listOf(skin, skinShade), startY = box.bottom - R, endY = box.bottom))
    val neckTop = box.top + 0.47f * box.height + 0.6f * R
    drawRoundRect(
        Brush.horizontalGradient(listOf(skinShade, skin, skinShade), startX = box.center.x - 0.42f * R, endX = box.center.x + 0.42f * R),
        topLeft = Offset(box.center.x - 0.4f * R, neckTop),
        size = Size(0.8f * R, box.bottom - 0.9f * R - neckTop),
    )

    // The buds sit in the ears, on the sides of the ball; one turned away is drawn behind the head.
    val ears = listOf(-1f, 1f).map { s -> s to place(s * 0.97f, -0.04f, 0f) }
    fun ear(s: Float, at: Offset, z: Float) {
        // The bud's face is seen fullest when its ear turns towards us, narrower as it turns away.
        val open = (0.62f + 0.38f * z).coerceIn(0.4f, 1f)
        scale(open, 1f, at) {
            bud(colour, dark, Offset(at.x + s * 0.12f * R, at.y), 0.3f * R, side = -s, shadow = 0f, tip = 0.6f)
        }
    }
    for ((s, p) in ears) if (p.second < -0.05f) ear(s, p.first, p.second)

    // The head: rounder above than at the chin, lit from the upper left, with a soft shadow under the chin.
    softOval(Offset(c.x, c.y + R * tall * 0.95f), 0.6f * R, 0.14f * R, Color.Black.copy(alpha = if (dark) 0.35f else 0.12f))
    val head = Path().apply {
        val top = c.y - R * tall
        val chin = c.y + R * tall
        moveTo(c.x, top)
        cubicTo(c.x + 0.56f * R, top, c.x + R, c.y - 0.62f * R, c.x + R, c.y - 0.05f * R)
        cubicTo(c.x + R, c.y + 0.62f * R, c.x + 0.5f * R, chin, c.x, chin)
        cubicTo(c.x - 0.5f * R, chin, c.x - R, c.y + 0.62f * R, c.x - R, c.y - 0.05f * R)
        cubicTo(c.x - R, c.y - 0.62f * R, c.x - 0.56f * R, top, c.x, top)
        close()
    }
    drawPath(
        head,
        Brush.radialGradient(
            0f to lerp(skin, Color.White, if (dark) 0.12f else 0.45f),
            0.55f to skin,
            1f to skinShade,
            center = Offset(c.x - 0.35f * R, c.y - 0.45f * R),
            radius = 1.6f * R,
        ),
    )

    // The face, drawn where it is on the ball: eyes, and a small smile.
    for (s in listOf(-1f, 1f)) {
        val lon = s * 0.36f
        val lat = 0.12f
        val (at, z) = place(cos(lat) * sin(lon), sin(lat), cos(lat) * cos(lon))
        if (z > 0.05f) {
            val squeeze = cos(yaw + lon).coerceIn(0.2f, 1f)
            drawOval(
                feature.copy(alpha = min(1f, z * 2.2f)),
                topLeft = Offset(at.x - 0.065f * R * squeeze, at.y - 0.09f * R * cos(pitch)),
                size = Size(0.13f * R * squeeze, 0.18f * R * cos(pitch)),
            )
        }
    }
    val smile = Path()
    var started = false
    for (k in 0..12) {
        val lon = -0.26f + 0.52f * k / 12f
        val lat = -0.36f - 0.07f * cos(PI.toFloat() * (k / 12f - 0.5f))
        val (at, z) = place(cos(lat) * sin(lon), sin(lat), cos(lat) * cos(lon))
        if (z <= 0.05f) continue
        if (!started) smile.moveTo(at.x, at.y).also { started = true } else smile.lineTo(at.x, at.y)
    }
    if (started) drawPath(smile, feature.copy(alpha = 0.8f), style = Stroke(0.055f * R, cap = StrokeCap.Round))

    for ((s, p) in ears) if (p.second >= -0.05f) ear(s, p.first, p.second)

    // Which way it moves, faintly: a double arrow beside the head for a nod, over it for a shake.
    val arrow = colors.faint.copy(alpha = 0.6f)
    val stroke = Stroke(0.05f * R, cap = StrokeCap.Round)
    if (nod) {
        val ring = Rect(c.x + 0.75f * R, c.y - 0.75f * R, c.x + 1.55f * R, c.y + 0.75f * R)
        doubleArrow(ring, -38f, 76f, arrow, stroke)
    } else {
        val ring = Rect(c.x - 0.85f * R, c.y - R * tall - 0.3f * R, c.x + 0.85f * R, c.y - R * tall + 0.5f * R)
        doubleArrow(ring, 222f, 96f, arrow, stroke)
    }
}

/** An arc along the oval [ring] from [start] for [sweep] degrees, with an arrowhead at each end. */
private fun DrawScope.doubleArrow(ring: Rect, start: Float, sweep: Float, color: Color, stroke: Stroke) {
    drawArc(color, start, sweep, false, ring.topLeft, ring.size, style = stroke)
    val head = 0.22f * min(ring.width, ring.height)
    for ((angle, way) in listOf(start to -1f, start + sweep to 1f)) {
        val a = angle * PI.toFloat() / 180f
        val tip = Offset(ring.center.x + ring.width / 2 * cos(a), ring.center.y + ring.height / 2 * sin(a))
        // The arc's direction at its end, and the two barbs back from it.
        val along = Offset(-ring.width / 2 * sin(a) * way, ring.height / 2 * cos(a) * way)
        val len = kotlin.math.sqrt(along.x * along.x + along.y * along.y)
        val d = Offset(along.x / len, along.y / len)
        val n = Offset(-d.y, d.x)
        val barb = Path().apply {
            moveTo(tip.x - d.x * head + n.x * head * 0.6f, tip.y - d.y * head + n.y * head * 0.6f)
            lineTo(tip.x, tip.y)
            lineTo(tip.x - d.x * head - n.x * head * 0.6f, tip.y - d.y * head - n.y * head * 0.6f)
        }
        drawPath(barb, color, style = stroke)
    }
}

/**
 * Fitting a bud, at [t]: it comes in towards an ear, settles into the bowl at a slant, is twisted
 * upright until it seals, and the seal check listens (rings going out from it). Then again.
 */
fun DrawScope.budsFitting(t: Float, colour: BudsColour, colors: Palette) {
    val box = fitted(16f / 9f)
    val dark = colors.isDark
    val h = box.height
    val skin = if (dark) lerp(colors.track, colors.faint, 0.35f) else lerp(colors.track, colors.card, 0.25f)
    val skinShade = lerp(skin, Color.Black, if (dark) 0.35f else 0.16f)
    val deep = lerp(skin, Color.Black, if (dark) 0.55f else 0.3f)

    // The ear, from the side: an upright shell with its rim folded over, the bowl in its lower front.
    val ear = Offset(box.center.x - 0.02f * h, box.center.y)
    rotate(10f, ear) {
        softOval(Offset(ear.x + 0.04f * h, ear.y + 0.42f * h), 0.26f * h, 0.05f * h, Color.Black.copy(alpha = if (dark) 0.3f else 0.1f))
        val outer = Path().apply {
            moveTo(ear.x - 0.1f * h, ear.y - 0.38f * h)
            cubicTo(ear.x + 0.12f * h, ear.y - 0.48f * h, ear.x + 0.34f * h, ear.y - 0.3f * h, ear.x + 0.3f * h, ear.y - 0.02f * h)
            cubicTo(ear.x + 0.27f * h, ear.y + 0.18f * h, ear.x + 0.12f * h, ear.y + 0.22f * h, ear.x + 0.1f * h, ear.y + 0.34f * h)
            cubicTo(ear.x + 0.08f * h, ear.y + 0.46f * h, ear.x - 0.08f * h, ear.y + 0.46f * h, ear.x - 0.1f * h, ear.y + 0.32f * h)
            cubicTo(ear.x - 0.16f * h, ear.y + 0.1f * h, ear.x - 0.24f * h, ear.y - 0.28f * h, ear.x - 0.1f * h, ear.y - 0.38f * h)
            close()
        }
        drawPath(
            outer,
            Brush.radialGradient(
                0f to lerp(skin, Color.White, if (dark) 0.1f else 0.4f),
                0.6f to skin,
                1f to skinShade,
                center = Offset(ear.x - 0.02f * h, ear.y - 0.2f * h),
                radius = 0.6f * h,
            ),
        )
        // The folded rim along the top and back.
        val rim = Path().apply {
            moveTo(ear.x - 0.08f * h, ear.y - 0.3f * h)
            cubicTo(ear.x + 0.1f * h, ear.y - 0.4f * h, ear.x + 0.26f * h, ear.y - 0.25f * h, ear.x + 0.23f * h, ear.y - 0.02f * h)
            cubicTo(ear.x + 0.21f * h, ear.y + 0.12f * h, ear.x + 0.1f * h, ear.y + 0.16f * h, ear.x + 0.06f * h, ear.y + 0.24f * h)
        }
        drawPath(rim, skinShade, style = Stroke(0.035f * h, cap = StrokeCap.Round))
        drawPath(rim, Color.White.copy(alpha = if (dark) 0.08f else 0.35f), style = Stroke(0.01f * h, cap = StrokeCap.Round))
    }
    // The bowl where the bud goes.
    val bowl = Offset(ear.x + 0.01f * h, ear.y + 0.04f * h)
    drawOval(
        Brush.radialGradient(0f to deep.copy(alpha = 0.55f), 0.5f to skinShade.copy(alpha = 0.5f), 1f to skin.copy(alpha = 0f), center = bowl, radius = 0.17f * h),
        topLeft = Offset(bowl.x - 0.17f * h, bowl.y - 0.15f * h),
        size = Size(0.34f * h, 0.3f * h),
    )

    // In, at a slant; twisted upright; the check listening; gone, and again.
    val arrive = ease(span(t, 0.04f, 0.3f))
    val twist = ease(span(t, 0.36f, 0.56f))
    val listen = span(t, 0.58f, 0.92f)
    val fade = 1f - span(t, 0.9f, 1f)
    val r = 0.13f * h
    val at = mix(Offset(bowl.x + 0.55f * h, bowl.y - 0.1f * h), bowl, arrive)
    val angle = mix(-38f, 0f, twist)

    // The seal check: rings going out from the bud, in the accent colour.
    if (listen > 0f) {
        for (k in 0..2) {
            val p = ((listen * 1.6f - k * 0.3f)).coerceIn(0f, 1f)
            if (p <= 0f || p >= 1f) continue
            drawCircle(colors.accent.copy(alpha = 0.5f * (1f - p) * fade), r * (1.15f + 1.2f * p), bowl, style = Stroke(0.012f * h))
        }
    }
    faded(fade * min(1f, arrive * 3f)) {
        rotate(angle, at) {
            bud(colour, dark, at, r * mix(1.35f, 1f, arrive), side = -1f, shadow = 0f, tip = 0.85f)
        }
    }
    // Which way to twist, while it's twisted: an arc round the bud with an arrowhead.
    val showTwist = span(t, 0.3f, 0.36f) * (1f - span(t, 0.56f, 0.62f))
    if (showTwist > 0f) {
        val arc = colors.faint.copy(alpha = 0.8f * showTwist)
        val ring = r * 1.45f
        drawArc(arc, -150f, 100f, false, Offset(bowl.x - ring, bowl.y - ring), Size(2 * ring, 2 * ring), style = Stroke(0.016f * h, cap = StrokeCap.Round))
        val end = (-50f) * PI.toFloat() / 180f
        val tip = Offset(bowl.x + ring * cos(end), bowl.y + ring * sin(end))
        val head = Path().apply {
            moveTo(tip.x + 0.035f * h * cos(end + 1.2f), tip.y + 0.035f * h * sin(end + 1.2f))
            lineTo(tip.x + 0.04f * h * cos(end + PI.toFloat() / 2), tip.y + 0.04f * h * sin(end + PI.toFloat() / 2))
            lineTo(tip.x - 0.035f * h * cos(end - 0.4f), tip.y - 0.035f * h * sin(end - 0.4f))
        }
        drawPath(head, arc, style = Stroke(0.016f * h, cap = StrokeCap.Round))
    }
}
