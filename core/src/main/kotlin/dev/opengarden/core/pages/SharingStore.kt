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

package dev.opengarden.core.pages

import kotlinx.serialization.Serializable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * This device's switches and who has looked, kept in [folder] between runs. Every category this
 * device can offer is shared until the person switches it off (the plan's "shared once it's
 * allowed on that device"; a source that still needs its permission says so in the catalogue),
 * but for those a new install starts waiting ([startOff]): off until the person chooses.
 */
internal class SharingStore(
    private val folder: File,
    private val sources: Sources,
    /** Called when a switch changes, to send the catalogue again. */
    private val switched: () -> Unit,
    /** Called by [clearKept]. */
    private val clear: () -> Unit,
) : Sharing {

    private val switchesFile = File(folder, SWITCHES)
    private val recentFile = File(folder, "recent.json")
    private var switches: Switches
    private val uses = ArrayList<Access>()

    init {
        folder.mkdirs()
        switches = runCatching { Wire.json.decodeFromString<Switches>(switchesFile.readText()) }.getOrDefault(Switches())
        runCatching { uses += Wire.json.decodeFromString<Recent>(recentFile.readText()).uses.take(KEEP) }
    }

    override val offerable: Set<Category> get() = Category.entries.filter { sources.of(it) != null }.toSet()

    override fun shared(category: Category): Boolean = category in offerable && synchronized(this) { category !in switches.off }

    override fun waiting(category: Category): Boolean = category in offerable && synchronized(this) { category in switches.waiting }

    override fun setShared(category: Category, on: Boolean) {
        val changed = synchronized(this) {
            val now = switches.turned(category, on)
            if (now == switches) return
            switches = now
            save(switchesFile, Wire.json.encodeToString(now))
            true
        }
        if (changed) switched()
    }

    override fun recent(): List<Access> = synchronized(this) { uses.toList() }

    override fun clearKept() = clear()

    /**
     * [device] used [category] just now. One use is one look: asking again within a few minutes
     * (the next page of photos, another thumbnail) is the same look.
     */
    fun used(device: String, category: Category, at: Long = System.currentTimeMillis()) {
        if (category == Category.OVERVIEW) return
        synchronized(this) {
            val last = uses.firstOrNull { it.device == device && it.category == category }
            if (last != null && at - last.at < SAME_LOOK_MS) return
            uses.add(0, Access(device, category, at))
            while (uses.size > KEEP) uses.removeAt(uses.size - 1)
            save(recentFile, Wire.json.encodeToString(Recent(uses.toList())))
        }
    }

    /** The devices this remembers uses by. */
    fun known(): Set<String> = synchronized(this) { uses.map { it.device }.toSet() }

    /** A device taken out of the garden: its uses go with it. */
    fun forget(device: String) {
        synchronized(this) {
            if (uses.removeAll { it.device == device }) save(recentFile, Wire.json.encodeToString(Recent(uses.toList())))
        }
    }

    private fun save(file: File, text: String) {
        val fresh = File(folder, file.name + ".new")
        runCatching {
            fresh.writeText(text)
            Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { fresh.delete() }
    }

    companion object {
        /** How many uses the page lists. */
        const val KEEP = 50
        private const val SAME_LOOK_MS = 10 * 60_000L
        private const val SWITCHES = "sharing.json"

        /**
         * A new install's first switches, written before its device services first run:
         * [categories] wait, off until the person chooses. Where switches are kept already (an
         * install from before, with its own choices), nothing is written.
         */
        fun startOff(folder: File, categories: Set<Category>) {
            val file = File(folder, SWITCHES)
            if (file.exists() || categories.isEmpty()) return
            folder.mkdirs()
            file.writeText(Wire.json.encodeToString(Switches(off = categories, waiting = categories)))
        }
    }
}

/**
 * The switches as kept. [waiting] are off because nobody has chosen yet (a new install's); they
 * are in [off] too, so an older version reading this keeps them off. [on] is unused, kept so a
 * file written by an older version still reads.
 */
@Serializable
internal data class Switches(
    val off: Set<Category> = emptySet(),
    val on: Set<Category> = emptySet(),
    val waiting: Set<Category> = emptySet(),
) {
    /** The person turned [category] on or off: a choice, so it no longer waits. */
    fun turned(category: Category, on: Boolean) = copy(off = if (on) off - category else off + category, waiting = waiting - category)
}

@Serializable private data class Recent(val uses: List<Access> = emptyList())
