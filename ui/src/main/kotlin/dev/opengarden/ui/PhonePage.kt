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

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.DevicePages

/** Another phone or computer's page on a phone: the header card, the tabs under it, the tab, and Send to at the foot. */
@Composable
internal fun TabbedPage(
    view: DevicePageView,
    device: PageDevice,
    pages: DevicePages,
    nav: PageNavigation,
    onBack: () -> Unit,
    onRemove: () -> Unit,
    sections: @Composable ColumnScope.() -> Unit,
) {
    val model = rememberDevicePage(pages, device)
    PhoneDevicePage(model, nav, view.kind, view.remove, onBack, onRemove, sections)
}

/**
 * A device's page on a phone, for a [model] the caller holds: what [DevicePageScreen] shows for
 * another phone or computer.
 */
@Composable
fun PhoneDevicePage(
    model: DevicePageModel,
    nav: PageNavigation,
    kind: String,
    remove: String?,
    onBack: () -> Unit,
    onRemove: () -> Unit,
    sections: @Composable ColumnScope.() -> Unit = {},
) {
    val host = LocalPageHost.current
    if (nav.tab !in model.tabs && model.catalogue != null) nav.open(Category.OVERVIEW)
    if (nav.conversation != null && nav.tab == Category.MESSAGES) {
        ConversationScreen(model, nav)
        return
    }
    Box(Modifier.fillMaxSize()) {
        Ground {
            if (nav.selecting) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RoundButton(Icons.Close, "Stop choosing", { nav.stopSelecting() })
                    Say("${nav.selected.size} selected", look.type.bodyStrong, Modifier.weight(1f), align = TextAlign.Center)
                    Pressable({ selectAll(model, nav) }, RoundedCornerShape(22.dp), look.colors.card, Modifier.height(44.dp)) {
                        Say("Select all", look.type.itemStrong, Modifier.padding(horizontal = 16.dp))
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RoundButton(Icons.Back, "Back to your garden", { if (!nav.back()) onBack() })
                    Say(kind, look.type.label, Modifier.weight(1f), color = look.colors.quiet, align = TextAlign.Center)
                    Spacer(Modifier.size(44.dp))
                }
            }
            Column(Modifier.weight(1f).padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (nav.selecting) SmallCard(model) else HeadCard(model)
                if (model.tabs.size > 1 || hasCameraTab(model)) TabChips(model, nav)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (nav.camera) CameraTab(model, nav, compact = true) else when (nav.tab) {
                        Category.OVERVIEW -> OverviewTab(model, compact = true, remove, onRemove, sections)
                        Category.FILES -> FilesTab(model, nav, compact = true)
                        Category.PHOTOS -> PhotosTab(model, nav, compact = true)
                        Category.MESSAGES -> MessagesTab(model, nav, compact = true)
                        Category.CONTACTS -> ContactsTab(model, nav, compact = true)
                        Category.NOTIFICATIONS -> NotificationsTab(model, compact = true)
                    }
                }
            }
            val sendable = model.takesFiles && host?.canPick == true && !nav.selecting && !nav.camera && nav.tab in setOf(Category.OVERVIEW, Category.FILES, Category.PHOTOS)
            if (sendable) {
                MainButton(
                    "Send to ${Wording.device(model.device.kind)}",
                    { host?.pick { model.send(it, folder = if (nav.tab == Category.FILES) nav.folder.lastOrNull()?.path else null) } },
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
                    icon = Icons.Send,
                )
            } else {
                Spacer(Modifier.height(12.dp))
            }
            if (!sendable) TransferTray(model, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
        }
        if (nav.viewing != null) PhotoViewer(model, nav, compact = true)
    }
}

/** Chooses everything the open tab has loaded. */
private fun selectAll(model: DevicePageModel, nav: PageNavigation) {
    val ids = when (nav.tab) {
        Category.PHOTOS -> model.photos.photos(nav.album).items.map { it.id }
        Category.FILES -> nav.folder.lastOrNull()?.let { folder -> model.files.listing(folder.path).items.filter { !it.folder }.map { it.path } }.orEmpty()
        else -> emptyList()
    }
    nav.selected.clear()
    nav.selected.addAll(ids)
}

/** The header card: the device's picture, name and live state, and its facts as chips. */
@Composable
private fun HeadCard(model: DevicePageModel) {
    Card {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                val tall = model.device.kind == DeviceKind.PHONE
                Box(Modifier.size(width = if (tall) 48.dp else 84.dp, height = 64.dp), contentAlignment = Alignment.Center) {
                    DevicePicture(model.device.picture, Modifier.size(width = if (tall) 48.dp else 84.dp, height = 64.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say(model.name, look.type.name, Modifier.semantics { heading() }, lines = 2)
                    val (where, live) = model.where()
                    Say(where, look.type.note.copy(fontWeight = FontWeight.Medium), color = if (live) look.colors.accent else look.colors.quiet, lines = 1)
                }
            }
            val chips = chips(model)
            if (chips.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) { chips.forEach { Chip(it) } }
            }
        }
    }
}

/** The facts as a phone's chips say them: "82%, charging", "210 GB free", "macOS 27". */
private fun chips(model: DevicePageModel): List<String> {
    val overview = model.overview
    return listOfNotNull(
        overview?.battery?.let { PageWords.battery(it, overview.charging) },
        overview?.storageFree?.let { PageWords.disk(it) + " free" },
        overview?.system ?: model.device.system.takeIf { it.isNotEmpty() },
    )
}

/** The header while choosing: smaller, so the photos have the room. */
@Composable
private fun SmallCard(model: DevicePageModel) {
    Card {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(width = 32.dp, height = 48.dp), contentAlignment = Alignment.Center) {
                DevicePicture(model.device.picture, Modifier.size(width = 32.dp, height = 48.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Say(model.name, look.type.topName, lines = 1)
                val (where, live) = model.where()
                val total = model.photos.photos(null).total
                Say(listOfNotNull(where, total?.let { "${PageWords.count(it)} photos" }).joinToString(" · "), look.type.smallStrong, color = if (live) look.colors.accent else look.colors.quiet, lines = 1)
            }
        }
    }
}
