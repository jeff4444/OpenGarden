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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The moving picture on the earbuds' case card, drawn from the earbuds' own still pictures: the
 * case settles in on a soft spring, the buds rise out from behind it and come to rest beside it,
 * and then the buds float gently while a glow behind them breathes, in a loop with no seam. It is
 * OpenGarden's own, so the phone app carries no animation from Apple.
 *
 * Only numbers live here, so the timing can be tested on its own; [CaseScene] turns them into a
 * picture.
 */
object CaseMotion {
    /**
     * Where the buds and the case stand, as parts of the scene's width. The card puts each
     * battery under its object, so it reads these too.
     */
    const val BUDS_AT = 0.28f
    const val CASE_AT = 0.71f

    /** The scene's width to its height: about the card's old picture, a little taller for the float. */
    const val ASPECT = 2.8f

    /** The case waits this long, so the card has nearly finished sliding up before it moves. */
    const val CASE_FROM_MS = 150L

    /** The buds follow once the case has mostly arrived. */
    const val BUDS_FROM_MS = 420L

    /** By now both springs have settled (to a few hundredths of a pixel) and the loop takes over. */
    const val LOOP_FROM_MS = 1900L

    /** One breath of the loop: slow enough to read as calm, not as something to look at. */
    const val PERIOD_MS = 4400L

    /** The glow's level at rest; it breathes up to full and back. */
    const val GLOW_REST = 0.7f

    /** How the scene stands when nothing moves: what the entrance comes to and the loop starts from. */
    val REST = CasePose(caseIn = 1f, caseAlpha = 1f, budsIn = 1f, budsAlpha = 1f, float = 0f, glow = GLOW_REST)

    /** The scene [ms] milliseconds after it first appeared. */
    fun pose(ms: Long): CasePose {
        val t = ms.coerceAtLeast(0L)
        if (t >= LOOP_FROM_MS) {
            val phase = ((t - LOOP_FROM_MS) % PERIOD_MS).toFloat() / PERIOD_MS
            // A raised cosine: 0 with no speed at the start of each breath, so the loop joins the
            // still entrance, and itself, without a jolt.
            val lift = (1f - cos(2f * PI.toFloat() * phase)) / 2f
            return REST.copy(float = lift, glow = GLOW_REST + (1f - GLOW_REST) * lift)
        }
        val caseT = (t - CASE_FROM_MS) / 1000f
        val budsT = (t - BUDS_FROM_MS) / 1000f
        return CasePose(
            // Soft: a little overshoot, then it settles.
            caseIn = spring(caseT, damping = 0.6f, stiffness = 150f),
            caseAlpha = smoothstep(caseT / 0.22f),
            // Softer still, so the buds glide rather than snap into place.
            budsIn = spring(budsT, damping = 0.72f, stiffness = 95f),
            budsAlpha = smoothstep(budsT / 0.18f),
            float = 0f,
            glow = GLOW_REST * smoothstep(caseT / 1.1f),
        )
    }

    /**
     * A spring from 0 to 1 at [seconds], released from rest: the same physics as Compose's own
     * spring (mass 1), worked out directly so any moment can be drawn without playing up to it.
     */
    private fun spring(seconds: Float, damping: Float, stiffness: Float): Float {
        if (seconds <= 0f) return 0f
        val omega = sqrt(stiffness)
        val decay = damping * omega
        val ringing = omega * sqrt(1f - damping * damping)
        return 1f - exp(-decay * seconds) * (cos(ringing * seconds) + decay / ringing * sin(ringing * seconds))
    }

    private fun smoothstep(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }
}

/**
 * One moment of the case card's animation. [caseIn] and [budsIn] run from 0 (not yet arrived) to
 * 1 (at rest), passing a little beyond on the way; [float] is how far the buds are lifted in the
 * loop (0 to 1); [glow] is how bright the glow behind them is (0 to 1).
 */
data class CasePose(
    val caseIn: Float,
    val caseAlpha: Float,
    val budsIn: Float,
    val budsAlpha: Float,
    val float: Float,
    val glow: Float,
)

/**
 * The case card's animation, playing. [buds] stands at the left and [case] at the right, as
 * [CaseMotion] places them; with no case (AirPods Max) the one picture stands in the middle.
 * [glow] and [shadow] are the colours at their strongest, so the card can pick ones that show on
 * its background. When [still] (the system's "remove animations"), it draws the scene at rest and
 * never asks for a frame.
 */
@Composable
fun CaseAnimation(
    buds: Painter,
    case: Painter?,
    glow: Color,
    shadow: Color,
    still: Boolean,
    modifier: Modifier = Modifier,
) {
    var ms by remember { mutableLongStateOf(0L) }
    if (!still) {
        LaunchedEffect(Unit) {
            val start = withFrameNanos { it }
            var drawn = Long.MIN_VALUE / 2
            while (true) {
                withFrameNanos { now ->
                    val t = (now - start) / 1_000_000L
                    // At most about 60 frames a second: the motion is slow, and a 120 Hz screen
                    // would otherwise draw it twice as often for nothing. Only the drawing reads
                    // the time, so a new frame redraws the scene without composing anything.
                    if (t - drawn >= 15L) {
                        ms = t
                        drawn = t
                    }
                }
            }
        }
    }
    CaseScene(buds, case, glow, shadow, modifier) { if (still) CaseMotion.REST else CaseMotion.pose(ms) }
}

/** The case card's animation at the moment [pose] gives, read as it draws. */
@Composable
fun CaseScene(
    buds: Painter,
    case: Painter?,
    glow: Color,
    shadow: Color,
    modifier: Modifier = Modifier,
    pose: () -> CasePose,
) {
    Canvas(modifier.sceneSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val p = pose()
        // Heights are measured on a stage of the scene's own shape, centred: in a box taller than
        // that the pictures stay in the middle rather than sinking to its bottom.
        val stage = min(size.height, size.width / CaseMotion.ASPECT)
        val top = (size.height - stage) / 2f
        if (case == null) drawAlone(p, buds, glow, shadow, top, stage) else drawPair(p, buds, case, glow, shadow, top, stage)
    }
}

/**
 * All the width it is given, and as tall as [CaseMotion.ASPECT] asks but never taller than it may
 * be: a short card the size settings allow then gets a shorter scene, with smaller pictures still
 * standing at their places across the width (over their batteries), instead of a scene that spills
 * over the card's title and batteries.
 */
private fun Modifier.sceneSize() = layout { measurable, constraints ->
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
    val wanted = (width / CaseMotion.ASPECT).roundToInt()
    val height = if (constraints.hasBoundedHeight) wanted.coerceAtMost(constraints.maxHeight) else wanted
    val placeable = measurable.measure(Constraints.fixed(width, height.coerceAtLeast(constraints.minHeight)))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** The buds beside their case. */
private fun DrawScope.drawPair(p: CasePose, buds: Painter, case: Painter, glow: Color, shadow: Color, top: Float, h: Float) {
    val w = size.width
    // Both stand on one floor, which keeps them looking set down rather than pasted on.
    val floor = top + h * 0.86f
    val caseSize = fit(case.intrinsicSize, w * 0.40f, h * 0.70f)
    val budsSize = fit(buds.intrinsicSize, w * 0.37f, h * 0.58f)
    val caseX = w * CaseMotion.CASE_AT
    val budsRestX = w * CaseMotion.BUDS_AT

    // The buds start smaller and hidden inside the case's outline (they're drawn before it), rise
    // out of it in an arc to their place, as if lifted out, and set down; then they float.
    val budsX = caseX + (budsRestX - caseX) * p.budsIn
    val budsArc = sin(PI.toFloat() * p.budsIn.coerceIn(0f, 1f))
    // How high off the floor the buds are, as a part of the scene's height.
    val budsHeight = (0.06f * (1f - p.budsIn) + 0.10f * budsArc + 0.045f * p.float).coerceAtLeast(0f)
    val budsScale = 0.72f + 0.28f * p.budsIn
    val budsBase = Offset(budsX, floor - h * budsHeight)
    val caseScale = 0.84f + 0.16f * p.caseIn
    val caseBase = Offset(caseX, floor + h * 0.08f * (1f - p.caseIn))

    // A glow behind each, which follows it in and swells a little as the buds lift.
    val swell = 1f + 0.06f * p.float
    drawGlow(
        centre = caseBase - Offset(0f, caseSize.height * caseScale / 2f),
        radiusX = caseSize.width * caseScale * swell,
        radiusY = caseSize.height * caseScale * 1.05f * swell,
        colour = glow,
        strength = p.glow * p.caseAlpha,
    )
    drawGlow(
        centre = budsBase - Offset(0f, budsSize.height * budsScale / 2f),
        radiusX = budsSize.width * budsScale * 0.95f * swell,
        radiusY = budsSize.height * budsScale * 1.1f * swell,
        colour = glow,
        strength = p.glow * p.budsAlpha * 0.8f,
    )
    // A shadow under each, fainter and smaller as the buds rise off the floor.
    drawShadow(Offset(budsX, floor), budsSize.width * 0.82f * (1f - budsHeight * 1.6f), h * 0.075f, shadow, p.budsAlpha * (1f - budsHeight * 4f))
    drawShadow(Offset(caseX, floor), caseSize.width * 0.86f, h * 0.085f, shadow, p.caseAlpha)

    drawPicture(buds, budsSize, budsBase, budsScale, p.budsAlpha)
    drawPicture(case, caseSize, caseBase, caseScale, p.caseAlpha)
}

/** One picture alone (AirPods Max): it settles in as the case does and floats as the buds do. */
private fun DrawScope.drawAlone(p: CasePose, picture: Painter, glow: Color, shadow: Color, top: Float, h: Float) {
    val w = size.width
    val floor = top + h * 0.88f
    val pictureSize = fit(picture.intrinsicSize, w * 0.50f, h * 0.76f)
    val scale = 0.84f + 0.16f * p.caseIn
    val base = Offset(w * 0.5f, floor + h * 0.08f * (1f - p.caseIn) - h * 0.035f * p.float)
    val swell = 1f + 0.06f * p.float
    drawGlow(
        centre = base - Offset(0f, pictureSize.height * scale / 2f),
        radiusX = pictureSize.width * scale * swell,
        radiusY = pictureSize.height * scale * 1.05f * swell,
        colour = glow,
        strength = p.glow * p.caseAlpha,
    )
    drawShadow(Offset(w * 0.5f, floor), pictureSize.width * 0.7f * (1f - p.float * 0.06f), h * 0.075f, shadow, p.caseAlpha * (1f - p.float * 0.15f))
    drawPicture(picture, pictureSize, base, scale, p.caseAlpha)
}

/** [size] scaled to fit [maxWidth] by [maxHeight], keeping its shape; a square when it has none. */
private fun fit(size: Size, maxWidth: Float, maxHeight: Float): Size {
    val ratio = if (size.isSpecified && size.width.isFinite() && size.height.isFinite() && size.width > 0f && size.height > 0f) size.width / size.height else 1f
    val width = min(maxWidth, maxHeight * ratio)
    return Size(width, width / ratio)
}

/** [picture] at [size], its bottom centre at [base], grown or shrunk by [scale] about that point. */
private fun DrawScope.drawPicture(picture: Painter, size: Size, base: Offset, scale: Float, alpha: Float) {
    if (alpha <= 0f) return
    scale(scale, pivot = base) {
        translate(base.x - size.width / 2f, base.y - size.height) {
            with(picture) { draw(size, alpha = alpha.coerceIn(0f, 1f)) }
        }
    }
}

/** A soft oval of light fading out from [centre], with no edge to it. */
private fun DrawScope.drawGlow(centre: Offset, radiusX: Float, radiusY: Float, colour: Color, strength: Float) {
    if (strength <= 0f || radiusY <= 0f) return
    val core = colour.copy(alpha = colour.alpha * strength.coerceIn(0f, 1f))
    // A circle stretched sideways into an oval; the falloff eases out so no ring shows.
    scale(scaleX = radiusX / radiusY, scaleY = 1f, pivot = centre) {
        drawCircle(
            brush = Brush.radialGradient(
                0f to core,
                0.35f to core.copy(alpha = core.alpha * 0.62f),
                0.7f to core.copy(alpha = core.alpha * 0.18f),
                1f to core.copy(alpha = 0f),
                center = centre,
                radius = radiusY,
            ),
            radius = radiusY,
            center = centre,
        )
    }
}

/** A soft shadow on the floor at [centre], [width] across and [height] deep. */
private fun DrawScope.drawShadow(centre: Offset, width: Float, height: Float, colour: Color, strength: Float) {
    if (strength <= 0f || width <= 0f || height <= 0f) return
    val core = colour.copy(alpha = colour.alpha * strength.coerceIn(0f, 1f))
    val radius = height / 2f
    scale(scaleX = width / height, scaleY = 1f, pivot = centre) {
        drawCircle(
            brush = Brush.radialGradient(
                0f to core,
                0.5f to core.copy(alpha = core.alpha * 0.45f),
                1f to core.copy(alpha = 0f),
                center = centre,
                radius = radius,
            ),
            radius = radius,
            center = centre,
        )
    }
}
