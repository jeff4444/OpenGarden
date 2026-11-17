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

package dev.opengarden.core.live

import dev.opengarden.core.Crypto
import dev.opengarden.core.live.LiveChannel.Companion.Flags
import dev.opengarden.core.live.LiveChannel.Companion.Track
import dev.opengarden.core.pages.eventually
import dev.opengarden.core.toBase64Url
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A session's own connection, both ends on this machine's loopback. */
class LiveChannelTest {
    private val session = Crypto.randomBytes(16).toBase64Url()
    private val key = Crypto.randomBytes(32)
    private val open = CopyOnWriteArrayList<AutoCloseable>()

    @AfterTest
    fun stop() {
        open.forEach { runCatching { it.close() } }
    }

    /** A source listening and a watcher connected to it. */
    private fun pair(): Pair<LiveChannel, LiveChannel> {
        val listener = LiveChannel.Listener(session, key).also { open += it }
        val accepted = CompletableFuture.supplyAsync { listener.accept(5_000) }
        val watcher = LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key).also { open += it }
        val source = accepted.get(5, TimeUnit.SECONDS).also { open += it }
        return source to watcher
    }

    @Test
    fun `frames go both ways on every track, whole`() {
        val (source, watcher) = pair()
        val picture = Random(1).nextBytes(200_000)
        // From a thread of its own: a picture bigger than the loopback's buffers waits for the
        // watcher to read, as it would on a real connection.
        val sending = thread {
            source.sendJson(Track.CONTROL, """{"t":"format","width":1080,"height":2400,"rotation":0,"mirrored":false,"codec":"h264","fps":60}""")
            source.send(Track.VIDEO, Flags.KEY or Flags.CONFIG, 16_666, picture)
            source.send(Track.AUDIO, 0, 20_000, byteArrayOf(1, 2, 3), offset = 1, length = 2)
            source.send(Track.INPUT, 0, 0, ByteArray(0))
        }
        watcher.sendJson(Track.CONTROL, """{"t":"keyframe"}""")
        watcher.sendJson(Track.INPUT, """{"t":"touch","a":"down","id":0,"x":0.5,"y":0.25}""")
        watcher.send(Track.VIDEO, 0, 1, byteArrayOf(9))
        watcher.send(Track.AUDIO, Flags.CONFIG, 2, byteArrayOf(8))

        val a = watcher.receive()
        assertEquals(Track.CONTROL, a.track)
        assertTrue(a.payload.toString(Charsets.UTF_8).contains("\"format\""))
        val b = watcher.receive()
        assertEquals(Track.VIDEO, b.track)
        assertEquals(Flags.KEY or Flags.CONFIG, b.flags)
        assertEquals(16_666, b.pts)
        assertContentEquals(picture, b.payload)
        val c = watcher.receive()
        assertEquals(Track.AUDIO, c.track)
        assertContentEquals(byteArrayOf(2, 3), c.payload)
        assertEquals(20_000, c.pts)
        val d = watcher.receive()
        assertEquals(Track.INPUT, d.track)
        assertEquals(0, d.payload.size)
        sending.join()

        assertEquals("""{"t":"keyframe"}""", source.receive().payload.toString(Charsets.UTF_8))
        val touch = source.receive()
        assertEquals(Track.INPUT, touch.track)
        assertEquals(0, touch.pts)
        assertEquals(Track.VIDEO, source.receive().track)
        assertEquals(Flags.CONFIG, source.receive().flags)
        eventually("nothing waits to go") { source.queued == 0 && watcher.queued == 0 }

        // Either end closing ends the other's reading.
        watcher.close()
        assertFailsWith<IOException> { source.receive() }
    }

    @Test
    fun `the largest frame goes, and one byte more is refused before anything is sent`() {
        val (source, watcher) = pair()
        val most = ByteArray(LiveChannel.MAX_FRAME) { it.toByte() }
        assertFailsWith<IllegalArgumentException> { source.send(Track.VIDEO, 0, 0, ByteArray(LiveChannel.MAX_FRAME + 1)) }
        val sending = thread { source.send(Track.VIDEO, Flags.KEY, 7, most) }
        assertContentEquals(most, watcher.receive().payload)
        sending.join()
        // The connection is still good after the refusal.
        source.sendJson(Track.CONTROL, """{"t":"audio","codec":"opus","rate":48000,"channels":2}""")
        assertEquals(Track.CONTROL, watcher.receive().track)
    }

    @Test
    fun `a watcher without the key is refused, and the one with it still gets in`() {
        val listener = LiveChannel.Listener(session, key).also { open += it }
        val accepted = CompletableFuture.supplyAsync { listener.accept(5_000) }
        assertFailsWith<IOException> { LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, Crypto.randomBytes(32)) }
        val watcher = LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key).also { open += it }
        accepted.get(5, TimeUnit.SECONDS).also { open += it }.sendJson(Track.CONTROL, """{"t":"pause","on":true}""")
        assertEquals(Track.CONTROL, watcher.receive().track)
        // Nobody else gets in on that session, key or no key.
        assertFailsWith<IOException> { LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key, timeoutMs = 1_000) }
    }

    @Test
    fun `silent connections don't keep the watcher out`() {
        val listener = LiveChannel.Listener(session, key).also { open += it }
        val accepted = CompletableFuture.supplyAsync { listener.accept(5_000) }
        // Someone on the network opens connections and says nothing (security #21).
        val silent = List(5) { java.net.Socket("127.0.0.1", listener.port) }
        try {
            val started = System.currentTimeMillis()
            val watcher = LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key).also { open += it }
            accepted.get(5, TimeUnit.SECONDS).also { open += it }.sendJson(Track.CONTROL, """{"t":"pause","on":true}""")
            assertEquals(Track.CONTROL, watcher.receive().track)
            assertTrue(System.currentTimeMillis() - started < 3_000)
        } finally {
            silent.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `a watcher of another session is hung up on, and the right one still gets in`() {
        val listener = LiveChannel.Listener(session, key).also { open += it }
        val accepted = CompletableFuture.supplyAsync { listener.accept(5_000) }
        val other = Crypto.randomBytes(16).toBase64Url()
        assertFailsWith<IOException> { LiveChannel.connect(listOf("127.0.0.1"), listener.port, other, key) }
        val watcher = LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key).also { open += it }
        val source = accepted.get(5, TimeUnit.SECONDS).also { open += it }
        source.sendJson(Track.CONTROL, """{"t":"ended","why":"test"}""")
        assertEquals(Track.CONTROL, watcher.receive().track)
    }

    @Test
    fun `a second watcher finds nobody`() {
        val listener = LiveChannel.Listener(session, key).also { open += it }
        val accepted = CompletableFuture.supplyAsync { listener.accept(5_000) }
        LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key).also { open += it }
        accepted.get(5, TimeUnit.SECONDS).also { open += it }
        assertFailsWith<IOException> { LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key, timeoutMs = 1_000) }
        assertFailsWith<IOException> { listener.accept(100) }
    }

    @Test
    fun `a source waits for its watcher only so long`() {
        val listener = LiveChannel.Listener(session, key).also { open += it }
        val started = System.currentTimeMillis()
        assertFailsWith<SocketTimeoutException> { listener.accept(300) }
        assertTrue(System.currentTimeMillis() - started < 3_000)
    }

    @Test
    fun `the watcher tries each address until one answers`() {
        val listener = LiveChannel.Listener(session, key).also { open += it }
        val accepted = CompletableFuture.supplyAsync { listener.accept(5_000) }
        // Nothing listens on the first: 192.0.2.x is set aside for examples and goes nowhere.
        val watcher = LiveChannel.connect(listOf("192.0.2.1", "127.0.0.1"), listener.port, session, key, timeoutMs = 300).also { open += it }
        accepted.get(5, TimeUnit.SECONDS).also { open += it }.sendJson(Track.CONTROL, """{"t":"pause","on":true}""")
        assertEquals(Track.CONTROL, watcher.receive().track)
    }

    @Test
    fun `many frames at once from several threads arrive whole and in order`() {
        val (source, watcher) = pair()
        val threads = 4
        val each = 150
        // Frame [n] of thread [t]: its number, then bytes made from both, of a size that varies
        // from nothing to a key frame's.
        fun frame(t: Int, n: Int): ByteArray {
            val random = Random(t * 10_000 + n)
            val size = if (n % 50 == 7) 1_500_000 else random.nextInt(0, 120_000)
            val bytes = random.nextBytes(8 + size)
            bytes[0] = t.toByte()
            bytes[1] = (n shr 8).toByte()
            bytes[2] = n.toByte()
            return bytes
        }
        val go = CountDownLatch(1)
        val senders = (0 until threads).map { t ->
            thread(name = "sender-$t") {
                go.await()
                for (n in 0 until each) source.send(Track.VIDEO + t % 3, t, n.toLong(), frame(t, n))
            }
        }
        val next = IntArray(threads)
        val reading = thread(name = "reader") {
            repeat(threads * each) {
                val got = watcher.receive()
                val t = got.payload[0].toInt()
                val n = ((got.payload[1].toInt() and 0xFF) shl 8) or (got.payload[2].toInt() and 0xFF)
                assertEquals(t, got.flags)
                assertEquals(next[t], n, "thread $t's frames in order")
                assertEquals(n.toLong(), got.pts)
                assertContentEquals(frame(t, n), got.payload, "frame $n of thread $t whole")
                next[t]++
            }
        }
        go.countDown()
        senders.forEach { it.join(60_000) }
        reading.join(60_000)
        assertEquals(List(threads) { each }, next.toList())
        assertEquals(0, source.queued)
    }

    @Test
    fun `what can't go yet is counted as queued, and drains`() {
        val (source, watcher) = pair()
        val big = ByteArray(3_000_000)
        // The watcher isn't reading: the kernel's small buffers fill, and the rest waits in the sender.
        val sending = (0 until 4).map { n -> thread { source.send(Track.VIDEO, 0, n.toLong(), big) } }
        eventually("frames wait in the sender") { source.queued > 4_000_000 }
        repeat(4) { assertEquals(big.size, watcher.receive().payload.size) }
        sending.forEach { it.join(10_000) }
        assertEquals(0, source.queued)
    }
}
