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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Sharing
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch

/**
 * A device's Overview. On a computer: its battery, storage and what is playing as cards, then the
 * settings it has today ([sections], which the app passes in), then the way out. On a phone the
 * facts are already in the header card, so it starts with what is playing.
 */
@Composable
internal fun OverviewTab(model: DevicePageModel, compact: Boolean, remove: String?, onRemove: () -> Unit, sections: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(if (compact) 14.dp else 18.dp),
    ) {
        if (!compact) PaneHead(if (model.device.own) model.name else "Overview", model.device.about)
        if (!model.device.here && !model.device.own) {
            AwayCard(model.name, PageWords.awayTab(Category.OVERVIEW, model.overview?.at?.takeIf { it > 0 }?.let { PageWords.moment(it) }))
        }
        if (model.device.own) {
            OwnSections(model, compact)
        } else if (compact) {
            PhoneOverview(model)
        } else {
            Cards(model)
        }
        sections()
        if (remove != null) {
            if (!compact) Spacer(Modifier.weight(1f))
            if (compact) PlainButton(remove, onRemove, color = look.colors.danger)
            else Pressable(onRemove, RoundedCornerShape(24.dp), look.colors.card, Modifier.height(48.dp)) {
                Say(remove, look.type.bodyStrong, Modifier.padding(horizontal = 22.dp), color = look.colors.danger)
            }
        }
    }
}

/** The facts as cards: battery, storage, what is playing. */
@Composable
private fun Cards(model: DevicePageModel) {
    val overview = model.overview
    val cards = mutableListOf<@Composable (Modifier) -> Unit>()
    overview?.battery?.let { level ->
        cards += { modifier ->
            FactCard("Battery", "$level%", PageWords.batteryState(level, overview.charging), modifier) {
                ProgressLine(level / 100f, height = 6.dp)
            }
        }
    }
    overview?.storageFree?.let { free ->
        cards += { modifier ->
            val total = overview.storageTotal
            FactCard("Storage", PageWords.disk(free), if (total != null) "Free of ${PageWords.disk(total)}" else "Free", modifier) {
                if (total != null && total > 0) ProgressLine(1f - free.toFloat() / total, height = 6.dp, color = look.colors.quiet)
            }
        }
    }
    val playing = overview?.playing?.takeIf { model.device.here }
    if (playing != null) {
        cards += { modifier ->
            Column(modifier.clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Say("Playing now", look.type.label, color = look.colors.quiet)
                Say(playing.title ?: "Something is playing", look.type.cardTitle, lines = 1)
                playingLine(playing)?.let { Say(it, look.type.small, color = look.colors.quiet, lines = 1) }
                if (model.can(Category.OVERVIEW, Abilities.MEDIA)) MediaButtons(model, playing.playing)
            }
        }
    }
    if (cards.isEmpty()) {
        if (overview == null) Fetching(PageWords.getting(null, model.name))
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (card in cards) card(Modifier.weight(1f).heightIn(min = 150.dp))
        repeat(3 - cards.size) { Spacer(Modifier.weight(1f)) }
    }
}

@Composable
private fun FactCard(label: String, big: String, under: String, modifier: Modifier, bar: @Composable () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(24.dp)).background(look.colors.card).padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Say(label, look.type.label, color = look.colors.quiet)
        Say(big, look.type.pageTitle, lines = 1)
        Say(under, look.type.small, color = look.colors.quiet, lines = 1)
        Box(Modifier.padding(top = 4.dp)) { bar() }
    }
}

@Composable
private fun MediaButtons(model: DevicePageModel, playing: Boolean) {
    Row(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RoundIcon(Icons.Previous, "Previous", { model.pages.media(model.id, MediaAction.PREVIOUS) }, size = 36.dp, color = look.colors.well)
        RoundIcon(
            if (playing) Icons.Pause else Icons.Play,
            if (playing) "Pause" else "Play",
            { model.pages.media(model.id, if (playing) MediaAction.PAUSE else MediaAction.PLAY) },
            size = 36.dp,
            color = look.colors.accent,
            tint = look.colors.onAccent,
        )
        RoundIcon(Icons.Next, "Next", { model.pages.media(model.id, MediaAction.NEXT) }, size = 36.dp, color = look.colors.well)
    }
}

/** A phone looking at another device: what is playing, its screen, and Ring. */
@Composable
private fun PhoneOverview(model: DevicePageModel) {
    val playing = model.overview?.playing?.takeIf { model.device.here }
    if (playing != null) {
        Card {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Say("Playing now", look.type.label, color = look.colors.quiet)
                Say(playing.title ?: "Something is playing", look.type.cardTitle, lines = 1)
                playingLine(playing)?.let { Say(it, look.type.small, color = look.colors.quiet, lines = 1) }
                if (model.can(Category.OVERVIEW, Abilities.MEDIA)) MediaButtons(model, playing.playing)
            }
        }
    }
    ScreenCard(model)
    if (model.rings) RingRow(model)
}

@Composable
private fun RingRow(model: DevicePageModel) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var said by remember { mutableStateOf<String?>(null) }
    Card {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say("Ring ${model.name}", look.type.bodyStrong)
                Say(said ?: if (model.device.here) "A loud sound to find it, even in silent mode" else "It can ring when it’s back", look.type.small, color = look.colors.quiet)
            }
            PillButton("Ring", {
                scope.launch {
                    said = runCatching { model.pages.ring(model.id).await() }.fold({ "Ringing. Stop it on ${model.name}." }, { failure(it, model.name).words })
                }
            }, strong = false)
        }
    }
}

/** Rings the device and says how that went, for a computer's Ring button. */
internal fun DevicePageModel.ring(said: (String) -> Unit) {
    scope.launch {
        said(runCatching { pages.ring(id).await() }.fold({ "Ringing. Stop it on $name." }, { failure(it, name).words }))
    }
}

// ---- This device's own page ----

/** Which categories the switches list, in the order the plan names them. */
private val shareable = listOf(Category.FILES, Category.PHOTOS, Category.CONTACTS, Category.NOTIFICATIONS, Category.MESSAGES)

/** "Shared with your garden" and "Who looked", on this device's own page. */
@Composable
internal fun OwnSections(model: DevicePageModel, compact: Boolean) {
    val sharing = LocalSharing.current ?: return
    SharedWithGarden(sharing, Wording.device(model.device.kind), model.device.kind, model.device.others.associate { it.id to it.name })
    WhoLooked(sharing, model.device.others.associate { it.id to it.name })
}

/**
 * A switch for each category this device can offer, and the Screen switch where it has live
 * sessions ([LocalLive]). Switching one on asks first where the platform does ([PageHost.asksBeforeSharing]:
 * a phone says what it would read and where it goes); elsewhere Messages asks, plainly, because
 * the other devices can then read and send them. [kind] is this device's: a phone also has the
 * switch that lets its computers open its apps on a screen of their own.
 */
@Composable
fun SharedWithGarden(sharing: Sharing, self: String, kind: DeviceKind? = null, names: Map<String, String> = emptyMap()) {
    // The switches aren't observable; this counts changes so the screen draws them again.
    var changes by remember { mutableIntStateOf(0) }
    var asking by remember { mutableStateOf(false) }
    val offered = shareable.filter { it in sharing.offerable }
    val host = LocalPageHost.current
    val live = LocalLive.current?.takeIf { it.hasScreenSwitch() || it.hasCameraSwitch() }
    if (offered.isEmpty() && live == null) return
    Section("Shared with your garden") {
        @Suppress("UNUSED_EXPRESSION") changes
        offered.forEachIndexed { index, category ->
            if (index > 0) Hairline(inset = 16.dp)
            val on = sharing.shared(category)
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(tabIcon(category), look.colors.quiet, 18.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say(PageWords.tab(category), look.type.bodyStrong)
                    Say(shareLine(category, on, self, sharing.waiting(category)), look.type.small, color = look.colors.quiet)
                }
                Toggle(on, "Share ${PageWords.tab(category).lowercase()}", { want ->
                    when {
                        // The platform asks, and switches it on itself if the answer is yes.
                        want && host?.asksBeforeSharing == true -> host.sharingTurningOn(category) { changes++ }
                        want && category == Category.MESSAGES -> asking = true
                        else -> {
                            sharing.setShared(category, want)
                            changes++
                        }
                    }
                })
            }
            // Where Files shares only the folders the person chose, they are listed under its switch.
            if (category == Category.FILES && on) SharedFolderRows()
            val keeps = host?.keepsPhotoPlaces
            if (category == Category.PHOTOS && on && keeps != null) PhotoPlaces(keeps) { want ->
                host.keepPhotoPlaces(want)
                changes++
            }
        }
        if (live != null && live.hasScreenSwitch()) ScreenSwitches(live, self, phone = kind == DeviceKind.PHONE, first = offered.isEmpty())
        if (live != null && live.hasCameraSwitch()) CameraSwitch(live, self, names, first = offered.isEmpty() && !live.hasScreenSwitch())
        if (kind == DeviceKind.PHONE) CameraWindowRow(first = offered.isEmpty() && live == null)
    }
    if (asking) {
        ConfirmSheet(
            title = "Let your other devices read and send your messages?",
            body = "They can read the conversations on $self and send messages from it, as if typed here. You can switch this off again at any time.",
            yes = "Share messages",
            onYes = {
                asking = false
                sharing.setShared(Category.MESSAGES, true)
                changes++
            },
            onNo = { asking = false },
            danger = false,
        )
    }
}

/**
 * Under Photos, where this device can leave it out ([PageHost.keepsPhotoPlaces]): whether the
 * originals sent from here keep where they were taken.
 */
@Composable
private fun PhotoPlaces(keeps: Boolean, onChange: (Boolean) -> Unit) {
    Hairline(inset = 46.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 46.dp, end = 14.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say("Keep where photos were taken", look.type.bodyStrong)
            Say(if (keeps) "Photos sent from here still say where each was taken" else "Left out of the photos sent from here", look.type.small, color = look.colors.quiet)
        }
        Toggle(keeps, "Keep where photos were taken", onChange)
    }
}

private fun shareLine(category: Category, on: Boolean, self: String, waiting: Boolean): String = if (!on) {
    if (waiting) "Not shared yet. Your other devices can ask for it" else "Not shared: your other devices don’t see this tab"
} else when (category) {
    Category.FILES -> "Your other devices can browse and send files"
    Category.PHOTOS -> "Your other devices can see and save photos"
    Category.CONTACTS -> "Your other devices can look people up"
    Category.NOTIFICATIONS -> "Your other devices see what shows on $self"
    Category.MESSAGES -> "Your other devices can read and send messages"
    Category.OVERVIEW -> "Battery, storage and what is playing"
}

/** Recent uses of this device by the others, newest first, so nothing happens unseen. */
@Composable
fun WhoLooked(sharing: Sharing, names: Map<String, String>) {
    var cleared by remember { mutableStateOf(false) }
    val recent = remember(sharing) { sharing.recent() }
    Section("Who looked") {
        if (recent.isEmpty()) {
            Say("No other device has looked yet.", look.type.note, Modifier.padding(16.dp), color = look.colors.quiet)
        } else {
            recent.take(8).forEachIndexed { index, access ->
                if (index > 0) Hairline(inset = 16.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(tabIcon(access.category), look.colors.quiet, 18.dp)
                    Say(PageWords.looked(access, names[access.device] ?: "Another device"), look.type.note, Modifier.weight(1f))
                }
            }
        }
        Hairline(inset = 16.dp)
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say("Kept from your other devices", look.type.bodyStrong)
                Say(if (cleared) "Cleared. Pages fill in again as you open them." else "Lists and thumbnails, so their pages open fast", look.type.small, color = look.colors.quiet)
            }
            if (!cleared) PillButton("Clear", { sharing.clearKept(); cleared = true }, strong = false)
        }
    }
}
