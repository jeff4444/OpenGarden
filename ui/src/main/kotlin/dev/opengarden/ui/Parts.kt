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

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.Qr

/** A line of text in one of the design's styles. */
@Composable
fun Say(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = look.colors.text,
    align: TextAlign = TextAlign.Unspecified,
    lines: Int = Int.MAX_VALUE,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = style.copy(color = color, textAlign = align),
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** How much something darkens while it is pressed, and while a pointer is over it. */
private const val PRESSED_SHADE = 0.10f
private const val HOVERED_SHADE = 0.07f
/** A card that stands on the ground gets a line round it instead: darkened, it would sink into the ground. */
private const val HOVERED_OUTLINE = 0.22f

/**
 * Anything that can be pressed. It gives a little under the finger (and darkens a touch), which
 * is the whole of the design's press feedback; rows inside a card darken without moving. Under a
 * pointer (a Mac's, or a mouse on a phone) it says it can be pressed before it is: the pointer
 * turns into a hand, and it darkens a little less than for a press. A card standing on the
 * ground (a tile, a round button) gets a line round it instead, since darkened it would only
 * sink into the ground.
 */
@Composable
internal fun Pressable(
    onClick: () -> Unit,
    shape: Shape,
    color: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    gives: Boolean = true,
    says: String? = null,
    align: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val hovered by source.collectIsHoveredAsState()
    val scale by animateFloatAsState(if (pressed && gives) 0.97f else 1f, spring(dampingRatio = 0.7f, stiffness = 600f), label = "press")
    // A card of its own, as against a row inside one (those don't give).
    val standsAlone = gives && color == look.colors.card
    val shade by animateColorAsState(
        when {
            pressed -> look.colors.text.copy(alpha = PRESSED_SHADE)
            hovered && enabled && !standsAlone -> look.colors.text.copy(alpha = HOVERED_SHADE)
            else -> Color.Transparent
        },
        label = "shade",
    )
    val outline by animateColorAsState(if (hovered && enabled && standsAlone) look.colors.text.copy(alpha = HOVERED_OUTLINE) else Color.Transparent, label = "outline")
    Box(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (enabled) 1f else 0.4f }
            .clip(shape)
            .background(color)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .background(shade)
            .border(1.5.dp, outline, shape)
            .then(if (says != null) Modifier.semantics { contentDescription = says } else Modifier),
        contentAlignment = align,
        content = content,
    )
}

/** The one main action on a screen. */
@Composable
fun MainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    Pressable(onClick, RoundedCornerShape(28.dp), look.colors.accent, modifier.fillMaxWidth().height(56.dp), enabled) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (icon != null) Icon(icon, look.colors.onAccent, 18.dp)
            Say(text, look.type.button, color = look.colors.onAccent)
        }
    }
}

/** The other choice beside a main action. */
@Composable
fun PlainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = look.colors.text) {
    Pressable(onClick, RoundedCornerShape(28.dp), look.colors.card, modifier.fillMaxWidth().height(56.dp)) {
        Say(text, look.type.button, color = color)
    }
}

/** A way out that shouldn't compete with the main action. */
@Composable
fun LinkButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Pressable(onClick, RoundedCornerShape(26.dp), Color.Transparent, modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Say(text, look.type.bodyStrong, Modifier.padding(horizontal = 4.dp, vertical = 8.dp), color = look.colors.accent, align = TextAlign.Center)
    }
}

/** A small action inside a row. [strong] for the next thing to do, quiet for the rest. */
@Composable
fun PillButton(text: String, onClick: () -> Unit, strong: Boolean, modifier: Modifier = Modifier) {
    Pressable(onClick, RoundedCornerShape(22.dp), if (strong) look.colors.accent else look.colors.well, modifier.height(44.dp)) {
        Say(text, look.type.noteStrong, Modifier.padding(horizontal = 20.dp), color = if (strong) look.colors.onAccent else look.colors.text)
    }
}

/** A round button that sits on the ground: back, close, settings. */
@Composable
fun RoundButton(icon: ImageVector, says: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Pressable(onClick, CircleShape, look.colors.card, modifier.size(44.dp), says = says) {
        Icon(icon, look.colors.text, 20.dp)
    }
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card), content = content)
}

@Composable
fun Hairline(inset: Dp) {
    Box(Modifier.padding(start = inset).fillMaxWidth().height(1.dp).background(look.colors.hairline))
}

/** A titled group of rows on the ground. */
@Composable
fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Say(title, look.type.label, Modifier.padding(start = 8.dp).semantics { heading() }, color = look.colors.quiet)
        Card(content = content)
    }
}

/** A device as a row: its picture, its name, what it is doing (in the accent) and a quiet line. */
data class DeviceLine(
    val id: String,
    val picture: PictureOf,
    val name: String,
    /** Said in the accent colour: where it is, or that it is nearby. */
    val live: String? = null,
    /** Said quietly: battery, "This phone", when it was last here. */
    val detail: String? = null,
)

@Composable
fun DeviceRow(line: DeviceLine, onClick: () -> Unit) {
    val tall = line.live != null && line.detail != null
    Pressable(onClick, RoundedCornerShape(0.dp), look.colors.card, Modifier.fillMaxWidth().heightIn(min = if (tall) 76.dp else 68.dp), gives = false, align = Alignment.CenterStart) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                DevicePicture(line.picture, Modifier.size(56.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Say(line.name, look.type.rowTitle, lines = 1)
                if (line.live != null) Say(line.live, look.type.smallStrong, color = look.colors.accent, lines = 1)
                if (line.detail != null) Say(line.detail, look.type.small, color = look.colors.quiet, lines = 1)
            }
            Icon(Icons.Forward, look.colors.faint, 18.dp)
        }
    }
}

/** Where a step sits in a guided path, such as 1 of 3. */
data class Step(val number: Int, val of: Int)

/** The top of a step: the way back, and how far along this is. */
@Composable
fun StepBar(step: Step?, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (onBack != null) RoundButton(Icons.Back, "Back", onBack) else Spacer(Modifier.width(44.dp))
        if (step != null && step.of > 1) {
            Row(
                Modifier.weight(1f).semantics { contentDescription = "Step ${step.number} of ${step.of}" },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (i in 1..step.of) {
                    Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(if (i <= step.number) look.colors.accent else look.colors.track))
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        Spacer(Modifier.width(44.dp))
    }
}

/** Good news, said once: a step that worked. */
@Composable
fun Banner(title: String, detail: String?, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.tint).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(look.colors.accent), contentAlignment = Alignment.Center) {
            Icon(Icons.Check, look.colors.onAccent, 18.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Say(title, look.type.bodyStrong, color = look.colors.onTint)
            if (detail != null) Say(detail, look.type.small, color = look.colors.onTint)
        }
    }
}

/** Something the person should know, with an icon, said quietly inside a card. */
@Composable
fun Note(icon: ImageVector, text: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, look.colors.quiet, 22.dp)
        Say(text, look.type.small, Modifier.weight(1f), color = look.colors.quiet)
    }
}

/** A switch. [says] names what it turns on and off, for people who can't see it. */
@Composable
fun Toggle(on: Boolean, says: String, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val track by animateColorAsState(if (on) look.colors.accent else look.colors.track, label = "track")
    val shade by animateColorAsState(if (hovered) look.colors.text.copy(alpha = HOVERED_SHADE * 2) else Color.Transparent, label = "shade")
    val knob by animateFloatAsState(if (on) 1f else 0f, spring(dampingRatio = 0.8f, stiffness = 500f), label = "knob")
    Box(
        modifier
            .size(width = 52.dp, height = 32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(track)
            .clickable(interactionSource = source, indication = null, role = Role.Switch) { onChange(!on) }
            .pointerHoverIcon(PointerIcon.Hand)
            .background(shade)
            .semantics { contentDescription = says }
            .padding(4.dp),
    ) {
        Box(Modifier.graphicsLayer { translationX = knob * 20.dp.toPx() }.size(24.dp).clip(CircleShape).background(Color.White))
    }
}

/** A fact about a device, in a small lozenge. */
@Composable
fun Chip(text: String) {
    Say(text, look.type.small, Modifier.clip(RoundedCornerShape(10.dp)).background(look.colors.well).padding(horizontal = 10.dp, vertical = 6.dp), color = look.colors.quiet)
}

/**
 * A pairing code. Always dark on white whatever the theme, so any camera reads it, with
 * OpenGarden's mark in the middle (the code is made with room to lose that much).
 */
@Composable
fun QrPicture(qr: Qr, modifier: Modifier = Modifier, box: Dp = 208.dp, code: Dp = 176.dp) {
    val accent = look.colors.accent
    val onAccent = look.colors.onAccent
    val white = Color.White
    val dark = Color(0xFF111113)
    val markPainter = rememberVectorPainter(Icons.Mark)
    Box(
        modifier.size(box).clip(RoundedCornerShape(box * 0.09f)).background(white).border(1.dp, Color(0xFFE4E4EA), RoundedCornerShape(box * 0.09f)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(code).semantics { contentDescription = "Pairing code" }) {
            val module = size.width / qr.size
            for (y in 0 until qr.size) for (x in 0 until qr.size) {
                // A hair over the module's size, so neighbours meet without a seam.
                if (qr[x, y]) drawRect(dark, Offset(x * module, y * module), Size(module + 0.5f, module + 0.5f))
            }
            val mark = module * Qr.markModules(qr.size)
            val corner = (size.width - mark) / 2
            drawRoundRect(white, Offset(corner, corner), Size(mark, mark), CornerRadius(mark * 0.22f))
            val inset = module * 0.9f
            val badge = mark - 2 * inset
            drawRoundRect(accent, Offset(corner + inset, corner + inset), Size(badge, badge), CornerRadius(mark * 0.18f))
            val glyph = badge * 0.8f
            val glyphOffset = (size.width - glyph) / 2
            translate(glyphOffset, glyphOffset) {
                with(markPainter) {
                    draw(Size(glyph, glyph), colorFilter = ColorFilter.tint(onAccent))
                }
            }
        }
    }
}
