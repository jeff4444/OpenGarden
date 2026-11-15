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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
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
 * is open: each phone and computer with its battery, Ring and Send, what's being sent to it, and
 * what another device is playing.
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
    return remember(heard, state) { MenuGarden.quick(pages, state, host, open, dropped) }
}

internal object MenuGarden {
    fun quick(pages: DevicePages, state: Member.State, host: Host, open: (String) -> Unit, dropped: () -> Unit = {}): MenuQuick {
        val others = state.devices
            .filter { it.id != state.selfId && it.kind != DeviceKind.EARBUDS }
            .sortedWith(compareBy({ it.id !in state.linked }, { it.name.lowercase() }))
        val transfers = pages.transfers.all
        val devices = others.map { record ->
            val live = record.id in state.linked
            val catalogue = pages.catalogue(record.id)
            val overview = pages.overview(record.id).takeIf { live }
            MenuDevice(
                id = record.id,
                name = record.name,
                live = live,
                line = if (live) line(overview) else Wording.lastHere(state.lastHere[record.id]),
                canRing = live && catalogue?.offer(Category.OVERVIEW)?.abilities?.contains(Abilities.RING) == true,
                canSend = catalogue?.offer(Category.FILES) != null,
                sending = sending(transfers.filter { it.outgoing && it.device == record.id && it.from == null }),
            )
        }
        val playing = others.asSequence()
            .filter { it.id in state.linked && pages.catalogue(it.id)?.offer(Category.OVERVIEW)?.abilities?.contains(Abilities.MEDIA) == true }
            .mapNotNull { record -> pages.overview(record.id)?.let { record to it } }
            .filter { (_, overview) -> overview.playing != null }
            .sortedWith(compareBy({ !it.second.playing!!.playing }, { -it.second.at }))
            .firstOrNull()
            ?.let { (record, overview) ->
                val now = overview.playing!!
                MenuPlaying(
                    device = record.id,
                    where = (if (now.playing) "Playing on " else "Paused on ") + record.name,
                    title = now.title ?: now.app ?: "Something",
                    line = listOfNotNull(now.artist, now.app.takeIf { now.title != null }).joinToString(" · ").ifEmpty { null },
                    playing = now.playing,
                )
            }
        return MenuQuick(
            devices = devices,
            playing = playing,
            ring = { id -> pages.ring(id) },
            send = { id -> pick(host) { files -> send(pages, id, files) } },
            drop = { id, files ->
                send(pages, id, files)
                dropped()
            },
            open = open,
            media = { id, action -> pages.media(id, action) },
        )
    }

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
