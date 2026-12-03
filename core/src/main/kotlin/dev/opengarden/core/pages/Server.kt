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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The serving side: answers what other devices ask of this one's [sources]. [Server.received]
 * only reads the frame and hands the work to a pool, so the link's reader is never held up by a
 * slow disk or a slow system call: general asks four at a time, thumbnails four at a time (the
 * plan's "the phone keeps cool"), streams eight. A pool that is full answers BUSY.
 *
 * Every path handed back is checked to lie inside one of the files source's roots before the
 * source sees it. Words in errors are this device's, for the asking page to show as they are.
 */
internal class Server(
    private val link: Link,
    private val sources: Sources,
    private val sharing: SharingStore,
    private val streams: StreamTable,
    private val timer: ScheduledExecutorService,
    private val writers: ExecutorService,
    folder: File,
    /** Where what another device does here is told, for the person here to see (null: nowhere). */
    private val activities: () -> dev.opengarden.core.activity.Activities? = { null },
) {
    /** Files being copied off here now, by device, for "is copying 2 files from here". */
    private val taking = ConcurrentHashMap<String, Int>()

    private fun takingChanged(device: String, by: Int) {
        val count = taking.merge(device, by, Int::plus)?.coerceAtLeast(0) ?: 0
        if (count == 0) taking.remove(device)
        activities()?.taking(device, link.name(device), count)
    }
    /** What a copy between two other devices runs through: this device's transfer engine. */
    @Volatile var relays: Relays? = null

    interface Relays {
        fun start(asker: String, id: String, what: Remote, name: String, size: Long, to: String, destination: Destination, folder: String?): JsonObject
        fun control(asker: String, id: String, action: String)
    }

    private val workers = pool("pages-serve", 4, LinkedBlockingQueue(128))
    private val thumbs = pool("pages-thumb", 4, LinkedBlockingQueue(512))
    /**
     * Files coming in and copies starting, kept apart from [workers] so a look that hangs (macOS
     * holding a folder until someone answers its question) never holds up a file on its way.
     */
    private val movers = pool("pages-move", 2, LinkedBlockingQueue(64))
    private val streamers = ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS, SynchronousQueue()) { Thread(it, "pages-stream").apply { isDaemon = true } }

    /** Asks being worked on, so CANCEL and a dropped link can stop them. */
    private val running = ConcurrentHashMap<Pair<String, Long>, FutureTask<Unit>>()
    private val watchers = ConcurrentHashMap<Category, MutableSet<String>>()

    /** Files being received from another device, kept across a dropped link so the sender can carry on. */
    private class Held(val incoming: Incoming, val digest: MessageDigest, val size: Long) {
        @Volatile var written = 0L
        @Volatile var flow: Inflow? = null
        @Volatile var idleSince = System.currentTimeMillis()
    }
    private val held = ConcurrentHashMap<Pair<String, String>, Held>()

    /** Files received and put in place in the last hour, by sender and transfer, in case the sender didn't hear. */
    private val placed = ConcurrentHashMap<Pair<String, String>, Pair<FileEntry, Long>>()

    private val spool = File(folder, "spool").apply { deleteRecursively(); mkdirs() }

    init {
        timer.scheduleWithFixedDelay({ runCatching { forgetIdle() } }, 5, 5, TimeUnit.MINUTES)
    }

    // ---- The catalogue and the overview -------------------------------------------------------

    fun catalogue(): Catalogue = Catalogue(
        offers = Category.entries.mapNotNull { category ->
            val source = sources.of(category) ?: return@mapNotNull null
            if (!sharing.shared(category)) {
                // Not chosen yet: the others see it as something to ask for, where it can be asked.
                // What it takes from them (files sent here) it takes meanwhile.
                return@mapNotNull if (sharing.waiting(category) && sources.asker != null) {
                    val takes = runCatching { source.abilities() }.getOrDefault(emptySet()).filter { it == Abilities.WRITE }.toSet()
                    Offer(category, Readiness.NEEDS_PERMISSION, notYet(category), takes, waiting = true)
                } else null
            }
            val (readiness, needs) = runCatching { source.readiness() }.getOrDefault(Readiness.READY to null)
            Offer(category, readiness, needs, runCatching { source.abilities() }.getOrDefault(emptySet()))
        },
    )

    @Volatile private var lastCatalogue: String? = null

    /**
     * False if it couldn't go: the link isn't one pages may travel on yet. What one device heard
     * isn't what all did: a change sent to one as it linked still goes to the others.
     */
    fun sendCatalogue(to: String): Boolean {
        val text = Wire.json.encodeToString(catalogue())
        return link.send(to, Wire.CATALOGUE, Wire.json.parseToJsonElement(text) as JsonObject)
    }

    /** Sends the catalogue to everyone linked, if it is not what they last heard. */
    fun catalogueChanged(linked: Collection<String>, force: Boolean = false) {
        val text = Wire.json.encodeToString(catalogue())
        if (!force && text == lastCatalogue) return
        lastCatalogue = text
        val header = Wire.json.parseToJsonElement(text) as JsonObject
        for (member in linked) link.send(member, Wire.CATALOGUE, header)
    }

    private val overviewLock = Object()
    private var pendingOverview: Overview? = null
    private var overviewSentAt = 0L
    private var overviewScheduled = false

    /**
     * The overview changed: everyone linked hears, since every page shows it, but at most once
     * every [OVERVIEW_EVERY_MS], the last word winning.
     */
    fun overviewChanged(overview: Overview, linked: () -> Collection<String>) {
        synchronized(overviewLock) {
            pendingOverview = overview
            if (overviewScheduled) return
            overviewScheduled = true
            val wait = (overviewSentAt + OVERVIEW_EVERY_MS - System.currentTimeMillis()).coerceAtLeast(0)
            timer.schedule({
                val now = synchronized(overviewLock) {
                    overviewScheduled = false
                    overviewSentAt = System.currentTimeMillis()
                    pendingOverview.also { pendingOverview = null }
                }
                if (now != null && offered(Category.OVERVIEW)) {
                    val body = Wire.json.encodeToString(now.stamped()).toByteArray(Charsets.UTF_8)
                    for (member in linked()) link.send(member, Wire.EVENT, Wire.header("e" to "overview"), body)
                }
            }, wait, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * A new link hears the catalogue and the overview as they are now. False if the catalogue
     * couldn't go yet (the link is an older app's, about to be replaced by one pages may use):
     * the caller tries again.
     */
    fun linked(member: String): Boolean {
        if (!sendCatalogue(member)) return false
        val overview = sources.overview ?: return true
        if (!offered(Category.OVERVIEW)) return true
        runCatching {
            workers.execute {
                val now = runCatching { overview.overview().stamped() }.getOrNull() ?: return@execute
                link.send(member, Wire.EVENT, Wire.header("e" to "overview"), Wire.json.encodeToString(now).toByteArray(Charsets.UTF_8))
            }
        }
        return true
    }

    fun unlinked(member: String) {
        for ((category, set) in watchers) if (set.remove(member)) watchersChanged(category)
        for (key in running.keys.toList()) if (key.first == member) stop(key)
    }

    // ---- Watching -----------------------------------------------------------------------------

    fun watch(member: String, category: Category) {
        if (!sharing.shared(category)) return
        watchers.getOrPut(category) { ConcurrentHashMap.newKeySet() }.add(member)
        watchersChanged(category)
        sharing.used(member, category)
    }

    fun unwatch(member: String, category: Category) {
        if (watchers[category]?.remove(member) == true) watchersChanged(category)
    }

    /** A switch changed: a category no longer shared has no watchers here, until a page opens it again. */
    fun switched() {
        for ((category, set) in watchers) {
            if (sharing.shared(category) || set.isEmpty()) continue
            set.clear()
            watchersChanged(category)
        }
    }

    /** Whether each source was last told it is watched. */
    private val watched = HashMap<Category, Boolean>()

    /** Tells [category]'s source whether any device watches it now, when that has changed. */
    private fun watchersChanged(category: Category) {
        val now = synchronized(watched) {
            val now = watchers[category]?.isNotEmpty() == true
            if ((watched[category] ?: false) == now) return
            watched[category] = now
            now
        }
        runCatching { sources.of(category)?.watched(now) }
    }

    /** A change in [category] goes only to devices whose page of it is open. */
    fun event(category: Category, name: String, body: ByteArray, extra: Pair<String, Any?>? = null) {
        val to = watchers[category]?.toList().orEmpty()
        if (to.isEmpty() || !offered(category)) return
        val header = Wire.header("e" to name, "c" to category.wire, extra ?: ("" to null))
        for (member in to) link.send(member, Wire.EVENT, header, body)
    }

    // ---- Asks ---------------------------------------------------------------------------------

    private class Call(val from: String, val id: Long, val op: String, val args: JsonObject) {
        fun string(key: String): String? = (args[key] as? JsonPrimitive)?.contentOrNull
        fun long(key: String): Long? = (args[key] as? JsonPrimitive)?.longOrNull
        fun int(key: String): Int? = (args[key] as? JsonPrimitive)?.intOrNull
        fun bool(key: String): Boolean = (args[key] as? JsonPrimitive)?.booleanOrNull == true
        fun need(key: String): String = string(key) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
    }

    /** What an ask is answered with. */
    private sealed interface Answer {
        class Json(val bytes: ByteArray) : Answer
        class Bin(val bytes: ByteArray?) : Answer
        object Done : Answer
        /** Answered already, or later, by whatever the ask started. */
        object Handled : Answer
    }

    fun ask(from: String, frame: Wire.Frame) {
        val id = frame.long("id") ?: return
        val op = frame.string("op") ?: return
        val args = frame.header["a"] as? JsonObject ?: JsonObject(emptyMap())
        val call = Call(from, id, op, args)
        val pool = when {
            op.endsWith(".thumb") || op == "contacts.photo" || op == "notifications.icon" || op == "photos.preview" -> thumbs
            op == "stream.read" -> streamers
            op == "stream.write" || op == "copy.start" -> movers
            else -> workers
        }
        val key = from to id
        val task = FutureTask<Unit> {
            try {
                serve(call)
            } finally {
                running.remove(key)
            }
        }
        // The asker sends a look again when it hears nothing: one still being worked on is let be.
        if (running.putIfAbsent(key, task) != null) return
        try {
            pool.execute(task)
        } catch (e: RejectedExecutionException) {
            running.remove(key)
            error(from, id, ServiceError(ServiceError.Code.BUSY, "${link.selfName} is busy. Try again in a moment."))
        }
    }

    fun cancel(from: String, id: Long) = stop(from to id)

    /**
     * Stops an ask. One still waiting its turn is taken out of the queue too: a cancelled task
     * that never starts never reaches its own clean-up, and would keep its place in the queue.
     */
    private fun stop(key: Pair<String, Long>) {
        val task = running.remove(key) ?: return
        task.cancel(true)
        for (pool in listOf(workers, thumbs, movers)) pool.remove(task)
    }

    private fun serve(call: Call) {
        val answer = try {
            run(call)
        } catch (e: ServiceError) {
            error(call.from, call.id, e)
            return
        } catch (e: InterruptedException) {
            return
        } catch (e: Exception) {
            if (Thread.currentThread().isInterrupted) return
            error(call.from, call.id, ServiceError(ServiceError.Code.FAILED, "Something went wrong on ${link.selfName}. Try again."))
            return
        }
        when (answer) {
            is Answer.Json -> content(call.from, call.id, answer.bytes, bin = false)
            is Answer.Bin -> if (answer.bytes == null) link.send(call.from, Wire.ANSWER, Wire.header("id" to call.id, "none" to true)) else content(call.from, call.id, answer.bytes, bin = true)
            Answer.Done -> link.send(call.from, Wire.ANSWER, Wire.header("id" to call.id))
            Answer.Handled -> Unit
        }
    }

    /** Sends an answer's content, in several frames if it is larger than one. */
    private fun content(to: String, id: Long, bytes: ByteArray, bin: Boolean) {
        if (bytes.size > Wire.ANSWER_MAX) {
            error(to, id, ServiceError(ServiceError.Code.TOO_LARGE, "That is too large to send from ${link.selfName}."))
            return
        }
        val first = minOf(bytes.size, Wire.CONTENT_MAX)
        val header = Wire.header("id" to id, "bin" to (if (bin) true else null), "size" to (if (bytes.size > first) bytes.size else null))
        if (!link.send(to, Wire.ANSWER, header, bytes, 0, first)) return
        var at = first
        while (at < bytes.size) {
            val n = minOf(Wire.CONTENT_MAX, bytes.size - at)
            if (!link.send(to, Wire.MORE, Wire.header("id" to id, "at" to at), bytes, at, n)) return
            at += n
        }
    }

    private fun error(to: String, id: Long, error: ServiceError) {
        link.send(to, Wire.ANSWER, Wire.header("id" to id, "e" to Wire.code(error.code), "w" to error.words))
    }

    private fun <T> json(serializer: KSerializer<T>, value: T) = Answer.Json(Wire.json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8))

    private fun used(call: Call, category: Category) {
        sharing.used(call.from, category)
        val what = when (category) {
            Category.FILES -> "your files"
            Category.PHOTOS -> "your photos"
            Category.CONTACTS -> "your contacts"
            Category.NOTIFICATIONS -> "your notifications"
            Category.MESSAGES -> "your messages"
            Category.OVERVIEW -> return
        }
        activities()?.looked(call.from, link.name(call.from), what)
    }

    private fun run(call: Call): Answer = when (call.op) {
        // Overview
        "overview.get" -> json(Overview.serializer(), source<OverviewSource>(Category.OVERVIEW).overview().stamped())
        "media.control" -> {
            val overview = source<OverviewSource>(Category.OVERVIEW)
            overview.media(enumOf(call.need("action")) ?: throw ServiceError(ServiceError.Code.NOT_OFFERED, "${link.selfName} can't do that."))
            Answer.Done
        }
        "device.ring" -> { source<OverviewSource>(Category.OVERVIEW).ring(); Answer.Done }
        "permission.ask" -> {
            val category = Wire.category(call.string("c")) ?: throw notOffered(null)
            if (sources.of(category) == null) throw notOffered(category)
            // A category the person switched off isn't asked for again; one nobody has chosen yet is.
            val waiting = sharing.waiting(category)
            if (!sharing.shared(category) && !waiting) throw switchedOff(category)
            val asker = sources.asker ?: throw ServiceError(ServiceError.Code.NOT_OFFERED, "${link.selfName} can't ask for that from here.")
            asker.ask(category, link.name(call.from), waiting)
            Answer.Done
        }

        // Files
        "files.roots" -> { used(call, Category.FILES); json(ListSerializer(Root.serializer()), files().roots()) }
        "files.list" -> {
            used(call, Category.FILES)
            val files = files()
            val path = inside(files, call.string("path"))
            val sort = enumOf<Sort>(call.string("sort")) ?: Sort.NAME
            json(Page.serializer(FileEntry.serializer()), files.list(path, sort, call.string("cursor"), Wire.PAGE).trimmed())
        }
        "files.search" -> {
            used(call, Category.FILES)
            json(Page.serializer(FileEntry.serializer()), files().search(call.need("query"), call.string("cursor"), Wire.PAGE).trimmed())
        }
        "files.stat" -> { val files = files(); json(FileEntry.serializer(), files.stat(inside(files, call.string("path")))) }
        "files.thumb" -> { val files = files(); Answer.Bin(files.thumbnail(inside(files, call.string("path")), side(call))) }

        // Photos
        "photos.albums" -> { used(call, Category.PHOTOS); json(ListSerializer(Album.serializer()), photos().albums()) }
        "photos.list" -> { used(call, Category.PHOTOS); json(Page.serializer(Photo.serializer()), photos().list(call.string("album"), call.string("cursor"), Wire.PAGE).trimmed()) }
        "photos.thumb" -> Answer.Bin(photos().thumbnail(call.need("id"), side(call)))
        "photos.preview" -> Answer.Bin(photos().preview(call.need("id"), (call.int("max") ?: 2048).coerceIn(64, 4096)))
        "photos.stat" -> json(Photo.serializer(), photos().stat(call.need("id")))

        // Contacts
        "contacts.list" -> { used(call, Category.CONTACTS); json(Page.serializer(Contact.serializer()), contacts().list(call.string("query"), call.string("cursor"), Wire.PAGE).trimmed()) }
        "contacts.photo" -> Answer.Bin(contacts().photo(call.need("id"), side(call)))

        // Notifications
        "notifications.list" -> { used(call, Category.NOTIFICATIONS); json(ListSerializer(Note.serializer()), notifications().list()) }
        "notifications.icon" -> Answer.Bin(notifications().icon(call.need("app")))
        "notifications.dismiss" -> { notifications().dismiss(call.need("key")); Answer.Done }
        "notifications.reply" -> {
            val notifications = notifications()
            if (Abilities.REPLY !in notifications.abilities()) throw ServiceError(ServiceError.Code.NOT_OFFERED, "Replies don't work from here on ${link.selfName}.")
            notifications.reply(call.need("key"), call.int("action") ?: 0, call.need("text"))
            activities()?.answered(call.from, link.name(call.from), null, replied = true)
            Answer.Done
        }
        "notifications.action" -> {
            notifications().action(call.need("key"), call.int("action") ?: 0)
            activities()?.answered(call.from, link.name(call.from), null, replied = false)
            Answer.Done
        }

        // Messages
        "messages.conversations" -> { used(call, Category.MESSAGES); json(Page.serializer(Conversation.serializer()), messages().conversations(call.string("cursor"), Wire.PAGE).trimmed()) }
        "messages.thread" -> { used(call, Category.MESSAGES); json(Page.serializer(Message.serializer()), messages().thread(call.need("conversation"), call.string("before"), Wire.PAGE).trimmed()) }
        "messages.send" -> {
            val messages = messages()
            val to = (call.args["to"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val ids = (call.args["attachments"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val files = ids.map { spooled(call.from, it) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "An attachment didn't reach ${link.selfName}. Try again.") }
            try {
                val sent = messages.sendFor(call.from, link.name(call.from), call.string("conversation"), to, call.string("text"), files)
                activities()?.sentText(call.from, link.name(call.from), null, imessage = false)
                json(Message.serializer(), sent)
            } finally {
                files.forEach { it.delete() }
            }
        }
        "messages.markRead" -> { messages().markRead(call.need("conversation")); Answer.Done }
        "messages.attachmentThumb" -> {
            val messages = messages()
            val id = call.need("id")
            val made = messages.attachmentThumbnail(id, side(call))
            // Where the system makes none, a small picture is its own thumbnail.
            Answer.Bin(made ?: if (call.string("mime")?.startsWith("image/") == true && (call.long("bytes") ?: Long.MAX_VALUE) <= SMALL_PICTURE) messages.attachment(id, 0).use { read(it, SMALL_PICTURE) } else null)
        }
        "messages.rcs" -> Answer.Json(messages().rcs()?.let { Wire.json.encodeToString(RcsPairing.serializer(), it) }?.toByteArray(Charsets.UTF_8) ?: "null".toByteArray())
        "messages.setRcs" -> {
            val messages = messages()
            messages.setRcs(call.bool("on"))
            Answer.Json(messages.rcs()?.let { Wire.json.encodeToString(RcsPairing.serializer(), it) }?.toByteArray(Charsets.UTF_8) ?: "null".toByteArray())
        }

        // Streams and copies
        "stream.read" -> { streamOut(call); Answer.Handled }
        "stream.write" -> { streamIn(call); Answer.Handled }
        "copy.start" -> {
            val relays = relays ?: throw notOffered(null)
            val what = remote(call.args["what"] as? JsonObject) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
            gate(categoryOf(what), needReady = true)
            if (what is Remote.FileAt) inside(files(), what.path)
            val state = relays.start(call.from, call.need("transfer"), what, Names.safe(call.need("name")), call.long("size") ?: -1, call.need("to"), enumOf(call.string("destination")) ?: Destination.DOWNLOADS, call.string("folder"))
            Answer.Json(state.toString().toByteArray(Charsets.UTF_8))
        }
        "copy.control" -> { (relays ?: throw notOffered(null)).control(call.from, call.need("transfer"), call.need("action")); Answer.Done }

        else -> throw ServiceError(ServiceError.Code.NOT_OFFERED, "${link.selfName} can't do that; its OpenGarden may need updating.")
    }

    // ---- Streams out: a file read from here ---------------------------------------------------

    /** What a stream reads, from which source: how big it is now, when it last changed, and its bytes. */
    private class Readable(val category: Category, val size: Long, val modified: Long, val open: () -> InputStream)

    private fun readable(what: Remote, sizeHint: Long?): Readable = when (what) {
        is Remote.FileAt -> {
            val files = files()
            val path = inside(files, what.path)
            val entry = files.stat(path)
            if (entry.folder) throw ServiceError(ServiceError.Code.NOT_FOUND, "That is a folder; only files can be copied.")
            Readable(Category.FILES, entry.size, entry.modified) { files.read(path, 0) }
        }
        is Remote.PhotoOf -> {
            val photos = photos()
            val photo = photos.stat(what.id)
            Readable(Category.PHOTOS, photo.size ?: -1, photo.taken) { photos.read(what.id, 0) }
        }
        is Remote.AttachmentOf -> {
            val messages = messages()
            Readable(Category.MESSAGES, sizeHint ?: -1, 0) { messages.attachment(what.id, 0) }
        }
    }

    /** Opens what [what] names on this device, for a copy to another (the engine's relays). */
    fun open(what: Remote, sizeHint: Long?): Triple<Long, Long, () -> InputStream> = readable(what, sizeHint).let { Triple(it.size, it.modified, it.open) }

    private fun streamOut(call: Call) {
        val s = call.long("s") ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
        val what = remote(call.args["what"] as? JsonObject) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
        val readable = readable(what, call.long("size"))
        used(call, readable.category)
        val offset = call.long("offset") ?: 0
        // Carry on from where the copy got to only if the file is as it was when it began.
        val same = call.long("size") == readable.size && call.long("modified") == readable.modified
        val from = if (offset > 0 && same && (readable.size < 0 || offset <= readable.size)) offset else 0
        val out = Outflow(link, call.from, s)
        streams.add(s, out)
        takingChanged(call.from, 1)
        try {
            out.start((call.int("w") ?: Wire.WINDOW_PIECES).coerceIn(1, Wire.WINDOW_PIECES * 4))
            link.send(call.from, Wire.ANSWER, Wire.header("id" to call.id), Wire.json.encodeToString(StreamStart(readable.size, readable.modified, from)).toByteArray(Charsets.UTF_8))
            val digest = MessageDigest.getInstance("SHA-256")
            readable.open().use { input ->
                if (Outflow.skip(input, from, digest) < from) throw ServiceError(ServiceError.Code.FAILED, "It changed on ${link.selfName} while it was being copied.")
                val end = out.pump(input, from, if (readable.size >= 0) readable.size else Long.MAX_VALUE, digest) {}
                out.finish(end, digest.digest().hex())
            }
        } catch (e: Stopped) {
            // Cancelled, paused or the link went: the other end knows.
        } catch (e: ServiceError) {
            link.send(call.from, Wire.CANCEL, Wire.header("s" to s, "e" to Wire.code(e.code), "w" to e.words))
        } catch (e: Exception) {
            if (!Thread.currentThread().isInterrupted) link.send(call.from, Wire.CANCEL, Wire.header("s" to s, "e" to Wire.code(ServiceError.Code.FAILED), "w" to "It couldn't be read on ${link.selfName}."))
        } finally {
            streams.remove(s, out)
            takingChanged(call.from, -1)
        }
    }

    // ---- Streams in: a file sent here ---------------------------------------------------------

    private fun streamIn(call: Call) {
        val s = call.long("s") ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
        val transfer = call.need("transfer")
        val size = call.long("size")?.takeIf { it >= 0 } ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "Something was missing from the request.")
        val key = call.from to transfer
        // The last go may still be writing what reached it before the link dropped (or even
        // finish it): this one goes on from where that one really ended.
        held[key]?.flow?.let { old ->
            old.halt(Stopped.Why.PAUSED)
            if (!old.awaitOver(Client.ASK_MS)) throw ServiceError(ServiceError.Code.BUSY, "${link.selfName} is still writing the last part. Try again in a moment.")
        }
        // Put in place already, but the link dropped before the sender heard: it hears now.
        if (!call.bool("restart")) placed[key]?.let { (entry, _) ->
            content(call.from, call.id, Wire.json.encodeToString(FileEntry.serializer(), entry).toByteArray(Charsets.UTF_8), bin = false)
            return
        }
        var h = held[key]
        if (h != null && (call.bool("restart") || h.size != size)) {
            held.remove(key, h)
            runCatching { h.incoming.abort() }
            h = null
        }
        if (h == null) {
            h = Held(incoming(call, size), MessageDigest.getInstance("SHA-256"), size)
            held[key] = h
        }
        val holding = h
        val flow = Inflow(link, call.from, s, holding.incoming.stream, holding.digest, holding.written, size, writers, object : Inflow.Listener {
            override fun progress(written: Long) {
                holding.written = written
                holding.idleSince = System.currentTimeMillis()
            }

            override fun ended(written: Long, whole: Boolean) {
                streams.remove(s, holding.flow ?: return)
                held.remove(key, holding)
                if (!whole) {
                    runCatching { holding.incoming.abort() }
                    // "again": the sender starts it over from nothing.
                    link.send(call.from, Wire.ANSWER, Wire.header("id" to call.id, "e" to Wire.code(ServiceError.Code.FAILED), "w" to "It didn't arrive whole on ${link.selfName}. Try again.", "again" to true))
                    return
                }
                val entry = try {
                    runCatching { holding.incoming.stream.close() }
                    holding.incoming.commit()
                } catch (e: ServiceError) {
                    error(call.from, call.id, e)
                    return
                } catch (e: Exception) {
                    runCatching { holding.incoming.abort() }
                    error(call.from, call.id, ServiceError(ServiceError.Code.FAILED, "It couldn't be saved on ${link.selfName}."))
                    return
                }
                placed[key] = entry to System.currentTimeMillis()
                if (call.string("purpose") != "attachment") activities()?.sentFile(call.from, link.name(call.from), entry.name, entry.path)
                content(call.from, call.id, Wire.json.encodeToString(FileEntry.serializer(), entry).toByteArray(Charsets.UTF_8), bin = false)
            }

            override fun stopped(why: Stopped.Why, error: Throwable?) {
                holding.flow?.let { streams.remove(s, it) }
                holding.idleSince = System.currentTimeMillis()
                // Paused or the link went: kept, so the sender carries on from here. Cancelled or broken: thrown away.
                if (error != null || why == Stopped.Why.CANCELLED) {
                    if (held.remove(key, holding)) runCatching { holding.incoming.abort() }
                    // Writing here failed (a full disk): the sender hears it in words.
                    if (error != null && error !is ServiceError) error(call.from, call.id, ServiceError(ServiceError.Code.FAILED, "It couldn't be written on ${link.selfName}."))
                }
            }
        })
        holding.flow = flow
        streams.add(s, flow)
        link.send(call.from, Wire.WINDOW, Wire.header("s" to s, "n" to Wire.WINDOW_PIECES, "from" to holding.written))
    }

    /** Where a file sent here goes: the gallery, Downloads, a folder, or (for a message) the spool. */
    private fun incoming(call: Call, size: Long): Incoming {
        val name = Names.safe(call.need("name"))
        val mime = call.string("mime")
        if (call.string("purpose") == "attachment") {
            gate(Category.MESSAGES, needReady = true)
            val id = java.util.UUID.randomUUID().toString().replace("-", "")
            val dir = File(spool, sender(call.from)).apply { mkdirs() }
            val file = File(dir, id)
            return object : Incoming {
                override val stream = file.outputStream().buffered()
                override fun commit() = FileEntry(path = id, name = name, size = file.length())
                override fun abort() { runCatching { stream.close() }; file.delete() }
            }
        }
        val to = enumOf(call.string("to")) ?: Destination.DOWNLOADS
        val photos = sources.photos?.takeIf { to == Destination.GALLERY && takes(Category.PHOTOS) && Abilities.WRITE in it.abilities() }
        if (photos != null) return photos.write(name, size, mime)
        val files = sources.files ?: throw ServiceError(ServiceError.Code.NOT_OFFERED, "Files can't be sent to ${link.selfName}.")
        if (!takes(Category.FILES)) throw switchedOff(Category.FILES)
        if (Abilities.WRITE !in files.abilities()) throw ServiceError(ServiceError.Code.NOT_OFFERED, "Files can't be sent to ${link.selfName}.")
        // A folder of the sender's choosing is one it saw on the Files tab: that needs Files shared.
        val folder = if (to == Destination.FOLDER) inside(gate(Category.FILES, needReady = false) as FilesSource, call.string("folder")) else null
        return files.write(name, size, mime, to, folder)
    }

    private fun spooled(from: String, id: String): File? =
        id.takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }?.let { File(File(spool, sender(from)), it) }?.takeIf { it.exists() }

    private fun sender(member: String) = Wire.sha(member.toByteArray()).take(16)

    /** Files half sent and then left for an hour are thrown away. */
    private fun forgetIdle() {
        val now = System.currentTimeMillis()
        for ((key, h) in held.entries.toList()) {
            val active = h.flow?.let { flow -> streams.of(flow.peer, flow.s) === flow } == true
            if (!active && now - h.idleSince > HOLD_MS && held.remove(key, h)) runCatching { h.incoming.abort() }
        }
        placed.entries.removeIf { now - it.value.second > HOLD_MS }
        for (file in spool.walkBottomUp()) if (file.isFile && now - file.lastModified() > HOLD_MS) file.delete()
    }

    fun close() {
        workers.shutdownNow()
        thumbs.shutdownNow()
        movers.shutdownNow()
        streamers.shutdownNow()
        for (h in held.values) runCatching { h.incoming.abort() }
        held.clear()
    }

    // ---- Checks -------------------------------------------------------------------------------

    private inline fun <reified T : Source> source(category: Category): T = gate(category, needReady = true) as T

    private fun files() = source<FilesSource>(Category.FILES)
    private fun photos() = source<PhotosSource>(Category.PHOTOS)
    private fun contacts() = source<ContactsSource>(Category.CONTACTS)
    private fun notifications() = source<NotificationsSource>(Category.NOTIFICATIONS)
    private fun messages() = source<MessagesSource>(Category.MESSAGES)

    /** The source for [category], if this device offers it, shares it, and (when [needReady]) has its permission. */
    private fun gate(category: Category, needReady: Boolean): Source {
        val source = sources.of(category) ?: throw notOffered(category)
        if (!sharing.shared(category)) {
            if (sharing.waiting(category) && sources.asker != null) throw ServiceError(ServiceError.Code.NEEDS_PERMISSION, notYet(category))
            throw switchedOff(category)
        }
        if (needReady) {
            val (readiness, needs) = source.readiness()
            if (readiness != Readiness.READY) throw ServiceError(ServiceError.Code.NEEDS_PERMISSION, needs ?: "${category.said().substringBefore(' ')} need a permission on ${link.selfName}.")
        }
        return source
    }

    /**
     * Whether [category] takes what the garden sends here (a photo into the gallery, a file into
     * Download). Taking needs no choice made, as showing what is here does: a category still
     * waiting takes, one switched off doesn't.
     */
    private fun takes(category: Category): Boolean = sharing.shared(category) || sharing.waiting(category)

    private fun offered(category: Category): Boolean {
        val source = sources.of(category) ?: return false
        return sharing.shared(category) && runCatching { source.readiness().first }.getOrNull() == Readiness.READY
    }

    private fun notOffered(category: Category?) =
        ServiceError(ServiceError.Code.NOT_OFFERED, if (category == null) "${link.selfName} can't do that." else "${link.selfName} doesn't offer ${category.word()}.")

    private fun switchedOff(category: Category) = ServiceError(ServiceError.Code.SWITCHED_OFF, "${category.said()} switched off on ${link.selfName}.")

    /** What a page says of a category nobody on this device has chosen to share yet: "Photos aren't shared from Pixel 6a yet". */
    private fun notYet(category: Category) = "${category.said().substringBefore(' ')} aren't shared from ${link.selfName} yet"

    @Volatile private var rootsCache: Pair<Long, List<String>>? = null

    /** [path] if it lies inside one of the files source's roots; NOT_FOUND if not. */
    private fun inside(files: FilesSource, path: String?): String {
        val roots = rootsCache?.takeIf { System.currentTimeMillis() - it.first < ROOTS_FOR_MS }?.second
            ?: files.roots().map { it.path }.also { rootsCache = System.currentTimeMillis() to it }
        if (path == null || !Paths.within(path, roots)) throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn't shared from ${link.selfName}.")
        return path
    }

    private fun side(call: Call) = (call.int("size") ?: 256).coerceIn(16, 2048)

    private fun categoryOf(what: Remote) = when (what) {
        is Remote.FileAt -> Category.FILES
        is Remote.PhotoOf -> Category.PHOTOS
        is Remote.AttachmentOf -> Category.MESSAGES
    }

    private fun Overview.stamped() = if (at == 0L) copy(at = System.currentTimeMillis()) else this

    /** A page never carries more than a page's worth, whatever the source gave. */
    private fun <T> Page<T>.trimmed() = if (items.size <= Wire.PAGE) this else copy(items = items.take(Wire.PAGE))

    private fun read(input: InputStream, most: Long): ByteArray? {
        val buffer = ByteArray((most + 1).toInt())
        val n = Outflow.readFully(input, buffer, buffer.size)
        return if (n in 1..most) buffer.copyOf(n) else null
    }

    companion object {
        const val OVERVIEW_EVERY_MS = 3_000L
        private const val ROOTS_FOR_MS = 5_000L
        private const val HOLD_MS = 60 * 60_000L
        private const val SMALL_PICTURE = 2L * 1024 * 1024

        private fun pool(name: String, threads: Int, queue: LinkedBlockingQueue<Runnable>) =
            ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, queue) { Thread(it, name).apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

        inline fun <reified E : Enum<E>> enumOf(text: String?): E? = enumValues<E>().firstOrNull { it.name.equals(text, ignoreCase = true) }

        /** What a stream's header or a copy names: `{kind: "file" | "photo" | "attachment", key}`. */
        fun remote(json: JsonObject?): Remote? {
            json ?: return null
            val key = (json["key"] as? JsonPrimitive)?.contentOrNull ?: return null
            return when ((json["kind"] as? JsonPrimitive)?.contentOrNull) {
                "file" -> Remote.FileAt(key)
                "photo" -> Remote.PhotoOf(key)
                "attachment" -> Remote.AttachmentOf(key)
                else -> null
            }
        }

        fun remote(what: Remote): JsonObject = when (what) {
            is Remote.FileAt -> Wire.header("kind" to "file", "key" to what.path)
            is Remote.PhotoOf -> Wire.header("kind" to "photo", "key" to what.id)
            is Remote.AttachmentOf -> Wire.header("kind" to "attachment", "key" to what.id)
        }
    }
}

/** What the sending end says as a stream begins: the file's size and modified time now, and where it starts. */
@kotlinx.serialization.Serializable
internal data class StreamStart(val size: Long, val modified: Long, val from: Long)

/** The check that a path lies inside one of a device's roots. */
internal object Paths {
    private val windows = File.separatorChar == '\\'

    fun within(path: String, roots: List<String>): Boolean {
        if (path.isEmpty() || '\u0000' in path) return false
        val unified = path.replace('\\', '/')
        if (unified.split('/').any { it == ".." || it == "." }) return false
        for (root in roots) {
            val base = root.replace('\\', '/').trimEnd('/')
            val lexical = unified.equals(base, windows) || unified.startsWith("$base/", windows)
            if (!lexical) continue
            // A link inside a root that leads out of it doesn't count.
            val file = File(path)
            val rootFile = File(root)
            if (file.exists() && rootFile.exists()) {
                val canonical = runCatching { file.canonicalPath }.getOrNull() ?: continue
                val canonicalRoot = runCatching { rootFile.canonicalPath }.getOrNull() ?: continue
                if (!canonical.equals(canonicalRoot, windows) && !canonical.startsWith(canonicalRoot.trimEnd(File.separatorChar) + File.separator, windows)) continue
            }
            return true
        }
        return false
    }
}
