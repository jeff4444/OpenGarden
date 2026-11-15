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
import kotlinx.serialization.json.JsonObject
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Sends this feature's frames over the garden's links. */
internal class Link(private val member: Member) {
    /**
     * Who this device is linked to, as the feature has heard. (The garden's own state may say so
     * a moment later than the feature hears it.)
     */
    val here: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun send(to: String, kind: Int, header: JsonObject, content: ByteArray = NOTHING, from: Int = 0, length: Int = content.size - from): Boolean =
        runCatching { member.send(to, DeviceServices.CHANNEL, Wire.encode(kind, header, content, from, length)) }.getOrDefault(false)

    fun linked(to: String): Boolean = to in here

    /** What the person calls [device]: "Pixel 10 Pro". */
    fun name(device: String): String = member.state.devices.firstOrNull { it.id == device }?.name ?: "That device"

    /** This device's own name, for the words its answers carry. */
    val selfName: String get() = member.state.self?.name ?: "This device"

    companion object {
        private val NOTHING = ByteArray(0)
    }
}

/** One end of a stream, as the frames for it arrive (on the features' thread: return at once). */
internal interface StreamEnd {
    val peer: String
    fun piece(at: Long, frame: Wire.Frame) {}
    fun end(size: Long, sha: String) {}
    fun window(pieces: Int, from: Long?) {}
    /**
     * The other end stopped it. [keep]: it means to come back to it (paused), so what arrived
     * stays. [error]: what went wrong there, in words for the page.
     */
    fun cancel(keep: Boolean, error: ServiceError?) {}
    /** The link went. */
    fun gone() {}
}

/** Every stream on its way in or out, by who it is with and its number. */
internal class StreamTable {
    private val ends = ConcurrentHashMap<Pair<String, Long>, StreamEnd>()

    fun add(s: Long, end: StreamEnd) { ends[end.peer to s] = end }
    fun remove(s: Long, end: StreamEnd) { ends.remove(end.peer to s, end) }
    fun of(peer: String, s: Long): StreamEnd? = ends[peer to s]

    /** The link to [peer] went: every stream with it hears so. */
    fun gone(peer: String) {
        for ((key, end) in ends.entries.toList()) if (key.first == peer) {
            ends.remove(key, end)
            runCatching { end.gone() }
        }
    }

    fun all(): List<StreamEnd> = ends.values.toList()
}

/** Why a stream stopped before its end. */
internal class Stopped(val why: Why) : Exception(why.name) {
    enum class Why { CANCELLED, PAUSED, GONE, STALLED }
}

/**
 * The sending end of stream [s] to [peer]: sends pieces as the receiver's window allows, so a
 * slow receiver is never flooded and the link stays free for everything else between pieces.
 */
internal class Outflow(private val link: Link, override val peer: String, val s: Long) : StreamEnd {
    private val lock = Object()
    private var credits = 0
    private var from: Long? = null
    private var stop: Stopped.Why? = null

    override fun window(pieces: Int, from: Long?) = synchronized(lock) {
        credits += pieces.coerceIn(0, Wire.WINDOW_PIECES * 4)
        if (from != null && this.from == null) this.from = from
        lock.notifyAll()
    }

    override fun cancel(keep: Boolean, error: ServiceError?) = halt(if (keep) Stopped.Why.PAUSED else Stopped.Why.CANCELLED)

    override fun gone() = halt(Stopped.Why.GONE)

    fun halt(why: Stopped.Why) = synchronized(lock) {
        if (stop == null) stop = why
        lock.notifyAll()
    }

    /** For a stream this device pushes: waits for the receiver's first window, which says where to start. */
    fun awaitStart(timeoutMs: Long): Long = synchronized(lock) {
        val until = System.currentTimeMillis() + timeoutMs
        while (from == null) {
            stop?.let { throw Stopped(it) }
            val left = until - System.currentTimeMillis()
            if (left <= 0) throw Stopped(Stopped.Why.STALLED)
            lock.wait(left)
        }
        from!!
    }

    /** Gives a stream that the receiver asked for its first window. */
    fun start(pieces: Int) = window(pieces, 0)

    /**
     * Sends what [input] holds from [at] on, at most [limit] bytes in all, updating [digest] with
     * every byte sent. Returns the offset after the last byte. Throws [Stopped].
     */
    fun pump(input: InputStream, at: Long, limit: Long, digest: MessageDigest, progress: (Long) -> Unit): Long {
        val buffer = ByteArray(Wire.PIECE_SIZE)
        var offset = at
        while (offset < limit) {
            val want = minOf(buffer.size.toLong(), limit - offset).toInt()
            val read = readFully(input, buffer, want)
            if (read <= 0) break
            digest.update(buffer, 0, read)
            take()
            if (!link.send(peer, Wire.PIECE, Wire.header("s" to s, "at" to offset), buffer, 0, read)) throw Stopped(Stopped.Why.GONE)
            offset += read
            progress(offset)
            if (read < want) break
        }
        return offset
    }

    fun finish(size: Long, sha: String): Boolean {
        synchronized(lock) { stop?.let { throw Stopped(it) } }
        return link.send(peer, Wire.END, Wire.header("s" to s, "size" to size, "sha" to sha))
    }

    private fun take() = synchronized(lock) {
        var waited = 0L
        while (credits == 0) {
            stop?.let { throw Stopped(it) }
            if (waited >= STALL_MS) throw Stopped(Stopped.Why.STALLED)
            lock.wait(1_000)
            waited += 1_000
        }
        stop?.let { throw Stopped(it) }
        credits--
    }

    companion object {
        /** A receiver that has taken nothing in for this long has stalled. */
        const val STALL_MS = 60_000L

        /** Reads up to [want] bytes, as many as there are before the end. */
        fun readFully(input: InputStream, buffer: ByteArray, want: Int): Int {
            var got = 0
            while (got < want) {
                val n = input.read(buffer, got, want - got)
                if (n < 0) break
                got += n
            }
            return got
        }

        /** Reads and hashes the first [count] bytes of [input] without sending them: the part the receiver has. */
        fun skip(input: InputStream, count: Long, digest: MessageDigest): Long {
            val buffer = ByteArray(64 * 1024)
            var left = count
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) break
                digest.update(buffer, 0, n)
                left -= n
            }
            return count - left
        }
    }
}

/**
 * The receiving end of stream [s] from [peer]: writes each piece to [out] on a thread of
 * [writers] (never the features' thread), keeps the SHA-256 of everything written, and gives the
 * sender more window as pieces are written. [at] is where the stream starts: what was already
 * there, already in [digest].
 */
internal class Inflow(
    private val link: Link,
    override val peer: String,
    val s: Long,
    private val out: OutputStream,
    private val digest: MessageDigest,
    at: Long,
    /** The most the stream may bring in all; more and it is thrown away. */
    private val most: Long,
    private val writers: ExecutorService,
    private val listener: Listener,
) : StreamEnd {

    interface Listener {
        /** [written] bytes are now in place, from the start of the file. */
        fun progress(written: Long) {}

        /** The sender said that was all. [whole]: the size and SHA-256 matched what was written. */
        fun ended(written: Long, whole: Boolean)

        /**
         * It stopped before its end. [error] is a [ServiceError] when the sender said why, and
         * anything else when writing here failed.
         */
        fun stopped(why: Stopped.Why, error: Throwable?)
    }

    private sealed interface Item
    private class Bytes(val at: Long, val frame: Wire.Frame) : Item
    private class Finish(val size: Long, val sha: String) : Item
    private class Halt(val why: Stopped.Why, val error: ServiceError?) : Item

    private val queue = ConcurrentLinkedQueue<Item>()
    private val draining = AtomicBoolean(false)
    private val queued = AtomicInteger(0)
    @Volatile private var expected = at
    @Volatile var written = at
        private set
    @Volatile private var finished = false
    private var sinceWindow = 0

    override fun piece(at: Long, frame: Wire.Frame) {
        if (finished) return
        // A piece out of place, past what was promised, or more than the window allows: not to be trusted.
        if (at != expected || at + frame.length > most || queued.incrementAndGet() > Wire.WINDOW_PIECES * 2) {
            halt(Stopped.Why.CANCELLED)
            link.send(peer, Wire.CANCEL, Wire.header("s" to s))
            return
        }
        expected = at + frame.length
        offer(Bytes(at, frame))
    }

    override fun end(size: Long, sha: String) = offer(Finish(size, sha))
    override fun cancel(keep: Boolean, error: ServiceError?) = offer(Halt(if (keep) Stopped.Why.PAUSED else Stopped.Why.CANCELLED, error))
    override fun gone() = halt(Stopped.Why.GONE)

    /** Stops taking pieces; the listener hears why once what was queued is written. */
    fun halt(why: Stopped.Why) = offer(Halt(why, null))

    private val over = java.util.concurrent.CountDownLatch(1)

    /** Waits until everything that arrived is written and the listener has heard how it ended. */
    fun awaitOver(timeoutMs: Long): Boolean = over.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    private fun offer(item: Item) {
        queue.add(item)
        if (draining.compareAndSet(false, true)) writers.execute(::drain)
    }

    private fun drain() {
        while (true) {
            val item = queue.poll()
            if (item == null) {
                draining.set(false)
                // Something may have come in between the poll and the flag.
                if (queue.isEmpty() || !draining.compareAndSet(false, true)) return
                continue
            }
            if (finished) continue
            when (item) {
                is Bytes -> {
                    queued.decrementAndGet()
                    try {
                        item.frame.write(out)
                        item.frame.update(digest)
                    } catch (e: Exception) {
                        finished = true
                        link.send(peer, Wire.CANCEL, Wire.header("s" to s))
                        try { listener.stopped(Stopped.Why.CANCELLED, e) } finally { over.countDown() }
                        continue
                    }
                    written = item.at + item.frame.length
                    listener.progress(written)
                    if (++sinceWindow >= GRANT) {
                        link.send(peer, Wire.WINDOW, Wire.header("s" to s, "n" to sinceWindow))
                        sinceWindow = 0
                    }
                }
                is Finish -> {
                    finished = true
                    runCatching { out.flush() }
                    val whole = item.size == written && item.sha == digest.digest().hex()
                    try { listener.ended(written, whole) } finally { over.countDown() }
                }
                is Halt -> {
                    finished = true
                    runCatching { out.flush() }
                    try { listener.stopped(item.why, item.error) } finally { over.countDown() }
                }
            }
        }
    }

    companion object {
        /** Window is given back this many pieces at a time. */
        private const val GRANT = 4
    }
}
