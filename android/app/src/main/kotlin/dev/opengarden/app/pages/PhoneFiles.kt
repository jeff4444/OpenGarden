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

package dev.opengarden.app.pages

import android.os.SystemClock
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.FilesSource
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sort
import dev.opengarden.ui.SharedFolders
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The phone's Files page: in the full build its shared storage (Download, DCIM, Documents,
 * Pictures, Music, Movies and Recordings) under All files access, in the Play build the folders
 * the person picked. Nothing else is offered: no app data, no system folders, nothing hidden.
 *
 * How the files are reached is the build's [FilesAccess]; this is what both do alike: asking,
 * one page of a folder at a time, folders first, and where a file sent here goes.
 */
class PhoneFiles(private val phone: PhoneSources) : FilesSource {

    private val receiving = Receiving(phone)
    internal val access: FilesAccess = filesAccess(phone)

    override fun readiness(): Pair<Readiness, String?> =
        access.missing()?.let { Readiness.NEEDS_PERMISSION to it } ?: (Readiness.READY to null)

    override fun abilities(): Set<String> = setOf(Abilities.WRITE, Abilities.SEARCH)

    override fun roots(): List<Root> {
        phone.need(this)
        return access.roots()
    }

    override fun list(path: String, sort: Sort, cursor: String?, limit: Int): Page<FileEntry> {
        phone.need(this)
        val all = listing(path, sort)
        val from = (cursor?.toIntOrNull() ?: 0).coerceIn(0, all.size)
        val to = minOf(all.size, from + limit.coerceAtLeast(1))
        return Page(access.entries(all.subList(from, to)), next = if (to < all.size) to.toString() else null, total = all.size)
    }

    private class Listing(val stamp: Long, val at: Long, val items: List<Item>)

    /** The last few folders listed, so the pages of one folder don't each read and sort it again. */
    private val listings = ConcurrentHashMap<String, Listing>()

    private fun listing(path: String, sort: Sort): List<Item> {
        val key = "$path\u0000$sort"
        val now = SystemClock.elapsedRealtime()
        val stamp = access.stamp(path)
        listings[key]?.let { if (stamp != null && it.stamp == stamp && now - it.at < LISTING_KEPT_MS) return it.items }
        val children = access.children(path)
        val byName = compareBy<Item, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        val order = when (sort) {
            Sort.NAME -> byName
            Sort.MODIFIED -> compareByDescending<Item> { it.modified }.then(byName)
            Sort.SIZE -> compareByDescending<Item> { it.size }.then(byName)
        }
        val sorted = children.sortedWith(compareBy<Item> { !it.folder }.then(order))
        if (listings.size >= LISTINGS_KEPT) listings.clear()
        if (stamp != null) listings[key] = Listing(stamp, now, sorted)
        return sorted
    }

    override fun stat(path: String): FileEntry {
        phone.need(this)
        return access.stat(path)
    }

    override fun search(query: String, cursor: String?, limit: Int): Page<FileEntry> {
        phone.need(this)
        if (query.isBlank()) return Page(emptyList())
        return access.search(query.trim(), cursor, limit)
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
        phone.need(this)
        return access.thumbnail(path, size)
    }

    override fun read(path: String, offset: Long): InputStream {
        phone.need(this)
        return phone.locks.holding(access.open(path, offset))
    }

    override fun write(name: String, size: Long, mime: String?, to: Destination, folder: String?): Incoming = when (to) {
        Destination.GALLERY -> receiving.intoGallery(name, size, mime)
        Destination.DOWNLOADS -> receiving.intoDownloads(name, size, mime)
        Destination.FOLDER -> {
            phone.need(this)
            access.intoFolder(folder ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Which folder on ${phone.name()}?"), name, size, mime)
        }
    }

    /** "Ask on Pixel 6a" for Files, where this build asks its own way; false where [PhoneAsker] does. */
    internal fun ask(): Boolean = access.ask()

    /** The folders the person chose, for the phone's own page; null in a build that shares all of storage. */
    val folders: SharedFolders? get() = access.folders

    companion object {
        private const val LISTING_KEPT_MS = 30_000L
        private const val LISTINGS_KEPT = 8

        /** A file in shared storage as the page lists it, read from the file system. */
        internal fun entry(file: File): FileEntry {
            val folder = file.isDirectory
            val mime = if (folder) null else Receiving.mimeOf(file.name)
            return FileEntry(
                path = file.path,
                name = file.name,
                folder = folder,
                size = if (folder) 0 else file.length(),
                modified = file.lastModified(),
                mime = mime,
                items = if (folder) file.list()?.count { !it.startsWith(".") } else null,
                thumbnail = mime != null && (mime.startsWith("image/") || mime.startsWith("video/")),
            )
        }
    }
}
