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

import dev.opengarden.core.Member
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Device pages on the garden's links, channel [CHANNEL]: this device serves what its [sources]
 * hold to the other members, and [pages] is how this device looks at theirs. One of these per app,
 * added to its [Member] like any other feature:
 *
 * ```
 * val services = DeviceServices(member, sources, File(folder, "pages"))
 * member.add(services)
 * mySources.changes = services.changes
 * ```
 *
 * [folder] holds what is kept between runs: the transfer queue, the lists and thumbnails kept of
 * other devices, this device's sharing switches and who looked.
 *
 * The messages on the channel are in docs/PROTOCOL.md, "Device pages". Everything here answers
 * at once: [received] only reads a frame and hands it on, so the clipboard and hand-off, which
 * share the link and the features' thread, never wait behind a page.
 */
class DeviceServices(
    private val member: Member,
    val sources: Sources,
    private val folder: File,
) : Member.Feature, Closeable {

    override val channel: Int get() = CHANNEL

    /** Where [Transfers.fetch] puts what it fetches when it isn't told where. A phone sets its own. */
    @Volatile var downloads: File = File(System.getProperty("user.home") ?: ".", "Downloads")

    /**
     * Hears true when a file starts on its way into or out of this device (a copy, an open, a
     * device fetching from here) and false when the last one ends: a phone holds a wake lock and a
     * Wi-Fi lock for that long, a Mac a power assertion, a PC its execution state. Any thread.
     */
    @Volatile var onTransferring: (Boolean) -> Unit = {}

    private val timer = java.util.concurrent.ScheduledThreadPoolExecutor(1) { Thread(it, "pages-timer").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    private val writers = Executors.newCachedThreadPool { Thread(it, "pages-write").apply { isDaemon = true } }
    private val link = Link(member)
    private val streams = StreamTable()
    private val kept = KeptStore(File(folder, "kept"))
    private val store: SharingStore = SharingStore(
        folder,
        sources,
        switched = {
            // A category switched off stops being watched here at once; its page goes from the others.
            server.switched()
            server.catalogueChanged(link.here)
        },
        clear = { client.clearKept() },
    )
    /** Where what other devices do here is told (set by the app); see [dev.opengarden.core.activity.Activities]. */
    @Volatile var activities: dev.opengarden.core.activity.Activities? = null

    /** For the tests: asks this returns true for are lost on the way, as a link going can lose them. */
    @Volatile internal var lose: ((Wire.Frame) -> Boolean)? = null
    private val server = Server(link, sources, store, streams, timer, writers, folder) { activities }
    private val client = Client(link, kept, streams, timer, writers, File(folder, "opened"), ownContacts = { sources.contacts })
    private val engine = Engine(link, client, server, File(folder, "transfers"), timer, { link.here.toSet() }, { downloads })

    init {
        folder.mkdirs()
        client.engine = engine
        server.relays = engine
        streams.busy = { onTransferring(it) }
        writers.execute { runCatching { kept.scan() } }
        // A device this one takes out of the garden isn't told to features as a change of the
        // list, so the list is looked at now and then as well.
        timer.scheduleWithFixedDelay({ runCatching { sweep() } }, 2, SWEEP_EVERY_S, TimeUnit.SECONDS)
        timer.scheduleWithFixedDelay({ runCatching { reconcile() } }, RECONCILE_EVERY_S, RECONCILE_EVERY_S, TimeUnit.SECONDS)
    }

    private val differs = HashMap<String, Int>()

    /**
     * Features can miss a link coming or going: the garden works out who came and went by
     * comparing with what it last published, and a change to the device list published in
     * between hides it. So what this feature believes is checked against the garden's own state
     * every second, and a difference seen twice running is taken as true.
     */
    private fun reconcile() {
        // A link pages couldn't travel on yet (an older app's) can be replaced by one they can,
        // with no coming or going in between: the hello that didn't go is said again.
        for (id in unheard.toList()) {
            if (id !in link.here) unheard -= id else if (greet(id)) unheard -= id
        }
        val linked = member.state.linked
        val seen = HashSet<String>()
        for (id in link.here + linked) {
            if ((id in link.here) == (id in linked)) continue
            seen += id
            val times = (differs[id] ?: 0) + 1
            if (times < 2) {
                differs[id] = times
                continue
            }
            differs.remove(id)
            val now = member.state.linked
            if (id in now && id !in link.here) linked(id) else if (id !in now && id in link.here) unlinked(id)
        }
        differs.keys.retainAll(seen)
    }

    /** The viewing side: what this device's screens use to look at the others. */
    val pages: DevicePages get() = client

    /** This device's own switches. */
    val sharing: Sharing get() = store

    /** Where this device's sources say what changed. Any thread. */
    val changes: Changes = object : Changes {
        override fun catalogueChanged() = server.catalogueChanged(link.here)
        override fun overviewChanged(overview: Overview) = server.overviewChanged(overview) { link.here.toList() }
        override fun notePosted(note: Note) = server.event(Category.NOTIFICATIONS, "note.posted", encode(Note.serializer(), note))
        override fun noteRemoved(key: String) = server.event(Category.NOTIFICATIONS, "note.removed", Wire.header("key" to key).bytes())
        override fun messageChanged(message: Message) = server.event(Category.MESSAGES, "message", encode(Message.serializer(), message))
        override fun conversationChanged(conversation: Conversation) = server.event(Category.MESSAGES, "conversation", encode(Conversation.serializer(), conversation))
        override fun photosChanged() = server.event(Category.PHOTOS, "photos.changed", ByteArray(0))
        override fun folderChanged(path: String) = server.event(Category.FILES, "folder.changed", Wire.header("path" to path).bytes())
        override fun rcsChanged(pairing: RcsPairing) = server.event(Category.MESSAGES, "rcs", encode(RcsPairing.serializer(), pairing))
    }

    /** What this device offers now, made from its sources and switches. */
    fun catalogue(): Catalogue = server.catalogue()

    /** Linked members that haven't heard this device's catalogue yet. */
    private val unheard: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Says this device's catalogue and overview to [member], and asks for its: one it sent when the
     * link came up may have arrived before this feature was listening (a computer adds it a moment
     * after the garden starts), and would be lost. False if the link can't carry pages yet.
     */
    private fun greet(member: String): Boolean = server.linked(member) && link.send(member, Wire.HELLO, Wire.header())

    override fun linked(member: String) {
        link.here += member
        if (greet(member)) unheard -= member else unheard += member
        client.linked(member)
        engine.linked(member)
    }

    override fun unlinked(member: String) {
        link.here -= member
        unheard -= member
        client.unlinked(member)
        streams.gone(member)
        server.unlinked(member)
        engine.unlinked(member)
        // A device taken out of the garden goes from the links a moment after it goes from the list.
        devicesChanged()
    }

    override fun devicesChanged() {
        runCatching { writers.execute { runCatching { sweep() } } }
    }

    override fun received(member: String, body: ByteArray) {
        val frame = Wire.decode(body) ?: return
        runCatching { route(member, frame) }
    }

    private fun route(from: String, frame: Wire.Frame) {
        when (frame.kind) {
            Wire.CATALOGUE -> client.catalogueHeard(from, frame)
            Wire.HELLO -> server.linked(from)
            Wire.ASK -> if (lose?.invoke(frame) != true) server.ask(from, frame)
            Wire.ANSWER -> client.answer(from, frame)
            Wire.MORE -> client.more(from, frame)
            Wire.CANCEL -> {
                val s = frame.long("s")
                if (s != null) {
                    val error = frame.string("e")?.let { ServiceError(Wire.code(it), frame.string("w") ?: "It stopped on ${link.name(from)}.") }
                    streams.of(from, s)?.cancel(frame.bool("keep"), error)
                } else {
                    frame.long("id")?.let { server.cancel(from, it) }
                }
            }
            Wire.WATCH -> Wire.category(frame.string("c"))?.let {
                server.watch(from, it)
                // A page opening is a good moment to notice a permission granted since.
                server.catalogueChanged(link.here)
            }
            Wire.UNWATCH -> Wire.category(frame.string("c"))?.let { server.unwatch(from, it) }
            Wire.EVENT -> client.event(from, frame)
            Wire.PIECE -> {
                piecesHeard.incrementAndGet()
                val s = frame.long("s") ?: return
                val at = frame.long("at") ?: return
                streams.of(from, s)?.piece(at, frame)
            }
            Wire.WINDOW -> frame.long("s")?.let { streams.of(from, it)?.window(frame.int("n") ?: 0, frame.long("from")) }
            Wire.END -> frame.long("s")?.let { streams.of(from, it)?.end(frame.long("size") ?: -1, frame.string("sha") ?: "") }
            // A kind from a newer version: nothing to do with it.
            else -> Unit
        }
    }

    /** Everything kept of a device taken out of the garden is deleted, here and in memory. */
    private fun sweep() {
        val state = member.state
        when (state.inGarden) {
            null -> return
            false -> {
                for (id in known()) forget(id)
                kept.forgetOthers(emptySet())
                return
            }
            true -> Unit
        }
        val devices = state.devices.map { it.id }.toSet()
        if (devices.isEmpty()) return
        val keep = devices + link.here
        for (id in known()) if (id !in keep) forget(id)
        kept.forgetOthers(keep)
    }

    private fun known(): Set<String> = client.known() + engine.known() + store.known()

    private fun forget(device: String) {
        client.forget(device)
        engine.forget(device)
        store.forget(device)
        kept.forget(device)
    }

    override fun close() {
        engine.close()
        server.close()
        client.close()
        timer.shutdownNow()
        // What is being kept is finished first (a catalogue, an overview): stopping the writers
        // mid-write lost it, and a restart then had nothing for an away device.
        writers.shutdown()
        runCatching { writers.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS) }
        writers.shutdownNow()
    }

    private fun <T> encode(serializer: KSerializer<T>, value: T) = Wire.json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)
    private fun JsonObject.bytes() = toString().toByteArray(Charsets.UTF_8)

    /** For tests: how much the cache of lists and thumbnails may hold, and holds. */
    internal var keptCap: Long
        get() = kept.cap
        set(value) { kept.cap = value }

    internal fun keptHeld(): Long = kept.held()

    /** For tests: how many pieces of streams have come to this device. */
    internal val piecesHeard = java.util.concurrent.atomic.AtomicLong()

    companion object {
        const val CHANNEL = 16

        /**
         * For a new install, before its device services first run in [folder]: [categories]
         * start off and waiting ([Sharing.waiting]), so nothing private is shared until the
         * person chooses. An install from before keeps the choices it has.
         */
        fun startOff(folder: File, categories: Set<Category>) = SharingStore.startOff(folder, categories)
        private const val SWEEP_EVERY_S = 60L
        private const val RECONCILE_EVERY_S = 3L
    }
}
