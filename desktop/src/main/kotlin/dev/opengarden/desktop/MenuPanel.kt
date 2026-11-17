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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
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
import dev.opengarden.ui.LiveRunning
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.PageWords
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
    /** Its screen can be shown here (the round button); null where it can't be at all. */
    val screen: MenuShow? = null,
    /** A session running with it, either way: its row says so, with Stop. */
    val session: MenuSession? = null,
    /** Said on its row for now, in place of its line: asking it, or why that didn't start. */
    val said: String? = null,
)

/** Files on their way to a device: "Sending 2 photos", and how far, if known. */
class MenuSending(val words: String, val fraction: Float?)

/**
 * A way of seeing another device here: [ready] to start now, or quiet, and pressing it says why
 * ([needs], in that device's words, or that it is away).
 */
class MenuShow(val ready: Boolean, val needs: String? = null)

/** A live session running: "Showing on this Mac", and its id, for Stop. */
class MenuSession(val id: String, val words: String)

/**
 * Something playing on another device, with its controls; Play here and With the picture where
 * that device can send them ([here], [picture]), or the session that plays it here now.
 */
class MenuPlaying(
    val device: String,
    val where: String,
    val title: String,
    val line: String?,
    val playing: Boolean,
    val here: MenuShow? = null,
    val picture: MenuShow? = null,
    val session: MenuSession? = null,
    val said: String? = null,
)

/** What the panel can do besides show: each phone and computer, what's playing, and the actions. */
class MenuQuick(
    val devices: List<MenuDevice>,
    val playing: MenuPlaying?,
    val ring: (String) -> Unit,
    val send: (String) -> Unit,
    val drop: (String, List<File>) -> Unit,
    val open: (String) -> Unit,
    val media: (String, MediaAction) -> Unit,
    /** Shows a phone's screen here, or says why it can't be. */
    val show: (String) -> Unit = {},
    /** Plays what a phone is playing here: its sound, or (true) with its picture. */
    val playHere: (device: String, picture: Boolean) -> Unit = { _, _ -> },
    /** Ends a session. */
    val stop: (String) -> Unit = {},
)

/**
 * What opens from OpenGarden's mark in the menu bar (or the notification area): what other devices
 * are doing with this computer, while they do and a while after, the earbuds and
 * the button that brings their sound here, what another device is playing, each device with Ring
 * and Send (and files dropped on it go to it), a phone's screen and what it plays brought here,
 * this computer's screen shown on a phone, the clipboard, and the way to the full window. For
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
    /** The phones this computer can be shown on, by name: each that shows a computer's screen. */
    showOn: List<MenuPhone> = emptyList(),
    /**
     * Shows this computer on that phone: the system's own picker chooses the screen or a window.
     * The platform's live sessions give it; null, or no [showOn], hides the card.
     */
    onShowHere: ((phone: String) -> Unit)? = null,
    /** What other devices are doing with this computer, and did lately: a card at the top while there is any. */
    happening: MenuHappening? = null,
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
            happening?.let { Happening(it) }
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card), contentAlignment = Alignment.Center) {
                Say("${desktop.self.replaceFirstChar { it.uppercase() }} isn’t in a garden yet. Open OpenGarden to add it.", look.type.note, Modifier.padding(24.dp), color = look.colors.quiet)
            }
        } else {
            val scroll = rememberScrollState()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxSize().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    happening?.let { Happening(it) }
                    if (airPods != null) Earbuds(airPods, onBring)
                    MenuCamera(state)
                    quick?.playing?.let { Playing(it, quick) }
                    if (quick != null) Devices(quick)
                    else if (members.isNotEmpty()) PlainDevices(members.map { Lines.member(it, state) })
                    if (onShowHere != null && showOn.isNotEmpty()) ShowHere(showOn, onShowHere)
                    if (clipboard != null) Clipboard(clipboard, onClipboard)
                }
                // More below than fits (a song playing, many devices): a fade at the foot says so,
                // and a thin bar in the margin shows where, so the last card isn't simply cut off.
                if (scroll.canScrollForward) {
                    Box(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(32.dp)
                            .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(look.colors.ground.copy(alpha = 0f), look.colors.ground))),
                    )
                }
                if (scroll.maxValue > 0) {
                    androidx.compose.foundation.VerticalScrollbar(
                        androidx.compose.foundation.rememberScrollbarAdapter(scroll),
                        Modifier.align(Alignment.CenterEnd).offset(x = 12.dp).fillMaxHeight(),
                        style = androidx.compose.foundation.LocalScrollbarStyle.current.copy(
                            thickness = 5.dp,
                            shape = RoundedCornerShape(3.dp),
                            unhoverColor = look.colors.track,
                            hoverColor = look.colors.quiet,
                        ),
                    )
                }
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

/**
 * What another device is playing: previous, play or pause, next, sent to that device. Under them,
 * Play here (its sound) and With the picture (on a screen of its own), or the session that plays
 * it here now, with Stop.
 */
@Composable
private fun Playing(playing: MenuPlaying, quick: MenuQuick) {
    val media = quick.media
    val session = playing.session
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
        if (session != null) {
            LiveRunning(session.words, { quick.stop(session.id) }, Modifier.padding(end = 4.dp))
        } else if (playing.here != null || playing.picture != null) {
            Row(Modifier.padding(end = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Quiet ones still take a press, which says why they can't start.
                playing.here?.let { here ->
                    Pressable({ quick.playHere(playing.device, false) }, RoundedCornerShape(20.dp), if (here.ready) look.colors.tint else look.colors.well, Modifier.weight(1f).height(40.dp)) {
                        Say("Play here", look.type.label, color = if (here.ready) look.colors.accent else look.colors.quiet)
                    }
                }
                playing.picture?.let { picture ->
                    Pressable({ quick.playHere(playing.device, true) }, RoundedCornerShape(20.dp), look.colors.well, Modifier.weight(1f).height(40.dp)) {
                        Say("With the picture", look.type.label, color = if (picture.ready) look.colors.text else look.colors.quiet)
                    }
                }
            }
        }
        playing.said?.let { Say(it, look.type.tiny, Modifier.padding(end = 4.dp), color = look.colors.quiet) }
    }
}

/** A phone in the panel's "Show this computer on a phone" card. */
data class MenuPhone(val id: String, val name: String)

/**
 * Shows this computer on a phone: the system's own picker chooses the whole screen or one
 * window, so there is nothing to allow first. With one phone it names it; with more, each has
 * its own Choose, so the person says which.
 */
@Composable
private fun ShowHere(phones: List<MenuPhone>, onShowHere: (phone: String) -> Unit) {
    val one = phones.singleOrNull()
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(look.colors.well), contentAlignment = Alignment.Center) {
                Icon(Icons.Display, look.colors.text, 22.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Say(if (one != null) "Show ${desktop.self} on ${one.name}" else "Show ${desktop.self} on a phone", look.type.bodyStrong, lines = 2)
                Say("You choose the screen or a window", look.type.small, color = look.colors.quiet, lines = 2)
            }
            if (one != null) {
                Pressable({ onShowHere(one.id) }, RoundedCornerShape(18.dp), look.colors.well, Modifier.height(36.dp), says = "Show ${desktop.self} on ${one.name}") {
                    Say("Choose", look.type.label, Modifier.padding(horizontal = 14.dp))
                }
            }
        }
        if (one == null) phones.forEach { phone ->
            androidx.compose.runtime.key(phone.id) {
                Row(Modifier.fillMaxWidth().padding(start = 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Say(phone.name, look.type.note, Modifier.weight(1f), lines = 1)
                    Pressable({ onShowHere(phone.id) }, RoundedCornerShape(18.dp), look.colors.well, Modifier.height(36.dp), says = "Show ${desktop.self} on ${phone.name}") {
                        Say("Choose", look.type.label, Modifier.padding(horizontal = 14.dp))
                    }
                }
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
                                // A drop says where it goes; a session running is good news, said in the accent.
                                val session = device.session
                                Say(
                                    when {
                                        dropping != null -> "Drop to send ${if (dropping <= 1) "it" else Wording.counted(dropping) + " files"} here"
                                        device.said != null -> device.said
                                        session != null -> session.words
                                        else -> device.line
                                    },
                                    if (dropping != null || (session != null && device.said == null)) look.type.tinyStrong else look.type.tiny,
                                    color = if (dropping != null || (session != null && device.said == null)) look.colors.accent else look.colors.quiet,
                                    // Why something didn't start gets the room to say it whole.
                                    lines = if (device.said != null && dropping == null) 3 else 1,
                                )
                            }
                        }
                    }
                    if (dropping == null) {
                        val session = device.session
                        val screen = device.screen
                        if (session != null) {
                            Pressable({ quick.stop(session.id) }, RoundedCornerShape(17.dp), look.colors.well, Modifier.height(34.dp), says = "Stop: ${session.words}") {
                                Say("Stop", look.type.tinyLabel, Modifier.padding(horizontal = 12.dp))
                            }
                        } else if (screen != null) {
                            // Quiet while it can't start; a press then says why, on the row.
                            Pressable({ quick.show(device.id) }, CircleShape, if (screen.ready) look.colors.tint else look.colors.well, Modifier.size(34.dp), says = "Show ${PageWords.whose(device.name)} screen") {
                                Icon(Icons.PhoneScreen, if (screen.ready) look.colors.accent else look.colors.quiet, 16.dp)
                            }
                        }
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
