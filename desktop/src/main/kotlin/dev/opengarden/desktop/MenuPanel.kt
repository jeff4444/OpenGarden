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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import dev.opengarden.core.Member
import dev.opengarden.ui.DevicePicture
import dev.opengarden.ui.Icon
import dev.opengarden.ui.Icons
import dev.opengarden.ui.Lines
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.Pressable
import dev.opengarden.ui.Say
import dev.opengarden.ui.Toggle
import dev.opengarden.ui.Wording

private val look @Composable get() = LocalLook.current
private val desktop @Composable get() = LocalDesktop.current

/**
 * What opens from OpenGarden's mark in the menu bar (or the notification area): where the earbuds
 * are, whether the clipboard is shared, who is nearby, and the way to the full window. For a
 * glance, not for setup.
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
) {
    val members = Lines.members(state).filter { it.id != state.selfId }.map { Lines.member(it, state) }
    val away = Lines.away(state)
    Column(
        Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp)).background(look.colors.ground).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(26.dp).clip(RoundedCornerShape(8.dp)).background(look.colors.accent), contentAlignment = Alignment.Center) {
                    Icon(Icons.Mark, look.colors.onAccent, 16.dp)
                }
                Say("OpenGarden", look.type.itemStrong)
            }
            if (state.inGarden == true) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (away.isEmpty()) look.colors.accent else look.colors.track))
                    Say(
                        when {
                            members.isEmpty() -> "Just ${desktop.self}"
                            away.isEmpty() -> "All in sync"
                            away.size == 1 -> "${away[0]} isn’t nearby"
                            else -> "${Wording.counted(away.size)} aren’t nearby"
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
                if (airPods != null) {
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
                if (clipboard != null) {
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
                if (members.isNotEmpty()) {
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
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pressable(onOpen, RoundedCornerShape(22.dp), look.colors.card, Modifier.weight(1f).height(44.dp)) { Say("Open OpenGarden", look.type.noteStrong) }
            Pressable(onQuit, RoundedCornerShape(22.dp), look.colors.card, Modifier.height(44.dp)) { Say("Quit", look.type.noteStrong, Modifier.padding(horizontal = 18.dp)) }
        }
    }
}
