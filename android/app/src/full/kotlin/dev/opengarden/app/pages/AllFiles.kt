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
import android.provider.MediaStore
import android.util.Size
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.ServiceError
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** The full build reads shared storage through the file system, under All files access. */
internal fun filesAccess(phone: PhoneSources): FilesAccess = AllFiles(phone)

/**
 * The phone's shared storage: Download, DCIM, Documents, Pictures, Music, Movies and Recordings,
 * read through the file system, which needs All files access. Search asks MediaStore, the
 * phone's own index of shared storage, rather than walking the disk.
 *
 * A path is the file's own absolute path. One handed back is checked to lie inside a root before
 * anything is read or written.
 */
internal class AllFiles(private val phone: PhoneSources) : FilesAccess {

    private val resolver = phone.context.contentResolver
    private val receiving = Receiving(phone)

    override fun missing(): String? =
        if (Environment.isExternalStorageManager()) null else "Files need All files access on ${phone.name()}"

    private fun rootFolders(): List<Pair<File, String>> = ROOTS.mapNotNull { (dir, name) ->
        Environment.getExternalStoragePublicDirectory(dir).canonicalFile.takeIf { it.isDirectory }?.let { it to name }
    }

    override fun roots(): List<Root> = rootFolders().map { (folder, name) -> Root(folder.path, name) }

    /** [path], if it is one of the roots or inside one. */
    private fun inside(path: String): File {
        val file = File(path).canonicalFile
        val ok = rootFolders().any { (root, _) -> file.path == root.path || file.path.startsWith(root.path + File.separator) }
        if (!ok || hidden(file)) throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t in ${phone.name()}’s shared storage.")
        return file
    }

    /** Hidden itself, or inside a hidden folder ("/.thumbnails/"). */
    private fun hidden(file: File) = file.path.split(File.separatorChar).any { it.startsWith(".") }

    override fun stamp(path: String): Long = inside(path).lastModified()

    override fun children(path: String): List<Item> {
        val folder = inside(path)
        if (!folder.isDirectory) throw ServiceError(ServiceError.Code.NOT_FOUND, "That folder isn’t on ${phone.name()} any more.")
        // Each file's facts are read once, not at every comparison.
        return folder.listFiles()?.filter { !it.name.startsWith(".") }.orEmpty().map {
            val isFolder = it.isDirectory
            Item(it.path, it.name, isFolder, if (isFolder) 0L else it.length(), it.lastModified())
        }
    }

    override fun entries(items: List<Item>): List<FileEntry> = items.map { PhoneFiles.entry(File(it.path)) }

    override fun stat(path: String): FileEntry {
        val file = inside(path)
        if (!file.exists()) throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t on ${phone.name()} any more.")
        return PhoneFiles.entry(file)
    }

    override fun search(query: String, cursor: String?, limit: Int): Page<FileEntry> {
        val roots = rootFolders().map { it.first.path }
        if (roots.isEmpty()) return Page(emptyList())
        val from = cursor?.toIntOrNull() ?: 0
        @Suppress("DEPRECATION")
        val data = MediaStore.MediaColumns.DATA
        val inRoots = roots.joinToString(" OR ", "(", ")") { "$data LIKE ? ESCAPE '\\'" }
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\' AND $inRoots AND $data NOT LIKE '%/.%'")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("%${like(query)}%") + roots.map { "${like(it)}/%" })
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
                if (file.exists()) found += PhoneFiles.entry(file)
            }
        }
        return Page(found, next = if (rows >= limit) (from + rows).toString() else null)
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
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

    override fun open(path: String, offset: Long): InputStream {
        val file = inside(path)
        if (!file.isFile) throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t on ${phone.name()} any more.")
        val stream = FileInputStream(file)
        if (offset > 0) stream.channel.position(offset)
        return stream
    }

    override fun intoFolder(folder: String, name: String, size: Long, mime: String?): Incoming =
        receiving.intoFolder(inside(folder), name, size, mime)

    private companion object {
        /** The folders offered, as Android names them and as the page shows them. */
        val ROOTS = listOf(
            Environment.DIRECTORY_DOWNLOADS to "Download",
            Environment.DIRECTORY_DCIM to "DCIM",
            Environment.DIRECTORY_DOCUMENTS to "Documents",
            Environment.DIRECTORY_PICTURES to "Pictures",
            Environment.DIRECTORY_MUSIC to "Music",
            Environment.DIRECTORY_MOVIES to "Movies",
            Environment.DIRECTORY_RECORDINGS to "Recordings",
        )

        /** [text] for a LIKE pattern, its own % and _ taken literally. */
        fun like(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}
