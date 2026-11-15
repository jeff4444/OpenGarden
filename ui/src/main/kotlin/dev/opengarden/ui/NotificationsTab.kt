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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Note

/** What is showing in the device's notification shade, by app, with dismiss, reply and the apps' own buttons. */
@Composable
internal fun NotificationsTab(model: DevicePageModel, compact: Boolean) {
    Gate(model, Category.NOTIFICATIONS, compact) {
        Watching(model, Category.NOTIFICATIONS)
        val notes = model.notes
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val shown = (notes.notes as? Load.Ready)?.value
            if (!compact) PaneHead("Notifications", shown?.let { if (it.isEmpty()) "On ${model.name}" else "${PageWords.count(it.size)} showing on ${model.name}" })
            if (!model.device.here) AwayCard(model.name, PageWords.awayTab(Category.NOTIFICATIONS, null))
            when (val state = notes.notes) {
                Load.Loading -> Fetching(PageWords.getting(Category.NOTIFICATIONS, model.name))
                is Load.Failed -> if (!state.away) Trouble(state.words, notes::reload)
                is Load.Ready -> if (state.value.isEmpty()) Empty("Nothing new on ${model.name}.") else {
                    val groups = state.value.sortedByDescending { it.posted }.groupBy { it.app }
                    LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        items(groups.entries.toList(), key = { it.key }) { (app, list) ->
                            AppGroup(model, app, list, compact)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppGroup(model: DevicePageModel, app: String, list: List<Note>, compact: Boolean) {
    val icon = rememberPicture("${model.id}/app/$app") { model.pages.appIcon(model.id, app) }
    Column(Modifier.widthIn(max = 720.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon != null) PictureBox(icon, look.colors.well, RoundedCornerShape(6.dp), Modifier.size(20.dp))
            else Face(list.first().appName, 20.dp)
            Say(list.first().appName, look.type.label, Modifier.semantics { heading() }, color = look.colors.quiet)
            if (list.size > 1) CountBadge(list.size, strong = false, small = true)
        }
        Card {
            list.forEachIndexed { index, note ->
                if (index > 0) Hairline(inset = 16.dp)
                NoteRow(model, note, compact)
            }
        }
    }
}

@Composable
private fun NoteRow(model: DevicePageModel, note: Note, compact: Boolean) {
    val notes = model.notes
    val replies = model.can(Category.NOTIFICATIONS, Abilities.REPLY)
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                note.title?.let { Say(it, look.type.item.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), lines = 1) }
                note.text?.let { Say(it, look.type.small, color = look.colors.quiet, lines = if (compact) 3 else 2) }
            }
            if (note.posted > 0) Say(PageWords.last(note.posted), look.type.tiny, Modifier.padding(top = 2.dp), color = look.colors.quiet)
            if (note.dismissable) RoundIcon(Icons.Cancel, "Dismiss", { notes.dismiss(note) }, size = 28.dp, color = look.colors.well)
        }
        if (replies && note.actions.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (action in note.actions) {
                    SmallButton(action.title, {
                        if (action.reply) {
                            notes.replying = note.key to action.index
                            notes.reply = ""
                        } else notes.act(note, action.index)
                    }, height = 32.dp)
                }
            }
        }
        val replying = notes.replying
        if (replying != null && replying.first == note.key) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TypeBox(notes.reply, { notes.reply = it }, "Reply", Modifier.weight(1f), onDone = { notes.sendReply(note, replying.second) })
                RoundIcon(Icons.Up, "Send reply", { notes.sendReply(note, replying.second) }, color = look.colors.accent, tint = look.colors.onAccent, enabled = notes.reply.isNotBlank())
            }
        }
    }
}
