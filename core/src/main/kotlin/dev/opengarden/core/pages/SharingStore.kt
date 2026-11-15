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
 * allowed on that device"; a source that still needs its permission says so in the catalogue).
 */
internal class SharingStore(
    private val folder: File,
    private val sources: Sources,
    /** Called when a switch changes, to send the catalogue again. */
    private val switched: () -> Unit,
    /** Called by [clearKept]. */
    private val clear: () -> Unit,
) : Sharing {

    @Serializable private data class Switches(val off: Set<Category> = emptySet(), val on: Set<Category> = emptySet())
    @Serializable private data class Recent(val uses: List<Access> = emptyList())

    private val switchesFile = File(folder, "sharing.json")
    private val recentFile = File(folder, "recent.json")
    private var off: Set<Category>
    private val uses = ArrayList<Access>()

    init {
        folder.mkdirs()
        off = runCatching { Wire.json.decodeFromString<Switches>(switchesFile.readText()).off }.getOrDefault(emptySet())
        runCatching { uses += Wire.json.decodeFromString<Recent>(recentFile.readText()).uses.take(KEEP) }
    }

    override val offerable: Set<Category> get() = Category.entries.filter { sources.of(it) != null }.toSet()

    override fun shared(category: Category): Boolean = category in offerable && synchronized(this) { category !in off }

    override fun setShared(category: Category, on: Boolean) {
        val changed = synchronized(this) {
            val now = if (on) off - category else off + category
            if (now == off) return
            off = now
            save(switchesFile, Wire.json.encodeToString(Switches(off = now)))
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
    }
}
