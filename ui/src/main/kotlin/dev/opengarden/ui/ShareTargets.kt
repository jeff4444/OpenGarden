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

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.Transfer
import java.io.File

/** A device the system's share menus offer: Android's share sheet, the Mac's Share menu, Windows' Send to. */
data class ShareTarget(
    val id: String,
    val name: String,
    val kind: DeviceKind,
    val picture: PictureOf,
    /** Linked now: what is sent goes at once. Otherwise it waits until the device is back. */
    val here: Boolean,
    /** Its Files take anything. False when only its Photos take things: photos and videos alone. */
    val takesFiles: Boolean,
    /** How it is, in a few words: "Connected · Wi-Fi", "Away · last here 5 minutes ago". */
    val line: String,
)

/**
 * What every share menu offers and does, so they agree: the garden's devices that take files (as
 * their Files or Photos say), those here first, and sending through the same transfers as a
 * device's page, so what is sent shows in the app, waits for a device that is away and survives the
 * app closing.
 */
object ShareTargets {

    /** The other devices that take files, those linked now first, then by name. */
    fun of(state: Member.State, pages: DevicePages, now: Long = System.currentTimeMillis()): List<ShareTarget> =
        state.devices
            .filter { it.id != state.selfId && it.kind != DeviceKind.EARBUDS }
            .mapNotNull { record ->
                val catalogue = pages.catalogue(record.id) ?: return@mapNotNull null
                val files = catalogue.offer(Category.FILES)?.abilities?.contains(Abilities.WRITE) == true
                val photos = catalogue.offer(Category.PHOTOS)?.abilities?.contains(Abilities.WRITE) == true
                if (!files && !photos) return@mapNotNull null
                val here = record.id in state.linked
                ShareTarget(
                    id = record.id,
                    name = record.name,
                    kind = record.kind,
                    picture = PictureOf(record),
                    here = here,
                    takesFiles = files,
                    line = if (here) "Connected · Wi-Fi" else "Away · " + Wording.lastHere(state.lastHere[record.id], now).replaceFirstChar { it.lowercase() },
                )
            }
            .sortedWith(compareBy({ !it.here }, { it.name.lowercase() }))

    /**
     * Where each file goes on [target], by name: on a phone photos and videos go to its gallery
     * and the rest to Download; a computer keeps everything in Downloads. A device whose Photos
     * alone take things gets photos and videos only; the rest is left out ([refused]).
     */
    fun plan(target: ShareTarget, names: List<String>): Plan {
        val into = LinkedHashMap<Destination, MutableList<Int>>()
        val refused = mutableListOf<Int>()
        names.forEachIndexed { index, name ->
            val media = PageWords.isPicture(name)
            val where = when {
                !target.takesFiles -> if (media) Destination.GALLERY else null
                media && target.kind == DeviceKind.PHONE -> Destination.GALLERY
                else -> Destination.DOWNLOADS
            }
            if (where == null) refused += index else into.getOrPut(where) { mutableListOf() } += index
        }
        return Plan(into, refused)
    }

    /** Which of the names go where (by their place in the list), and those [target] can't take. */
    data class Plan(val into: Map<Destination, List<Int>>, val refused: List<Int>)

    /** Sends [files] to [target] as [plan] says, through the transfers every page uses. */
    fun send(pages: DevicePages, target: ShareTarget, files: List<File>): List<Transfer> {
        val plan = plan(target, files.map { it.name })
        return plan.into.flatMap { (to, indexes) -> pages.transfers.send(target.id, indexes.map(files::get), to) }
    }

    /** What to tell the person once [count] things are on their way to [target]. */
    fun said(target: ShareTarget, count: Int, refused: Int = 0): String {
        val them = if (count == 1) "it" else "them"
        val main = when {
            count == 0 -> "${target.name} takes only photos and videos."
            target.here -> "Sending ${things(count)} to ${target.name}."
            else -> "${target.name} is away. It gets $them when it’s back."
        }
        return if (refused > 0 && count > 0) "$main ${if (refused == 1) "One file was" else "${Wording.counted(refused)} files were"} left out: it takes only photos and videos." else main
    }

    /** "it", "2 files". */
    private fun things(count: Int) = if (count == 1) "it" else "${Wording.counted(count).lowercase()} files"

    /** Where a set of transfers stands, for a notification or a share sheet: null while one is still to finish. */
    fun settled(transfers: List<Transfer>): Transfer.State? {
        if (transfers.isEmpty()) return null
        val states = transfers.map { it.state }
        return when {
            states.any { it == Transfer.State.QUEUED || it == Transfer.State.RUNNING || it == Transfer.State.PAUSED } -> null
            states.any { it == Transfer.State.WAITING_FOR_DEVICE } -> Transfer.State.WAITING_FOR_DEVICE
            states.any { it == Transfer.State.FAILED } -> Transfer.State.FAILED
            states.all { it == Transfer.State.CANCELLED } -> Transfer.State.CANCELLED
            else -> Transfer.State.DONE
        }
    }
}
