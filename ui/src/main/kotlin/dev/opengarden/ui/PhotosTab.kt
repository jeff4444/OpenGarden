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

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.Remote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext

/** One line of the grid: a day's heading, or a row of photos. */
private sealed interface GridLine {
    data class Day(val words: String) : GridLine
    data class Pictures(val photos: List<Photo>, val first: Boolean) : GridLine
}

/** Photos and videos by day, with the albums as chips, Select, Save to and drop in. */
@Composable
internal fun PhotosTab(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    Gate(model, Category.PHOTOS, compact) {
        Watching(model, Category.PHOTOS)
        val photos = model.photos
        val list = photos.photos(nav.album)
        val away = !model.device.here
        val asOf = model.overview?.at?.takeIf { away && it > 0 }?.let { PageWords.moment(it) }
        val host = LocalPageHost.current
        val writes = model.can(Category.PHOTOS, Abilities.WRITE) || model.can(Category.FILES, Abilities.WRITE)
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 16.dp)) {
                if (!compact) {
                    PaneHead("Photos", list.total?.let { PageWords.photos(it, asOf) } ?: list.items.size.takeIf { it > 0 }?.let { PageWords.photos(it, asOf) }) {
                        SmallButton(if (nav.selecting) "Done" else "Select", { if (nav.selecting) nav.stopSelecting() else nav.selecting = true }, color = look.colors.card)
                    }
                }
                val albums = (photos.albums as? Load.Ready)?.value.orEmpty()
                // On a phone, choosing gives the photos the room.
                if ((albums.isNotEmpty() || compact) && !(compact && nav.selecting)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ChoiceChip("All photos", nav.album == null, { nav.album = null })
                            for (album in albums) ChoiceChip(album.name, nav.album == album.id, { nav.album = album.id })
                        }
                        if (compact && !nav.selecting) SmallButton("Select", { nav.selecting = true }, color = look.colors.card, height = 34.dp)
                    }
                }
                if (away) AwayCard(model.name, PageWords.awayTab(Category.PHOTOS, asOf))
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (val state = list.state) {
                        Load.Loading -> Fetching(PageWords.getting(Category.PHOTOS, model.name))
                        is Load.Failed -> when {
                            state.away -> Empty("Its photos show when ${model.name} is back.")
                            state.needs -> AskHere(model, Category.PHOTOS, state.words, list::reload)
                            else -> Trouble(state.words, list::reload)
                        }
                        is Load.Ready -> if (list.items.isEmpty()) Empty("No photos on ${model.name} yet.") else Grid(model, nav, list, compact, Modifier.fillMaxSize())
                    }
                }
                if (writes && !compact && !nav.selecting) {
                    val drop = host?.dropTarget(hover = { nav.hovering = it }, drop = { nav.hovering = null; model.send(it) }) ?: Modifier
                    DropZone(PageWords.photoZone(model.name, away), drop, lit = nav.hovering != null)
                }
            }
            if (nav.selecting) {
                val chosen = list.items.filter { it.id in nav.selected }
                SelectBar(
                    model,
                    chosen.size,
                    onSave = {
                        chosen.forEach { model.pages.transfers.fetch(model.id, Remote.PhotoOf(it.id), photoName(it), it.size ?: 0) }
                        model.refreshTransfers()
                        nav.stopSelecting()
                    },
                    onSendTo = { target ->
                        chosen.forEach { model.pages.transfers.copy(model.id, Remote.PhotoOf(it.id), photoName(it), it.size ?: 0, target.id) }
                        model.refreshTransfers()
                        nav.stopSelecting()
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (compact) 12.dp else 0.dp),
                    compact = compact,
                )
            }
        }
    }
}

/** What a photo is called when it is saved: its own name, or one made from when it was taken. */
internal fun photoName(photo: Photo): String = photo.name ?: run {
    val stamp = java.time.Instant.ofEpochMilli(photo.taken).atZone(java.time.ZoneId.systemDefault())
    val made = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").format(stamp)
    (if (photo.video) "VID_" else "IMG_") + made + if (photo.video) ".mp4" else ".jpg"
}

@Composable
private fun Grid(model: DevicePageModel, nav: PageNavigation, list: Paged<Photo>, compact: Boolean, modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val gap = if (compact) 4.dp else 6.dp
        val across = if (compact) 3 else ((maxWidth + gap) / (100.dp + gap)).toInt().coerceIn(3, 10)
        val lines = buildList {
            var day: String? = null
            var row = mutableListOf<Photo>()
            var first = true
            fun flush() {
                if (row.isNotEmpty()) add(GridLine.Pictures(row, first))
                row = mutableListOf()
                first = false
            }
            for (photo in list.items) {
                val words = PageWords.day(photo.taken)
                if (words != day) {
                    flush()
                    add(GridLine.Day(words))
                    day = words
                    first = true
                }
                row += photo
                if (row.size == across) flush()
            }
            flush()
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(gap)) {
            items(lines.size) { index -> Column {
                when (val line = lines[index]) {
                    is GridLine.Day -> GroupHead(line.words, Modifier.padding(top = if (index == 0) 0.dp else 10.dp, bottom = 2.dp, start = if (compact) 6.dp else 0.dp))
                    is GridLine.Pictures -> Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        for (photo in line.photos) Cell(model, nav, photo, list, Modifier.weight(1f))
                        repeat(across - line.photos.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                if (index == lines.lastIndex) {
                    if (list.hasMore) LaunchedEffect(list.items.size) { list.loadMore() }
                    // Under the last row: why there are no more yet.
                    val more = list.more
                    if (more is Load.Failed) {
                        Say(
                            if (more.away) "Older photos show when ${model.name} is back." else more.words,
                            look.type.small,
                            Modifier.padding(start = 2.dp, top = 8.dp),
                            color = look.colors.quiet,
                        )
                    }
                }
            } }
            if (nav.selecting) item { Spacer(Modifier.height(84.dp)) }
        }
    }
}

@Composable
private fun Cell(model: DevicePageModel, nav: PageNavigation, photo: Photo, list: Paged<Photo>, modifier: Modifier) {
    val picture = rememberPicture("${model.id}/photo/${photo.id}") { model.pages.photoThumbnail(model.id, photo, 256) }
    val chosen = photo.id in nav.selected
    // Until its thumbnail arrives, a photo is a plain grey square (paler for an away device's that
    // this device didn't keep): colours would look like pictures that aren't there.
    val placeholder = if (!model.device.here) look.colors.track.copy(alpha = 0.55f) else look.colors.track
    val shape = RoundedCornerShape(10.dp)
    val says = (if (photo.video) "Video" else "Photo") + ", " + PageWords.clock(photo.taken) +
        (photo.durationMs?.let { ", " + PageWords.length(it) } ?: "") + (if (chosen) ", chosen" else "")
    // A photo can be dragged out onto this computer; when chosen ones are, all of them go.
    val host = LocalPageHost.current
    val drag = host?.dragSource {
        val photos = if (chosen) list.items.filter { it.id in nav.selected }.ifEmpty { listOf(photo) } else listOf(photo)
        photos.map { DragItem(model.id, Remote.PhotoOf(it.id), photoName(it), it.size ?: 0) }
    } ?: Modifier
    Pressable(
        { if (nav.selecting) nav.toggle(photo.id) else nav.viewing = photo },
        shape,
        Color.Transparent,
        drag.then(modifier).aspectRatio(1f),
        gives = false,
        says = says,
    ) {
        PictureBox(picture, placeholder, shape, Modifier.fillMaxSize().then(if (chosen) Modifier.border(3.dp, look.colors.accent, shape) else Modifier)) {
            if (photo.video && photo.durationMs != null) {
                Say(
                    PageWords.length(photo.durationMs!!),
                    look.type.badge,
                    Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color(0x8C111113)).padding(horizontal = 5.dp, vertical = 1.dp),
                    color = Color.White,
                )
            }
            if (nav.selecting) Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) { ChooseMark(chosen) }
        }
    }
}

/**
 * A photo opened full size: the preview the size of the screen, with Save to here. Over the
 * whole page, dark in both modes, as pictures are best seen.
 */
@Composable
internal fun PhotoViewer(model: DevicePageModel, nav: PageNavigation, compact: Boolean) {
    val photo = nav.viewing ?: return
    val host = LocalPageHost.current
    val list = model.photos.photos(nav.album).items
    val at = list.indexOfFirst { it.id == photo.id }
    val thumbnail = KeptPictures.get("${model.id}/photo/${photo.id}")
    val preview by produceState<Load<ImageBitmap>>(Load.Loading, photo.id) {
        value = try {
            val bytes = model.pages.preview(model.id, photo, 2048).await()
            val image = withContext(Dispatchers.Default) { host?.image(bytes) }
            if (image != null) Load.Ready(image) else Load.Failed("This photo can’t be shown here. Save it to open it.")
        } catch (e: Throwable) {
            failure(e, model.name)
        }
    }
    // Dark to the very edges, its buttons clear of the phone's status bar and gesture bar.
    Column(Modifier.fillMaxSize().background(look.colors.ink).windowInsetsPadding(WindowInsets.safeDrawing).semantics { contentDescription = "Photo viewer" }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundIcon(Icons.Close, "Close", { nav.viewing = null }, color = Color(0x33FFFFFF), tint = Color.White)
            Column(Modifier.weight(1f)) {
                Say(PageWords.day(photo.taken) + ", " + PageWords.clock(photo.taken), look.type.bodyStrong, color = Color.White, lines = 1)
                Say(listOfNotNull(photo.name, photo.size?.let(PageWords::size), photo.durationMs?.let(PageWords::length)).joinToString(" · "), look.type.small, color = look.colors.onInk, lines = 1)
            }
            Pressable(
                {
                    model.pages.transfers.fetch(model.id, Remote.PhotoOf(photo.id), photoName(photo), photo.size ?: 0)
                    model.refreshTransfers()
                },
                RoundedCornerShape(20.dp),
                look.colors.accent,
                Modifier.height(40.dp),
            ) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Save, look.colors.onAccent, 16.dp)
                    Say(if (compact) "Save here" else "Save to ${host?.here ?: "this device"}", look.type.itemStrong, color = look.colors.onAccent)
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (compact) 0.dp else 72.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            when (val shown = preview) {
                is Load.Ready -> Image(shown.value, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                else -> {
                    if (thumbnail != null) Image(thumbnail, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit, alpha = 0.6f)
                    val words = when (shown) {
                        is Load.Failed -> if (shown.away) "Opening a photo full size needs ${model.name} back." else shown.words
                        else -> "Getting it from ${model.name}"
                    }
                    Say(words, look.type.note, Modifier.clip(RoundedCornerShape(16.dp)).background(Color(0x99000000)).padding(horizontal = 16.dp, vertical = 10.dp), color = Color.White, align = TextAlign.Center)
                }
            }
            if (photo.video && preview is Load.Ready) {
                Say("Save the video to play it", look.type.small, Modifier.align(Alignment.BottomCenter).padding(12.dp).clip(RoundedCornerShape(12.dp)).background(Color(0x99000000)).padding(horizontal = 12.dp, vertical = 6.dp), color = Color.White)
            }
        }
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            if (at > 0) RoundIcon(Icons.Back, "Previous photo", { nav.viewing = list[at - 1] }, color = Color(0x33FFFFFF), tint = Color.White) else Spacer(Modifier.height(40.dp))
            if (at in 0 until list.lastIndex) RoundIcon(Icons.Chevron, "Next photo", { nav.viewing = list[at + 1] }, color = Color(0x33FFFFFF), tint = Color.White)
        }
    }
}
