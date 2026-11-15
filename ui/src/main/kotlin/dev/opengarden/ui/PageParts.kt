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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.pages.FileEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture

/** A tab's title on a computer, with what it holds under it and its buttons on the right. */
@Composable
internal fun PaneHead(title: String, under: String?, modifier: Modifier = Modifier, above: @Composable (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            above?.invoke()
            Say(title, look.type.pageTitle, Modifier.semantics { heading() }, lines = 1)
            if (under != null) Say(under, look.type.note, color = look.colors.quiet, lines = 1)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
    }
}

/** A round button with an icon: on the ground it is a card, inside a card it is a well. */
@Composable
internal fun RoundIcon(icon: ImageVector, says: String, onClick: () -> Unit, size: Dp = 40.dp, color: Color = look.colors.card, tint: Color = look.colors.text, enabled: Boolean = true) {
    Pressable(onClick, CircleShape, color, Modifier.size(size), enabled = enabled, says = says) {
        Icon(icon, tint, if (size <= 32.dp) 16.dp else 18.dp)
    }
}

/** A button smaller than the main one: "Send files", "Ring", "Select", "Not now". */
@Composable
internal fun SmallButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    strong: Boolean = false,
    color: Color = if (strong) look.colors.accent else look.colors.well,
    height: Dp = 40.dp,
    enabled: Boolean = true,
    /** The smallest kind, inside a tray's row: "Show in Finder". */
    small: Boolean = false,
    /** Room on either side of the words; less where two share a narrow row. */
    padding: Dp = if (small) 12.dp else 18.dp,
) {
    val ink = when {
        strong -> look.colors.onAccent
        !enabled -> look.colors.faint
        else -> look.colors.text
    }
    val inside: @Composable () -> Unit = {
        Row(Modifier.padding(horizontal = padding), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon != null) Icon(icon, ink, 16.dp)
            Say(text, if (small) look.type.tinyLabel else look.type.itemStrong, color = ink, lines = 1)
        }
    }
    // One that can't be pressed now keeps its colour and says so with quieter words.
    if (!enabled) {
        Box(modifier.height(height).clip(RoundedCornerShape(height / 2)).background(color).semantics { contentDescription = "$text, not now" }, contentAlignment = Alignment.Center) { inside() }
        return
    }
    Pressable(onClick, RoundedCornerShape(height / 2), color, modifier.height(height)) { inside() }
}

/** One of a row of choices (an album, a folder, a tab on a phone). The chosen one wears the accent's tint. */
@Composable
internal fun ChoiceChip(text: String, chosen: Boolean, onClick: () -> Unit, height: Dp = 34.dp, big: Boolean = false) {
    Pressable(
        onClick,
        RoundedCornerShape(height / 2),
        if (chosen) look.colors.tint else look.colors.card,
        Modifier.height(height).semantics { if (chosen) contentDescription = "$text, chosen" },
        gives = false,
    ) {
        val style = if (big) look.type.item else look.type.small
        Say(
            text,
            style.copy(fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium),
            Modifier.padding(horizontal = if (big) 16.dp else 14.dp),
            color = if (chosen) look.colors.onTint else look.colors.text,
            lines = 1,
        )
    }
}

/** A count on a tab: the accent for what is unread, quiet for the rest. */
@Composable
internal fun CountBadge(count: Int, strong: Boolean, small: Boolean = false) {
    val side = if (small) 20.dp else 22.dp
    Box(
        Modifier.heightIn(min = side).widthIn(min = side).clip(RoundedCornerShape(side / 2))
            .background(if (strong) look.colors.accent else look.colors.hairline).padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Say(
            if (count > 99) "99+" else count.toString(),
            (if (small) look.type.badge else look.type.tinyLabel),
            color = if (strong) look.colors.onAccent else look.colors.quiet,
        )
    }
}

/** Someone's round face: initials on a soft colour picked by their name, or a group's mark. */
@Composable
internal fun Face(name: String, size: Dp = 40.dp, group: Boolean = false) {
    val faces = look.colors.faces
    val (back, ink) = if (group) look.colors.tint to look.colors.accent
    else faces.getOrElse(Math.floorMod(name.hashCode(), faces.size.coerceAtLeast(1))) { look.colors.well to look.colors.quiet }
    Box(Modifier.size(size).clip(CircleShape).background(back), contentAlignment = Alignment.Center) {
        when {
            group -> Icon(Icons.Group, ink, size * 0.5f)
            PageWords.initials(name).isEmpty() -> Icon(Icons.Contact, ink, size * 0.5f)
            size < 28.dp -> Say(PageWords.initials(name).take(1), look.type.badge, color = ink)
            else -> Say(PageWords.initials(name), (if (size >= 40.dp) look.type.bodyStrong else look.type.noteStrong), color = ink)
        }
    }
}

/** Words for what a tab is fetching, in place of a bare spinner. */
@Composable
internal fun Fetching(words: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(look.colors.accent))
            Say(words, look.type.note, color = look.colors.quiet)
        }
    }
}

/** What went wrong, in the device's own words, with the way to try again. */
@Composable
internal fun Trouble(words: String, onRetry: (() -> Unit)?, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Say(words, look.type.note)
        if (onRetry != null) SmallButton("Try again", onRetry, height = 36.dp)
    }
}

/** An away device's tab: what is shown is what it had when it was last here. */
@Composable
internal fun AwayCard(device: String, words: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(horizontal = 16.dp, vertical = 14.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(look.colors.well), contentAlignment = Alignment.Center) {
            Icon(Icons.Away, look.colors.quiet, 20.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say("$device is away", look.type.bodyStrong)
            Say(words, look.type.small, color = look.colors.quiet)
        }
    }
}

/** A dashed place to drop things, at the foot of a tab. */
@Composable
internal fun DropZone(words: String, modifier: Modifier = Modifier, lit: Boolean = false) {
    val line = if (lit) look.colors.accent else look.colors.track
    Row(
        modifier.fillMaxWidth().height(56.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (lit) look.colors.tint else Color.Transparent)
            .drawBehind {
                val width = 1.5.dp.toPx()
                drawRoundRect(
                    line,
                    topLeft = androidx.compose.ui.geometry.Offset(width / 2, width / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - width, size.height - width),
                    cornerRadius = CornerRadius(18.dp.toPx()),
                    style = Stroke(width, pathEffect = if (lit) null else PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))),
                )
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        Icon(Icons.Save, if (lit) look.colors.onTint else look.colors.quiet, 18.dp)
        Say(words, look.type.note, color = if (lit) look.colors.onTint else look.colors.quiet, lines = 1)
    }
}

/** The dark pill under a drag that says where the files will go. Dark in both modes, like the camera's surround. */
@Composable
internal fun DropPill(words: String, modifier: Modifier = Modifier) {
    Row(
        modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(look.colors.ink).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Save, look.colors.onInk, 18.dp)
        Say(words, look.type.itemStrong, color = Color.White, lines = 1)
    }
}

/** A box to type in, as a pill: search, a message, a reply. */
@Composable
internal fun TypeBox(
    value: String,
    onChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    color: Color = look.colors.well,
    height: Dp = 40.dp,
    style: androidx.compose.ui.text.TextStyle = look.type.item.copy(fontWeight = FontWeight.Normal),
    onDone: (() -> Unit)? = null,
) {
    Row(
        modifier.height(height).clip(RoundedCornerShape(height / 2)).background(color).padding(horizontal = if (icon != null) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) Icon(icon, look.colors.quiet, 16.dp)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Say(hint, style, color = look.colors.quiet, lines = 1)
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = style.copy(color = look.colors.text),
                cursorBrush = SolidColor(look.colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = if (onDone != null) ImeAction.Send else ImeAction.Default),
                keyboardActions = KeyboardActions(onSend = { onDone?.invoke() }),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = hint },
            )
        }
    }
}

/** A heading over a group inside a tab: "Today", "Recent", "Home folder". */
@Composable
internal fun GroupHead(text: String, modifier: Modifier = Modifier) {
    Say(text, look.type.label, modifier.padding(start = 2.dp).semantics { heading() }, color = look.colors.quiet)
}

// ---- Pictures from other devices ----

/** Thumbnails decoded once and kept while the app runs, the most recent few hundred. */
internal object KeptPictures {
    private val held = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 240
    }

    @Synchronized
    fun get(key: String): ImageBitmap? = held[key]

    @Synchronized
    fun put(key: String, picture: ImageBitmap) {
        held[key] = picture
    }
}

/** A picture from another device, asked for when it comes into view and kept once decoded; null until then. */
@Composable
internal fun rememberPicture(key: String, fetch: () -> CompletableFuture<ByteArray?>): ImageBitmap? {
    val host = LocalPageHost.current
    val picture by produceState(KeptPictures.get(key), key) {
        if (value != null || host == null) return@produceState
        val bytes = runCatching { fetch().await() }.getOrNull() ?: return@produceState
        val image = withContext(Dispatchers.Default) { runCatching { host.image(bytes) }.getOrNull() } ?: return@produceState
        KeptPictures.put(key, image)
        value = image
    }
    return picture
}

/** A picture filling its box, or a soft colour in its place until it comes. */
@Composable
internal fun PictureBox(picture: ImageBitmap?, placeholder: Color, shape: Shape, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit = {}) {
    Box(modifier.clip(shape).background(placeholder)) {
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        content()
    }
}

/** A soft colour for a picture still to come, picked by its id so it doesn't flicker between looks. */
@Composable
internal fun softColour(id: String): Color {
    val dark = look.colors.ground.red < 0.5f
    val light = listOf(0xFFC9B8A3, 0xFF8FA6B5, 0xFF6E7F63, 0xFFD7C6B8, 0xFF4F5B66, 0xFFB7A58C, 0xFF9CB09A, 0xFFE2D4C4, 0xFF7C8C99, 0xFFA88F7A)
    val colour = Color(light[Math.floorMod(id.hashCode(), light.size)])
    return if (dark) colour.copy(alpha = 0.55f) else colour
}

/** A file's mark in a list: a folder in the accent's tint, a picture's thumbnail, or what kind of file it is. */
@Composable
internal fun FileMark(entry: FileEntry, thumbnail: ImageBitmap?, size: Dp = 32.dp) {
    val shape = RoundedCornerShape(9.dp)
    when {
        entry.folder -> Box(Modifier.size(size).clip(shape).background(look.colors.tint), contentAlignment = Alignment.Center) {
            Icon(Icons.Folder, look.colors.accent, 18.dp)
        }
        entry.thumbnail -> PictureBox(thumbnail, softColour(entry.path), shape, Modifier.size(size))
        else -> Box(Modifier.size(size).clip(shape).background(look.colors.well), contentAlignment = Alignment.Center) {
            Icon(fileIcon(entry), look.colors.text, 18.dp)
        }
    }
}

private fun fileIcon(entry: FileEntry): ImageVector {
    val ending = entry.name.substringAfterLast('.', "").lowercase()
    val mime = entry.mime.orEmpty()
    return when {
        mime.startsWith("audio/") || ending in setOf("m4a", "mp3", "wav", "aac", "ogg", "flac", "opus") -> Icons.Sound
        ending in setOf("apk", "zip", "dmg", "pkg", "exe", "msi", "gz", "7z", "rar", "tar") -> Icons.Package
        mime.startsWith("text/") || ending in setOf("txt", "doc", "docx", "md", "rtf", "pages", "odt", "csv") -> Icons.Document
        else -> Icons.File
    }
}

/** A small round mark of a thing done, waiting or wrong, at the start of a tray row. */
@Composable
internal fun RoundMark(icon: ImageVector, back: Color, ink: Color, size: Dp = 32.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(back), contentAlignment = Alignment.Center) { Icon(icon, ink, 16.dp) }
}

/** A bar's progress: [part] of one. */
@Composable
internal fun ProgressLine(part: Float, modifier: Modifier = Modifier, height: Dp = 4.dp, color: Color = look.colors.accent) {
    Box(modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(height / 2)).background(look.colors.track)) {
        Box(Modifier.fillMaxWidth(part.coerceIn(0f, 1f)).height(height).clip(RoundedCornerShape(height / 2)).background(color))
    }
}

/** A number in a circle, for steps the person takes elsewhere. */
@Composable
internal fun StepNumber(number: Int, strong: Boolean, size: Dp = 30.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(if (strong) look.colors.accent else look.colors.well), contentAlignment = Alignment.Center) {
        Say(number.toString(), (if (strong) look.type.noteStrong else look.type.tinyLabel).copy(fontWeight = FontWeight.Bold), color = if (strong) look.colors.onAccent else look.colors.text)
    }
}

/** Words centred in the middle of an empty tab. */
@Composable
internal fun Empty(words: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Say(words, look.type.note, color = look.colors.quiet, align = TextAlign.Center)
    }
}

/** A hairline around a card that a drag is over. */
internal fun Modifier.lit(on: Boolean, color: Color, shape: Shape): Modifier = if (on) border(2.dp, color, shape) else this

@Composable
internal fun Gap(height: Dp) = Spacer(Modifier.height(height))
