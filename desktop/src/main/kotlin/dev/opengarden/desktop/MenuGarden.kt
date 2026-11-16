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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.ui.LiveChoice
import dev.opengarden.ui.LiveChoices
import dev.opengarden.ui.begin
import dev.opengarden.ui.liveChanges
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Catalogue
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.PageListener
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.PageWords
import dev.opengarden.ui.Wording
import kotlinx.coroutines.launch
import java.io.File

/**
 * What the menu bar panel shows of the garden and can do to it, kept up to date while the panel
 * is open: each phone and computer with its battery, Ring and Send, what's being sent to it, its
 * screen and the sessions running with it ([live]), and what another device is playing.
 */
@Composable
fun rememberMenuQuick(
    pages: DevicePages,
    state: Member.State,
    host: Host,
    /** Opens the window at that device's page. */
    open: (String) -> Unit,
    /** Files were dropped on a device. */
    dropped: () -> Unit = {},
    live: Live? = null,
): MenuQuick {
    val scope = rememberCoroutineScope()
    var heard by remember { mutableStateOf(0) }
    DisposableEffect(pages) {
        val listening = pages.listen(object : PageListener {
            override fun catalogueChanged(device: String, catalogue: Catalogue?) { scope.launch { heard++ } }
            override fun overviewChanged(device: String, overview: Overview) { scope.launch { heard++ } }
            override fun transfersChanged(transfers: List<Transfer>) { scope.launch { heard++ } }
        })
        onDispose { listening.close() }
    }
    val sessions = liveChanges(live)
    // What a row or the Playing card says for now: asking a device, or why it didn't start.
    val said = remember { mutableStateMapOf<String, String>() }
    val start: (String, String, LiveChoice) -> Unit = { slot, device, choice ->
        val name = state.devices.firstOrNull { it.id == device }?.name ?: "That device"
        when {
            live == null -> {}
            !choice.ready -> said[slot] = choice.needs ?: "$name is away. Try again when it’s back."
            else -> {
                said[slot] = PageWords.asking(name)
                scope.launch {
                    val failed = live.begin(device, name, choice)
                    if (failed == null) said.remove(slot) else said[slot] = failed
                }
            }
        }
    }
    val saying = said.toMap()
    return remember(heard, state, sessions, saying, live) {
        MenuGarden.quick(pages, state, host, open, dropped, live, host.desktop.self, saying, start)
    }
}

internal object MenuGarden {
    /**
     * The panel's view of the garden. [live] adds each phone's screen, Play here and the sessions
     * running; [here] is what this computer calls itself; [said] is what [start] last said, by
     * device (a row) or "play:" and the device (the Playing card).
     */
    fun quick(
        pages: DevicePages,
        state: Member.State,
        host: Host?,
        open: (String) -> Unit,
        dropped: () -> Unit = {},
        live: Live? = null,
        here: String = "this Mac",
        said: Map<String, String> = emptyMap(),
        start: (slot: String, device: String, LiveChoice) -> Unit = { _, _, _ -> },
    ): MenuQuick {
        val others = state.devices
            .filter { it.id != state.selfId && it.kind != DeviceKind.EARBUDS }
            .sortedWith(compareBy({ it.id !in state.linked }, { it.name.lowercase() }))
        val transfers = pages.transfers.all
        val playing = others.asSequence()
            .filter { it.id in state.linked && pages.catalogue(it.id)?.offer(Category.OVERVIEW)?.abilities?.contains(Abilities.MEDIA) == true }
            .mapNotNull { record -> pages.overview(record.id)?.let { record to it } }
            .filter { (_, overview) -> overview.playing != null }
            .sortedWith(compareBy({ !it.second.playing!!.playing }, { -it.second.at }))
            .firstOrNull()
            ?.let { (record, overview) ->
                val now = overview.playing!!
                // Its sound (or its picture too) coming here now: the card says so, with Stop.
                val session = live?.sessions?.firstOrNull { it.peer == record.id && !it.sending && it.kind == Kind.APP }
                MenuPlaying(
                    device = record.id,
                    where = if (session != null) "From ${record.name}" else (if (now.playing) "Playing on " else "Paused on ") + record.name,
                    title = now.title ?: now.app ?: "Something",
                    line = listOfNotNull(now.artist, now.app.takeIf { now.title != null }).joinToString(" · ").ifEmpty { null },
                    playing = now.playing,
                    here = live?.let { LiveChoices.playHere(it, record.id, here = true) }?.let(::show),
                    picture = live?.let { LiveChoices.withPicture(it, record.id, here = true) }?.let(::show),
                    session = session?.let { running -> PageWords.session(running, here)?.let { MenuSession(running.id, it) } },
                    said = said["play:${record.id}"],
                )
            }
        val devices = others.map { record ->
            val linked = record.id in state.linked
            val catalogue = pages.catalogue(record.id)
            val overview = pages.overview(record.id).takeIf { linked }
            // A session the Playing card doesn't already say: its screen here, or this computer's there.
            val session = live?.let { LiveChoices.running(it, record.id) }
                ?.firstOrNull { it.sending || it.kind != Kind.APP || playing?.device != record.id }
            MenuDevice(
                id = record.id,
                name = record.name,
                live = linked,
                line = if (linked) line(overview) + cameraInUse(live, record.id) else Wording.lastHere(state.lastHere[record.id]),
                canRing = linked && catalogue?.offer(Category.OVERVIEW)?.abilities?.contains(Abilities.RING) == true,
                canSend = catalogue?.offer(Category.FILES) != null,
                sending = sending(transfers.filter { it.outgoing && it.device == record.id && it.from == null }),
                screen = live?.let { LiveChoices.screen(it, record.id, linked) }?.let(::show),
                session = session?.let { running -> PageWords.session(running, here)?.let { MenuSession(running.id, it) } },
                said = said[record.id],
            )
        }
        return MenuQuick(
            devices = devices,
            playing = playing,
            ring = { id -> pages.ring(id) },
            send = { id -> if (host != null) pick(host) { files -> send(pages, id, files) } },
            drop = { id, files ->
                send(pages, id, files)
                dropped()
            },
            open = open,
            media = { id, action -> pages.media(id, action) },
            // Each asks afresh, so a press acts on what the device says now.
            show = { id -> live?.let { LiveChoices.screen(it, id, id in state.linked) }?.let { start(id, id, it) } },
            playHere = { id, picture ->
                live?.let { if (picture) LiveChoices.withPicture(it, id, id in state.linked) else LiveChoices.playHere(it, id, id in state.linked) }
                    ?.let { start("play:$id", id, it) }
            },
            stop = { session -> live?.stop(session) },
        )
    }

    private fun show(choice: LiveChoice) = MenuShow(choice.ready, choice.needs)

    /** "78% · Charging · Wi-Fi"; "Connected · Wi-Fi" when the battery isn't known. */
    private fun line(overview: Overview?): String {
        val battery = overview?.battery ?: return "Connected · Wi-Fi"
        return listOfNotNull("$battery%", "Charging".takeIf { overview.charging == true }, "Wi-Fi").joinToString(" · ")
    }

    /** What's going to a device that isn't finished, in a few words, with how far it is. */
    private fun sending(going: List<Transfer>): MenuSending? {
        val open = going.filter { it.state in setOf(Transfer.State.QUEUED, Transfer.State.RUNNING, Transfer.State.PAUSED, Transfer.State.WAITING_FOR_DEVICE) }
        if (open.isEmpty()) return null
        val what = if (open.size == 1) open[0].name else if (open.all { PageWords.isPicture(it.name) }) "${Wording.counted(open.size)} photos" else "${Wording.counted(open.size)} files"
        val size = open.sumOf { it.size.coerceAtLeast(0) }
        return when {
            open.all { it.state == Transfer.State.WAITING_FOR_DEVICE } -> MenuSending("$what, when it’s back", null)
            open.all { it.state == Transfer.State.PAUSED } -> MenuSending("$what, paused", if (size > 0) open.sumOf { it.done }.toFloat() / size else null)
            else -> MenuSending("Sending $what", if (size > 0) (open.sumOf { it.done }.toFloat() / size).coerceIn(0f, 1f) else null)
        }
    }

    /** Pictures go to the device's photos, anything else to its Downloads, as from its page. */
    private fun send(pages: DevicePages, id: String, files: List<File>) {
        if (files.isEmpty()) return
        val to = if (files.all { PageWords.isPicture(it.name) }) Destination.GALLERY else Destination.DOWNLOADS
        pages.transfers.send(id, files, to)
    }

    /** The system's file chooser, with the app in front so it isn't behind another app's window. */
    private fun pick(host: Host, then: (List<File>) -> Unit) {
        host.comeForward()
        java.awt.EventQueue.invokeLater {
            val chooser = java.awt.FileDialog(null as java.awt.Frame?, "Choose files to send", java.awt.FileDialog.LOAD).apply { isMultipleMode = true }
            chooser.isVisible = true
            val files = chooser.files.orEmpty().toList()
            if (files.isNotEmpty()) then(files)
        }
    }
}
