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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Transfer

/** The icon a tab wears in a list of tabs. */
internal fun tabIcon(category: Category): ImageVector = when (category) {
    Category.OVERVIEW -> Icons.Overview
    Category.FILES -> Icons.Folder
    Category.PHOTOS -> Icons.Photos
    Category.MESSAGES -> Icons.Messages
    Category.CONTACTS -> Icons.Contact
    Category.NOTIFICATIONS -> Icons.Bell
}

/**
 * The device's facts, as label and value: what the side panel lists and a phone's chips say.
 * [version] is this app's own, said on this device's own page only.
 */
internal fun DevicePageModel.facts(version: String? = null): List<Pair<String, String>> {
    val overview = overview
    val facts = mutableListOf<Pair<String, String>>()
    overview?.battery?.let { facts += "Battery" to PageWords.battery(it, overview.charging) }
    overview?.storageFree?.let { facts += "Storage" to PageWords.storage(it, overview.storageTotal) }
    (overview?.system ?: device.system.takeIf { it.isNotEmpty() })?.let { facts += "System" to it }
    overview?.ringer?.let { facts += "Ringer" to PageWords.ringer(it) }
    if (device.own) version?.let { facts += "Version" to "OpenGarden $it" }
    return facts
}

/** Its live state in words, and whether that is good news (said in the accent). */
internal fun DevicePageModel.where(): Pair<String, Boolean> {
    if (device.own) return Wording.device(device.kind).replaceFirstChar { it.uppercase() } to false
    return PageWords.where(device.here, overview?.network, device.lastHere) to device.here
}

/** Whether things can be sent to it: its Files or Photos take them. */
internal val DevicePageModel.takesFiles: Boolean
    get() = !device.own && (can(Category.FILES, Abilities.WRITE) || can(Category.PHOTOS, Abilities.WRITE))

internal val DevicePageModel.rings: Boolean get() = !device.own && can(Category.OVERVIEW, Abilities.RING)

/** The device's picture, in a box the size of its kind: a phone is tall, a computer wide. */
@Composable
internal fun PagePicture(model: DevicePageModel, height: Dp) {
    val width = if (model.device.kind == DeviceKind.PHONE) height * 0.75f else height
    Box(Modifier.size(width = width, height = height), contentAlignment = Alignment.Center) {
        DevicePicture(model.device.picture, Modifier.size(width = width, height = height))
    }
}

/**
 * The side panel on a computer: the device, its state and facts, what is playing, the main
 * actions (and a phone's screen), the tabs as a list, and the transfers at its foot.
 */
@Composable
internal fun SidePanel(model: DevicePageModel, nav: PageNavigation, onSend: () -> Unit, onRing: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    PagePicture(model, 64.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Say(model.name, look.type.sideName, Modifier.semantics { heading() }, lines = 2)
                        val (where, live) = model.where()
                        Say(where, look.type.smallStrong, color = if (live) look.colors.accent else look.colors.quiet, lines = 1)
                    }
                }
                Facts(model)
                Playing(model)
                Actions(model, onSend, onRing)
                ScreenActions(model)
            }
        }
        if (model.tabs.size > 1 || hasCameraTab(model)) TabList(model, nav)
        Box(Modifier.weight(1f))
        TransferTray(model)
    }
}

@Composable
private fun Facts(model: DevicePageModel) {
    val facts = model.facts(LocalPageHost.current?.version)
    if (facts.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val at = model.overview?.at
        if (!model.device.here && !model.device.own && at != null && at > 0) Say(PageWords.asItWas(at), look.type.tiny, color = look.colors.quiet)
        Column {
            for ((label, value) in facts) {
                Row(Modifier.fillMaxWidth().height(28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Say(label, look.type.small, color = look.colors.quiet)
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { Say(value, look.type.smallStrong, lines = 1) }
                }
            }
        }
    }
}

/** What is playing on the device, with play and pause where it can be. */
@Composable
internal fun Playing(model: DevicePageModel) {
    val playing = model.overview?.playing ?: return
    if (!model.device.here) return
    val media = model.can(Category.OVERVIEW, Abilities.MEDIA)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(look.colors.well).padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Say("Playing now", look.type.tiny, color = look.colors.quiet)
            Say(playing.title ?: "Something is playing", look.type.small.copy(fontWeight = FontWeight.SemiBold), lines = 1)
            playingLine(playing)?.let { Say(it, look.type.tiny, color = look.colors.quiet, lines = 2) }
        }
        if (media) {
            val action = if (playing.playing) MediaAction.PAUSE else MediaAction.PLAY
            RoundIcon(if (playing.playing) Icons.Pause else Icons.Play, if (playing.playing) "Pause" else "Play", { model.pages.media(model.id, action) }, size = 36.dp)
        }
    }
}

/** "YouTube Music · on AirPods Pro". */
internal fun playingLine(playing: dev.opengarden.core.pages.Playing): String? =
    listOfNotNull(playing.artist?.takeIf { playing.title != null }, playing.app, playing.output?.let { "on $it" }).joinToString(" · ").takeIf { it.isNotEmpty() }

@Composable
private fun Actions(model: DevicePageModel, onSend: () -> Unit, onRing: () -> Unit) {
    val send = model.takesFiles
    val ring = model.rings
    if (!send && !ring) return
    val away = !model.device.here
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (send) SmallButton("Send files", onSend, Modifier.weight(1f), icon = Icons.Send, strong = true, padding = 6.dp)
            if (ring) SmallButton("Ring", onRing, Modifier.weight(1f), icon = Icons.Ring, enabled = !away, padding = 6.dp)
        }
        if (away) {
            // Its screen buttons, below, wait for it too: one sentence says so for all of them.
            val screen = LocalLive.current?.let { LiveChoices.screen(it, model.id, here = false) } != null
            Say(
                when {
                    ring && screen -> "It can ring and show its screen when it’s back. Files you send wait for it."
                    ring -> "It can ring when it’s back. Files you send wait for it."
                    else -> "Files you send wait for it."
                },
                look.type.tiny,
                color = look.colors.quiet,
            )
        }
    }
}

/** The tabs as a list, with what is unread on Messages and how many on Notifications. */
@Composable
internal fun TabList(model: DevicePageModel, nav: PageNavigation) {
    Column(Modifier.semantics { contentDescription = "On ${model.name}" }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (tab in model.tabs) {
            val chosen = nav.tab == tab && !nav.camera
            val count = when (tab) {
                Category.MESSAGES -> model.unread?.takeIf { it > 0 }
                Category.NOTIFICATIONS -> model.noteCount?.takeIf { it > 0 }
                else -> null
            }
            Pressable(
                { nav.open(tab) },
                RoundedCornerShape(12.dp),
                if (chosen) look.colors.tint else androidx.compose.ui.graphics.Color.Transparent,
                Modifier.fillMaxWidth().height(40.dp),
                gives = false,
                align = Alignment.CenterStart,
                says = PageWords.tab(tab) + (count?.let { if (tab == Category.MESSAGES) ", $it unread" else ", $it" } ?: ""),
            ) {
                Row(Modifier.padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val ink = if (chosen) look.colors.onTint else look.colors.text
                    Icon(tabIcon(tab), ink, 18.dp)
                    Say(PageWords.tab(tab), look.type.item.copy(fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium), Modifier.weight(1f), color = ink)
                    if (count != null) CountBadge(count, strong = tab == Category.MESSAGES)
                }
            }
            if (tab == cameraAfter(model.tabs)) CameraTabRow(model, nav)
        }
    }
}

/** The tabs as a row of chips that scrolls sideways: a phone's page, and a narrow window's. */
@Composable
internal fun TabChips(model: DevicePageModel, nav: PageNavigation, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (tab in model.tabs) {
            ChoiceChip(PageWords.tab(tab), nav.tab == tab && !nav.camera, { nav.open(tab) }, height = 36.dp, big = true)
            if (tab == cameraAfter(model.tabs)) CameraChip(model, nav)
        }
    }
}

/**
 * Copies to and from this device, at the foot of its side panel: what is going now, what waits
 * for it to come back, what arrived, and what didn't, each with what can be done about it.
 */
@Composable
internal fun TransferTray(model: DevicePageModel, modifier: Modifier = Modifier) {
    val host = LocalPageHost.current
    val all = model.mine
    if (all.isEmpty()) return
    val transfers = model.pages.transfers
    val rows = mutableListOf<@Composable () -> Unit>()

    val failed = all.filter { it.state == Transfer.State.FAILED }
    val going = all.filter { it.outgoing && it.state in setOf(Transfer.State.RUNNING, Transfer.State.QUEUED, Transfer.State.PAUSED) }
    val coming = all.filter { !it.outgoing && it.state in setOf(Transfer.State.RUNNING, Transfer.State.QUEUED, Transfer.State.PAUSED) }
    val waiting = all.filter { it.state == Transfer.State.WAITING_FOR_DEVICE }
    val done = all.lastOrNull { it.state == Transfer.State.DONE }

    failed.firstOrNull()?.let { one ->
        rows += {
            TrayRow(
                mark = { RoundMark(Icons.Cancel, look.colors.well, look.colors.danger) },
                title = "${one.name} didn’t ${if (one.outgoing) "go" else "arrive"}",
                line = one.problem ?: "Something went wrong on the way.",
                actions = {
                    SmallButton("Try again", { transfers.retry(one.id); model.refreshTransfers() }, height = 32.dp, small = true)
                },
            )
        }
    }
    for ((group, outgoing) in listOf(going to true, coming to false)) {
        if (group.isEmpty()) continue
        rows += {
            val size = group.sumOf { it.size }
            val doneSoFar = group.sumOf { it.done }
            val paused = group.all { it.state == Transfer.State.PAUSED }
            val what = PageWords.things(group.map { it.name })
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TrayRow(
                    mark = null,
                    title = (if (paused) "Paused: " else if (outgoing) "Sending " else "Copying ") + what,
                    line = (if (outgoing) "To ${model.name}" else "From ${model.name}") + " · " + progress(doneSoFar, size),
                    actions = {
                        if (paused) RoundIcon(Icons.Play, "Go on", { group.forEach { transfers.resume(it.id) }; model.refreshTransfers() }, size = 32.dp, color = look.colors.well)
                        else RoundIcon(Icons.Pause, "Pause ${if (outgoing) "sending" else "copying"}", { group.forEach { transfers.pause(it.id) }; model.refreshTransfers() }, size = 32.dp, color = look.colors.well)
                        RoundIcon(Icons.Cancel, "Cancel ${if (outgoing) "sending" else "copying"}", { group.forEach { transfers.cancel(it.id) }; model.refreshTransfers() }, size = 32.dp, color = look.colors.well)
                    },
                )
                ProgressLine(if (size > 0) doneSoFar.toFloat() / size else 0f)
            }
        }
    }
    if (waiting.isNotEmpty()) {
        rows += {
            TrayRow(
                mark = { RoundMark(Icons.Clock, look.colors.well, look.colors.quiet) },
                title = "${PageWords.things(waiting.map { it.name })} ${if (waiting.size == 1) "waits" else "wait"} for ${model.name}",
                line = "${if (waiting.size == 1) "It goes" else "They go"} when it’s back",
                actions = {
                    RoundIcon(Icons.Cancel, "Cancel sending", { waiting.forEach { transfers.cancel(it.id) }; model.refreshTransfers() }, size = 32.dp, color = look.colors.well)
                },
            )
        }
    }
    if (done != null && rows.size < 2) {
        rows += {
            val local = done.local
            TrayRow(
                mark = { RoundMark(Icons.Done, look.colors.tint, look.colors.accent) },
                title = done.name,
                line = if (done.outgoing) "Sent to ${model.name}" else "Copied to ${host?.here ?: "this device"}",
                actions = {
                    if (!done.outgoing && local != null && host?.reveal != null) SmallButton(host.reveal!!, { host.reveal(local) }, height = 32.dp, small = true)
                    else RoundIcon(Icons.Cancel, "Clear", { transfers.clearFinished(); model.refreshTransfers() }, size = 32.dp, color = look.colors.well)
                },
            )
        }
    }
    if (rows.isEmpty()) return
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(look.colors.card).padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)
            .semantics { contentDescription = "Transfers" },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        rows.take(2).forEachIndexed { index, row ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(look.colors.hairline))
            row()
        }
    }
}

private fun progress(done: Long, size: Long): String {
    val whole = PageWords.size(size)
    val unit = whole.substringAfterLast(' ')
    val part = PageWords.size(done)
    return if (part.substringAfterLast(' ') == unit) "${part.substringBeforeLast(' ')} of $whole" else "$part of $whole"
}

@Composable
private fun TrayRow(mark: (@Composable () -> Unit)?, title: String, line: String, actions: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        mark?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Say(title, look.type.small.copy(fontWeight = FontWeight.SemiBold), lines = 1)
            Say(line, look.type.tiny, color = look.colors.quiet, lines = 2)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
    }
}

/** A narrow window's side panel, folded into a header above the tab: the device, its actions, a phone's screen and its tabs. */
@Composable
internal fun FoldedHead(model: DevicePageModel, nav: PageNavigation, onSend: () -> Unit, onRing: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                PagePicture(model, 52.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Say(model.name, look.type.cardTitle.copy(fontWeight = FontWeight.Bold), Modifier.semantics { heading() }, lines = 1)
                    val (where, live) = model.where()
                    Say(
                        (listOf(where) + model.facts(LocalPageHost.current?.version).filter { it.first != "System" }.map { it.second }).joinToString(" · "),
                        look.type.small,
                        color = if (live) look.colors.accent else look.colors.quiet,
                        lines = 1,
                    )
                }
                if (model.takesFiles) SmallButton("Send files", onSend, icon = Icons.Send, strong = true)
                if (model.rings) SmallButton("Ring", onRing, icon = Icons.Ring, enabled = model.device.here)
            }
        }
        ScreenCard(model)
        if (model.tabs.size > 1 || hasCameraTab(model)) TabChips(model, nav)
    }
}
