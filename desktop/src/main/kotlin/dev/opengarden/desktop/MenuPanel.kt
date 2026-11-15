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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import dev.opengarden.core.Member
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.ui.DevicePicture
import dev.opengarden.ui.Icon
import dev.opengarden.ui.Icons
import dev.opengarden.ui.Lines
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.Pressable
import dev.opengarden.ui.Say
import dev.opengarden.ui.Toggle
import dev.opengarden.ui.Wording
import java.io.File

private val look @Composable get() = LocalLook.current
private val desktop @Composable get() = LocalDesktop.current

/** A phone or computer in the panel, and what can be done to it from there. */
class MenuDevice(
    val id: String,
    val name: String,
    /** Connected now. */
    val live: Boolean,
    /** "78% · Charging · Wi-Fi", "Last here yesterday". */
    val line: String,
    val canRing: Boolean,
    /** It takes files (sent now, or when it's back). */
    val canSend: Boolean,
    val sending: MenuSending? = null,
)

/** Files on their way to a device: "Sending 2 photos", and how far, if known. */
class MenuSending(val words: String, val fraction: Float?)

/** Something playing on another device, with its controls. */
class MenuPlaying(val device: String, val where: String, val title: String, val line: String?, val playing: Boolean)

/** What the panel can do besides show: each phone and computer, what's playing, and the actions. */
class MenuQuick(
    val devices: List<MenuDevice>,
    val playing: MenuPlaying?,
    val ring: (String) -> Unit,
    val send: (String) -> Unit,
    val drop: (String, List<File>) -> Unit,
    val open: (String) -> Unit,
    val media: (String, MediaAction) -> Unit,
)

/**
 * What opens from OpenGarden's mark in the menu bar (or the notification area): the earbuds and
 * the button that brings their sound here, what another device is playing, each device with Ring
 * and Send (and files dropped on it go to it), the clipboard, and the way to the full window. For
 * doing the quick things without opening OpenGarden.
 */
@Composable
fun MenuPanel(
    state: Member.State,
    airPods: DesktopEarbudsView?,
    clipboard: DesktopClipboardView?,
    onBring: (here: Boolean) -> Unit,
    onClipboard: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onQuit: () -> Unit,
    quick: MenuQuick? = null,
) {
    val members = Lines.members(state).filter { it.id != state.selfId }
    val away = Lines.away(state)
    Column(
        Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp)).background(look.colors.ground).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Mark, look.colors.accent, 28.dp)
                Say("OpenGarden", look.type.itemStrong)
            }
            if (state.inGarden == true) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (away.isEmpty()) look.colors.accent else look.colors.track))
                    Say(
                        when {
                            members.isEmpty() -> "Just ${desktop.self}"
                            away.isEmpty() -> "All in sync"
                            away.size == 1 -> "${away[0]} isn’t connected"
                            else -> "${Wording.counted(away.size)} aren’t connected"
                        },
                        look.type.tiny,
                        color = look.colors.quiet,
                        lines = 1,
                    )
                }
            }
        }

        if (state.inGarden != true) {
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card), contentAlignment = Alignment.Center) {
                Say("${desktop.self.replaceFirstChar { it.uppercase() }} isn’t in a garden yet. Open OpenGarden to add it.", look.type.note, Modifier.padding(24.dp), color = look.colors.quiet)
            }
        } else {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (airPods != null) Earbuds(airPods, onBring)
                quick?.playing?.let { Playing(it, quick.media) }
                if (quick != null) Devices(quick)
                else if (members.isNotEmpty()) PlainDevices(members.map { Lines.member(it, state) })
                if (clipboard != null) Clipboard(clipboard, onClipboard)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pressable(onOpen, RoundedCornerShape(22.dp), look.colors.card, Modifier.weight(1f).height(44.dp)) { Say("Open OpenGarden", look.type.noteStrong) }
            Pressable(onQuit, RoundedCornerShape(22.dp), look.colors.card, Modifier.height(44.dp)) { Say("Quit", look.type.noteStrong, Modifier.padding(horizontal = 18.dp)) }
        }
    }
}

@Composable
private fun Earbuds(airPods: DesktopEarbudsView, onBring: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DevicePicture(airPods.picture, Modifier.size(width = 56.dp, height = 44.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Say(airPods.name, look.type.bodyStrong, lines = 1)
                Say(airPods.line, if (airPods.live) look.type.smallStrong else look.type.small, color = if (airPods.live) look.colors.accent else look.colors.quiet, lines = 1)
            }
        }
        if (airPods.here) {
            Pressable({ onBring(false) }, RoundedCornerShape(22.dp), look.colors.well, Modifier.fillMaxWidth().height(44.dp)) { Say("Let them go", look.type.noteStrong) }
        } else {
            Pressable({ onBring(true) }, RoundedCornerShape(22.dp), look.colors.accent, Modifier.fillMaxWidth().height(44.dp)) {
                Say("Bring them to ${desktop.self}", look.type.noteStrong, color = look.colors.onAccent)
            }
        }
    }
}

/** What another device is playing: previous, play or pause, next, sent to that device. */
@Composable
private fun Playing(playing: MenuPlaying, media: (String, MediaAction) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(look.colors.tint), contentAlignment = Alignment.Center) {
            Icon(Icons.Sound, look.colors.accent, 22.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Say(playing.where, look.type.tiny, color = look.colors.quiet, lines = 1)
            Say(playing.title, look.type.bodyStrong, lines = 1)
            playing.line?.let { Say(it, look.type.small, color = look.colors.quiet, lines = 1) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Pressable({ media(playing.device, MediaAction.PREVIOUS) }, CircleShape, look.colors.card, Modifier.size(34.dp), says = "Previous") {
                Icon(Icons.Previous, look.colors.text, 16.dp)
            }
            Pressable(
                { media(playing.device, if (playing.playing) MediaAction.PAUSE else MediaAction.PLAY) },
                CircleShape,
                look.colors.accent,
                Modifier.size(40.dp),
                says = if (playing.playing) "Pause" else "Play",
            ) {
                Icon(if (playing.playing) Icons.Pause else Icons.Play, look.colors.onAccent, 16.dp)
            }
            Pressable({ media(playing.device, MediaAction.NEXT) }, CircleShape, look.colors.card, Modifier.size(34.dp), says = "Next") {
                Icon(Icons.Next, look.colors.text, 16.dp)
            }
        }
    }
}

/** Each phone and computer: its name opens its page; Ring and Send are beside it; files dropped on it go to it. */
@Composable
private fun Devices(quick: MenuQuick) {
    if (quick.devices.isEmpty()) return
    val self = desktop
    val host = remember(self) { DesktopPageHost(self) }
    var over by remember { mutableStateOf<Pair<String, Int>?>(null) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 8.dp)) {
        quick.devices.forEachIndexed { index, device -> androidx.compose.runtime.key(device.id) {
            if (index > 0) Box(Modifier.padding(start = 6.dp).fillMaxWidth().height(1.dp).background(look.colors.hairline))
            val dropping = over?.takeIf { it.first == device.id }?.second
            val target = host.dropTarget(hover = { count -> over = count?.let { device.id to it } ?: over?.takeIf { it.first != device.id } }, drop = { files -> quick.drop(device.id, files) })
            val drop = if (device.canSend) target else Modifier
            Column(
                drop.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .then(if (dropping != null) Modifier.background(look.colors.tint).border(2.dp, look.colors.accent, RoundedCornerShape(14.dp)) else Modifier),
            ) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pressable({ quick.open(device.id) }, RoundedCornerShape(12.dp), look.colors.card.copy(alpha = 0f), Modifier.weight(1f).heightIn(min = 44.dp), says = "Open ${device.name}’s page", align = Alignment.CenterStart) {
                        Row(Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (device.live) look.colors.accent else look.colors.track))
                            Column {
                                Say(device.name, if (dropping != null) look.type.itemStrong else look.type.item, lines = 1)
                                Say(
                                    if (dropping != null) "Drop to send ${if (dropping <= 1) "it" else Wording.counted(dropping) + " files"} here" else device.line,
                                    if (dropping != null) look.type.tinyStrong else look.type.tiny,
                                    color = if (dropping != null) look.colors.accent else look.colors.quiet,
                                    lines = 1,
                                )
                            }
                        }
                    }
                    if (dropping == null) {
                        if (device.canRing) RoundAction(Icons.Ring, "Ring ${device.name}") { quick.ring(device.id) }
                        if (device.canSend) RoundAction(Icons.Send, "Send files to ${device.name}") { quick.send(device.id) }
                    }
                }
                device.sending?.let { sending ->
                    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 6.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Say(sending.words, look.type.tiny, Modifier.weight(1f), color = look.colors.text, lines = 1)
                            sending.fraction?.let { Say("${(it * 100).toInt()}%", look.type.tiny, color = look.colors.quiet) }
                        }
                        sending.fraction?.let { fraction ->
                            Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(look.colors.hairline)) {
                                Box(Modifier.fillMaxWidth(fraction).height(4.dp).clip(RoundedCornerShape(2.dp)).background(look.colors.accent))
                            }
                        }
                    }
                }
            }
        } }
        if (quick.devices.any { it.canSend }) {
            Say("Drop files on a device to send them. A device’s name opens its page.", look.type.tiny, Modifier.padding(start = 6.dp, top = 4.dp, end = 6.dp), color = look.colors.quiet)
        }
    }
}

@Composable
private fun RoundAction(icon: androidx.compose.ui.graphics.vector.ImageVector, says: String, onClick: () -> Unit) {
    Pressable(onClick, CircleShape, look.colors.well, Modifier.size(34.dp), says = says) {
        Icon(icon, look.colors.text, 16.dp)
    }
}

/** The devices as a list to glance at, where the panel has no actions for them. */
@Composable
private fun PlainDevices(members: List<dev.opengarden.ui.DeviceLine>) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(horizontal = 14.dp, vertical = 6.dp)) {
        members.forEachIndexed { index, line ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(look.colors.hairline))
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (line.live != null) look.colors.accent else look.colors.track))
                Say(line.name, look.type.item, Modifier.weight(1f), lines = 1)
                Say(line.live ?: line.detail ?: "", look.type.small, color = look.colors.quiet, lines = 1)
            }
        }
    }
}

@Composable
private fun Clipboard(clipboard: DesktopClipboardView, onClipboard: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(look.colors.tint), contentAlignment = Alignment.Center) {
            Icon(Icons.Clipboard, look.colors.accent, 22.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Say(if (clipboard.on) "Clipboard shared" else "Clipboard not shared", look.type.bodyStrong, lines = 1)
            // What a copy won't reach comes first: it is the thing the person would otherwise have to guess.
            Say((clipboard.waiting.takeIf { clipboard.on }) ?: clipboard.last ?: if (clipboard.on) clipboard.with else "Copies stay on ${desktop.self}", look.type.small, color = look.colors.quiet, lines = 1)
        }
        Toggle(clipboard.on, "Share the clipboard", onClipboard)
    }
}
