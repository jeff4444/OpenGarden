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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** OpenGarden's colours. See docs/DESIGN.md, "The agreed design". */
@Immutable
class Palette(
    /** Behind everything. */
    val ground: Color,
    /** Cards, and the round buttons that sit on the ground. */
    val card: Color,
    val text: Color,
    /** Second lines, section labels, hints. */
    val quiet: Color,
    /** Chevrons and other marks that shouldn't draw the eye. */
    val faint: Color,
    val hairline: Color,
    /** The one accent: what is live, and the main action on a screen. */
    val accent: Color,
    val onAccent: Color,
    /** Behind the accent, for banners and done marks, and the text that sits on it. */
    val tint: Color,
    val onTint: Color,
    /** A step not reached yet. */
    val track: Color,
    /** Chips and the quieter buttons inside a card. */
    val well: Color,
    val danger: Color,
    /** The camera's surround: dark in both modes. */
    val ink: Color,
    val onInk: Color,
    /**
     * The screen of a device in its picture, top and bottom. Flat and dark by day; after dark it
     * is lit a little from the top, or a phone with its screen off would vanish into its card.
     */
    val screenTop: Color,
    val screenBottom: Color,
    /**
     * The round faces of people and conversations that have no picture: a soft colour behind
     * their initials, and the initials' colour. Picked by name, so a person keeps theirs.
     */
    val faces: List<Pair<Color, Color>> = emptyList(),
) {
    companion object {
        val Light = Palette(
            ground = Color(0xFFF2F2F7),
            card = Color(0xFFFFFFFF),
            text = Color(0xFF111113),
            quiet = Color(0xFF5B5B66),
            faint = Color(0xFF8E8E99),
            hairline = Color(0xFFEDEDF2),
            accent = Color(0xFF1A7F45),
            onAccent = Color(0xFFFFFFFF),
            tint = Color(0xFFDCEFE3),
            onTint = Color(0xFF0F4D2A),
            track = Color(0xFFD5D5DD),
            well = Color(0xFFF2F2F7),
            danger = Color(0xFFB3261E),
            ink = Color(0xFF1C1C1E),
            onInk = Color(0xFFE4E4EA),
            screenTop = Color(0xFF1C1C1E),
            screenBottom = Color(0xFF1C1C1E),
            faces = listOf(
                Color(0xFFF3E3D3) to Color(0xFF6B3E14),
                Color(0xFFDCEBFB) to Color(0xFF0A3A75),
                Color(0xFFEDE3F5) to Color(0xFF4B2A6B),
                Color(0xFFDCEFE3) to Color(0xFF0F4D2A),
                Color(0xFFE9E9EE) to Color(0xFF3F3F48),
            ),
        )

        /** The same design after dark. Derived from the light one; not yet drawn and agreed. */
        val Dark = Palette(
            ground = Color(0xFF0B0B0D),
            card = Color(0xFF1C1C1F),
            text = Color(0xFFF4F4F6),
            quiet = Color(0xFFA3A3AE),
            faint = Color(0xFF74747F),
            hairline = Color(0xFF2B2B30),
            accent = Color(0xFF3DBA6F),
            onAccent = Color(0xFF06210F),
            tint = Color(0xFF14311F),
            onTint = Color(0xFFBFEBCF),
            track = Color(0xFF3A3A41),
            well = Color(0xFF2A2A2F),
            danger = Color(0xFFFF8A80),
            ink = Color(0xFF000000),
            onInk = Color(0xFFE4E4EA),
            screenTop = Color(0xFF464A56),
            screenBottom = Color(0xFF24262C),
            faces = listOf(
                Color(0xFF3A2C1F) to Color(0xFFF3D9BF),
                Color(0xFF16293F) to Color(0xFFBFD9F5),
                Color(0xFF2D2238) to Color(0xFFDCC8EE),
                Color(0xFF14311F) to Color(0xFFBFEBCF),
                Color(0xFF2A2A2F) to Color(0xFFD5D5DD),
            ),
        )
    }
}

/** OpenGarden's type: Inter, in the sizes the design uses. */
@Immutable
class Type(private val family: FontFamily) {
    private fun style(size: Int, line: Int, weight: FontWeight, tracking: Double = 0.0) = TextStyle(
        fontFamily = family,
        fontSize = size.sp,
        lineHeight = line.sp,
        fontWeight = weight,
        letterSpacing = (tracking / size).em,
    )

    /** The one line on the welcome screen. */
    val hero = style(36, 42, FontWeight.Bold, -0.8)
    /** A screen's title on the garden. */
    val title = style(32, 38, FontWeight.Bold, -0.6)
    /** A screen's title on a step or a sheet. */
    val heading = style(30, 36, FontWeight.Bold, -0.5)
    /** A device's name on its page. */
    val name = style(22, 28, FontWeight.Bold, -0.3)
    val lead = style(17, 25, FontWeight.Normal)
    val cardTitle = style(17, 24, FontWeight.SemiBold)
    val rowTitle = style(16, 22, FontWeight.SemiBold)
    val button = style(16, 22, FontWeight.SemiBold)
    val body = style(15, 22, FontWeight.Normal)
    val bodyStrong = style(15, 20, FontWeight.SemiBold)
    val point = style(15, 21, FontWeight.Medium)
    val note = style(14, 20, FontWeight.Normal)
    val noteStrong = style(14, 20, FontWeight.SemiBold)
    val small = style(13, 18, FontWeight.Normal)
    val smallStrong = style(13, 18, FontWeight.Medium)
    val label = style(13, 18, FontWeight.SemiBold)
    val brand = style(15, 20, FontWeight.SemiBold, -0.1)

    // The sizes a Mac window adds: a wider title, and the smaller text of a sidebar and tiles.
    val display = style(40, 46, FontWeight.Bold, -0.9)
    val step = style(16, 22, FontWeight.Normal)
    val item = style(14, 19, FontWeight.Medium)
    val itemStrong = style(14, 19, FontWeight.SemiBold)
    val tiny = style(12, 16, FontWeight.Normal)
    val tinyStrong = style(12, 16, FontWeight.Medium)
    val tinyLabel = style(12, 16, FontWeight.SemiBold)

    // The sizes a device's page adds.
    /** A tab's title, and the big numbers on an overview. */
    val pageTitle = style(28, 34, FontWeight.Bold, -0.5)
    /** A device's name in its side panel. */
    val sideName = style(19, 24, FontWeight.Bold, -0.2)
    /** The heading of a card that is the whole of a tab (pairing RCS). */
    val cardHeading = style(24, 30, FontWeight.Bold, -0.4)
    /** The heading of what a tab needs before it can show anything. */
    val askHeading = style(20, 26, FontWeight.Bold, -0.2)
    /** A name at the top of a phone's screen, beside the way back. */
    val topName = style(17, 22, FontWeight.Bold)
    /** A message, on a computer. */
    val bubble = style(14, 20, FontWeight.Normal)
    /** A badge on a picture: a video's length. */
    val badge = style(11, 15, FontWeight.SemiBold)
}

@Immutable
class Look(val colors: Palette, val type: Type)

val LocalLook = staticCompositionLocalOf<Look> { error("wrap the screen in GardenLook") }

/** The colours and type in use, for the parts in this module. */
internal val look: Look
    @Composable get() = LocalLook.current

/**
 * Wraps OpenGarden's screens. [font] is Inter, which each platform loads its own way; with
 * [pictures] the platform draws the devices (see [DevicePictures]).
 */
@Composable
fun GardenLook(font: FontFamily, dark: Boolean, pictures: DevicePictures, content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalLook provides Look(if (dark) Palette.Dark else Palette.Light, Type(font)),
        LocalDevicePictures provides pictures,
        content = content,
    )
}
