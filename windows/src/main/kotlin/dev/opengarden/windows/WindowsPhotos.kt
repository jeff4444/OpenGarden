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
import dev.opengarden.core.pages.Album
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.PhotosSource
import dev.opengarden.core.pages.ServiceError
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

/**
 * This PC's photos and videos: what is in Pictures, and in Camera Roll and Screenshots wherever
 * Windows keeps them, newest first. The albums are Camera Roll, Screenshots, the pictures loose in
 * Pictures, and each folder in Pictures that holds any (with what is in its own folders).
 *
 * When a photo was taken is read from its name where the camera or Windows put the time there
 * ("IMG_20261114_140512", "Screenshot 2026-11-14 140512"), else it is when the file was made or
 * last changed, whichever is earlier: reading each photo's own details would mean opening every
 * file, and downloading those that are only in OneDrive.
 */
class WindowsPhotos internal constructor(
    private val folders: UserFolders,
    private val thumbnails: Thumbnails,
    private val watch: FolderWatch,
    private val pc: String,
) : PhotosSource {
    private class Item(val path: Path, val photo: Photo, val album: Path?)

    /** Every photo and video, newest first, as found the last time they were looked through. */
    private class Index(val items: List<Item>, val at: Long) {
        val byAlbum = ConcurrentHashMap<Path, List<Item>>()
    }

    @Volatile private var index: Index? = null
    @Volatile private var stale = true
    /** How many times the photos have changed since the watch began: with [FolderWatch.since], the library's generation. */
    private val changes = AtomicLong(0)

    override fun abilities(): Set<String> = setOf(Abilities.WRITE)

    override fun albums(): List<Album> {
        val items = index().items
        val counts = items.groupingBy { it.album }.eachCount()
        val first = listOfNotNull(folders.cameraRoll, folders.screenshots, folders.pictures)
        val rest = counts.keys.filterNotNull().filter { it !in first }.sortedWith { a, b -> natural(a.fileName.toString(), b.fileName.toString()) }
        return (first + rest).distinct().mapNotNull { folder ->
            counts[folder]?.let { Album(id = folder.toString(), name = albumName(folder), count = it) }
        }
    }

    override fun list(album: String?, cursor: String?, limit: Int): Page<Photo> {
        val index = index()
        val items = if (album == null) {
            index.items
        } else {
            val folder = folders.inside(album, folders.photoRoots) ?: throw gone(pc)
            index.byAlbum.computeIfAbsent(folder) { wanted -> index.items.filter { it.album == wanted } }
        }
        val from = (cursor?.toIntOrNull() ?: 0).coerceIn(0, items.size)
        val to = (from + limit.coerceIn(1, 1000)).coerceAtMost(items.size)
        return Page(items.subList(from, to).map { it.photo }, next = to.takeIf { it < items.size }?.toString(), total = items.size)
    }

    override fun thumbnail(id: String, size: Int): ByteArray? = thumbnails.of(file(id), size)

    override fun preview(id: String, maxSide: Int): ByteArray =
        thumbnails.of(file(id), maxSide.coerceIn(64, 4096), mayDownload = true) ?: throw ServiceError(ServiceError.Code.FAILED, "This one can’t be shown from $pc. Save it here to look at it.")

    override fun read(id: String, offset: Long): InputStream = openAt(file(id), offset, pc)

    override fun stat(id: String): Photo {
        val file = file(id)
        val attributes = runCatching { Files.readAttributes(file, BasicFileAttributes::class.java) }.getOrNull() ?: throw gone(pc)
        val photo = photoOf(file, attributes)
        if (Kinds.extension(photo.name.orEmpty()) !in Kinds.readable) return photo
        // Not for one only in OneDrive: reading even its first bytes would download all of it.
        if (Thumbnails.onlyInCloud(file)) return photo
        // Its size, from its first few bytes, where Java can read them.
        val (width, height) = runCatching {
            ImageIO.createImageInputStream(file.toFile()).use { input ->
                val reader = ImageIO.getImageReaders(input).next()
                try {
                    reader.setInput(input, true, true)
                    reader.getWidth(0) to reader.getHeight(0)
                } finally {
                    reader.dispose()
                }
            }
        }.getOrDefault(0 to 0)
        return photo.copy(width = width, height = height)
    }

    override fun generation(): String? = if (watch.hearing) "${watch.since}.${changes.get()}" else null

    override fun write(name: String, size: Long, mime: String?): Incoming {
        val into = folders.received?.also { Files.createDirectories(it) } ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "$pc has no Pictures folder.")
        return Receiving(into, name, size, pc) { placed ->
            changed(setOf(into))
            val attributes = Files.readAttributes(placed, BasicFileAttributes::class.java)
            val photo = photoOf(placed, attributes)
            FileEntry(
                path = placed.toString(),
                name = photo.name.orEmpty(),
                size = attributes.size(),
                modified = attributes.lastModifiedTime().toMillis(),
                mime = photo.mime,
                thumbnail = thumbnails.canMake(photo.name.orEmpty()),
            )
        }
    }

    /** What the watch heard. True if any of it is among the photos, which are then looked through again when next asked for. */
    internal fun changed(changed: Set<Path>): Boolean {
        if (changed.none { folder -> folders.photoRoots.any { folder.startsWith(it) } }) return false
        stale = true
        changes.incrementAndGet()
        return true
    }

    /** The photo or video [id] names, if it is one of this PC's. */
    private fun file(id: String): Path =
        folders.inside(id, folders.photoRoots)?.takeIf { Kinds.isMedia(it.fileName.toString()) && !Files.isDirectory(it) } ?: throw gone(pc)

    private fun index(): Index {
        watch.start()
        val kept = index
        val now = System.currentTimeMillis()
        if (kept != null && !stale && now - kept.at < (if (watch.hearing) KEPT_HEARD else KEPT_UNHEARD)) return kept
        synchronized(this) {
            val again = index
            if (again != null && again !== kept) return again
            stale = false
            return look(now).also { index = it }
        }
    }

    /** Looks through every photo folder, its own folders too, as Explorer lists them. */
    private fun look(now: Long): Index {
        val items = ArrayList<Item>()
        for (root in folders.photoRoots) {
            runCatching {
                Files.walkFileTree(root, emptySet(), DEPTH, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attributes: BasicFileAttributes): FileVisitResult =
                        if (dir == root || (!hidden(dir, attributes) && leadsInside(dir, attributes, emptyList()))) FileVisitResult.CONTINUE
                        else FileVisitResult.SKIP_SUBTREE

                    override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                        if (!attributes.isDirectory && !attributes.isSymbolicLink && !hidden(file, attributes) && Kinds.isMedia(file.fileName.toString())) {
                            items += Item(file, photoOf(file, attributes), albumOf(file))
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
                })
            }
        }
        items.sortWith(compareByDescending<Item> { it.photo.taken }.thenComparator { a, b -> natural(b.photo.name.orEmpty(), a.photo.name.orEmpty()) })
        return Index(items, now)
    }

    private fun albumOf(file: Path): Path? {
        folders.cameraRoll?.let { if (file.startsWith(it)) return it }
        folders.screenshots?.let { if (file.startsWith(it)) return it }
        val pictures = folders.pictures?.takeIf { file.startsWith(it) } ?: return null
        val inside = pictures.relativize(file)
        return if (inside.nameCount == 1) pictures else pictures.resolve(inside.getName(0))
    }

    private fun albumName(folder: Path): String = when (folder) {
        folders.cameraRoll -> "Camera Roll"
        folders.screenshots -> "Screenshots"
        folders.pictures -> "Pictures"
        else -> folder.fileName.toString()
    }

    private fun photoOf(file: Path, attributes: BasicFileAttributes): Photo {
        val name = file.fileName.toString()
        val made = listOf(attributes.creationTime().toMillis(), attributes.lastModifiedTime().toMillis()).filter { it > 0 }.minOrNull() ?: 0
        return Photo(
            id = file.toString(),
            video = Kinds.isVideo(name),
            taken = takenFromName(name) ?: made,
            name = name,
            size = attributes.size(),
            mime = Kinds.mime(name),
        )
    }

    internal companion object {
        const val DEPTH = 8
        const val KEPT_HEARD = 30 * 60_000L
        const val KEPT_UNHEARD = 60_000L

        // 20261114_140512, 2026-11-14 140512, 20261114-WA0001, WIN_20261114_14_05_12: a date, and a time where there is one.
        private val stamp = Regex("""(?<![0-9])((?:19|20)[0-9]{2})[-_.]?([01][0-9])[-_.]?([0-3][0-9])(?:[ _T-]+([0-2][0-9])[-_.:]?([0-5][0-9])[-_.:]?([0-5][0-9]))?""")

        /** When the name says it was taken, on this PC's clock; null if it doesn't say. */
        fun takenFromName(name: String, zone: ZoneId = ZoneId.systemDefault(), now: Long = System.currentTimeMillis()): Long? {
            val found = stamp.find(name) ?: return null
            val part = { i: Int -> found.groupValues[i].takeIf { it.isNotEmpty() }?.toInt() }
            return try {
                val at = LocalDateTime.of(part(1)!!, part(2)!!, part(3)!!, part(4) ?: 12, part(5) ?: 0, part(6) ?: 0)
                at.atZone(zone).toInstant().toEpochMilli().takeIf { it in EARLIEST..(now + 86_400_000L) }
            } catch (e: DateTimeException) {
                null
            }
        }

        /** 1990: nothing older is a date a camera put in a name. */
        private const val EARLIEST = 631_152_000_000L
    }
}
