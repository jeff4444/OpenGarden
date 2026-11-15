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

import android.content.ContentResolver
import android.content.ContentUris
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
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
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The phone's shared storage: Download, DCIM, Documents, Pictures, Music, Movies and Recordings,
 * read through the file system, which needs All files access. Nothing outside them is offered:
 * no app data, no system folders, nothing hidden. Search asks MediaStore, the phone's own index
 * of shared storage, rather than walking the disk.
 *
 * A path is the file's own absolute path. One handed back is checked to lie inside a root before
 * anything is read or written.
 */
class PhoneFiles(private val phone: PhoneSources) : FilesSource {

    private val context = phone.context
    private val resolver = context.contentResolver
    private val receiving = Receiving(phone)

    override fun readiness(): Pair<Readiness, String?> =
        if (Environment.isExternalStorageManager()) Readiness.READY to null
        else Readiness.NEEDS_PERMISSION to "Files need All files access on ${phone.name()}"

    override fun abilities(): Set<String> = setOf(Abilities.WRITE, Abilities.SEARCH)

    private fun rootFolders(): List<Pair<File, String>> = ROOTS.mapNotNull { (dir, name) ->
        Environment.getExternalStoragePublicDirectory(dir).canonicalFile.takeIf { it.isDirectory }?.let { it to name }
    }

    override fun roots(): List<Root> {
        phone.need(this)
        return rootFolders().map { (folder, name) -> Root(folder.path, name) }
    }

    /** [path], if it is one of the roots or inside one. */
    private fun inside(path: String): File {
        val file = File(path).canonicalFile
        val ok = rootFolders().any { (root, _) -> file.path == root.path || file.path.startsWith(root.path + File.separator) }
        if (!ok || hidden(file)) throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t in ${phone.name()}’s shared storage.")
        return file
    }

    /** Hidden itself, or inside a hidden folder ("/.thumbnails/"). */
    private fun hidden(file: File) = file.path.split(File.separatorChar).any { it.startsWith(".") }

    override fun list(path: String, sort: Sort, cursor: String?, limit: Int): Page<FileEntry> {
        phone.need(this)
        val folder = inside(path)
        if (!folder.isDirectory) throw ServiceError(ServiceError.Code.NOT_FOUND, "That folder isn’t on ${phone.name()} any more.")
        val all = listing(folder, sort)
        val from = (cursor?.toIntOrNull() ?: 0).coerceIn(0, all.size)
        val to = minOf(all.size, from + limit.coerceAtLeast(1))
        return Page(all.subList(from, to).map(::entry), next = if (to < all.size) to.toString() else null, total = all.size)
    }

    private class Listing(val modified: Long, val at: Long, val files: List<File>)

    /** The last few folders listed, so the pages of one folder don't each read and sort it again. */
    private val listings = ConcurrentHashMap<String, Listing>()

    private fun listing(folder: File, sort: Sort): List<File> {
        val key = "${folder.path}\u0000$sort"
        val now = SystemClock.elapsedRealtime()
        listings[key]?.let { if (it.modified == folder.lastModified() && now - it.at < LISTING_KEPT_MS) return it.files }
        val children = folder.listFiles()?.filter { !it.name.startsWith(".") }.orEmpty()
        // Each file's facts are read once, not at every comparison.
        val facts = children.associateWith { Triple(it.isDirectory, it.lastModified(), if (it.isDirectory) 0L else it.length()) }
        val byName = compareBy<File, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        val order = when (sort) {
            Sort.NAME -> byName
            Sort.MODIFIED -> compareByDescending<File> { facts.getValue(it).second }.then(byName)
            Sort.SIZE -> compareByDescending<File> { facts.getValue(it).third }.then(byName)
        }
        val sorted = children.sortedWith(compareBy<File> { !facts.getValue(it).first }.then(order))
        if (listings.size >= LISTINGS_KEPT) listings.clear()
        listings[key] = Listing(folder.lastModified(), now, sorted)
        return sorted
    }

    override fun stat(path: String): FileEntry {
        phone.need(this)
        val file = inside(path)
        if (!file.exists()) throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t on ${phone.name()} any more.")
        return entry(file)
    }

    override fun search(query: String, cursor: String?, limit: Int): Page<FileEntry> {
        phone.need(this)
        val words = query.trim()
        if (words.isEmpty()) return Page(emptyList())
        val roots = rootFolders().map { it.first.path }
        if (roots.isEmpty()) return Page(emptyList())
        val from = cursor?.toIntOrNull() ?: 0
        @Suppress("DEPRECATION")
        val data = MediaStore.MediaColumns.DATA
        val inRoots = roots.joinToString(" OR ", "(", ")") { "$data LIKE ? ESCAPE '\\'" }
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\' AND $inRoots AND $data NOT LIKE '%/.%'")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("%${like(words)}%") + roots.map { "${like(it)}/%" })
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(ContentResolver.QUERY_ARG_OFFSET, from)
        }
        val found = mutableListOf<FileEntry>()
        var rows = 0
        resolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), arrayOf(data), args, null)?.use { c ->
            while (c.moveToNext()) {
                rows++
                val file = c.getString(0)?.let(::File) ?: continue
                if (file.exists()) found += entry(file)
            }
        }
        return Page(found, next = if (rows >= limit) (from + rows).toString() else null)
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
        phone.need(this)
        val file = inside(path)
        val mime = Receiving.mimeOf(file.name) ?: return null
        if (!mime.startsWith("image/") && !mime.startsWith("video/")) return null
        return phone.thumbnail {
            // The system's own thumbnail when the file is in its index; it is usually made already.
            val bitmap: Bitmap? = indexed(file)?.let { uri -> runCatching { resolver.loadThumbnail(uri, Size(size, size), null) }.getOrNull() }
                ?: runCatching {
                    if (mime.startsWith("image/")) ThumbnailUtils.createImageThumbnail(file, Size(size, size), null)
                    else ThumbnailUtils.createVideoThumbnail(file, Size(size, size), null)
                }.getOrNull()
            bitmap?.fit(size)?.jpeg()
        }
    }

    /** The file's MediaStore item, if the phone's index has it as a photo or video. */
    private fun indexed(file: File): android.net.Uri? {
        @Suppress("DEPRECATION")
        val data = MediaStore.MediaColumns.DATA
        val projection = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE)
        resolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), projection, "$data = ?", arrayOf(file.path), null)?.use { c ->
            if (!c.moveToFirst()) return null
            val id = c.getLong(0)
            return when (c.getInt(1)) {
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                else -> null
            }
        }
        return null
    }

    override fun read(path: String, offset: Long): InputStream {
        phone.need(this)
        val file = inside(path)
        if (!file.isFile) throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t on ${phone.name()} any more.")
        val stream = FileInputStream(file)
        if (offset > 0) stream.channel.position(offset)
        return phone.locks.holding(stream)
    }

    override fun write(name: String, size: Long, mime: String?, to: Destination, folder: String?): Incoming = when (to) {
        Destination.GALLERY -> receiving.intoGallery(name, size, mime)
        Destination.DOWNLOADS -> receiving.intoDownloads(name, size, mime)
        Destination.FOLDER -> {
            phone.need(this)
            receiving.intoFolder(inside(folder ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Which folder on ${phone.name()}?")), name, size, mime)
        }
    }

    companion object {
        /** The folders offered, as Android names them and as the page shows them. */
        private val ROOTS = listOf(
            Environment.DIRECTORY_DOWNLOADS to "Download",
            Environment.DIRECTORY_DCIM to "DCIM",
            Environment.DIRECTORY_DOCUMENTS to "Documents",
            Environment.DIRECTORY_PICTURES to "Pictures",
            Environment.DIRECTORY_MUSIC to "Music",
            Environment.DIRECTORY_MOVIES to "Movies",
            Environment.DIRECTORY_RECORDINGS to "Recordings",
        )

        private const val LISTING_KEPT_MS = 30_000L
        private const val LISTINGS_KEPT = 8

        /** [text] for a LIKE pattern, its own % and _ taken literally. */
        private fun like(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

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
