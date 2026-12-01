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

import android.content.ContentValues
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.ServiceError
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Where a file sent to this phone is written. Photos and videos go into the gallery
 * (Pictures/OpenGarden) and everything else into Download, both through MediaStore, which needs
 * no permission, in either build; a file dropped on an open folder goes into that folder, which
 * needs All files access (the Play build writes into a picked folder itself, in PickedFolders).
 * Either way it is written out of sight (a pending MediaStore item, or a hidden partial file
 * beside where it lands) and only appears once it is put in place.
 */
internal class Receiving(private val phone: PhoneSources) {

    private val context = phone.context
    private val resolver = context.contentResolver

    /** A photo or video into the gallery; anything else into Download. */
    fun intoGallery(name: String, size: Long, mime: String?): Incoming {
        val type = mime ?: mimeOf(name)
        val collection = when {
            type?.startsWith("image/") == true -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            type?.startsWith("video/") == true -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> return intoDownloads(name, size, mime)
        }
        return intoMediaStore(collection, "${Environment.DIRECTORY_PICTURES}/OpenGarden", name, size, type)
    }

    fun intoDownloads(name: String, size: Long, mime: String?): Incoming =
        intoMediaStore(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_DOWNLOADS, name, size, mime ?: mimeOf(name))

    private fun intoMediaStore(collection: Uri, where: String, name: String, size: Long, mime: String?): Incoming {
        roomFor(size)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, clean(name))
            if (mime != null) put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, where)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull()
            ?: throw ServiceError(ServiceError.Code.FAILED, "Couldn’t save it on ${phone.name()}.")
        val opened = runCatching { resolver.openOutputStream(uri, "w") }.getOrNull()
        if (opened == null) {
            resolver.delete(uri, null, null)
            throw ServiceError(ServiceError.Code.FAILED, "Couldn’t save it on ${phone.name()}.")
        }
        val (stream, done) = phone.locks.holding(opened)
        return object : Incoming {
            override val stream: OutputStream = stream

            override fun commit(): FileEntry {
                try {
                    stream.close()
                    resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    return entryOf(uri) ?: throw ServiceError(ServiceError.Code.FAILED, "Couldn’t save it on ${phone.name()}.")
                } finally {
                    done()
                }
            }

            override fun abort() {
                try {
                    runCatching { stream.close() }
                    runCatching { resolver.delete(uri, null, null) }
                } finally {
                    done()
                }
            }
        }
    }

    /** Into [folder], which the caller has checked lies inside one of the roots. */
    fun intoFolder(folder: File, name: String, size: Long, mime: String?): Incoming {
        if (!folder.isDirectory) throw ServiceError(ServiceError.Code.NOT_FOUND, "That folder isn’t on ${phone.name()} any more.")
        roomFor(size)
        val partial = File(folder, ".opengarden-${UUID.randomUUID()}.partial")
        val opened = runCatching { FileOutputStream(partial) }.getOrElse {
            throw ServiceError(ServiceError.Code.FAILED, "Couldn’t save it in that folder on ${phone.name()}.", it)
        }
        val (stream, done) = phone.locks.holding(opened)
        return object : Incoming {
            override val stream: OutputStream = stream

            override fun commit(): FileEntry {
                try {
                    stream.close()
                    val target = unique(folder, clean(name))
                    if (!partial.renameTo(target)) throw ServiceError(ServiceError.Code.FAILED, "Couldn’t save it in that folder on ${phone.name()}.")
                    // So the gallery and other apps see it too.
                    MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(mime ?: mimeOf(target.name)), null)
                    return PhoneFiles.entry(target)
                } finally {
                    done()
                }
            }

            override fun abort() {
                try {
                    runCatching { stream.close() }
                    partial.delete()
                } finally {
                    done()
                }
            }
        }
    }

    private fun entryOf(uri: Uri): FileEntry? {
        @Suppress("DEPRECATION")
        val data = MediaStore.MediaColumns.DATA
        resolver.query(uri, arrayOf(data), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return PhoneFiles.entry(File(it)) }
        }
        return null
    }

    /** Throws if the phone hasn't room for [size] bytes, keeping a little back for the system. */
    internal fun roomFor(size: Long) {
        val free = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrNull() ?: return
        if (size > 0 && size > free - KEEP_FREE) {
            throw ServiceError(ServiceError.Code.TOO_LARGE, "There isn’t room for it on ${phone.name()}: ${Formatter.formatShortFileSize(context, maxOf(0, free))} free.")
        }
    }

    companion object {
        private const val KEEP_FREE = 200L * 1024 * 1024

        fun mimeOf(name: String): String? =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

        /** A name that is only a name: no folders in it, not hidden. */
        fun clean(name: String): String =
            name.substringAfterLast('/').trim().trimStart('.').ifBlank { "File" }

        /** "name.ext", else "name (2).ext", "name (3).ext"…: a name that's taken is never written over. */
        fun unique(folder: File, name: String): File = File(folder, unique(name) { File(folder, it).exists() })

        /** [name], else "name (2).ext", "name (3).ext"…: the first that isn't [taken]. */
        fun unique(name: String, taken: (String) -> Boolean): String {
            if (!taken(name)) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 }
            val base = if (dot != null) name.substring(0, dot) else name
            val ext = if (dot != null) name.substring(dot) else ""
            return generateSequence(2) { it + 1 }.map { "$base ($it)$ext" }.first { !taken(it) }
        }
    }
}
