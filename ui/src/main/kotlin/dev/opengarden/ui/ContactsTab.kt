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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Contact

/** A device's contacts, A to Z, with search; read only. */
@Composable
internal fun ContactsTab(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    Gate(model, Category.CONTACTS, compact) {
        val contacts = model.contacts
        val list = contacts.list
        val open = list.items.firstOrNull { it.id == nav.contact }
        if (compact && open != null) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SmallButton("All contacts", { nav.contact = null }, icon = Icons.Back, color = look.colors.card, height = 36.dp)
                ContactCard(model, open)
            }
            return@Gate
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!compact) PaneHead("Contacts", list.total?.let { "${PageWords.count(it)} on ${model.name}" } ?: "On ${model.name}")
            if (!model.device.here) AwayCard(model.name, PageWords.awayTab(Category.CONTACTS, model.overview?.at?.takeIf { it > 0 }?.let { PageWords.moment(it) }))
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(
                    (if (compact) Modifier.fillMaxWidth() else Modifier.width(320.dp)).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    var typed by remember { mutableStateOf(contacts.query) }
                    TypeBox(typed, { typed = it; contacts.search(it) }, "Search contacts", Modifier.fillMaxWidth(), icon = Icons.Search, color = look.colors.card)
                    when (val state = list.state) {
                        Load.Loading -> Fetching(PageWords.getting(Category.CONTACTS, model.name))
                        is Load.Failed -> if (state.away) Empty("Contacts show when ${model.name} is back.") else Trouble(state.words, list::reload)
                        is Load.Ready -> if (list.items.isEmpty()) Empty(if (contacts.query.isBlank()) "No contacts on ${model.name}." else "No one matches “${contacts.query}”.")
                        else AToZ(model, nav, list, compact, Modifier.weight(1f, fill = false))
                    }
                }
                if (!compact) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        val shown = open ?: list.items.firstOrNull()
                        if (shown != null) ContactCard(model, shown)
                    }
                }
            }
        }
    }
}

@Composable
private fun AToZ(model: DevicePageModel, nav: PageNavigation, list: Paged<Contact>, compact: Boolean, modifier: Modifier) {
    val items = list.items
    LazyColumn(modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(vertical = 8.dp)) {
        items(items.size, key = { items[it].id }) { index ->
            val contact = items[index]
            val letter = letterOf(contact.name)
            if (index == 0 || letterOf(items[index - 1].name) != letter) {
                Say(letter, look.type.tinyLabel, Modifier.padding(start = 18.dp, top = if (index == 0) 4.dp else 12.dp, bottom = 4.dp).semantics { heading() }, color = look.colors.quiet)
            }
            val chosen = !compact && (nav.contact ?: items.firstOrNull()?.id) == contact.id
            Pressable({ nav.contact = contact.id }, RoundedCornerShape(14.dp), if (chosen) look.colors.tint else Color.Transparent, Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = 48.dp), gives = false, align = Alignment.CenterStart) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ContactFace(model, contact, 36.dp)
                    Say(contact.name, look.type.item, color = if (chosen) look.colors.onTint else look.colors.text, lines = 1)
                }
            }
            if (index == items.lastIndex && list.hasMore) LaunchedEffect(items.size) { list.loadMore() }
        }
    }
}

private fun letterOf(name: String): String = name.firstOrNull()?.uppercaseChar()?.takeIf { it.isLetter() }?.toString() ?: "#"

/** A contact's picture where the device has one, else their initials. */
@Composable
private fun ContactFace(model: DevicePageModel, contact: Contact, size: Dp) {
    if (contact.photo) {
        val picture = rememberPicture("${model.id}/contact/${contact.id}") { model.pages.contactPhoto(model.id, contact, 128) }
        if (picture != null) {
            PictureBox(picture, look.colors.well, CircleShape, Modifier.size(size))
            return
        }
    }
    Face(contact.name, size)
}

/** One contact: their face and name, then their numbers and addresses. */
@Composable
private fun ContactCard(model: DevicePageModel, contact: Contact) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ContactFace(model, contact, 64.dp)
            Say(contact.name, look.type.name, Modifier.semantics { heading() })
        }
        val rows = contact.phones.map { (it.label ?: "Phone") to it.value } + contact.emails.map { (it.label ?: "Email") to it.value }
        if (rows.isEmpty()) Say("No numbers or addresses.", look.type.note, color = look.colors.quiet)
        rows.forEachIndexed { index, (label, value) ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(look.colors.hairline))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say(label.replaceFirstChar { it.uppercase() }, look.type.small, color = look.colors.quiet)
                Say(value, look.type.body.copy(fontWeight = FontWeight.Medium))
            }
        }
    }
}
