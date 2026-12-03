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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Remote
import dev.opengarden.core.pages.Root
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch

/** A device's Files: its places, a folder at a time, with open, Save to and drop in. */
@Composable
internal fun FilesTab(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    Gate(model, Category.FILES, compact) {
        Watching(model, Category.FILES)
        val files = model.files
        when (val roots = files.roots) {
            Load.Loading -> Column {
                if (!compact) PaneHead("Files", null)
                Fetching(PageWords.getting(Category.FILES, model.name))
            }
            is Load.Failed -> Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (!compact) PaneHead("Files", null)
                when {
                    roots.away -> AwayCard(model.name, "Its files show when it’s back.")
                    roots.needs -> AskHere(model, Category.FILES, roots.words, files::reloadRoots)
                    else -> Trouble(roots.words, files::reloadRoots)
                }
            }
            is Load.Ready -> {
                // A computer has a folder open: the first place, until another is chosen. Not one its
                // system asks about first (a Mac's Desktop): its places show then, as on a phone,
                // so the person there isn't asked before anyone here picked that folder.
                val opening = roots.value.firstOrNull()?.takeIf { !it.asks }
                if (!compact && nav.folder.isEmpty() && opening != null) nav.folder = listOf(opening)
                if (nav.folder.isEmpty()) PlacesList(model, nav, roots.value, compact) else Folder(model, nav, roots.value, compact)
            }
        }
    }
}

/**
 * A phone's first Files screen, and a computer's whose first place asks first: the device's places,
 * and its newest files. Places that ask aren't looked in until picked.
 */
@Composable
private fun PlacesList(model: DevicePageModel, nav: PageNavigation, roots: List<Root>, compact: Boolean) {
    val files = model.files
    LaunchedEffect(roots) { files.findRecent(roots.filter { !it.asks }) }
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (!compact) PaneHead("Files", null)
        if (!model.device.here) AwayCard(model.name, PageWords.awayTab(Category.FILES, model.overview?.at?.takeIf { it > 0 }?.let { PageWords.moment(it) }))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GroupHead(PageWords.storageName(model.device.kind), Modifier.padding(start = 6.dp))
            Card {
                roots.forEachIndexed { index, root ->
                    if (index > 0) Hairline(inset = 60.dp)
                    val total = if (root.asks) null else files.listing(root.path).let { listing -> listing.total ?: listing.items.size.takeIf { listing.state is Load.Ready } }
                    Pressable({ nav.folder = listOf(root) }, RoundedCornerShape(0.dp), look.colors.card, Modifier.fillMaxWidth().height(56.dp), gives = false, align = Alignment.CenterStart) {
                        Row(Modifier.padding(start = 16.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            FileMark(FileEntry(root.path, root.name, folder = true), null)
                            Say(root.name, look.type.bodyStrong, Modifier.weight(1f), lines = 1)
                            if (total != null) Say(PageWords.items(total), look.type.small, color = look.colors.quiet)
                            Icon(Icons.Chevron, look.colors.faint, 16.dp)
                        }
                    }
                }
            }
        }
        if (files.recent.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GroupHead("Recent", Modifier.padding(start = 6.dp))
                Card {
                    files.recent.forEachIndexed { index, (entry, root) ->
                        if (index > 0) Hairline(inset = 60.dp)
                        FileRow(model, nav, entry, compact = true, where = root.name)
                    }
                }
            }
        }
    }
}

/** One folder: where it is, its places as chips on a computer, and what is in it. */
@Composable
private fun Folder(model: DevicePageModel, nav: PageNavigation, roots: List<Root>, compact: Boolean) {
    val files = model.files
    val here = nav.folder.lastOrNull() ?: return
    val listing = files.listing(here.path)
    val writes = model.can(Category.FILES, Abilities.WRITE)
    val host = LocalPageHost.current
    val searching = files.found
    val shown = searching ?: listing
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!compact) {
                val count = shown.total ?: shown.items.size
                val size = shown.items.filter { !it.folder }.sumOf { it.size }
                PaneHead(
                    if (searching != null) "Search" else here.name,
                    when {
                        shown.state !is Load.Ready -> null
                        searching != null -> "${PageWords.items(count)} for “${files.query}”"
                        size > 0 -> "${PageWords.items(count)} · ${PageWords.size(size)}"
                        else -> PageWords.items(count)
                    },
                    above = { Crumbs(model, nav) },
                ) {
                    if (model.can(Category.FILES, Abilities.SEARCH)) SearchButton(files.query, files::search, "Search files")
                    SmallButton(if (nav.selecting) "Done" else "Select", { if (nav.selecting) nav.stopSelecting() else nav.selecting = true }, color = look.colors.card)
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (root in roots) ChoiceChip(root.name, nav.folder.firstOrNull()?.path == root.path, { nav.folder = listOf(root); files.search("") })
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) { Crumbs(model, nav) }
                    SmallButton(if (nav.selecting) "Done" else "Select", { if (nav.selecting) nav.stopSelecting() else nav.selecting = true }, color = look.colors.card, height = 36.dp)
                }
            }
            if (!model.device.here) AwayCard(model.name, PageWords.awayTab(Category.FILES, model.overview?.at?.takeIf { it > 0 }?.let { PageWords.moment(it) }))
            val hovering = nav.hovering != null
            val drop = if (writes && host != null && !compact) host.dropTarget(
                hover = { nav.hovering = it },
                drop = { dropped -> nav.hovering = null; model.send(dropped, folder = here.path) },
            ) else Modifier
            when (val state = shown.state) {
                Load.Loading -> Fetching(PageWords.getting(Category.FILES, model.name))
                is Load.Failed -> when {
                    state.away -> Empty("This folder shows when ${model.name} is back.")
                    state.needs -> AskHere(model, Category.FILES, state.words, shown::reload)
                    else -> Trouble(state.words, shown::reload)
                }
                is Load.Ready -> if (shown.items.isEmpty()) {
                    Box(drop.fillMaxWidth().lit(hovering, look.colors.accent, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(look.colors.card)) {
                        Empty(if (searching != null) "Nothing on ${model.name} matches “${files.query}”." else "Nothing in ${here.name} yet." + if (writes && !compact) " Drop files here to put them there." else "")
                    }
                } else {
                    FileList(model, nav, shown, compact, drop.weight(1f, fill = false).lit(hovering, look.colors.accent, RoundedCornerShape(24.dp)))
                }
            }
            if (nav.selecting) Spacer(Modifier.height(72.dp))
        }
        val dropping = nav.hovering
        if (dropping != null && !compact) {
            DropPill(PageWords.dropPill(dropping, here.name, model.name, !model.device.here), Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp))
        }
        if (nav.selecting) {
            val chosen = shown.items.filter { it.path in nav.selected && !it.folder }
            SelectBar(
                model,
                chosen.size,
                onSave = {
                    chosen.forEach { model.pages.transfers.fetch(model.id, Remote.FileAt(it.path), it.name, it.size) }
                    model.refreshTransfers()
                    nav.stopSelecting()
                },
                onSendTo = { target ->
                    chosen.forEach { model.pages.transfers.copy(model.id, Remote.FileAt(it.path), it.name, it.size, target.id) }
                    model.refreshTransfers()
                    nav.stopSelecting()
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

/** Where the open folder is: "Phone storage › Download › Receipts". Each step but the last goes back to it. */
@Composable
private fun Crumbs(model: DevicePageModel, nav: PageNavigation) {
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        val steps = listOf<Root?>(null) + nav.folder
        steps.forEachIndexed { index, step ->
            if (index > 0) Icon(Icons.Chevron, look.colors.faint, 12.dp)
            val last = index == steps.lastIndex
            val words = step?.name ?: PageWords.storageName(model.device.kind)
            if (last) Say(words, look.type.small.copy(fontWeight = FontWeight.SemiBold), lines = 1)
            else Pressable({ nav.folder = nav.folder.take(index) }, RoundedCornerShape(8.dp), Color.Transparent, Modifier.height(24.dp), gives = false) {
                Say(words, look.type.smallStrong, Modifier.padding(horizontal = 2.dp), color = look.colors.quiet, lines = 1)
            }
        }
    }
}

/** A computer's list with Name, Size and Modified; a phone's with the size and date under each name. */
@Composable
private fun FileList(model: DevicePageModel, nav: PageNavigation, listing: Paged<FileEntry>, compact: Boolean, modifier: Modifier) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(look.colors.card)) {
        if (!compact) {
            Row(Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Say("Name", look.type.tinyLabel, Modifier.weight(1f), color = look.colors.quiet)
                Say("Size", look.type.tinyLabel, Modifier.width(110.dp), color = look.colors.quiet)
                Say("Modified", look.type.tinyLabel, Modifier.width(130.dp), color = look.colors.quiet)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(look.colors.hairline))
        }
        LazyColumn(Modifier.fillMaxWidth()) {
            itemsIndexed(listing.items, key = { _, entry -> entry.path }) { index, entry ->
                if (index > 0) Box(Modifier.padding(start = if (compact) 60.dp else 64.dp, end = if (compact) 0.dp else 20.dp).fillMaxWidth().height(1.dp).background(look.colors.hairline))
                FileRow(model, nav, entry, compact, chosenFiles = { listing.items.filter { it.path in nav.selected && !it.folder } })
                if (index == listing.items.lastIndex && listing.hasMore) LaunchedEffect(listing.items.size) { listing.loadMore() }
            }
            item { Spacer(Modifier.height(if (compact) 0.dp else 12.dp)) }
        }
    }
}

/** One file or folder. A folder opens; a file opens here, or is chosen while choosing. */
@Composable
private fun FileRow(model: DevicePageModel, nav: PageNavigation, entry: FileEntry, compact: Boolean, where: String? = null, chosenFiles: () -> List<FileEntry> = { emptyList() }) {
    val host = LocalPageHost.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var opening by remember(entry.path) { mutableStateOf<String?>(null) }
    val thumbnail = if (entry.thumbnail) rememberPicture("${model.id}/file/${entry.path}/${entry.modified}") { model.pages.fileThumbnail(model.id, entry, 96) } else null
    val chosen = entry.path in nav.selected
    val open: () -> Unit = {
        when {
            nav.selecting -> if (!entry.folder) nav.toggle(entry.path)
            entry.folder -> {
                model.files.search("")
                nav.folder = nav.folder + Root(entry.path, entry.name)
            }
            else -> {
                opening = "Getting it from ${model.name}…"
                scope.launch {
                    opening = runCatching { model.pages.open(model.id, entry).await() }.fold({ file -> host?.open(file); null }, { failure(it, model.name).words })
                }
            }
        }
    }
    val size = if (entry.folder) entry.items?.let(PageWords::items) ?: "Folder" else PageWords.size(entry.size)
    val modified = if (entry.modified > 0) PageWords.modified(entry.modified) else ""
    // A file can be dragged out onto this computer; when chosen ones are, all of them go.
    val drag = if (entry.folder || host == null) Modifier else host.dragSource {
        val files = if (chosen) chosenFiles().ifEmpty { listOf(entry) } else listOf(entry)
        files.map { DragItem(model.id, Remote.FileAt(it.path), it.name, it.size) }
    }
    Pressable(open, RoundedCornerShape(0.dp), if (chosen) look.colors.tint else look.colors.card, drag.fillMaxWidth().height(if (compact) 60.dp else 52.dp), gives = false, align = Alignment.CenterStart) {
        Row(Modifier.padding(horizontal = if (compact) 16.dp else 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp)) {
            if (nav.selecting && !entry.folder) ChooseMark(chosen, onCard = true)
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FileMark(entry, thumbnail)
                if (compact) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Say(entry.name, look.type.bodyStrong, lines = 1)
                        val line = opening ?: listOfNotNull(size, where, modified.takeIf { it.isNotEmpty() }?.let { if (where != null && it.startsWith("Today, ")) it.removePrefix("Today, ") else it }).joinToString(" · ")
                        Say(line, look.type.small, color = look.colors.quiet, lines = 1)
                    }
                } else {
                    Say(entry.name, look.type.item, Modifier.weight(1f), lines = 1)
                }
            }
            if (!compact) {
                Say(size, look.type.small, Modifier.width(110.dp), color = look.colors.quiet, lines = 1)
                Say(opening ?: modified, look.type.small, Modifier.width(130.dp), color = look.colors.quiet, lines = 1)
            } else if (entry.folder) {
                Icon(Icons.Chevron, look.colors.faint, 16.dp)
            }
        }
    }
}

/** The round mark that says whether a photo or file is chosen. */
@Composable
internal fun ChooseMark(chosen: Boolean, onCard: Boolean = false) {
    val ring = if (onCard) look.colors.track else Color.White
    Box(
        Modifier.size(24.dp).clip(CircleShape)
            .background(if (chosen) look.colors.accent else if (onCard) Color.Transparent else Color(0x2E111113))
            .then(Modifier.lit(true, if (chosen) Color.White else ring, CircleShape)),
        contentAlignment = Alignment.Center,
    ) {
        if (chosen) Icon(Icons.Done, Color.White, 14.dp)
    }
}

/** The search button, which turns into a box to type in while searching. */
@Composable
internal fun SearchButton(query: String, onSearch: (String) -> Unit, says: String) {
    var open by remember { mutableStateOf(query.isNotEmpty()) }
    var typed by remember { mutableStateOf(query) }
    if (!open) {
        RoundIcon(Icons.Search, says, { open = true })
    } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TypeBox(typed, { typed = it }, says, Modifier.width(220.dp), icon = Icons.Search, color = look.colors.card, onDone = { onSearch(typed) })
            RoundIcon(Icons.Cancel, "Stop searching", { typed = ""; open = false; onSearch("") })
        }
    }
}

/**
 * The bar while choosing: Save to this device, and Send to… another one, which goes straight
 * between those two devices.
 */
@Composable
internal fun SelectBar(model: DevicePageModel, count: Int, onSave: () -> Unit, onSendTo: (SendTarget) -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val host = LocalPageHost.current
    var choosing by remember { mutableStateOf(false) }
    val targets = model.device.others
    Box(modifier.padding(bottom = if (compact) 0.dp else 4.dp)) {
        Row(
            Modifier.then(if (compact) Modifier.fillMaxWidth() else Modifier.width(440.dp))
                .shadow(14.dp, RoundedCornerShape(28.dp), clip = false)
                .clip(RoundedCornerShape(28.dp)).background(look.colors.card).padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val here = if (compact) "here" else "to ${host?.here ?: "this device"}"
            Pressable(onSave, RoundedCornerShape(22.dp), look.colors.accent, Modifier.weight(1f).height(52.dp), enabled = count > 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Save, look.colors.onAccent, 18.dp)
                    Say("Save $here", look.type.bodyStrong, color = look.colors.onAccent, lines = 1)
                }
            }
            if (targets.isNotEmpty()) {
                Pressable({ choosing = !choosing }, RoundedCornerShape(22.dp), look.colors.well, Modifier.weight(1f).height(52.dp), enabled = count > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Send, look.colors.text, 18.dp)
                        Say("Send to…", look.type.bodyStrong, lines = 1)
                    }
                }
            }
        }
        if (choosing) {
            Popup(alignment = Alignment.BottomEnd, offset = androidx.compose.ui.unit.IntOffset(0, -180), onDismissRequest = { choosing = false }) {
                Column(
                    Modifier.width(260.dp).shadow(14.dp, RoundedCornerShape(20.dp), clip = false).clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(vertical = 6.dp),
                ) {
                    Say("Send straight to", look.type.tinyLabel, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = look.colors.quiet)
                    for (target in targets) {
                        Pressable({ choosing = false; onSendTo(target) }, RoundedCornerShape(0.dp), look.colors.card, Modifier.fillMaxWidth().height(52.dp), gives = false, align = Alignment.CenterStart) {
                            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                DevicePicture(target.picture, Modifier.size(32.dp))
                                Column {
                                    Say(target.name, look.type.item, lines = 1)
                                    Say(if (target.here) "Here" else "Away: it gets them when it’s back", look.type.tiny, color = if (target.here) look.colors.accent else look.colors.quiet, lines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
