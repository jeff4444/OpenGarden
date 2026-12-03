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

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The viewing side ([DevicePages]): asks other devices, and keeps what it learns. Catalogues,
 * overviews, lists and thumbnails go on disk ([KeptStore]); conversations, notifications and
 * message pictures stay in memory only and are gone when the app closes.
 *
 * A device that isn't linked is answered AWAY at once; one that doesn't answer in time, BUSY.
 * Futures complete on a thread of the client's, never the link's, and fail with [ServiceError]
 * itself (not wrapped), so a page can show its words as they are.
 */
internal class Client(
    private val link: Link,
    private val kept: KeptStore,
    private val streams: StreamTable,
    private val timer: ScheduledExecutorService,
    private val writers: ExecutorService,
    private val opened: File,
    /** This device's own Contacts, for naming numbers on other devices' pages ([GardenBook]). */
    private val ownContacts: () -> ContactsSource? = { null },
) : DevicePages {

    lateinit var engine: Engine
    override val transfers: Transfers get() = engine

    /** Answers complete futures here, so whatever a page chains on them never runs on the link's thread. */
    private val answers = Executors.newCachedThreadPool { Thread(it, "pages-answer").apply { isDaemon = true } }
    /** Listeners hear things here, one at a time, in order. */
    private val telling = Executors.newSingleThreadExecutor { Thread(it, "pages-listeners").apply { isDaemon = true } }
    /** Work a request needs done before it can ask (sending a message's attachments). */
    private val work = Executors.newCachedThreadPool { Thread(it, "pages-client").apply { isDaemon = true } }

    private val listeners = CopyOnWriteArrayList<PageListener>()
    private val catalogues = ConcurrentHashMap<String, Catalogue>()
    private val overviews = ConcurrentHashMap<String, Overview>()
    // Held in memory only: words people wrote never go on this device's disk.
    private val conversationsKept = ConcurrentHashMap<String, Kept<Page<Conversation>>>()

    /** Names for the numbers a device's Messages couldn't name, from the garden's other Contacts. */
    private val book = GardenBook(ownContacts, ::sharingContacts, { device, cursor -> contacts(device, null, cursor) }, timer)

    private fun sharingContacts(): List<String> =
        catalogues.keys.filter { link.linked(it) && catalogues[it]?.offer(Category.CONTACTS)?.readiness == Readiness.READY }

    private fun named(conversation: Conversation) = Addresses.named(conversation, book::nameFor)

    private fun named(page: Page<Conversation>) = page.copy(items = page.items.map(::named))
    private val notesKept = ConcurrentHashMap<String, Kept<List<Note>>>()
    private val pictures = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        var bytes = 0L
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean {
            if (bytes <= PICTURES_MAX) return false
            bytes -= eldest.value.size
            return true
        }
    }

    // ---- Asking -------------------------------------------------------------------------------

    class Reply(val content: ByteArray, val bin: Boolean, val none: Boolean)

    private inner class Pending(val device: String, timeoutMs: Long, val onAnswer: ((Wire.Frame) -> Unit)?) {
        val future = CompletableFuture<Reply>()
        @Volatile var deadline = if (timeoutMs > 0) System.currentTimeMillis() + timeoutMs else Long.MAX_VALUE
        /** What has come of a long answer, grown as it arrives (never ahead of it), up to [expected]. */
        var buffer: ByteArray? = null
        var expected = 0
        var filled = 0
        var bin = false

        init {
            // However it ends, what it held back of the budget is given back.
            future.whenComplete { _, _ -> release() }
        }

        /** Gives back what this answer held of [budget]. */
        fun release() {
            val held = expected
            expected = 0
            if (held > 0) budget.addAndGet(-held.toLong())
        }
    }

    /**
     * What long answers coming in may say they will need, together (security #22): a device that
     * says every answer will be 32 MiB can't make this one keep more than this in waiting. And
     * memory is taken only as the bytes arrive, never on a header's word alone.
     */
    private val budget = java.util.concurrent.atomic.AtomicLong()

    private val ids = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, Pending>()

    init {
        opened.deleteRecursively()
        opened.mkdirs()
    }

    /**
     * Asks [device] to do [op]. [onAnswer] runs on the link's thread as the answer arrives, before
     * anything after it: a stream's pieces follow its answer at once.
     */
    fun ask(device: String, op: String, args: JsonObject = EMPTY, timeoutMs: Long = ASK_MS, onAnswer: ((Wire.Frame) -> Unit)? = null): CompletableFuture<Reply> {
        if (!link.linked(device)) return failed(away(device))
        val id = ids.getAndIncrement()
        val waiting = Pending(device, timeoutMs, onAnswer)
        pending[id] = waiting
        val header = Wire.header("id" to id, "op" to op, "a" to args)
        link.post(device, Wire.ASK, header).thenAccept { sent ->
            if (sent || pending.remove(id) == null) return@thenAccept
            // Linked, yet the garden won't carry pages to it: an older app, which hasn't proven who it is.
            val why = if (link.linked(device)) ServiceError(ServiceError.Code.NOT_OFFERED, "${link.name(device)} needs a newer OpenGarden for its page to show here.") else away(device)
            answers.execute { waiting.future.completeExceptionally(why) }
        }
        // Nothing ticks while nothing is asked: each ask has a timer of its own, until it is answered.
        val timeout = if (timeoutMs > 0) timer.schedule({ runCatching { expire(id) } }, timeoutMs, TimeUnit.MILLISECONDS) else null
        // A look that hears nothing back is asked once more, in case the first was lost.
        val again = if (op in LOOKS && onAnswer == null && (timeoutMs <= 0 || timeoutMs > AGAIN_MS)) timer.schedule({ runCatching { again(id, header) } }, AGAIN_MS, TimeUnit.MILLISECONDS) else null
        // A page that stops waiting (it scrolled away) stops the work there too.
        waiting.future.whenComplete { _, error ->
            timeout?.cancel(false)
            again?.cancel(false)
            if (error is CancellationException && pending.remove(id) != null) link.post(device, Wire.CANCEL, Wire.header("id" to id))
        }
        return waiting.future
    }

    /**
     * Sends a look again, under the same id, when nothing of its answer has come. An ask written
     * onto a link just as the two ends settle on another one is lost without a word (seen right
     * after a Mac's OpenGarden restarted: "didn't answer", then Try again worked at once). The
     * other end works on only one of the two: a copy of one still being worked on is let go.
     */
    private fun again(id: Long, header: JsonObject) {
        val waiting = pending[id] ?: return
        if (waiting.buffer != null || !link.linked(waiting.device)) return
        link.post(waiting.device, Wire.ASK, header)
    }

    /** An answer, or its first part. On the link's thread: quick. */
    fun answer(from: String, frame: Wire.Frame) {
        val id = frame.long("id") ?: return
        val waiting = pending[id]?.takeIf { it.device == from } ?: return
        frame.string("e")?.let { code ->
            pending.remove(id)
            // A file that didn't arrive whole there is sent again from the start.
            val error = if (frame.bool("again")) Mismatch() else ServiceError(Wire.code(code), frame.string("w") ?: "${link.name(from)} couldn't do that.")
            answers.execute { waiting.future.completeExceptionally(error) }
            return
        }
        val size = frame.int("size")
        if (size != null && size > frame.length) {
            if (size > Wire.ANSWER_MAX || budget.addAndGet(size.toLong()) > ANSWERS_BUDGET) {
                if (size <= Wire.ANSWER_MAX) budget.addAndGet(-size.toLong())
                pending.remove(id)
                answers.execute { waiting.future.completeExceptionally(ServiceError(ServiceError.Code.TOO_LARGE, "That is too large to fetch from ${link.name(from)}.")) }
                return
            }
            waiting.expected = size
            waiting.buffer = ByteArray(minOf(size, maxOf(frame.length * 2, FIRST_BUFFER))).also { frame.copyTo(it, 0) }
            waiting.filled = frame.length
            waiting.bin = frame.bool("bin")
            waiting.deadline = maxOf(waiting.deadline, System.currentTimeMillis() + ASK_MS)
            return
        }
        pending.remove(id)
        runCatching { waiting.onAnswer?.invoke(frame) }.onFailure { error ->
            answers.execute { waiting.future.completeExceptionally(error as? ServiceError ?: ServiceError(ServiceError.Code.FAILED, "It couldn't be written here.")) }
            return
        }
        val reply = Reply(frame.content(), frame.bool("bin"), frame.bool("none"))
        answers.execute { waiting.future.complete(reply) }
    }

    /** More of a long answer. */
    fun more(from: String, frame: Wire.Frame) {
        val id = frame.long("id") ?: return
        val waiting = pending[id]?.takeIf { it.device == from } ?: return
        var buffer = waiting.buffer ?: return
        val at = frame.int("at") ?: return
        if (at != waiting.filled || at + frame.length > waiting.expected) {
            pending.remove(id)
            answers.execute { waiting.future.completeExceptionally(ServiceError(ServiceError.Code.FAILED, "${link.name(from)} sent something that didn't fit together.")) }
            return
        }
        // Grown as the bytes come, by doubling, up to what was said.
        if (at + frame.length > buffer.size) {
            buffer = buffer.copyOf(minOf(waiting.expected, maxOf(buffer.size * 2, at + frame.length)))
            waiting.buffer = buffer
        }
        frame.copyTo(buffer, at)
        waiting.filled += frame.length
        waiting.deadline = maxOf(waiting.deadline, System.currentTimeMillis() + ASK_MS)
        if (waiting.filled == waiting.expected) {
            pending.remove(id)
            val whole = if (buffer.size == waiting.expected) buffer else buffer.copyOf(waiting.expected)
            val reply = Reply(whole, waiting.bin, false)
            answers.execute { waiting.future.complete(reply) }
        }
    }

    /** An ask's time is up, unless a long answer is still coming in (then it waits as long again). */
    private fun expire(id: Long) {
        val waiting = pending[id] ?: return
        val left = waiting.deadline - System.currentTimeMillis()
        if (left > 0) {
            val again = timer.schedule({ runCatching { expire(id) } }, left, TimeUnit.MILLISECONDS)
            waiting.future.whenComplete { _, _ -> again.cancel(false) }
            return
        }
        if (pending.remove(id) == null) return
        link.post(waiting.device, Wire.CANCEL, Wire.header("id" to id))
        waiting.future.completeExceptionally(ServiceError(ServiceError.Code.BUSY, "${link.name(waiting.device)} didn't answer. Try again in a moment."))
    }

    /** Asks, then reads the answer as [serializer] says. */
    private fun <T> call(device: String, op: String, serializer: KSerializer<T>, args: JsonObject = EMPTY, timeoutMs: Long = ASK_MS, keep: ((T) -> Unit)? = null): CompletableFuture<T> {
        val out = CompletableFuture<T>()
        val asked = ask(device, op, args, timeoutMs)
        out.whenComplete { _, error -> if (error is CancellationException) asked.cancel(true) }
        asked.whenComplete { reply, error ->
            if (error != null) {
                out.completeExceptionally(shown(error, device))
                return@whenComplete
            }
            val value = try {
                Wire.json.decodeFromString(serializer, reply.content.toString(Charsets.UTF_8))
            } catch (e: Exception) {
                out.completeExceptionally(ServiceError(ServiceError.Code.FAILED, "${link.name(device)} answered in a way this OpenGarden doesn't understand."))
                return@whenComplete
            }
            keep?.let { runCatching { it(value) } }
            out.complete(value)
        }
        return out
    }

    private fun unit(device: String, op: String, args: JsonObject = EMPTY, timeoutMs: Long = ASK_MS): CompletableFuture<Unit> {
        val out = CompletableFuture<Unit>()
        ask(device, op, args, timeoutMs).whenComplete { _, error -> if (error != null) out.completeExceptionally(shown(error, device)) else out.complete(Unit) }
        return out
    }

    /** A picture: from what is kept if it is there (even for an away device), else asked for and then kept. */
    private fun picture(device: String, key: String, op: String, args: JsonObject, timeoutMs: Long = THUMB_MS, memoryOnly: Boolean = false): CompletableFuture<ByteArray?> {
        val full = "$device|$key"
        if (memoryOnly) synchronized(pictures) { pictures[full] }?.let { return done(it.takeIf { b -> b.isNotEmpty() }) }
        else kept.get(device, key)?.let { return done(it.first.takeIf { b -> b.isNotEmpty() }) }
        val out = CompletableFuture<ByteArray?>()
        val asked = ask(device, op, args, timeoutMs)
        out.whenComplete { _, error -> if (error is CancellationException) asked.cancel(true) }
        asked.whenComplete { reply, error ->
            if (error != null) {
                out.completeExceptionally(shown(error, device))
                return@whenComplete
            }
            val bytes = if (reply.none) ByteArray(0) else reply.content
            // "None" is kept too, so a picture the device can't make isn't asked for again and again.
            if (memoryOnly) synchronized(pictures) { pictures.put(full, bytes)?.let { pictures.bytes -= it.size }; pictures.bytes += bytes.size }
            else kept.put(device, key, bytes)
            out.complete(bytes.takeIf { it.isNotEmpty() })
        }
        return out
    }

    private fun away(device: String) = ServiceError(ServiceError.Code.AWAY, "${link.name(device)} is away.")

    /** Any failure as a page is given it: always a [ServiceError] with words. */
    private fun shown(error: Throwable, device: String): Throwable = when (val e = plain(error, device)) {
        is Stopped -> if (e.why == Stopped.Why.GONE || !link.linked(device)) away(device) else ServiceError(ServiceError.Code.BUSY, "${link.name(device)} stopped sending it. Try again.")
        is Mismatch -> ServiceError(ServiceError.Code.FAILED, "It didn't arrive whole. Try again.")
        else -> e
    }

    /** Any failure as a [ServiceError] with words. */
    private fun plain(error: Throwable, device: String): Throwable {
        var e = error
        while ((e is CompletionException || e is ExecutionException) && e.cause != null) e = e.cause!!
        return when (e) {
            is ServiceError, is CancellationException, is Mismatch, is Stopped -> e
            is TimeoutException -> ServiceError(ServiceError.Code.BUSY, "${link.name(device)} didn't answer. Try again in a moment.")
            else -> ServiceError(ServiceError.Code.FAILED, "Something went wrong with ${link.name(device)}. Try again.")
        }
    }

    // ---- What other devices say -------------------------------------------------------------

    fun catalogueHeard(from: String, frame: Wire.Frame) {
        val catalogue = runCatching { Wire.json.decodeFromJsonElement(Catalogue.serializer(), frame.header) }.getOrNull() ?: return
        catalogues[from] = catalogue
        writers.execute { kept.keepCatalogue(from, catalogue) }
        tell { it.catalogueChanged(from, catalogue) }
    }

    fun event(from: String, frame: Wire.Frame) {
        val text = frame.text()
        runCatching {
            when (frame.string("e")) {
                "overview" -> {
                    val overview = Wire.json.decodeFromString<Overview>(text)
                    overviews[from] = overview
                    writers.execute { kept.keepOverview(from, overview) }
                    tell { it.overviewChanged(from, overview) }
                }
                "note.posted" -> {
                    val note = Wire.json.decodeFromString<Note>(text)
                    notesKept.computeIfPresent(from) { _, k -> Kept(listOf(note) + k.value.filter { it.key != note.key }, System.currentTimeMillis()) }
                    tell { it.notePosted(from, note) }
                }
                "note.removed" -> {
                    val key = Wire.json.parseToJsonElement(text).jsonObject["key"]?.jsonPrimitive?.contentOrNull ?: return
                    notesKept.computeIfPresent(from) { _, k -> Kept(k.value.filter { it.key != key }, System.currentTimeMillis()) }
                    tell { it.noteRemoved(from, key) }
                }
                "message" -> {
                    val message = Addresses.named(Wire.json.decodeFromString<Message>(text), book::nameFor)
                    tell { it.messageChanged(from, message) }
                }
                "conversation" -> {
                    val conversation = named(Wire.json.decodeFromString<Conversation>(text))
                    conversationsKept.computeIfPresent(from) { _, k -> Kept(k.value.copy(items = listOf(conversation) + k.value.items.filter { it.id != conversation.id }), System.currentTimeMillis()) }
                    tell { it.conversationChanged(from, conversation) }
                }
                "photos.changed" -> tell { it.photosChanged(from) }
                "folder.changed" -> {
                    val path = Wire.json.parseToJsonElement(text).jsonObject["path"]?.jsonPrimitive?.contentOrNull ?: return
                    tell { it.folderChanged(from, path) }
                }
                "rcs" -> {
                    val pairing = Wire.json.decodeFromString<RcsPairing>(text)
                    tell { it.rcsChanged(from, pairing) }
                }
                "transfer" -> engine.relayHeard(from, Wire.json.parseToJsonElement(text).jsonObject)
            }
        }
    }

    fun tell(what: (PageListener) -> Unit) {
        if (listeners.isEmpty()) return
        runCatching { telling.execute { for (listener in listeners) runCatching { what(listener) } } }
    }

    // ---- Links ---------------------------------------------------------------------------------

    private val watching = ConcurrentHashMap<Pair<String, Category>, AtomicInteger>()

    fun linked(device: String) {
        for ((key, count) in watching) if (key.first == device && count.get() > 0) link.send(device, Wire.WATCH, Wire.header("c" to key.second.wire))
    }

    fun unlinked(device: String) {
        val error = away(device)
        for ((id, waiting) in pending.entries.toList()) {
            if (waiting.device == device && pending.remove(id) != null) answers.execute { waiting.future.completeExceptionally(error) }
        }
    }

    /** The devices this holds anything of. */
    fun known(): Set<String> = catalogues.keys + overviews.keys + conversationsKept.keys + notesKept.keys + watching.keys.map { it.first }

    /** A device taken out of the garden: everything known of it goes. */
    fun forget(device: String) {
        catalogues.remove(device)
        overviews.remove(device)
        conversationsKept.remove(device)
        notesKept.remove(device)
        synchronized(pictures) {
            val gone = pictures.keys.filter { it.startsWith("$device|") }
            for (key in gone) pictures.remove(key)?.let { pictures.bytes -= it.size }
        }
        watching.keys.removeAll { it.first == device }
    }

    /** Lists and thumbnails go; catalogues and overviews stay, so pages still have their tabs. */
    fun clearKept() {
        conversationsKept.clear()
        notesKept.clear()
        synchronized(pictures) { pictures.clear(); pictures.bytes = 0 }
        kept.clear()
    }

    fun close() {
        answers.shutdownNow()
        telling.shutdownNow()
        work.shutdownNow()
    }

    // ---- DevicePages ----------------------------------------------------------------------------

    override fun catalogue(device: String): Catalogue? = catalogues[device] ?: kept.catalogue(device)?.also { catalogues.putIfAbsent(device, it) }

    override fun overview(device: String): Overview? = overviews[device] ?: kept.overview(device)?.also { overviews.putIfAbsent(device, it) }

    override fun listen(listener: PageListener): Closeable {
        listeners += listener
        return Closeable { listeners -= listener }
    }

    override fun watch(device: String, category: Category): Closeable {
        val count = watching.computeIfAbsent(device to category) { AtomicInteger() }
        if (count.incrementAndGet() == 1) link.post(device, Wire.WATCH, Wire.header("c" to category.wire))
        val closed = AtomicBoolean(false)
        return Closeable {
            if (closed.compareAndSet(false, true) && count.decrementAndGet() == 0) link.post(device, Wire.UNWATCH, Wire.header("c" to category.wire))
        }
    }

    override fun ring(device: String) = unit(device, "device.ring")
    override fun media(device: String, action: MediaAction) = unit(device, "media.control", Wire.header("action" to action.name.lowercase()))
    override fun askPermission(device: String, category: Category) = unit(device, "permission.ask", Wire.header("c" to category.wire))

    fun overviewNow(device: String): CompletableFuture<Overview> = call(device, "overview.get", Overview.serializer()) { overview ->
        overviews[device] = overview
        writers.execute { kept.keepOverview(device, overview) }
    }

    override fun roots(device: String) = call(device, "files.roots", ListSerializer(Root.serializer())) { keep(device, ROOTS, ListSerializer(Root.serializer()), it) }

    override fun list(device: String, path: String, sort: Sort, cursor: String?) =
        call(device, "files.list", Page.serializer(FileEntry.serializer()), Wire.header("path" to path, "sort" to sort.name.lowercase(), "cursor" to cursor)) {
            if (cursor == null) keep(device, "list|$path|$sort", Page.serializer(FileEntry.serializer()), it)
        }

    override fun search(device: String, query: String, cursor: String?) =
        call(device, "files.search", Page.serializer(FileEntry.serializer()), Wire.header("query" to query, "cursor" to cursor))

    override fun fileThumbnail(device: String, entry: FileEntry, size: Int): CompletableFuture<ByteArray?> {
        if (entry.folder || !entry.thumbnail) return done(null)
        return picture(device, "thumb|file|${entry.path}|${entry.modified}|${entry.size}|$size", "files.thumb", Wire.header("path" to entry.path, "size" to size))
    }

    /**
     * Files being opened now, by where their copy goes: a second open of the same file (a
     * double-click) waits for the first rather than pulling into the same partial copy, which
     * left one of them with "It couldn't be saved here" and could mix the two (finding 5).
     */
    private val opening = ConcurrentHashMap<File, CompletableFuture<File>>()

    override fun open(device: String, entry: FileEntry): CompletableFuture<File> {
        if (entry.folder) return failed(ServiceError(ServiceError.Code.NOT_FOUND, "Only files can be opened."))
        val dir = File(opened, Wire.sha("$device|${entry.path}".toByteArray()).take(16))
        val file = File(dir, Names.safe(entry.name))
        opening[file]?.let { return it }
        if (file.exists() && file.length() == entry.size && file.lastModified() / 1000 == entry.modified / 1000) return done(file)
        if (!link.linked(device)) return failed(away(device))
        val out = CompletableFuture<File>()
        opening.putIfAbsent(file, out)?.let { return it }
        fun finish(result: File?, error: Throwable?) {
            opening.remove(file, out)
            if (result != null) out.complete(result) else out.completeExceptionally(error)
        }
        dir.mkdirs()
        val partial = File(dir, ".${file.name}.part").apply { delete() }
        val pulling = runCatching { pull(device, Remote.FileAt(entry.path), partial, entry.size, entry.modified, prefix = null, progress = {}).done }
            .getOrElse { finish(null, it); return out }
        pulling.whenComplete { _, error ->
            if (error != null) {
                partial.delete()
                finish(null, shown(error, device))
                return@whenComplete
            }
            file.delete()
            if (!partial.renameTo(file)) {
                finish(null, ServiceError(ServiceError.Code.FAILED, "It couldn't be saved here."))
                return@whenComplete
            }
            if (entry.modified > 0) file.setLastModified(entry.modified)
            finish(file, null)
        }
        return out
    }

    override fun albums(device: String) = call(device, "photos.albums", ListSerializer(Album.serializer())) { keep(device, "albums", ListSerializer(Album.serializer()), it) }

    override fun photos(device: String, album: String?, cursor: String?) =
        call(device, "photos.list", Page.serializer(Photo.serializer()), Wire.header("album" to album, "cursor" to cursor)) {
            if (cursor == null) keep(device, "photos|$album", Page.serializer(Photo.serializer()), it)
        }

    override fun photoThumbnail(device: String, photo: Photo, size: Int) =
        picture(device, "thumb|photo|${photo.id}|${photo.taken}|${photo.size}|$size", "photos.thumb", Wire.header("id" to photo.id, "size" to size))

    override fun preview(device: String, photo: Photo, maxSide: Int): CompletableFuture<ByteArray> {
        val out = CompletableFuture<ByteArray>()
        picture(device, "preview|${photo.id}|${photo.taken}|${photo.size}|$maxSide", "photos.preview", Wire.header("id" to photo.id, "max" to maxSide), PREVIEW_MS).whenComplete { bytes, error ->
            when {
                error != null -> out.completeExceptionally(error)
                bytes == null -> out.completeExceptionally(ServiceError(ServiceError.Code.NOT_FOUND, "${link.name(device)} couldn't make a picture of that."))
                else -> out.complete(bytes)
            }
        }
        return out
    }

    override fun contacts(device: String, query: String?, cursor: String?) =
        call(device, "contacts.list", Page.serializer(Contact.serializer()), Wire.header("query" to query, "cursor" to cursor)) {
            if (cursor == null && query == null) keep(device, "contacts", Page.serializer(Contact.serializer()), it)
        }

    override fun contactPhoto(device: String, contact: Contact, size: Int): CompletableFuture<ByteArray?> {
        if (!contact.photo) return done(null)
        return picture(device, "contact|${contact.id}|$size", "contacts.photo", Wire.header("id" to contact.id, "size" to size))
    }

    override fun notifications(device: String) = call(device, "notifications.list", ListSerializer(Note.serializer())) {
        notesKept[device] = Kept(it, System.currentTimeMillis())
    }

    override fun appIcon(device: String, app: String) = picture(device, "icon|$app", "notifications.icon", Wire.header("app" to app))
    override fun dismiss(device: String, key: String) = unit(device, "notifications.dismiss", Wire.header("key" to key))
    override fun reply(device: String, key: String, action: Int, text: String) = unit(device, "notifications.reply", Wire.header("key" to key, "action" to action, "text" to text), SEND_MS)
    override fun action(device: String, key: String, action: Int) = unit(device, "notifications.action", Wire.header("key" to key, "action" to action))

    override fun conversations(device: String, cursor: String?): CompletableFuture<Page<Conversation>> =
        call(device, "messages.conversations", Page.serializer(Conversation.serializer()), Wire.header("cursor" to cursor)) {
            if (cursor == null) conversationsKept[device] = Kept(it, System.currentTimeMillis())
        }.thenCompose { page -> book.fresh(NAMES_WAIT_MS).thenApplyAsync({ named(page) }, answers) }

    override fun thread(device: String, conversation: String, before: String?): CompletableFuture<Page<Message>> =
        call(device, "messages.thread", Page.serializer(Message.serializer()), Wire.header("conversation" to conversation, "before" to before))
            .thenApply { page -> page.copy(items = page.items.map { Addresses.named(it, book::nameFor) }) }

    override fun send(device: String, conversation: String?, to: List<String>, text: String?, attachments: List<File>): CompletableFuture<Message> {
        if (!link.linked(device)) return failed(away(device))
        val args = { spooled: List<String> ->
            JsonObject(
                Wire.header("conversation" to conversation, "text" to text) + mapOf(
                    "to" to JsonArray(to.map(::JsonPrimitive)),
                    "attachments" to JsonArray(spooled.map(::JsonPrimitive)),
                ),
            )
        }
        if (attachments.isEmpty()) return call(device, "messages.send", Message.serializer(), args(emptyList()), SEND_MS)
        // Attachments go first, each as a stream, then the message that names them.
        val out = CompletableFuture<Message>()
        work.execute {
            try {
                val spooled = attachments.map { file ->
                    val entry = push(device, file, Wire.header("transfer" to java.util.UUID.randomUUID().toString(), "name" to file.name, "size" to file.length(), "purpose" to "attachment"), restart = true) {}
                    entry.path
                }
                call(device, "messages.send", Message.serializer(), args(spooled), SEND_MS).whenComplete { message, error ->
                    if (error != null) out.completeExceptionally(error) else out.complete(message)
                }
            } catch (e: Exception) {
                out.completeExceptionally(shown(e, device))
            }
        }
        return out
    }

    override fun markRead(device: String, conversation: String) = unit(device, "messages.markRead", Wire.header("conversation" to conversation))

    override fun attachmentThumbnail(device: String, attachment: Attachment, size: Int) =
        picture(device, "attachment|${attachment.id}|$size", "messages.attachmentThumb", Wire.header("id" to attachment.id, "size" to size, "mime" to attachment.mime, "bytes" to attachment.size), memoryOnly = true)

    override fun rcs(device: String) = call(device, "messages.rcs", RcsPairing.serializer().nullable)
    override fun setRcs(device: String, on: Boolean) = call(device, "messages.setRcs", RcsPairing.serializer().nullable, Wire.header("on" to on), SEND_MS)

    override fun keptRoots(device: String) = keptOf(device, ROOTS, ListSerializer(Root.serializer()))
    override fun keptList(device: String, path: String, sort: Sort) = keptOf(device, "list|$path|$sort", Page.serializer(FileEntry.serializer()))
    override fun keptAlbums(device: String) = keptOf(device, "albums", ListSerializer(Album.serializer()))
    override fun keptPhotos(device: String, album: String?) = keptOf(device, "photos|$album", Page.serializer(Photo.serializer()))
    override fun keptContacts(device: String) = keptOf(device, "contacts", Page.serializer(Contact.serializer()))
    override fun keptConversations(device: String) = conversationsKept[device]?.let { Kept(named(it.value), it.at) }
    override fun keptNotifications(device: String) = notesKept[device]

    private fun <T> keep(device: String, key: String, serializer: KSerializer<T>, value: T) {
        val bytes = Wire.json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)
        writers.execute { kept.put(device, "kept|$key", bytes) }
    }

    private fun <T> keptOf(device: String, key: String, serializer: KSerializer<T>): Kept<T>? {
        val (bytes, at) = kept.get(device, "kept|$key") ?: return null
        return runCatching { Kept(Wire.json.decodeFromString(serializer, bytes.toString(Charsets.UTF_8)), at) }.getOrNull()
    }

    // ---- Streams -----------------------------------------------------------------------------

    /** A fetch on its way in: [done] completes with the size once the whole file is in place and its SHA-256 matched. */
    class Pulling(val done: CompletableFuture<Long>, val stop: (Stopped.Why) -> Unit)

    /**
     * Fetches [what] from [device] into [partial], carrying on from what [partial] holds if [size]
     * and [modified] are what the device still says; [prefix] is the SHA-256 so far of what it
     * holds (null: it is read again). [started] hears the file's size and modified time as the
     * device tells them, before any of it arrives.
     */
    fun pull(device: String, what: Remote, partial: File, size: Long?, modified: Long?, prefix: MessageDigest?, started: (StreamStart) -> Unit = {}, progress: (Long) -> Unit): Pulling {
        val done = CompletableFuture<Long>()
        val s = random.nextLong() and Long.MAX_VALUE
        val have = if (partial.exists()) partial.length() else 0L
        val digest = if (have > 0) prefix ?: MessageDigest.getInstance("SHA-256").also { d -> partial.inputStream().use { Outflow.skip(it, have, d) } } else MessageDigest.getInstance("SHA-256")
        val flow = AtomicReference<Inflow?>(null)
        val output = AtomicReference<FileOutputStream?>(null)
        val movedAt = AtomicLong(System.currentTimeMillis())
        val args = Wire.header("what" to Server.remote(what), "offset" to have, "size" to size, "modified" to modified, "s" to s, "w" to Wire.WINDOW_PIECES)
        val asked = ask(device, "stream.read", args, ASK_MS) { frame ->
            // On the link's thread, before the first piece: where it starts, and somewhere to write.
            val start = Wire.json.decodeFromString<StreamStart>(frame.text())
            if (start.from != 0L && start.from != have) throw ServiceError(ServiceError.Code.FAILED, "${link.name(device)} started in the wrong place.")
            val from = start.from
            if (from == 0L) digest.reset()
            started(start)
            // Opened to add to, and emptied when starting over: Windows won't open a hidden file (a
            // partial file is hidden there) to be written over, only to be added to.
            val out = FileOutputStream(partial, true).also { output.set(it) }
            if (from == 0L) out.channel.truncate(0)
            val most = if (start.size >= 0) start.size else Long.MAX_VALUE
            movedAt.set(System.currentTimeMillis())
            val inflow = Inflow(link, device, s, out, digest, from, most, writers, object : Inflow.Listener {
                override fun progress(written: Long) {
                    movedAt.set(System.currentTimeMillis())
                    progress(written)
                }

                override fun ended(written: Long, whole: Boolean) {
                    runCatching { out.close() }
                    flow.get()?.let { streams.remove(s, it) }
                    if (whole) done.complete(written) else done.completeExceptionally(Mismatch())
                }

                override fun stopped(why: Stopped.Why, error: Throwable?) {
                    runCatching { out.close() }
                    flow.get()?.let { streams.remove(s, it) }
                    done.completeExceptionally(
                        when {
                            error is ServiceError -> error
                            error != null -> ServiceError(ServiceError.Code.FAILED, "It couldn't be saved here.")
                            else -> Stopped(why)
                        },
                    )
                }
            })
            flow.set(inflow)
            streams.add(s, inflow)
        }
        asked.whenComplete { _, error ->
            if (error != null) {
                runCatching { output.get()?.close() }
                done.completeExceptionally(plain(error, device))
            }
        }
        val stop = { why: Stopped.Why ->
            if (!asked.isDone) asked.cancel(true)
            link.post(device, Wire.CANCEL, Wire.header("s" to s, "keep" to (if (why == Stopped.Why.PAUSED) true else null)))
            flow.get()?.halt(why) ?: done.completeExceptionally(Stopped(why))
            Unit
        }
        // A sender that goes quiet while the link stays up has stalled.
        val watchdog = timer.scheduleWithFixedDelay({
            if (asked.isDone && !done.isDone && System.currentTimeMillis() - movedAt.get() > Outflow.STALL_MS) stop(Stopped.Why.STALLED)
        }, 5, 5, TimeUnit.SECONDS)
        done.whenComplete { _, _ -> watchdog.cancel(false) }
        return Pulling(done, stop)
    }

    /** A copy whose SHA-256 didn't match: it starts again. */
    class Mismatch : Exception("mismatch")

    /**
     * Sends [file] to [device] as a stream, carrying on from where [device] says it got to.
     * [header] says what it is (transfer, name, size, mime, to, folder, purpose). Blocks until the
     * device has it, and returns how it is listed there. [control] is given the stream as it
     * starts, to stop it. Throws [ServiceError] or [Stopped].
     */
    fun push(device: String, file: File, header: JsonObject, restart: Boolean, control: (Outflow) -> Unit = {}, progress: (Long) -> Unit): FileEntry =
        push(device, header, restart, file.length(), control, progress) { file.inputStream() }

    fun push(device: String, header: JsonObject, restart: Boolean, size: Long, control: (Outflow) -> Unit, progress: (Long) -> Unit, open: () -> InputStream): FileEntry {
        val s = random.nextLong() and Long.MAX_VALUE
        val out = Outflow(link, device, s)
        streams.add(s, out)
        var waiting: CompletableFuture<Reply>? = null
        try {
            control(out)
            val args = JsonObject(header + mapOf("s" to JsonPrimitive(s), "restart" to JsonPrimitive(restart)))
            val asked = ask(device, "stream.write", args, timeoutMs = 0)
            waiting = asked
            // An answer before any window: refused, or (after a dropped link) it was there already.
            asked.whenComplete { _, _ -> out.halt(Stopped.Why.CANCELLED) }
            val from = try {
                out.awaitStart(ASK_MS)
            } catch (e: Stopped) {
                if (asked.isCompletedExceptionally) throw plain(runCatching { asked.join() }.exceptionOrNull() ?: e, device)
                if (asked.isDone) return Wire.json.decodeFromString(FileEntry.serializer(), asked.join().content.toString(Charsets.UTF_8))
                asked.cancel(true)
                throw e
            }
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                open().use { input ->
                    if (Outflow.skip(input, from, digest) < from) throw ServiceError(ServiceError.Code.FAILED, "It changed here while it was being sent.")
                    val end = out.pump(input, from, size, digest, progress)
                    if (end != size) throw ServiceError(ServiceError.Code.FAILED, "It changed here while it was being sent.")
                    out.finish(end, digest.digest().hex())
                }
            } catch (e: Stopped) {
                // Stopped because the device said no: its words, not ours.
                val refused = runCatching { asked.getNow(null) }.exceptionOrNull()
                if (refused != null) throw plain(refused, device)
                throw e
            }
            val reply = try {
                asked.get(COMMIT_MS, TimeUnit.MILLISECONDS)
            } catch (e: ExecutionException) {
                throw plain(e, device)
            } catch (e: TimeoutException) {
                asked.cancel(true)
                throw ServiceError(ServiceError.Code.BUSY, "${link.name(device)} didn't say it had it. Try again in a moment.")
            }
            return Wire.json.decodeFromString(FileEntry.serializer(), reply.content.toString(Charsets.UTF_8))
        } finally {
            streams.remove(s, out)
            // Paused or stopped part way: nothing more is waited for.
            waiting?.let { if (!it.isDone) it.cancel(true) }
        }
    }

    companion object {
        private val EMPTY = JsonObject(emptyMap())
        private val random = SecureRandom()
        const val ASK_MS = 20_000L
        /**
         * Where a device's places are kept. Places kept before they said whether they ask (a Mac's
         * Desktop) read as never asking, and a computer opened the first one straight away, setting
         * off macOS's question there: those are left where they were, unread.
         */
        internal const val ROOTS = "roots.asks"
        /** How long a look waits for its first word back before it is asked again. */
        internal const val AGAIN_MS = 6_000L
        /** Asks that only look, so asking twice does no harm: the ones sent again if lost. */
        internal val LOOKS = setOf(
            "overview.get", "files.roots", "files.list", "files.search", "files.stat", "files.thumb",
            "photos.albums", "photos.list", "photos.thumb", "photos.preview", "photos.stat",
            "contacts.list", "contacts.photo", "notifications.list", "notifications.icon",
            "messages.conversations", "messages.thread", "messages.attachmentThumb", "messages.rcs",
        )

        /** What long answers may say they need, all together (see [budget]): room for a few of the largest. */
        internal const val ANSWERS_BUDGET = 3L * Wire.ANSWER_MAX

        /** A long answer's first buffer: it grows from there as the bytes come. */
        private const val FIRST_BUFFER = 256 * 1024
        /** How long a conversation list waits for the garden's names the first time ([GardenBook]). */
        const val NAMES_WAIT_MS = 3_000L
        private const val THUMB_MS = 30_000L
        private const val PREVIEW_MS = 60_000L
        private const val SEND_MS = 60_000L
        private const val COMMIT_MS = 120_000L
        private const val PICTURES_MAX = 32L * 1024 * 1024
    }
}
