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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
import dev.opengarden.core.Qr
import dev.opengarden.core.pages.Destination
import dev.opengarden.ui.Banner
import dev.opengarden.ui.PillButton
import dev.opengarden.ui.DevicePagePane
import dev.opengarden.ui.LocalDevicePages
import dev.opengarden.ui.LocalPageHost
import dev.opengarden.ui.DragItem
import dev.opengarden.ui.PageHost
import dev.opengarden.ui.PageWords
import dev.opengarden.ui.Section
import dev.opengarden.ui.pageDevice
import java.io.File
import dev.opengarden.ui.Card
import dev.opengarden.ui.Chip
import dev.opengarden.ui.DeviceLine
import dev.opengarden.ui.DevicePageView
import dev.opengarden.ui.DevicePicture
import dev.opengarden.ui.Icon
import dev.opengarden.ui.Icons
import dev.opengarden.ui.Lines
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.PlainButton
import dev.opengarden.ui.Pressable
import dev.opengarden.ui.QrPicture
import dev.opengarden.ui.Say
import dev.opengarden.ui.Toggle
import dev.opengarden.ui.Wording

private val look @Composable get() = LocalLook.current
private val desktop @Composable get() = LocalDesktop.current

/** OpenGarden's mark and name, as they sit at the top of a window. */
@Composable
private fun Brand() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Mark, look.colors.accent, 28.dp)
        Say("OpenGarden", look.type.itemStrong)
    }
}

/**
 * What a computer shows before it is in a garden: a code for a phone in the garden to scan, and
 * how. [code] is null while it is being made or when there is a [problem] instead.
 */
@Composable
fun DesktopJoinScreen(code: Qr?, problem: String?, onStart: () -> Unit) {
    Column(Modifier.fillMaxSize().background(look.colors.ground)) {
        // Beside the window's own close, minimise and zoom buttons, where they are drawn over the window.
        Row(Modifier.height(56.dp).padding(start = desktop.buttonsAtStart), verticalAlignment = Alignment.CenterVertically) { Brand() }
        Row(
            Modifier.weight(1f).padding(start = 64.dp, end = 64.dp, bottom = 56.dp),
            horizontalArrangement = Arrangement.spacedBy(56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(28.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Say("Add ${desktop.self} to your garden", look.type.display, Modifier.semantics { heading() })
                    Say("One scan from a phone that’s already in it. Your earbuds and your clipboard follow.", look.type.lead, color = look.colors.quiet)
                }
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    HowTo(1, "Open ", "OpenGarden", " on your phone")
                    HowTo(2, "Tap ", "Add a device", ", then ", "A Mac or PC")
                    HowTo(3, "Point the phone at the code on the right")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Say("No garden yet?", look.type.note, color = look.colors.quiet)
                    Pressable(onStart, RoundedCornerShape(22.dp), Color.Transparent, Modifier.height(44.dp)) {
                        Say("Start one on ${desktop.self}", look.type.noteStrong, Modifier.padding(horizontal = 6.dp), color = look.colors.accent)
                    }
                }
            }
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(32.dp)).background(look.colors.card).padding(36.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                if (code != null) {
                    QrPicture(code, box = 300.dp, code = 256.dp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(look.colors.accent))
                        Say("Waiting for your phone", look.type.bodyStrong)
                    }
                    Say("This code works once and only while this window is open.", look.type.small, Modifier.widthIn(max = 300.dp), color = look.colors.quiet, align = TextAlign.Center)
                } else {
                    Box(Modifier.size(300.dp).clip(RoundedCornerShape(27.dp)).background(look.colors.well), contentAlignment = Alignment.Center) {
                        Say(problem ?: "Getting the code ready…", look.type.note, Modifier.padding(28.dp), color = if (problem != null) look.colors.text else look.colors.quiet, align = TextAlign.Center)
                    }
                }
            }
        }
    }
}

/** One numbered thing to do. Every second piece of [words] is said strongly. */
@Composable
private fun HowTo(number: Int, vararg words: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(look.colors.accent), contentAlignment = Alignment.Center) {
            Say(number.toString(), look.type.bodyStrong.copy(fontWeight = FontWeight.Bold), color = look.colors.onAccent)
        }
        BasicText(
            buildAnnotatedString {
                words.forEachIndexed { index, word ->
                    if (index % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(word) } else append(word)
                }
            },
            style = look.type.step.copy(color = look.colors.text),
        )
    }
}

/** Where the garden window is looking. */
sealed interface Place {
    data object Garden : Place
    data class Device(val id: String) : Place
    data object Add : Place
}

/** The shared clipboard as the garden window shows it: on or off, with whom, and the last thing shared. */
/** [waiting] says which nearby devices a copy won't reach, and why; null when it reaches them all. */
class DesktopClipboardView(val on: Boolean, val with: String, val last: String?, val waiting: String? = null) {
    /** Someone is taking this computer's copies: the line under "Clipboard" is good news. */
    val live: Boolean get() = on && with.startsWith("Shared with")
}

/**
 * The AirPods this computer knows, as the garden window shows them: where they are, and the one thing
 * to do about it. [choices] are the person's hand-off settings: switch on play, take from a
 * playing device, follow the device in use.
 */
class DesktopEarbudsView(val id: String, val name: String, val picture: PictureOf, val line: String, val live: Boolean, val here: Boolean, val choices: List<Boolean>)

/** What the add-a-device pane shows besides its fixed words. */
class DesktopAdd(
    val code: Qr?,
    val problem: String?,
    val joined: String?,
    /** Merging another garden with this one: the code to show a phone of it, once the person said yes; null before. */
    val mergeCode: Qr? = null,
    /** The person chose to merge another garden with this one: they are asked first. */
    val onMerge: (() -> Unit)? = null,
    /** They changed their mind while the code shows. */
    val onStopMerge: (() -> Unit)? = null,
    /** The two gardens became one, just now. */
    val merged: Boolean = false,
)

/** The garden window: every device down the side, and one place at a time beside it. */
@Composable
fun DesktopGardenScreen(
    state: Member.State,
    place: Place,
    onPlace: (Place) -> Unit,
    add: DesktopAdd,
    onRemove: (String) -> Unit,
    clipboard: DesktopClipboardView? = null,
    onClipboard: (Boolean) -> Unit = {},
    airPods: DesktopEarbudsView? = null,
    onBring: (here: Boolean) -> Unit = {},
    onChoice: (which: Int, on: Boolean) -> Unit = { _, _ -> },
    /** Whether OpenGarden opens at login; null when that can't be chosen (not running as an app). */
    atLogin: Boolean? = null,
    onAtLogin: (Boolean) -> Unit = {},
) {
    val members = Lines.members(state)
    val earbuds = state.devices.filter { it.kind == DeviceKind.EARBUDS }.sortedBy { it.name.lowercase() }.map { Lines.earbudsElsewhere(it, state) }
    val others = members.map { Lines.member(it, state) }

    // A phone's, Mac's or PC's page: the sidebar narrows to a rail, and the page has the rest.
    val open = (place as? Place.Device)?.let { shown -> state.devices.firstOrNull { it.id == shown.id } }?.takeIf { it.kind != DeviceKind.EARBUDS }
    if (open != null) {
        Row(Modifier.fillMaxSize().background(look.colors.ground)) {
            Rail(state, place, onPlace, airPods)
            DevicePagePane(
                Lines.pageDevice(open, state),
                onRemove = { onRemove(open.id) },
                modifier = Modifier.weight(1f),
                sections = { if (open.id == state.selfId && atLogin != null) AtLoginCard(atLogin, onAtLogin) },
            )
        }
        return
    }

    Row(Modifier.fillMaxSize().background(look.colors.ground)) {
        Column(
            Modifier.width(264.dp).fillMaxHeight().background(look.colors.card).padding(start = 12.dp, end = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // The window's own buttons sit above; the mark and name start under them.
            Box(Modifier.padding(start = 8.dp, top = desktop.buttonsAbove)) { Brand() }
            SideItem(selected = place == Place.Garden, onClick = { onPlace(Place.Garden) }) { tint ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Garden, tint, 18.dp)
                    Say("Your garden", look.type.itemStrong, color = tint)
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                if (earbuds.isNotEmpty()) SideGroup("Earbuds", earbuds, place, onPlace)
                SideGroup("Phones and computers", others, place, onPlace)
            }
            Pressable({ onPlace(Place.Add) }, RoundedCornerShape(22.dp), if (place == Place.Add) look.colors.tint else look.colors.well, Modifier.fillMaxWidth().height(44.dp)) {
                val tint = if (place == Place.Add) look.colors.onTint else look.colors.text
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Plus, tint, 16.dp)
                    Say("Add a device", look.type.itemStrong, color = tint)
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(look.colors.hairline))
        Column(
            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = 36.dp, end = 36.dp, top = 34.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            when (place) {
                Place.Garden -> GardenPane(state, earbuds, others, onPlace, clipboard, onClipboard, airPods, onBring)
                is Place.Device -> DevicePane(place.id, state, earbuds, onRemove, airPods?.takeIf { it.id == place.id }, onChoice, atLogin.takeIf { place.id == state.selfId }, onAtLogin)
                Place.Add -> AddPane(add)
            }
        }
    }
}

@Composable
private fun SideGroup(title: String, lines: List<DeviceLine>, place: Place, onPlace: (Place) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Say(title, look.type.tinyLabel, Modifier.padding(start = 12.dp, bottom = 4.dp).semantics { heading() }, color = look.colors.quiet)
        for (line in lines) {
            SideItem(selected = place == Place.Device(line.id), onClick = { onPlace(Place.Device(line.id)) }, tall = true) { tint ->
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Say(line.name, look.type.item, color = tint, lines = 1)
                    if (line.live != null) Say(line.live, look.type.tinyStrong, color = look.colors.accent, lines = 1)
                    else if (line.detail != null) Say(line.detail, look.type.tiny, color = look.colors.quiet, lines = 1)
                }
            }
        }
    }
}

/** A place to go, in the sidebar. The one the window is showing is filled with the accent's tint. */
@Composable
private fun SideItem(selected: Boolean, onClick: () -> Unit, tall: Boolean = false, content: @Composable (Color) -> Unit) {
    Pressable(
        onClick,
        RoundedCornerShape(14.dp),
        if (selected) look.colors.tint else Color.Transparent,
        Modifier.fillMaxWidth().heightIn(min = if (tall) 48.dp else 44.dp),
        gives = false,
        align = Alignment.CenterStart,
    ) {
        Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { content(if (selected) look.colors.onTint else look.colors.text) }
    }
}

@Composable
private fun PaneTitle(title: String, under: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Say(title, look.type.title, Modifier.semantics { heading() })
        Say(under, look.type.body, color = look.colors.quiet)
    }
}

@Composable
private fun ColumnScope.GardenPane(
    state: Member.State,
    earbuds: List<DeviceLine>,
    others: List<DeviceLine>,
    onPlace: (Place) -> Unit,
    clipboard: DesktopClipboardView?,
    onClipboard: (Boolean) -> Unit,
    airPods: DesktopEarbudsView?,
    onBring: (Boolean) -> Unit,
) {
    PaneTitle("Your garden", Wording.summary(earbuds.size + others.size, Lines.away(state), desktop.kind, Lines.awayWhy(state)))
    if (clipboard != null || airPods != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (airPods != null) EarbudsCard(airPods, onBring, Modifier.weight(1f))
            if (clipboard != null) ClipboardCard(clipboard, onClipboard, Modifier.weight(1f))
            if (airPods == null || clipboard == null) Spacer(Modifier.weight(1f))
        }
    }
    if (earbuds.isNotEmpty()) Tiles("Earbuds", earbuds, onPlace)
    Tiles("Phones and computers", others, onPlace)
}

@Composable
private fun EarbudsCard(view: DesktopEarbudsView, onBring: (Boolean) -> Unit, modifier: Modifier) {
    Card(modifier) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                DevicePicture(view.picture, Modifier.size(width = 72.dp, height = 56.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say(view.name, look.type.cardTitle, lines = 1)
                    Say(view.line, if (view.live) look.type.smallStrong else look.type.small, color = if (view.live) look.colors.accent else look.colors.quiet, lines = 1)
                }
            }
            if (view.here) {
                Pressable({ onBring(false) }, RoundedCornerShape(22.dp), look.colors.well, Modifier.fillMaxWidth().height(44.dp)) {
                    Say("Let them go", look.type.noteStrong)
                }
            } else {
                Pressable({ onBring(true) }, RoundedCornerShape(22.dp), look.colors.accent, Modifier.fillMaxWidth().height(44.dp)) {
                    Say("Bring them to ${desktop.self}", look.type.noteStrong, color = look.colors.onAccent)
                }
            }
            Say("They come by themselves when you play something here.", look.type.small, color = look.colors.quiet)
        }
    }
}

@Composable
private fun ClipboardCard(view: DesktopClipboardView, onChange: (Boolean) -> Unit, modifier: Modifier) {
    Card(modifier) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(look.colors.tint), contentAlignment = Alignment.Center) {
                    Icon(Icons.Clipboard, look.colors.accent, 26.dp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say("Clipboard", look.type.cardTitle)
                    if (view.on) Say(view.with, look.type.smallStrong, color = if (view.live) look.colors.accent else look.colors.quiet, lines = 1)
                    else Say("Not shared", look.type.small, color = look.colors.quiet)
                }
                Toggle(view.on, "Share the clipboard", onChange)
            }
            if (view.on && view.waiting != null) Say(view.waiting, look.type.small, color = look.colors.quiet)
            if (view.last != null) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(look.colors.well).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Say("Last shared", look.type.tiny, color = look.colors.quiet)
                    Say(view.last, look.type.item)
                }
            }
            Say("Text, images and files. Passwords stay hidden on both.", look.type.small, color = look.colors.quiet)
        }
    }
}

/** A group of devices as tiles, three to a row. */
@Composable
private fun Tiles(title: String, lines: List<DeviceLine>, onPlace: (Place) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Say(title, look.type.label, Modifier.padding(start = 4.dp).semantics { heading() }, color = look.colors.quiet)
        for (row in lines.chunked(3)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (line in row) {
                    Pressable({ onPlace(Place.Device(line.id)) }, RoundedCornerShape(20.dp), look.colors.card, Modifier.weight(1f).heightIn(min = 76.dp), align = Alignment.CenterStart) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            DevicePicture(line.picture, Modifier.size(48.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Say(line.name, look.type.itemStrong, lines = 1)
                                if (line.live != null) Say(line.live, look.type.tinyStrong, color = look.colors.accent, lines = 1)
                                if (line.detail != null) Say(line.detail, look.type.tiny, color = look.colors.quiet, lines = 1)
                            }
                        }
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun ColumnScope.DevicePane(
    id: String,
    state: Member.State,
    earbuds: List<DeviceLine>,
    onRemove: (String) -> Unit,
    airPods: DesktopEarbudsView?,
    onChoice: (Int, Boolean) -> Unit,
    atLogin: Boolean?,
    onAtLogin: (Boolean) -> Unit,
) {
    val record = state.devices.firstOrNull { it.id == id } ?: return
    val view = if (record.kind == DeviceKind.EARBUDS) {
        val line = earbuds.first { it.id == id }
        if (airPods != null) DevicePageView(Wording.kind(DeviceKind.EARBUDS), line.picture, line.name, live = airPods.line.takeIf { airPods.live }, detail = airPods.line.takeIf { !airPods.live })
        else DevicePageView(Wording.kind(DeviceKind.EARBUDS), line.picture, line.name, detail = line.detail, note = "To use them with ${desktop.self}, pair them in ${desktop.self}’s Bluetooth settings.")
    } else {
        Lines.memberPage(record, state)
    }
    Say(view.kind, look.type.label, color = look.colors.quiet)
    Card(Modifier.widthIn(max = 560.dp)) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                DevicePicture(view.picture, Modifier.size(width = 104.dp, height = 88.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say(view.name, look.type.name, Modifier.semantics { heading() })
                    if (view.live != null) Say(view.live, look.type.noteStrong, color = look.colors.accent)
                    if (view.detail != null) Say(view.detail, look.type.note, color = look.colors.quiet)
                }
            }
            if (view.facts.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { view.facts.forEach { Chip(it) } }
            if (view.note != null) Say(view.note, look.type.small, color = look.colors.quiet)
        }
    }
    if (airPods != null) {
        Say("Moving between your devices", look.type.label, Modifier.padding(start = 4.dp), color = look.colors.quiet)
        Card(Modifier.widthIn(max = 560.dp)) {
            val rows = listOf(
                "Come here when something plays" to "Music or a video you start on ${desktop.self} brings them over",
                "Even from a device that is playing" to "The newest thing you play wins; a short sound never does",
                "Follow the device I’m using" to "With nothing playing, they go where you are",
            )
            rows.forEachIndexed { index, (title, why) ->
                if (index > 0) Box(Modifier.padding(start = 18.dp).fillMaxWidth().height(1.dp).background(look.colors.hairline))
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Say(title, look.type.bodyStrong)
                        Say(why, look.type.small, color = look.colors.quiet)
                    }
                    Toggle(airPods.choices[index], title, { onChoice(index, it) })
                }
            }
        }
    }
    if (atLogin != null) AtLoginCard(atLogin, onAtLogin)
    if (view.remove != null) PlainButton(view.remove, { onRemove(id) }, Modifier.width(280.dp), color = look.colors.danger)
}

/** On this computer's own page: whether OpenGarden opens when the person logs in, and which OpenGarden this is. */
@Composable
private fun AtLoginCard(atLogin: Boolean, onAtLogin: (Boolean) -> Unit) {
    Section("This ${desktop.name}") {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say("Open at login", look.type.bodyStrong)
                Say("In the ${desktop.tray}, with no window, so your devices are always in reach", look.type.small, color = look.colors.quiet)
            }
            Toggle(atLogin, "Open at login", onAtLogin)
        }
        appVersion?.let { version ->
            Box(Modifier.padding(start = 18.dp).fillMaxWidth().height(1.dp).background(look.colors.hairline))
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Say("Version", look.type.bodyStrong, Modifier.weight(1f))
                Say("OpenGarden $version", look.type.small, color = look.colors.quiet)
            }
        }
    }
}

/**
 * The garden's sidebar narrowed to a rail of device pictures, while a phone's, Mac's or PC's page
 * is open: the garden, the earbuds, the phones and computers (a green dot on each that is here,
 * the open one tinted), and Add. Files dropped on a device's picture go to it.
 */
@Composable
private fun Rail(state: Member.State, place: Place, onPlace: (Place) -> Unit, airPods: DesktopEarbudsView?) {
    val earbuds = state.devices.filter { it.kind == DeviceKind.EARBUDS }.sortedBy { it.name.lowercase() }
    val members = Lines.members(state)
    Row(Modifier.fillMaxHeight()) {
        Column(
            Modifier.width(76.dp).fillMaxHeight().background(look.colors.card).padding(top = desktop.buttonsAbove - 10.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.padding(bottom = 8.dp)) { Icon(Icons.Mark, look.colors.accent, 30.dp) }
            Pressable({ onPlace(Place.Garden) }, RoundedCornerShape(14.dp), Color.Transparent, Modifier.size(width = 52.dp, height = 44.dp), gives = false, says = "Your garden") {
                Icon(Icons.Garden, look.colors.quiet, 18.dp)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (earbuds.isNotEmpty()) {
                    RailLine()
                    for (record in earbuds) {
                        val live = airPods?.id == record.id && airPods.live
                        RailDevice(record.id, PictureOf(record), "${record.name}${if (live) ", ${airPods?.line}" else ""}", place == Place.Device(record.id), live, takesDrops = false) { onPlace(Place.Device(record.id)) }
                    }
                }
                RailLine()
                for (record in members) {
                    val here = record.id in state.linked
                    val words = when {
                        record.id == state.selfId -> "${record.name}, ${desktop.self}"
                        here -> "${record.name}, here"
                        else -> "${record.name}, away"
                    }
                    RailDevice(record.id, PictureOf(record), words, place == Place.Device(record.id), here, takesDrops = record.id != state.selfId) { onPlace(Place.Device(record.id)) }
                }
            }
            Pressable({ onPlace(Place.Add) }, CircleShape, look.colors.well, Modifier.size(44.dp), says = "Add a device") {
                Icon(Icons.Plus, look.colors.text, 16.dp)
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(look.colors.hairline))
    }
}

@Composable
private fun RailLine() = Box(Modifier.padding(vertical = 4.dp).size(width = 32.dp, height = 1.dp).background(look.colors.hairline))

@Composable
private fun RailDevice(id: String, picture: PictureOf, says: String, chosen: Boolean, here: Boolean, takesDrops: Boolean, onClick: () -> Unit) {
    val host = LocalPageHost.current
    val pages = LocalDevicePages.current
    var hovering by remember { mutableStateOf(false) }
    val drop = if (takesDrops && host != null && pages != null) host.dropTarget(
        hover = { hovering = it != null },
        drop = { files ->
            hovering = false
            val to = if (files.all { PageWords.isPicture(it.name) }) Destination.GALLERY else Destination.DOWNLOADS
            pages.transfers.send(id, files, to)
        },
    ) else Modifier
    val back = if (chosen || hovering) look.colors.tint else Color.Transparent
    Pressable(onClick, RoundedCornerShape(14.dp), back, drop.size(52.dp), gives = false, says = says) {
        val tall = picture.kind == DeviceKind.PHONE
        DevicePicture(picture, Modifier.size(width = if (tall) 30.dp else 44.dp, height = if (tall) 40.dp else 40.dp))
        if (here) {
            Box(
                Modifier.align(Alignment.BottomEnd).padding(5.dp).size(10.dp).clip(CircleShape).background(back.takeIf { it != Color.Transparent } ?: look.colors.card)
                    .padding(2.dp).clip(CircleShape).background(look.colors.accent),
            )
        }
    }
}

/**
 * What a device's page needs of a computer: its pictures decoded with Skia, files opened with the
 * app that opens them and shown in Finder or Explorer, a file chooser for Send files, and drops
 * from Finder or Explorer.
 */
class DesktopPageHost(
    private val desktop: Desktop,
    /** Dragging out of the window: the system's part, and the copying. Null where it can't be done. */
    private val dragOut: Pair<DragOutPlatform, DragFetch>? = null,
) : PageHost {
    override val here: String get() = desktop.self

    override fun image(bytes: ByteArray): ImageBitmap? = runCatching {
        // From another device: its size first, and only one that fits is decoded (security #22).
        val codec = org.jetbrains.skia.Codec.makeFromData(org.jetbrains.skia.Data.makeFromBytes(bytes))
        if (!dev.opengarden.core.pages.PictureLimits.fits(codec.width, codec.height)) return@runCatching null
        org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
    }.getOrNull()

    override fun open(file: File) {
        kotlin.concurrent.thread(name = "open") { runCatching { java.awt.Desktop.getDesktop().open(file) } }
    }

    override val reveal: String get() = if (desktop.kind == DeviceKind.MAC) "Show in Finder" else "Show in Explorer"

    override fun reveal(file: File) {
        kotlin.concurrent.thread(name = "reveal") {
            runCatching {
                if (desktop.kind == DeviceKind.MAC) ProcessBuilder("open", "-R", file.absolutePath).start()
                else ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start()
            }
        }
    }

    override val canPick: Boolean get() = true

    override fun pick(then: (List<File>) -> Unit) {
        val chooser = java.awt.FileDialog(null as java.awt.Frame?, "Choose files to send", java.awt.FileDialog.LOAD).apply { isMultipleMode = true }
        chooser.isVisible = true
        val files = chooser.files.orEmpty().toList()
        if (files.isNotEmpty()) then(files)
    }

    /**
     * Once the pointer has moved a little with the button held, the system's own drag takes over:
     * the window no longer hears that pointer until it is let go, which is how the system wants it.
     */
    @Composable
    override fun dragSource(items: () -> List<DragItem>): Modifier {
        val (platform, fetcher) = dragOut ?: return Modifier
        val current by rememberUpdatedState(items)
        return Modifier.pointerInput(Unit) {
            detectDragGestures(
                onDragStart = {
                    val dragged = runCatching { current() }.getOrDefault(emptyList())
                    if (dragged.isNotEmpty()) {
                        platform.start(dragged.map { it.name }, dragged.map { it.size }) { index, folder, done ->
                            fetcher.fetch(dragged[index], folder, done)
                        }
                    }
                },
                onDrag = { change, _ -> change.consume() },
            )
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Composable
    override fun dropTarget(hover: (Int?) -> Unit, drop: (List<File>) -> Unit): Modifier {
        val onHover by rememberUpdatedState(hover)
        val onDrop by rememberUpdatedState(drop)
        val target = remember {
            object : DragAndDropTarget {
                fun files(event: DragAndDropEvent): List<File> =
                    (runCatching { event.dragData() }.getOrNull() as? DragData.FilesList)?.readFiles().orEmpty()
                        .mapNotNull { runCatching { File(java.net.URI(it)) }.getOrNull() }

                override fun onEntered(event: DragAndDropEvent) = onHover(runCatching { files(event).size }.getOrDefault(0))
                override fun onExited(event: DragAndDropEvent) = onHover(null)
                override fun onEnded(event: DragAndDropEvent) = onHover(null)
                override fun onDrop(event: DragAndDropEvent): Boolean {
                    val files = files(event).filter { it.isFile }
                    onHover(null)
                    if (files.isEmpty()) return false
                    onDrop(files)
                    return true
                }
            }
        }
        return Modifier.dragAndDropTarget(
            // Not the window's own drag coming back: what it drags isn't there yet (finding 18), and
            // only asking what is dragged leaves an empty file behind on Windows.
            shouldStartDragAndDrop = { event -> dragOut?.first?.dragging != true && runCatching { event.dragData() is DragData.FilesList }.getOrDefault(false) },
            target = target,
        )
    }
}

@Composable
private fun ColumnScope.AddPane(add: DesktopAdd) {
    PaneTitle("Add a device", "One scan, and it knows every other device in your garden.")
    if (add.joined != null) Banner("${add.joined} joined your garden.", "It already knows every device here.", Modifier.widthIn(max = 560.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Card(Modifier.weight(1f)) {
            Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say("A phone or tablet", look.type.cardTitle)
                    Say("Open OpenGarden on it, tap Join one I already have, and point it at this code.", look.type.note, color = look.colors.quiet)
                }
                if (add.code != null) {
                    QrPicture(add.code, box = 236.dp, code = 200.dp)
                    Say("Shown only while you are here. Anyone who scans it joins your garden.", look.type.small, color = look.colors.quiet, align = TextAlign.Center)
                } else {
                    Say(
                        add.problem ?: "Getting the code ready…",
                        look.type.note,
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(look.colors.well).padding(16.dp),
                        align = TextAlign.Center,
                    )
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Card {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say("Another Mac or PC", look.type.cardTitle)
                    Say("Open OpenGarden on it. It shows a code: scan that with a phone in your garden.", look.type.note, color = look.colors.quiet)
                }
            }
            // Two gardens made by mistake, or one for each device: one scan merges them.
            if (add.onMerge != null) {
                Card {
                    Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Say("Another garden", look.type.cardTitle)
                            Say(
                                if (add.mergeCode != null) "On a phone in the other garden, tap Add a device, then A Mac or PC, and scan this code. This garden goes into that one."
                                else "Move this garden into another one: a phone in that garden scans a code shown here.",
                                look.type.note, color = look.colors.quiet,
                            )
                        }
                        when {
                            add.mergeCode != null -> {
                                QrPicture(add.mergeCode, box = 236.dp, code = 200.dp)
                                PillButton("Keep them apart", { add.onStopMerge?.invoke() }, strong = false)
                            }
                            else -> PillButton("Move this garden into another", add.onMerge, strong = false)
                        }
                    }
                }
            }
            if (add.merged) Banner("Your two gardens are one.", "Devices that are off now join when they’re next on.", Modifier.widthIn(max = 560.dp))
            Card {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say("Earbuds", look.type.cardTitle)
                    Say("Pair them with a phone in your garden. They appear here by themselves.", look.type.note, color = look.colors.quiet)
                }
            }
        }
    }
}
