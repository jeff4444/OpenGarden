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

package dev.opengarden.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The shared clipboard: copy on one device, paste on any other in the garden. This is all of it
 * except touching the clipboard itself, which each platform does through [Local].
 *
 * A copy made on a device is sent at once to every member it is linked to. Everyone else learns
 * of it by being told what a member now holds, and asks for it if theirs is older; that is also
 * how a device that was away catches up, and how a copy reaches a member the copying device isn't
 * linked to. A member is never sent the same copy twice, and a copy that only comes back to where
 * it was made (the platform reporting what this code just wrote, or Apple's own clipboard sharing
 * between two Macs delivering the same thing) is recognised by its contents and goes no further.
 *
 * On the link's channel [CHANNEL], each message is one byte saying what it is, then its body:
 *
 *   HOLD  {id, time, has, awake, sharing}  what this member holds now, whether it still has the
 *                                 contents, whether it is awake (a phone with its screen off is
 *                                 not), and whether it shares its clipboard at all
 *   WANT  {id}                  send me that
 *   CLIP  {stamp, items, ...}   here comes a copy: what it is made of
 *   DATA  id, item, bytes       part of one item of it
 *   END   {id}                  that was all of it
 *   SKIP  {id}                  stop, I have it or don't want it
 */
class ClipboardSync(private val member: Member, private val local: Local) : Member.Feature {

    /** The device's own clipboard, as the platform reaches it. */
    interface Local {
        /** A folder of its own for copies on their way in or out. Everything in it is deleted when the app starts. */
        val clips: File

        /**
         * Puts a copy from another device on this device's clipboard: [files] hold its items' bytes,
         * in the order of [clip]'s items. False if it couldn't.
         */
        fun write(clip: Clipboard.Clip, files: List<File>): Boolean
    }

    /** A copy that was shared, for the screens to tell: what, when, and from whom (null: from this device). */
    data class Shared(val clip: Clipboard.Clip, val from: String?, val at: Long)

    override val channel: Int get() = CHANNEL

    /** Whether this device shares its clipboard. Off: it sends nothing and takes nothing. */
    @Volatile var enabled: Boolean = true
        set(value) {
            field = value
            synchronized(this) { tellAll() }
        }

    /**
     * Whether this device is in use. A phone says false while its screen is off: nobody sends it
     * copies then (a copy made on a Mac must not wake a phone), and it catches up when it wakes.
     */
    @Volatile var awake: Boolean = true
        set(value) {
            val changed = value != field
            field = value
            // Everyone is told: going to sleep so they stop sending, waking so that whoever holds
            // something newer says so.
            if (changed) synchronized(this) { tellAll() }
        }

    /** Called (on any thread) each time a copy is shared to or from this device. */
    @Volatile var onShared: (Shared) -> Unit = {}

    /**
     * The linked members that share their clipboard right now. A member that is linked but not
     * in here takes no copies and sends none: a phone that hasn't done its one-time step yet, or
     * a device whose switch is off. Screens say "shared with" only of these.
     */
    fun sharingWith(): Set<String> = synchronized(this) { HashSet(sharing) }

    /** Called (on any thread) when [sharingWith] changes. */
    @Volatile var onSharingWith: () -> Unit = {}

    private val sharing = HashSet<String>()

    private class Held(val clip: Clipboard.Clip, val files: List<File>) {
        /** Each item's own digest ([part]), worked out the first time a copy is held up against them. */
        val parts: List<String> by lazy { clip.items.mapIndexed { i, item -> part(item, files[i]) } }
    }
    private class Incoming(val clip: Clipboard.Clip, val files: List<File>, val outputs: List<OutputStream>, val received: LongArray, val digest: MessageDigest)

    private val clock = Clipboard.Clock()
    // Whatever was on the clipboard when the app started is "now" with no contents: a restart
    // neither sends stale data nor asks for it.
    private var stamp = clock.next()
    private var held: Held? = null
    private val incoming = HashMap<String, Incoming>()
    private val asleep = HashSet<String>()
    private val sending = ConcurrentHashMap<Pair<String, Long>, Boolean>()
    private val senders = Executors.newCachedThreadPool { Thread(it, "clipboard-send").apply { isDaemon = true } }
    /**
     * Sends what this device holds, in order, off the caller's thread. Platforms set [awake] and
     * [enabled] from their main thread, where Android forbids writing to the network: the 6a's app
     * died on every screen on and off (the rig, 2 Dec, NetworkOnMainThreadException), and a slow
     * link would stall a Mac's or PC's screens as well.
     */
    private val tellers = Executors.newSingleThreadExecutor { Thread(it, "clipboard-tell").apply { isDaemon = true } }

    init {
        local.clips.mkdirs()
        local.clips.listFiles()?.forEach { it.deleteRecursively() }
    }

    /**
     * The platform saw a new copy on this device's clipboard. [items] describe it and [files] hold
     * each item's bytes; the files become this object's to delete. Does nothing if it is what this
     * device already holds (its own write coming back), or the same text with fewer of its formats:
     * a program on Windows that empties the clipboard and puts it back puts back fewer of them.
     */
    fun copied(items: List<Clipboard.Item>, files: List<File>, sensitive: Boolean) {
        val digest = digest(items, files)
        val text = items.any { it.kind == Clipboard.Kind.TEXT }
        val parts = if (text) items.mapIndexed { i, item -> part(item, files[i]) } else emptyList()
        val now: Held
        synchronized(this) {
            val fewer = text && held?.parts?.containsAll(parts) == true
            val same = digest == held?.clip?.digest || fewer || incoming.values.any { it.clip.digest == digest }
            val tooBig = files.size > Clipboard.MAX_FILES || files.sumOf { it.length() } > Clipboard.MAX_BYTES
            if (!enabled || same || tooBig || items.isEmpty()) {
                files.forEach { it.delete() }
                return
            }
            stamp = clock.next()
            now = Held(Clipboard.Clip(stamp, items.mapIndexed { i, item -> item.copy(size = files[i].length()) }, sensitive, digest), files)
            replaceHeld(now)
        }
        onShared(Shared(now.clip, null, System.currentTimeMillis()))
        for (to in member.state.linked) if (synchronized(this) { to !in asleep }) send(to, now)
    }

    @Synchronized
    override fun linked(member: String) = tell(member)

    @Synchronized
    override fun unlinked(member: String) {
        incoming.remove(member)?.let(::discard)
        asleep.remove(member)
        if (sharing.remove(member)) onSharingWith()
        sending.keys.filter { it.first == member }.forEach { sending[it] = false }
    }

    override fun received(member: String, body: ByteArray) {
        if (body.isEmpty()) return
        val rest = body.copyOfRange(1, body.size)
        runCatching {
            when (body[0].toInt()) {
                HOLD -> heardHold(member, json.decodeFromString<Hold>(rest.toString(Charsets.UTF_8)))
                WANT -> heardWant(member, json.decodeFromString<Id>(rest.toString(Charsets.UTF_8)).id)
                CLIP -> heardClip(member, json.decodeFromString<Clipboard.Clip>(rest.toString(Charsets.UTF_8)))
                DATA -> heardData(member, rest)
                END -> heardEnd(member, json.decodeFromString<Id>(rest.toString(Charsets.UTF_8)).id)
                SKIP -> sending[member to json.decodeFromString<Id>(rest.toString(Charsets.UTF_8)).id] = false
            }
        }
    }

    @Synchronized
    private fun heardHold(from: String, hold: Hold) {
        clock.saw(hold.time)
        if (hold.awake) asleep.remove(from) else asleep.add(from)
        if (if (hold.sharing) sharing.add(from) else sharing.remove(from)) onSharingWith()
        if (!enabled) return
        // What is on its way in counts as held: no asking a second member for the same copy.
        if (incoming.values.any { it.clip.stamp.id == hold.id }) return
        val newest = incoming.values.maxByOrNull { it.clip.stamp.time }?.clip?.stamp?.takeIf { it.time > stamp.time } ?: stamp
        when (Clipboard.whoSends(newest, held != null, Clipboard.Stamp(hold.id, hold.time), hold.has)) {
            // Theirs is newer: ask for it, unless this device is asleep (it asks when it wakes).
            Clipboard.Turn.THEIRS -> if (awake) this.member.send(from, CHANNEL, message(WANT, json.encodeToString(Id(hold.id))))
            // Mine is newer and they are awake: make sure they know, so they can ask.
            Clipboard.Turn.MINE -> if (hold.awake) tell(from)
            Clipboard.Turn.NEITHER -> Unit
        }
    }

    private fun heardWant(from: String, id: Long) {
        val now = synchronized(this) { held?.takeIf { enabled && it.clip.stamp.id == id } } ?: return
        send(from, now)
    }

    @Synchronized
    private fun heardClip(from: String, clip: Clipboard.Clip) {
        clock.saw(clip.stamp.time)
        incoming.remove(from)?.let(::discard)
        val have = clip.stamp.id == stamp.id || incoming.values.any { it.clip.stamp.id == clip.stamp.id }
        val newer = Clipboard.whoSends(stamp, true, clip.stamp, true) == Clipboard.Turn.THEIRS
        val fits = clip.items.isNotEmpty() && clip.items.size <= Clipboard.MAX_FILES && clip.items.all { it.size >= 0 } && clip.items.sumOf { it.size } <= Clipboard.MAX_BYTES
        if (!enabled || have || !newer || !fits) {
            this.member.send(from, CHANNEL, message(SKIP, json.encodeToString(Id(clip.stamp.id))))
            return
        }
        val files = clip.items.indices.map { File(local.clips, "in-${clip.stamp.id.toULong()}-$it") }
        incoming[from] = Incoming(clip, files, files.map { it.outputStream().buffered() }, LongArray(files.size), MessageDigest.getInstance("SHA-256"))
    }

    @Synchronized
    private fun heardData(from: String, body: ByteArray) {
        val coming = incoming[from] ?: return
        val buffer = ByteBuffer.wrap(body)
        val id = buffer.long
        val item = buffer.int
        if (id != coming.clip.stamp.id || item !in coming.files.indices) return
        val bytes = body.size - buffer.position()
        // More than it said it would send: not a copy to trust.
        if (coming.received[item] + bytes > coming.clip.items[item].size) {
            incoming.remove(from)?.let(::discard)
            return
        }
        coming.outputs[item].write(body, buffer.position(), bytes)
        coming.received[item] += bytes.toLong()
    }

    private fun heardEnd(from: String, id: Long) {
        val arrived: Held
        synchronized(this) {
            val coming = incoming[from]?.takeIf { it.clip.stamp.id == id } ?: return
            incoming.remove(from)
            coming.outputs.forEach { it.close() }
            val whole = coming.clip.items.indices.all { coming.received[it] == coming.clip.items[it].size }
            // Something newer may have been copied here while this was on its way.
            val stillNewer = Clipboard.whoSends(stamp, true, coming.clip.stamp, true) == Clipboard.Turn.THEIRS
            if (!whole || !stillNewer || !enabled || digest(coming.clip.items, coming.files) != coming.clip.digest) {
                coming.files.forEach { it.delete() }
                return
            }
            arrived = Held(coming.clip, coming.files)
            stamp = coming.clip.stamp
            replaceHeld(arrived)
        }
        // Outside the lock: the platform's clipboard can be slow, and will report this write back.
        if (local.write(arrived.clip, arrived.files)) onShared(Shared(arrived.clip, from, System.currentTimeMillis()))
        synchronized(this) { tellAll() }
    }

    /** Sends a copy to one member, on a thread of its own so a large one holds nothing else up. */
    private fun send(to: String, what: Held) {
        val key = to to what.clip.stamp.id
        if (sending.putIfAbsent(key, true) != null) return
        senders.execute {
            try {
                if (!member.send(to, CHANNEL, message(CLIP, json.encodeToString(what.clip)))) return@execute
                val chunk = ByteArray(CHUNK)
                what.files.forEachIndexed { item, file ->
                    file.inputStream().use { input ->
                        while (true) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            if (sending[key] != true) return@execute
                            val body = ByteBuffer.allocate(1 + 8 + 4 + read).put(DATA.toByte()).putLong(what.clip.stamp.id).putInt(item).put(chunk, 0, read).array()
                            if (!member.send(to, CHANNEL, body)) return@execute
                        }
                    }
                }
                member.send(to, CHANNEL, message(END, json.encodeToString(Id(what.clip.stamp.id))))
            } catch (e: Exception) {
                // The file went (a newer copy replaced it) or the link did: the newer copy follows on its own.
            } finally {
                sending.remove(key)
            }
        }
    }

    private fun replaceHeld(now: Held) {
        val old = held
        held = now
        // A copy still being sent keeps its files until the next one replaces it; then they go.
        old?.files?.forEach { it.delete() }
    }

    private fun discard(coming: Incoming) {
        coming.outputs.forEach { runCatching { it.close() } }
        coming.files.forEach { it.delete() }
    }

    private fun tellAll() = member.state.linked.forEach(::tell)

    /** Tells [to] what this device holds as of now; the message itself goes out on [tellers]. */
    private fun tell(to: String) {
        val body = message(HOLD, json.encodeToString(Hold(stamp.id, stamp.time, enabled && held != null, awake, enabled)))
        tellers.execute { member.send(to, CHANNEL, body) }
    }

    // (A member from before "sharing" was said is taken to be sharing.)
    @Serializable private data class Hold(val id: Long, val time: Long, val has: Boolean, val awake: Boolean = true, val sharing: Boolean = true)
    @Serializable private data class Id(val id: Long)

    companion object {
        const val CHANNEL = 2
        private const val HOLD = 1
        private const val WANT = 2
        private const val CLIP = 3
        private const val DATA = 4
        private const val END = 5
        private const val SKIP = 6
        /** How much of an item goes in one message; well under the link's limit. */
        private const val CHUNK = 256 * 1024
        private val json = Json { ignoreUnknownKeys = true }

        private fun message(kind: Int, body: String): ByteArray = byteArrayOf(kind.toByte()) + body.toByteArray(Charsets.UTF_8)

        /** Names one item of a copy by what is in it, as [digest] names the whole. */
        private fun part(item: Clipboard.Item, file: File): String = digest(listOf(item), listOf(file))

        /** Names a copy by what is in it, so the same contents are known again wherever they turn up. */
        fun digest(items: List<Clipboard.Item>, files: List<File>): String {
            val sha = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            items.forEachIndexed { i, item ->
                sha.update("${item.kind}|${item.mime}|${item.name}|".toByteArray(Charsets.UTF_8))
                files[i].inputStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        sha.update(buffer, 0, read)
                    }
                }
            }
            return sha.digest().toHex()
        }
    }
}
