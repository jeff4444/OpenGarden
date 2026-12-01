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

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import android.util.Size
import androidx.compose.runtime.mutableStateOf
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.ui.SharedFolders
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import me.kavishdevar.librepods.R
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** The Play build shares only the folders the person picks. */
internal fun filesAccess(phone: PhoneSources): FilesAccess = PickedFolders(phone)

/**
 * The Play build's Files: only the folders the person chose, each through Android's own folder
 * picker (the Storage Access Framework), since Google Play doesn't allow All files access for
 * this. Picking a folder is the person's own choice, made on Android's screen, and lasts until
 * they take it off the list; nothing else on the phone is reachable.
 *
 * Each folder is a root of its own, by the name it was picked under, and everything in it is
 * reached through its provider ([DocumentsContract]), never the file system. Paths are made up
 * here ([FolderPaths]): "/Camera/2026/IMG_1.jpg". The phone's own storage names its documents by
 * path, so one there is found at once; any other provider's are found by name, a step at a time,
 * and remembered for a minute.
 *
 * Search walks the folders, since Android keeps no index of them that this app may ask.
 */
internal class PickedFolders(private val phone: PhoneSources) : FilesAccess, SharedFolders {

    private val context = phone.context
    private val resolver = context.contentResolver
    private val receiving = Receiving(phone)
    private val store by lazy { context.getSharedPreferences(STORE, Context.MODE_PRIVATE) }

    /** A folder the person picked: the name it goes by here, and its tree URI, which holds the grant. */
    @Serializable
    private class Picked(val name: String, val uri: String)

    @Volatile private var picked: List<Picked>? = null

    private fun folders(): List<Picked> = picked ?: synchronized(this) { picked ?: load().also { picked = it } }

    /** What was saved, less any folder whose grant is gone (the app's data cleared, or brought back on another phone). */
    private fun load(): List<Picked> {
        val saved = store.getString(KEY, null)
            ?.let { runCatching { Json.decodeFromString(ListSerializer(Picked.serializer()), it) }.getOrNull() }
            .orEmpty()
        val held = runCatching { resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet() }.getOrDefault(emptySet())
        val kept = saved.filter { it.uri in held }
        if (kept.size != saved.size) save(kept)
        return kept
    }

    private fun save(list: List<Picked>) {
        store.edit().putString(KEY, Json.encodeToString(ListSerializer(Picked.serializer()), list)).apply()
    }

    // ---- The list on the phone's own page ------------------------------------------------------

    private val shown by lazy { mutableStateOf(folders().map { it.name }) }

    override val names: List<String> get() = shown.value

    override fun add() {
        context.startActivity(Intent(context, FolderPickActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun remove(name: String) {
        val gone = synchronized(this) {
            val now = folders()
            val gone = now.firstOrNull { it.name == name } ?: return
            picked = now - gone
            save(now - gone)
            gone
        }
        // Read and write were both taken where the provider allowed it; give back whatever is held.
        val tree = Uri.parse(gone.uri)
        runCatching { resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            .onFailure { runCatching { resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        changed()
    }

    /** The folder the person just chose in the picker ([FolderPickActivity]); its grant is already taken. */
    internal fun added(tree: Uri) {
        val name = FolderPaths.rootName(runCatching { nameOf(tree) }.getOrNull())
        synchronized(this) {
            val now = folders()
            if (now.any { it.uri == tree.toString() }) return@synchronized
            val list = now + Picked(FolderPaths.unique(name, now.map { it.name }), tree.toString())
            picked = list
            save(list)
        }
        context.getSystemService(NotificationManager::class.java).cancel(ASKED)
        changed()
    }

    private fun nameOf(tree: Uri): String? {
        val id = DocumentsContract.getTreeDocumentId(tree)
        resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return FolderPaths.lastName(id).ifEmpty { null }
    }

    /** The list changed: the page shows it, and other devices hear if Files is now ready or no longer. */
    private fun changed() {
        val list = folders()
        shown.value = list.map { it.name }
        synchronized(ids) { ids.clear() }
        found = null
        phone.recheck()
        Log.i(PhoneSources.TAG, "files: ${list.size} folders picked")
    }

    // ---- Asking ---------------------------------------------------------------------------------

    override fun missing(): String? = if (folders().isEmpty()) "Choose folders on ${phone.name()} to see them here" else null

    /** "Ask on Pixel 6a": a notification that opens the folder picker. */
    override fun ask(): Boolean {
        if (folders().isNotEmpty()) return true
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!phone.granted(Manifest.permission.POST_NOTIFICATIONS) || !notifications.areNotificationsEnabled()) {
            throw ServiceError(ServiceError.Code.FAILED, "OpenGarden can’t show notifications on ${phone.name()}. Open OpenGarden there to choose folders.")
        }
        // The same channel as every other "Ask on…" (PhoneAsker's), so the person's choice for it holds here too.
        if (notifications.getNotificationChannel(CHANNEL) == null) {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Asked for by your other devices", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            context,
            ASKED,
            Intent(context, FolderPickActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = "Tap, choose a folder, then Use this folder. Your other devices see only the folders you choose."
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle("Choose folders your devices can see")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        notifications.notify(ASKED, notification)
        Log.i(PhoneSources.TAG, "asked for folders")
        return true
    }

    override val folders: SharedFolders get() = this

    // ---- Finding documents ----------------------------------------------------------------------

    /** A file or folder inside a picked folder, as its provider describes it. */
    private class Doc(path: String, name: String, folder: Boolean, size: Long, modified: Long, val tree: Uri, val id: String, val mime: String?) :
        Item(path, name, folder, size, modified) {
        val uri: Uri get() = DocumentsContract.buildDocumentUriUsingTree(tree, id)
    }

    /** Where [path] is: the picked folder's tree, the document's id, and its name ([Picked.name] for the folder itself). */
    private class Place(val tree: Uri, val id: String, val name: String?)

    /** Document ids found by name, for providers whose ids aren't paths: path to (id, when found). */
    private val ids = object : LinkedHashMap<String, Pair<String, Long>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, Long>>) = size > IDS_KEPT
    }

    private fun knownId(path: String): String? = synchronized(ids) {
        ids[path]?.takeIf { SystemClock.elapsedRealtime() - it.second < ID_KEPT_MS }?.first
    }

    private fun remember(path: String, id: String) {
        synchronized(ids) { ids[path] = id to SystemClock.elapsedRealtime() }
    }

    private fun place(path: String): Place {
        val (rootName, steps) = FolderPaths.split(path) ?: throw notHere()
        val folder = folders().firstOrNull { it.name == rootName } ?: throw notHere()
        val tree = Uri.parse(folder.uri)
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        if (steps.isEmpty()) return Place(tree, rootId, folder.name)
        FolderPaths.guessId(tree.authority, rootId, steps)?.let { return Place(tree, it, null) }
        knownId(path)?.let { return Place(tree, it, null) }
        // Any other provider: each step by name, from the deepest one already known.
        var id = rootId
        var at = FolderPaths.root(rootName)
        for (step in steps) {
            at = "$at/$step"
            id = knownId(at) ?: childNamed(tree, id, step)?.also { remember(at, it) } ?: throw gone()
        }
        return Place(tree, id, null)
    }

    private fun childNamed(tree: Uri, parent: String, step: String): String? = guarded {
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent), arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1)?.let(FolderPaths::step) == step) return@guarded c.getString(0)
        }
        null
    }

    /** What is at [path] now. NOT_FOUND if nothing is. */
    private fun doc(path: String): Doc {
        val first = place(path)
        return row(path, first) ?: run {
            // An id remembered from before may be out of date: look it up once more.
            synchronized(ids) { ids.remove(path) }
            place(path).takeIf { it.id != first.id }?.let { row(path, it) }
        } ?: throw gone()
    }

    private fun row(path: String, place: Place): Doc? = guarded {
        resolver.query(DocumentsContract.buildDocumentUriUsingTree(place.tree, place.id), COLUMNS, null, null, null)?.use { c ->
            if (c.moveToFirst()) doc(c, path, place.tree, place.name) else null
        }
    }

    private fun doc(c: Cursor, path: String, tree: Uri, name: String? = null): Doc {
        val id = c.getString(0)
        val mime = c.getString(2)
        val folder = mime == Document.MIME_TYPE_DIR
        return Doc(
            path = path,
            name = name ?: c.getString(1) ?: FolderPaths.lastName(id),
            folder = folder,
            size = if (folder || c.isNull(3)) 0 else c.getLong(3),
            modified = if (c.isNull(4)) 0 else c.getLong(4),
            tree = tree,
            id = id,
            mime = mime,
        )
    }

    /** Runs a provider call; null where the provider says the document isn't there (or can't be reached). */
    private inline fun <T> guarded(call: () -> T?): T? = try {
        call()
    } catch (e: Exception) {
        // FileNotFoundException, IllegalArgumentException for an id that isn't the provider's,
        // SecurityException for one outside the picked folder or a grant taken back.
        if (e is ServiceError) throw e
        null
    }

    private fun notHere() = ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t in a folder ${phone.name()} shares.")

    private fun gone() = ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t on ${phone.name()} any more.")

    private fun folderGone() = ServiceError(ServiceError.Code.NOT_FOUND, "That folder isn’t on ${phone.name()} any more.")

    // ---- The page -------------------------------------------------------------------------------

    override fun roots(): List<Root> = folders().map { Root(FolderPaths.root(it.name), it.name) }

    /** A folder's own modified time, which its provider (the phone's storage) moves on whenever what is in it changes. */
    override fun stamp(path: String): Long? = doc(path).modified.takeIf { it > 0 }

    override fun children(path: String): List<Item> {
        val parent = doc(path)
        if (!parent.folder) throw folderGone()
        return inside(parent) ?: throw folderGone()
    }

    /** What is in [parent], hidden things left out; null if its provider can't say. */
    private fun inside(parent: Doc): List<Doc>? {
        // Ids that aren't paths are kept, so what is listed now is found again at once.
        val keep = FolderPaths.guessId(parent.tree.authority, DocumentsContract.getTreeDocumentId(parent.tree), emptyList()) == null
        return guarded {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(parent.tree, parent.id), COLUMNS, null, null, null)?.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (!FolderPaths.shown(name)) continue
                        val child = doc(c, FolderPaths.child(parent.path, name), parent.tree)
                        if (keep) remember(child.path, child.id)
                        add(child)
                    }
                }
            }
        }
    }

    override fun entries(items: List<Item>): List<FileEntry> {
        // Counting what is in each folder asks its provider once per folder: only for so long a page.
        val until = SystemClock.elapsedRealtime() + COUNTING_MS
        return items.map { item -> entry(item as Doc, counting = SystemClock.elapsedRealtime() < until) }
    }

    private fun entry(doc: Doc, counting: Boolean): FileEntry {
        val mime = if (doc.folder) null else Receiving.mimeOf(doc.name) ?: doc.mime?.takeUnless { it == OCTET }
        return FileEntry(
            path = doc.path,
            name = doc.name,
            folder = doc.folder,
            size = doc.size,
            modified = doc.modified,
            mime = mime,
            items = if (doc.folder && counting) count(doc) else null,
            thumbnail = mime != null && (mime.startsWith("image/") || mime.startsWith("video/")),
        )
    }

    private fun count(folder: Doc): Int? = guarded {
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(folder.tree, folder.id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            var n = 0
            while (c.moveToNext()) if (c.getString(0)?.let(FolderPaths::shown) == true) n++
            n
        }
    }

    override fun stat(path: String): FileEntry = entry(doc(path), counting = true)

    /** The last search's matches, newest first, so its later pages don't walk the folders again. */
    @Volatile private var found: Triple<String, Long, List<Doc>>? = null

    override fun search(query: String, cursor: String?, limit: Int): Page<FileEntry> {
        val now = SystemClock.elapsedRealtime()
        val all = found?.takeIf { it.first == query && now - it.second < SEARCH_KEPT_MS }?.third
            ?: walk(query).also { found = Triple(query, now, it) }
        val from = (cursor?.toIntOrNull() ?: 0).coerceIn(0, all.size)
        val to = minOf(all.size, from + limit.coerceAtLeast(1))
        return Page(entries(all.subList(from, to)), next = if (to < all.size) to.toString() else null)
    }

    /** Every name in the picked folders that has [query] in it, newest first: as many as a few seconds of looking finds. */
    private fun walk(query: String): List<Doc> {
        val until = SystemClock.elapsedRealtime() + SEARCH_MS
        val matches = mutableListOf<Doc>()
        val queue = ArrayDeque(roots().mapNotNull { root -> runCatching { doc(root.path) }.getOrNull() })
        var looked = 0
        while (queue.isNotEmpty() && looked < SEARCH_FOLDERS && matches.size < SEARCH_FOUND && SystemClock.elapsedRealtime() < until) {
            val folder = queue.removeFirst()
            looked++
            for (doc in inside(folder).orEmpty()) {
                if (doc.name.contains(query, ignoreCase = true)) matches += doc
                if (doc.folder) queue.addLast(doc)
            }
        }
        return matches.sortedByDescending { it.modified }.take(SEARCH_FOUND)
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
        val doc = doc(path)
        if (doc.folder) return null
        val mime = Receiving.mimeOf(doc.name) ?: doc.mime ?: return null
        val video = mime.startsWith("video/")
        if (!video && !mime.startsWith("image/")) return null
        return phone.thumbnail {
            // The provider's own thumbnail where it makes one; else one made here from the file.
            val bitmap: Bitmap? = runCatching { resolver.loadThumbnail(doc.uri, Size(size, size), null) }.getOrNull()
                ?: runCatching { if (video) frame(doc.uri, size) else picture(doc.uri, size) }.getOrNull()
            bitmap?.fit(size)?.jpeg()
        }
    }

    /** A picture decoded small: never the whole of a large photo in memory. */
    private fun picture(uri: Uri, size: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val sample = maxOf(info.size.width, info.size.height) / size.coerceAtLeast(1)
            if (sample > 1) decoder.setTargetSampleSize(sample)
        }

    /** A frame from a video. */
    private fun frame(uri: Uri, size: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            return retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, size, size)
        } finally {
            retriever.release()
        }
    }

    override fun open(path: String, offset: Long): InputStream {
        val doc = doc(path)
        if (doc.folder) throw gone()
        val descriptor = guarded { resolver.openFileDescriptor(doc.uri, "r") } ?: throw gone()
        val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        if (offset > 0) {
            // A file on the phone's storage can be moved through; anything else is read up to there.
            val moved = runCatching { stream.channel.position(offset) }.isSuccess
            if (!moved) skip(stream, offset)
        }
        return stream
    }

    private fun skip(stream: InputStream, bytes: Long) {
        val buffer = ByteArray(64 * 1024)
        var left = bytes
        while (left > 0) {
            val n = stream.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) break
            left -= n
        }
    }

    /**
     * Into the folder at [folder], written out of sight (a hidden partial file beside where it
     * lands, as in the full build) and renamed into place once it has all arrived. A provider
     * that can't rename gets the file under its own name from the start.
     */
    override fun intoFolder(folder: String, name: String, size: Long, mime: String?): Incoming {
        val parent = doc(folder)
        if (!parent.folder) throw folderGone()
        receiving.roomFor(size)
        val wanted = Receiving.clean(name)
        val hidden = create(parent, OCTET, ".opengarden-${UUID.randomUUID()}.partial")
        val renames = hidden != null && (flags(hidden) and Document.FLAG_SUPPORTS_RENAME) != 0
        if (hidden != null && !renames) delete(hidden)
        val target = if (renames) hidden else create(parent, mime ?: Receiving.mimeOf(wanted) ?: OCTET, unique(parent, wanted))
        target ?: throw couldNotSave()
        val opened: OutputStream = guarded { resolver.openOutputStream(target, "w") } ?: run {
            delete(target)
            throw couldNotSave()
        }
        val (stream, done) = phone.locks.holding(opened)
        return object : Incoming {
            override val stream: OutputStream = stream

            override fun commit(): FileEntry {
                try {
                    stream.close()
                    // Renaming answers the document as it is now named (its id may change with its name), or null if it couldn't.
                    val placed = if (renames) {
                        guarded { DocumentsContract.renameDocument(resolver, target, unique(parent, wanted)) }
                            ?: run { delete(target); throw couldNotSave() }
                    } else target
                    return placedEntry(folder, parent, placed) ?: throw couldNotSave()
                } finally {
                    done()
                }
            }

            override fun abort() {
                try {
                    runCatching { stream.close() }
                    delete(target)
                } finally {
                    done()
                }
            }
        }
    }

    private fun create(parent: Doc, mime: String, name: String): Uri? = guarded { DocumentsContract.createDocument(resolver, parent.uri, mime, name) }

    private fun delete(uri: Uri) {
        guarded { DocumentsContract.deleteDocument(resolver, uri) }
    }

    private fun flags(uri: Uri): Int = guarded {
        resolver.query(uri, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { c -> if (c.moveToFirst()) c.getInt(0) else null }
    } ?: 0

    /** [name], or "name (2)…" if the folder has something by that name already. */
    private fun unique(parent: Doc, name: String): String {
        val taken = guarded {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(parent.tree, parent.id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                buildSet { while (c.moveToNext()) c.getString(0)?.let { add(it.lowercase()) } }
            }
        }.orEmpty()
        // Lowercase: the phone's storage doesn't tell "Photo.jpg" from "photo.jpg".
        return Receiving.unique(name) { it.lowercase() in taken }
    }

    /** How the file put in place at [uri] is now listed, under its own name (the provider may have changed it). */
    private fun placedEntry(folder: String, parent: Doc, uri: Uri): FileEntry? = guarded {
        resolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val name = c.getString(1) ?: return@use null
            entry(doc(c, FolderPaths.child(folder, name), parent.tree), counting = false)
        }
    }

    private fun couldNotSave() = ServiceError(ServiceError.Code.FAILED, "Couldn’t save it in that folder on ${phone.name()}.")

    private companion object {
        const val STORE = "files"
        const val KEY = "picked"
        const val OCTET = "application/octet-stream"
        const val CHANNEL = "asks"
        const val ASKED = 0x6f67_0180

        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )

        const val IDS_KEPT = 4096
        const val ID_KEPT_MS = 60_000L
        const val COUNTING_MS = 1_500L
        const val SEARCH_MS = 8_000L
        const val SEARCH_FOLDERS = 3_000
        const val SEARCH_FOUND = 1_000
        const val SEARCH_KEPT_MS = 30_000L
    }
}
