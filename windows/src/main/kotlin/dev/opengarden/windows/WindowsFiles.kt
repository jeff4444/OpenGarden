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

package dev.opengarden.windows

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.FilesSource
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sort
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * This PC's files: the person's own folders (Desktop, Documents, Downloads, Pictures, Music,
 * Videos), wherever Windows keeps them, and nothing outside them: no system folders, no app data,
 * nothing Explorer hides. Every path handed back is checked to lie inside them, links followed.
 */
class WindowsFiles internal constructor(
    private val folders: UserFolders,
    private val thumbnails: Thumbnails,
    private val watch: FolderWatch,
    /** What the PC is called, for the words the asking device shows. */
    private val pc: String,
) : FilesSource {
    /** A folder's listing, sorted, kept for paging through it: until it changes, or for a while if changes can't be heard. */
    private class Listing(val entries: List<FileEntry>, val at: Long)

    private val listings = ConcurrentHashMap<Pair<Path, Sort>, Listing>()

    override fun abilities(): Set<String> = setOf(Abilities.WRITE)

    override fun roots(): List<Root> {
        watch.start()
        return folders.roots.map { (name, path) -> Root(path.toString(), name) }
    }

    override fun list(path: String, sort: Sort, cursor: String?, limit: Int): Page<FileEntry> {
        watch.start()
        val folder = folders.inside(path, folders.rootPaths)?.takeIf { Files.isDirectory(it) } ?: throw gone(pc)
        val all = listing(folder, sort, fresh = cursor == null)
        val from = (cursor?.toIntOrNull() ?: 0).coerceIn(0, all.size)
        val to = (from + limit.coerceIn(1, 1000)).coerceAtMost(all.size)
        return Page(all.subList(from, to).toList(), next = to.takeIf { it < all.size }?.toString(), total = all.size)
    }

    override fun stat(path: String): FileEntry {
        val file = folders.inside(path, folders.rootPaths) ?: throw gone(pc)
        val attributes = runCatching { Files.readAttributes(file, BasicFileAttributes::class.java) }.getOrNull() ?: throw gone(pc)
        return entry(file, attributes)
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
        val file = folders.inside(path, folders.rootPaths) ?: throw gone(pc)
        if (Files.isDirectory(file)) return null
        return thumbnails.of(file, size)
    }

    override fun read(path: String, offset: Long): InputStream {
        val file = folders.inside(path, folders.rootPaths)?.takeUnless { Files.isDirectory(it) } ?: throw gone(pc)
        return openAt(file, offset, pc)
    }

    override fun write(name: String, size: Long, mime: String?, to: Destination, folder: String?): Incoming {
        val into = when (to) {
            Destination.GALLERY -> folders.received?.also { Files.createDirectories(it) }
            Destination.DOWNLOADS -> folders.downloads
            Destination.FOLDER -> folder?.let { folders.inside(it, folders.rootPaths) }?.takeIf { Files.isDirectory(it) }
        } ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That folder isn’t on $pc any more.")
        return Receiving(into, name, size, pc) { placed ->
            changed(setOf(into))
            stat(placed.toString())
        }
    }

    /** What the watch heard: listings of those folders are made again when next asked for. */
    internal fun changed(changed: Set<Path>) {
        listings.keys.removeIf { it.first in changed }
    }

    /** [folder]'s entries, folders first, sorted. A first page is read afresh unless changes are heard; later pages page through the same listing. */
    private fun listing(folder: Path, sort: Sort, fresh: Boolean): List<FileEntry> {
        val key = folder to sort
        val now = System.currentTimeMillis()
        listings[key]?.let { kept ->
            val age = now - kept.at
            if (age < (if (watch.hearing) KEPT_HEARD else if (fresh) KEPT_FIRST else KEPT_PAGING)) return kept.entries
        }
        val entries = ArrayList<FileEntry>()
        // A walk one deep reads each entry's details from the folder's own listing, as Explorer does,
        // rather than asking for each file again.
        runCatching {
            Files.walkFileTree(folder, emptySet(), 1, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (file != folder && !hidden(file, attributes) && leadsInside(file, attributes, folders.rootPaths)) {
                        runCatching { entries += entry(file, attributes) }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
            })
        }
        val sorted = entries.sortedWith(order(sort))
        if (listings.size >= KEPT_LISTINGS) listings.entries.minByOrNull { it.value.at }?.let { listings.remove(it.key) }
        listings[key] = Listing(sorted, now)
        return sorted
    }

    private fun entry(file: Path, listed: BasicFileAttributes): FileEntry {
        // A link (rare in these folders) is described by what it leads to.
        val attributes = if (listed.isSymbolicLink) Files.readAttributes(file, BasicFileAttributes::class.java) else listed
        val name = file.fileName.toString()
        val folder = attributes.isDirectory
        return FileEntry(
            path = file.toString(),
            name = name,
            folder = folder,
            size = if (folder) 0 else attributes.size(),
            modified = attributes.lastModifiedTime().toMillis(),
            mime = if (folder) null else Kinds.mime(name),
            thumbnail = !folder && thumbnails.canMake(name),
        )
    }

    private companion object {
        const val KEPT_HEARD = 10 * 60_000L
        const val KEPT_FIRST = 5_000L
        const val KEPT_PAGING = 5 * 60_000L
        const val KEPT_LISTINGS = 24

        val byName = Comparator<FileEntry> { a, b -> natural(a.name, b.name) }

        /** Folders first, as Explorer has them, then by [sort]: names A to Z, the newest, or the largest. */
        fun order(sort: Sort): Comparator<FileEntry> = compareBy<FileEntry> { !it.folder }.then(
            when (sort) {
                Sort.NAME -> byName
                Sort.MODIFIED -> compareByDescending<FileEntry> { it.modified }.then(byName)
                Sort.SIZE -> compareByDescending<FileEntry> { it.size }.then(byName)
            },
        )
    }
}

/** [file]'s bytes from [offset] on. The caller closes it. */
internal fun openAt(file: Path, offset: Long, pc: String): InputStream {
    val channel = try {
        FileChannel.open(file, StandardOpenOption.READ)
    } catch (e: java.nio.file.NoSuchFileException) {
        throw gone(pc)
    } catch (e: IOException) {
        // Most often another app has it open and won't share it.
        throw ServiceError(ServiceError.Code.FAILED, "$pc couldn’t read that just now. Is it open in another app there?", e)
    }
    val start = offset.coerceAtLeast(0)
    // A file only in OneDrive is downloaded as it's read. Opening it works even when OneDrive can't
    // fetch it (not running, or offline); the first read is what fails, so it's tried here, where it
    // can be said plainly, rather than part way through sending it.
    if (Thumbnails.onlyInCloud(file)) {
        try {
            channel.read(java.nio.ByteBuffer.allocate(1), start)
        } catch (e: IOException) {
            channel.close()
            throw ServiceError(ServiceError.Code.FAILED, "That’s only in OneDrive on $pc, and OneDrive can’t fetch it just now. Is OneDrive running there?", e)
        }
    }
    return Channels.newInputStream(channel.position(start))
}

/**
 * A file being received into [folder]. It is written to a hidden partial file beside where it
 * lands, then put in place under its own name, or "name (2).ext" when that is taken: never over
 * another file.
 */
internal class Receiving(
    private val folder: Path,
    name: String,
    size: Long,
    pc: String,
    private val placed: (Path) -> FileEntry,
) : Incoming {
    private val name = safeName(name)
    private val partial: Path = folder.resolve(".${this.name}.${UUID.randomUUID().toString().take(8)}.partial")
    override val stream: OutputStream

    init {
        val room = runCatching { Files.getFileStore(folder).usableSpace }.getOrDefault(Long.MAX_VALUE)
        if (size > room) throw ServiceError(ServiceError.Code.TOO_LARGE, "There isn’t room for it on $pc.")
        stream = BufferedOutputStream(Files.newOutputStream(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), 256 * 1024)
        hide(partial, true)
    }

    override fun commit(): FileEntry {
        stream.close()
        // Sent from another device: the Mark of the Web, before it is in place (security #12).
        dev.opengarden.core.pages.Downloaded.mark(partial)
        for (n in 1..9999) {
            val target = folder.resolve(numbered(name, n))
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) continue
            try {
                // Without replacing: if another file took the name meanwhile, this fails and the next is tried.
                Files.move(partial, target)
            } catch (taken: FileAlreadyExistsException) {
                continue
            }
            hide(target, false)
            return placed(target)
        }
        abort()
        throw ServiceError(ServiceError.Code.FAILED, "Too many files have that name already.")
    }

    override fun abort() {
        runCatching { stream.close() }
        runCatching { Files.deleteIfExists(partial) }
    }

    private fun hide(path: Path, on: Boolean) {
        runCatching { Files.setAttribute(path, "dos:hidden", on) }
    }

    companion object {
        private val reserved = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }

        /** A name Windows takes as it is: no folders in it, none of the characters it forbids, not a device's name. */
        fun safeName(name: String): String {
            var safe = name.substringAfterLast('/').substringAfterLast('\\')
                .map { if (it < ' ' || it in "<>:\"|?*") '_' else it }.joinToString("")
                .trim().trimEnd('.', ' ')
            if (safe.isEmpty()) safe = "file"
            if (safe.substringBefore('.').trimEnd().uppercase() in reserved) safe = "_$safe"
            if (safe.length > 180) {
                val ext = safe.substringAfterLast('.', "").take(16).let { if (it.isEmpty()) "" else ".$it" }
                safe = safe.take(180 - ext.length) + ext
            }
            // Never one Explorer reads by itself (a shortcut, desktop.ini): see Names.inert.
            return dev.opengarden.core.pages.Names.inert(safe)
        }

        /** "name.ext", then "name (2).ext", "name (3).ext". */
        fun numbered(name: String, n: Int): String {
            if (n == 1) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            return name.substring(0, dot) + " ($n)" + name.substring(dot)
        }
    }
}
