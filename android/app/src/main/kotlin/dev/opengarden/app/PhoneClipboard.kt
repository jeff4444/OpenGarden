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

package dev.opengarden.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.PersistableBundle
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.FileProvider
import dev.opengarden.core.Clipboard
import java.io.File
import java.io.IOException

/**
 * This phone's clipboard as the app itself reaches it, without the helper (the Play build, or a
 * helper that isn't running).
 *
 * - **Writing** what arrives from the garden: Android lets an app put something on the clipboard
 *   from the background (ClipboardService allows a write without focus), only not read it. Files
 *   go as content URIs of the app's own FileProvider, from a folder of their own that is kept
 *   until the next copy arrives (the core's own files go as soon as a newer copy does); Android
 *   lets whichever app pastes them read them. Where a phone won't take it from the background,
 *   it waits for a tap on a notification ([waiting], [copyWaiting]).
 * - **Reading** what is copied here, for Send clipboard ([read]): Android lets only the app in
 *   front read the clipboard, so this is called by [SendClipboard] once it has the focus.
 */
class PhoneClipboard(context: Context) {
    private val context = context.applicationContext
    private val manager get() = context.getSystemService(ClipboardManager::class.java)
    private val pasted = File(context.cacheDir, "pasted")

    /** A copy from the garden that couldn't be put on the clipboard from the background, until a tap does. */
    @Volatile var waiting: ClipData? = null
        private set

    /** Puts a copy from another device on this phone's clipboard; false if it can't be made into one. */
    fun write(clip: Clipboard.Clip, files: List<File>): Boolean {
        val data = try {
            clipData(clip, files)
        } catch (e: IOException) {
            Log.i(TAG, "clipboard: a copy couldn't be made ready: ${e.javaClass.simpleName}")
            null
        } ?: return false
        return try {
            manager.setPrimaryClip(data)
            waiting = null
            true
        } catch (e: RuntimeException) {
            // A phone that doesn't let an app write the clipboard from the background: a
            // notification's tap puts it there (GardenHost says so, with who it came from).
            Log.i(TAG, "clipboard: couldn't put a copy on the clipboard from the background: ${e.javaClass.simpleName}")
            waiting = data
            true
        }
    }

    /** Puts the copy that was [waiting] on the clipboard, from an activity in front; false if there is none. */
    fun copyWaiting(): Boolean {
        val data = waiting ?: return false
        return runCatching { manager.setPrimaryClip(data) }.isSuccess.also { if (it) waiting = null }
    }

    private fun clipData(clip: Clipboard.Clip, files: List<File>): ClipData? {
        val text = clip.items.indexOfFirst { it.kind == Clipboard.Kind.TEXT }.takeIf { it >= 0 }
        val html = clip.items.indexOfFirst { it.kind == Clipboard.Kind.HTML }.takeIf { it >= 0 }
        val data = when {
            // Text small enough to go to the clipboard as it is; a very long one goes as a file,
            // which Android can carry whatever its size.
            text != null && files[text].length() <= MAX_TEXT_BYTES -> {
                val plain = files[text].readText()
                if (html != null && files[html].length() <= MAX_TEXT_BYTES) ClipData.newHtmlText(LABEL, plain, files[html].readText())
                else ClipData.newPlainText(LABEL, plain)
            }
            text != null -> uris(listOf(Clipboard.Item(Clipboard.Kind.FILE, "text/plain", "Copied text.txt") to files[text]), clip.stamp.id)
            else -> uris(clip.items.zip(files).filter { it.first.kind == Clipboard.Kind.FILE }, clip.stamp.id)
        } ?: return null
        // Kept out of previews and clipboard history here too, as where it was copied.
        if (clip.sensitive) data.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        return data
    }

    /** Files as the app's own content URIs, from a folder of this copy's that the next one replaces. */
    private fun uris(items: List<Pair<Clipboard.Item, File>>, id: Long): ClipData? {
        if (items.isEmpty()) return null
        val folder = File(pasted, id.toULong().toString())
        pasted.listFiles()?.filter { it != folder }?.forEach { it.deleteRecursively() }
        val uris = items.mapIndexed { index, (item, file) ->
            val name = item.name.replace(Regex("[/\\\\\u0000]"), "_").trim().ifEmpty { "clipboard" }.take(120)
            // A folder for each, so two with the same name don't clash.
            val copy = File(File(folder, index.toString()).apply { mkdirs() }, name)
            file.copyTo(copy, overwrite = true)
            FileProvider.getUriForFile(context, "${context.packageName}.provider", copy)
        }
        val mimes = items.map { it.first.mime.ifEmpty { "application/octet-stream" } }.distinct().toTypedArray()
        return ClipData(ClipDescription(LABEL, mimes), ClipData.Item(uris.first())).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
    }

    /** What was read off the clipboard for the garden: its items, their bytes in files, and whether it is sensitive. */
    class Read(val items: List<Clipboard.Item>, val files: List<File>, val sensitive: Boolean)

    /**
     * Reads [data] (taken off the clipboard by an activity in front) into files in [into], as the
     * helper does: the files of a copy of files, else its text and rich text. Null when it holds
     * nothing the garden takes. May take a while for big files: not on the main thread.
     */
    fun read(data: ClipData, into: File): Read? {
        if (data.itemCount == 0) return null
        into.mkdirs()
        val description = data.description
        val sensitive = description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
        val tag = System.nanoTime().toString(36)
        val first = data.getItemAt(0)
        if (first.uri?.scheme == "content") {
            val items = mutableListOf<Clipboard.Item>()
            val files = mutableListOf<File>()
            var total = 0L
            for (i in 0 until minOf(data.itemCount, Clipboard.MAX_FILES)) {
                val uri = data.getItemAt(i).uri?.takeIf { it.scheme == "content" } ?: continue
                val file = File(into, "send-$tag-$i")
                val size = copy(uri, file, Clipboard.MAX_BYTES - total)
                if (size <= 0) {
                    file.delete()
                    continue
                }
                total += size
                val name = name(uri) ?: "clipboard"
                val mime = context.contentResolver.getType(uri) ?: description.takeIf { data.itemCount == 1 && it.mimeTypeCount > 0 }?.getMimeType(0)?.takeIf { '*' !in it } ?: "application/octet-stream"
                items += Clipboard.Item(Clipboard.Kind.FILE, mime, name, size)
                files += file
            }
            if (items.isNotEmpty()) return Read(items, files, sensitive)
        }
        // A link copied as a URI is its own text; a content:// address means nothing off this phone.
        val text = first.text?.toString() ?: first.uri?.takeIf { it.scheme != "content" }?.toString()
        if (text.isNullOrEmpty()) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > Clipboard.MAX_BYTES) return null
        val items = mutableListOf(Clipboard.Item(Clipboard.Kind.TEXT, "text/plain", "", bytes.size.toLong()))
        val files = mutableListOf(File(into, "send-$tag-text").apply { writeBytes(bytes) })
        first.htmlText?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)?.takeIf { bytes.size + it.size <= Clipboard.MAX_BYTES }?.let {
            items += Clipboard.Item(Clipboard.Kind.HTML, "text/html", "", it.size.toLong())
            files += File(into, "send-$tag-html").apply { writeBytes(it) }
        }
        return Read(items, files, sensitive)
    }

    /** Copies at most [most] bytes of [uri] into [to]: its size, or 0 if it couldn't be read or is bigger. */
    private fun copy(uri: Uri, to: File, most: Long): Long = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            to.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    copied += read
                    if (copied > most) return 0
                    output.write(buffer, 0, read)
                }
                copied
            }
        } ?: 0
    } catch (e: Exception) {
        Log.i(TAG, "clipboard: a copied file couldn't be read (${uri.authority}): ${e.javaClass.simpleName}")
        0
    }

    private fun name(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.replace(Regex("[/\\\\\u0000]"), "_")?.take(200) ?: uri.lastPathSegment?.takeIf { '.' in it && it.length < 120 }

    private companion object {
        const val TAG = "OpenGarden"
        const val LABEL = "OpenGarden"

        /** Text longer than this goes as a file: the clipboard's own way is one Binder call. */
        const val MAX_TEXT_BYTES = 256L * 1024
    }
}
