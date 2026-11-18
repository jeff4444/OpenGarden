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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * One live session's own connection: TCP, encrypted under the session's key, carrying the
 * picture, the sound, input and small control messages as frames on four tracks. The wire is in
 * docs/PROTOCOL.md, "Live sessions", "The session's connection"; OpenGarden Media (Swift) and the
 * PC's native layer (C++) speak the same bytes, checked against docs/live-vectors.json.
 *
 * [send] may be called from any thread (frames go out whole, in the order sent); [receive] from
 * one. Small packets aren't held back (TCP_NODELAY), and the send buffer is kept small, so a
 * frame that can't go waits in the sender, where it can be dropped, not in the kernel.
 *
 * Each end's `hello` is said and heard before [connect] or [Listener.accept] returns, so
 * [receive] starts with what comes after it.
 */
class LiveChannel private constructor(
    /** Null over plain streams (the test vectors). */
    private val socket: Socket?,
    private val input: DataInputStream,
    private val output: OutputStream,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
) : Closeable {

    enum class Role { SOURCE, WATCHER }

    class Frame(val track: Int, val flags: Int, val pts: Long, val payload: ByteArray)

    // Fair, so frames from several threads go in the order they were handed over.
    private val writing = ReentrantLock(true)
    private val waiting = AtomicInteger()
    /** The next frame's counter each way; [sent] under [writing], [received] on the one reading thread. */
    private var sent = 0L
    private var received = 0L
    @Volatile private var closed = false

    /** Sends a frame: [pts] in microseconds of the source's own clock. */
    @Throws(IOException::class)
    fun send(track: Int, flags: Int, pts: Long, payload: ByteArray, offset: Int = 0, length: Int = payload.size) {
        require(track in 0..0xFF) { "no such track: $track" }
        require(flags in 0..0xFF) { "flags are one byte" }
        require(offset >= 0 && length >= 0 && offset + length <= payload.size) { "outside the payload" }
        require(length <= MAX_FRAME) { "frame too large: $length bytes" }
        val whole = 4 + HEADER + length + TAG
        // Counted from the moment it is handed over, so a sender can tell it is falling behind
        // while this frame still waits for the one before it.
        waiting.addAndGet(whole)
        var left = whole
        try {
            writing.withLock {
                if (closed) throw IOException("the session's connection is closed")
                val frame = ByteArray(whole)
                ByteBuffer.wrap(frame, 0, 4).putInt(HEADER + length + TAG)
                val header = ByteBuffer.allocate(HEADER).put(track.toByte()).put(flags.toByte()).putLong(pts).array()
                // The header and the payload are sealed as one, without copying the payload first.
                val cipher = Crypto.frameCipher(Cipher.ENCRYPT_MODE, sendKey, sent)
                var sealed = cipher.update(header, 0, HEADER, frame, 4)
                sealed += cipher.doFinal(payload, offset, length, frame, 4 + sealed)
                check(sealed == HEADER + length + TAG)
                sent++
                // In pieces, so [queued] falls as a large frame goes rather than all at the end.
                var at = 0
                while (at < whole) {
                    val step = minOf(PIECE, whole - at)
                    output.write(frame, at, step)
                    at += step
                    left -= step
                    waiting.addAndGet(-step)
                }
                output.flush()
            }
        } catch (e: IOException) {
            close()
            throw e
        } finally {
            if (left > 0) waiting.addAndGet(-left)
        }
    }

    /** A control or input message: one JSON object, UTF-8. */
    @Throws(IOException::class)
    fun sendJson(track: Int, json: String) {
        // Messages carry no time of their own: pts is the picture's and the sound's.
        send(track, 0, 0, json.toByteArray(Charsets.UTF_8))
    }

    /** The next frame; throws when the connection ends. */
    @Throws(IOException::class)
    fun receive(): Frame = try {
        val length = input.readInt()
        if (length < HEADER + TAG || length > MAX_FRAME + HEADER + TAG) throw IOException("a frame of $length bytes")
        val sealed = ByteArray(length)
        input.readFully(sealed)
        val plain = try {
            Crypto.open(receiveKey, received, sealed)
        } catch (e: Exception) {
            throw WrongKey()
        }
        received++
        val head = ByteBuffer.wrap(plain, 0, HEADER)
        val track = head.get().toInt() and 0xFF
        val flags = head.get().toInt() and 0xFF
        Frame(track, flags, head.getLong(), plain.copyOfRange(HEADER, plain.size))
    } catch (e: IOException) {
        close()
        throw e
    }

    /**
     * Bytes handed to [send] and not yet written to the socket: frames waiting their turn, and
     * what is left of the one being written. The kernel's own buffer is kept small, so this is
     * most of what is on its way: a source drops pictures (not key frames) while it is high.
     */
    val queued: Int get() = waiting.get()

    override fun close() {
        closed = true
        val socket = socket
        if (socket != null) {
            runCatching { socket.close() }
        } else {
            runCatching { output.close() }
            runCatching { input.close() }
        }
    }

    /** A source's listening end for one session: one watcher, once, under the session's key. */
    class Listener @Throws(IOException::class) constructor(session: String, key: ByteArray) : Closeable {
        private val id = sessionId(session)
        // Its own copy, forgotten once the watcher is in, or when it gives up.
        private val key = key.copyOf()
        private val server = dev.opengarden.core.Listening.on()
        private val bound = server.localPort
        @Volatile private var over = false

        val port: Int get() = bound

        /**
         * Waits for the watcher; throws after [timeoutMs]. Connections are greeted side by side, a
         * few at a time, and the first to prove it holds the key is the watcher (security #21):
         * one that says nothing, is for another session, isn't OpenGarden, or doesn't hold the key
         * is hung up on, and holds up nobody else. Either way it listens no more after this: a
         * second watcher finds nobody.
         */
        @Throws(IOException::class)
        fun accept(timeoutMs: Int = ACCEPT_MS): LiveChannel {
            if (over) throw IOException("this session has had its watcher")
            val watcher = CompletableFuture<LiveChannel>()
            val greeting = AtomicInteger()
            thread(name = "live-accept", isDaemon = true) {
                while (!watcher.isDone && !server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    if (greeting.incrementAndGet() > GREETING_AT_ONCE) {
                        greeting.decrementAndGet()
                        runCatching { socket.close() }
                        continue
                    }
                    thread(name = "live-greet", isDaemon = true) {
                        try {
                            tune(socket)
                            socket.soTimeout = HANDSHAKE_MS
                            val channel = handshake(socket, socket.getInputStream(), socket.getOutputStream(), Role.SOURCE, id, key, Crypto.randomBytes(NONCE), app)
                            socket.soTimeout = 0
                            if (!watcher.complete(channel)) channel.close()
                        } catch (e: Exception) {
                            // Another session's watcher at the wrong door, a port scan, someone
                            // without the key, a watcher that gave up part way (it may try this
                            // device's next address).
                            runCatching { socket.close() }
                        } finally {
                            greeting.decrementAndGet()
                        }
                    }
                }
            }
            try {
                return watcher.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                throw SocketTimeoutException("no watcher came")
            } catch (e: ExecutionException) {
                throw IOException("no watcher came", e.cause)
            } finally {
                close()
                // One greeted just as the wait ended is let go.
                if (!watcher.isDone) watcher.cancel(false)
            }
        }

        override fun close() {
            over = true
            runCatching { server.close() }
            key.fill(0)
        }
    }

    /** Someone at the other end without the session's key, or a frame changed on the way. */
    private class WrongKey : IOException("a frame didn't open with the session's key")

    /** A watcher of another session: hung up on before anything is said. */
    private class WrongSession : IOException("that isn't this session")

    companion object {
        object Track {
            const val CONTROL = 0
            const val VIDEO = 1
            const val AUDIO = 2
            const val INPUT = 3
        }

        object Flags {
            /** A video frame that starts a picture afresh. */
            const val KEY = 1

            /** Codec setup: SPS/PPS(/VPS) for video, the Opus or AAC header for sound. */
            const val CONFIG = 2
        }

        /** The most one frame may carry. */
        const val MAX_FRAME = 8 * 1024 * 1024

        /** How long a source waits for its watcher to connect. */
        const val ACCEPT_MS = 30_000

        /** How many connections a source greets at once while it waits for its watcher. */
        private const val GREETING_AT_ONCE = 8

        /** What this end calls itself in its `hello`: a platform sets it once ("OpenGarden 0.2.0 Android"). */
        @Volatile var app: String = "OpenGarden"

        const val VERSION = 1

        /** The watcher's end: connects to the first of [hosts] that answers. */
        @Throws(IOException::class)
        fun connect(hosts: List<String>, port: Int, session: String, key: ByteArray, timeoutMs: Int = 5_000): LiveChannel {
            val id = sessionId(session)
            var last: IOException? = null
            for (host in hosts) {
                val socket = Socket()
                try {
                    tune(socket)
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    socket.soTimeout = HANDSHAKE_MS
                    val channel = handshake(socket, socket.getInputStream(), socket.getOutputStream(), Role.WATCHER, id, key, Crypto.randomBytes(NONCE), app)
                    socket.soTimeout = 0
                    return channel
                } catch (e: IOException) {
                    // Not there, or something else is: the next address may be the source.
                    runCatching { socket.close() }
                    last = e
                } catch (e: IllegalArgumentException) {
                    runCatching { socket.close() }
                    last = IOException("not an address: $host", e)
                }
            }
            throw last ?: IOException("no address to connect to")
        }

        private val MAGIC = "OGLV".toByteArray(Charsets.US_ASCII)
        private const val GREETING = 40
        private const val NONCE = 16
        private const val ID = 16
        /** track, flags, pts. */
        private const val HEADER = 10
        private const val TAG = 16
        /** How much of a frame is written at a time. */
        private const val PIECE = 16 * 1024
        /** Kept small, so frames wait in the sender, where they can be dropped (see [queued]). */
        private const val SEND_BUFFER = 64 * 1024
        private const val HANDSHAKE_MS = 10_000
        private val W2S = "opengarden live w2s".toByteArray(Charsets.US_ASCII)
        private val S2W = "opengarden live s2w".toByteArray(Charsets.US_ASCII)
        private val json = Json { ignoreUnknownKeys = true }

        private fun tune(socket: Socket) {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            runCatching { socket.sendBufferSize = SEND_BUFFER }
        }

        /** A session's id as the greeting carries it: base64url (no padding) of 16 bytes. */
        private fun sessionId(session: String): ByteArray {
            val bytes = runCatching { Base64.getUrlDecoder().decode(session.trimEnd('=')) }.getOrNull()
            if (bytes == null || bytes.size != ID) throw IOException("not a session id")
            return bytes
        }

        private fun role(role: Role): Int = if (role == Role.WATCHER) 1 else 2

        /** "OGLV" | version | role | 2 zero bytes | session id | nonce. */
        internal fun greeting(role: Role, session: ByteArray, nonce: ByteArray): ByteArray =
            ByteBuffer.allocate(GREETING).put(MAGIC).put(VERSION.toByte()).put(role(role).toByte()).putShort(0).put(session).put(nonce).array()

        internal fun hello(role: Role, app: String): String = buildJsonObject {
            put("t", "hello")
            put("role", if (role == Role.WATCHER) "watcher" else "source")
            put("app", app)
        }.toString()

        /** Reads the other end's greeting; the nonce it carries. */
        private fun readGreeting(input: DataInputStream, from: Role, session: ByteArray): ByteArray {
            val bytes = ByteArray(GREETING)
            try {
                input.readFully(bytes)
            } catch (e: EOFException) {
                // A source that doesn't know the session hangs up rather than greet.
                throw IOException("the other end hung up without a greeting")
            }
            if (!bytes.copyOfRange(0, 4).contentEquals(MAGIC)) throw IOException("the other end isn't an OpenGarden session")
            if (bytes[4].toInt() != VERSION) throw IOException("the other end speaks version ${bytes[4]}, this is $VERSION")
            if (bytes[5].toInt() != role(from)) throw IOException("both ends are the ${if (from == Role.WATCHER) "source" else "watcher"}")
            if (!bytes.copyOfRange(8, 8 + ID).contentEquals(session)) throw WrongSession()
            return bytes.copyOfRange(8 + ID, GREETING)
        }

        /**
         * The opening, either end: greetings (the watcher's first), a key each way, and each
         * end's hello. Over any pair of streams, so the test vectors can drive it byte for byte.
         */
        internal fun handshake(
            socket: Socket?,
            input: InputStream,
            output: OutputStream,
            role: Role,
            session: ByteArray,
            key: ByteArray,
            nonce: ByteArray,
            app: String,
        ): LiveChannel {
            require(key.size == 32) { "a session key is 32 bytes" }
            val din = DataInputStream(BufferedInputStream(input, 64 * 1024))
            val mine = greeting(role, session, nonce)
            val theirs: ByteArray
            if (role == Role.WATCHER) {
                output.write(mine)
                output.flush()
                theirs = readGreeting(din, Role.SOURCE, session)
            } else {
                // The source hears which session first, and says nothing to a stranger.
                theirs = readGreeting(din, Role.WATCHER, session)
                output.write(mine)
                output.flush()
            }
            val salt = if (role == Role.WATCHER) nonce + theirs else theirs + nonce
            val w2s = Crypto.hkdf(key, salt, W2S, 32)
            val s2w = Crypto.hkdf(key, salt, S2W, 32)
            val channel = if (role == Role.WATCHER) LiveChannel(socket, din, output, w2s, s2w) else LiveChannel(socket, din, output, s2w, w2s)
            try {
                channel.sendJson(Track.CONTROL, hello(role, app))
                // The first frame shows whether the other end holds the key.
                val first = channel.receive()
                val said = if (first.track == Track.CONTROL) runCatching { json.parseToJsonElement(first.payload.toString(Charsets.UTF_8)) as? JsonObject }.getOrNull() else null
                if ((said?.get("t") as? JsonPrimitive)?.contentOrNull != "hello") throw IOException("the other end didn't say hello")
            } catch (e: IOException) {
                channel.close()
                throw e
            }
            return channel
        }
    }
}
