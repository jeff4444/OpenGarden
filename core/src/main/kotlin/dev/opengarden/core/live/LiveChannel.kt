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

import java.io.Closeable
import java.io.IOException

/**
 * One live session's own connection: TCP, encrypted under the session's key, carrying the
 * picture, the sound, input and small control messages as frames on four tracks. The wire is in
 * docs/PROTOCOL.md, "Live sessions", "The session's connection"; OpenGarden Media (Swift) and the
 * PC's native layer (C++) speak the same bytes.
 *
 * [send] may be called from any thread (frames go out whole, in the order sent); [receive] from
 * one. Small packets aren't held back (TCP_NODELAY), and the send buffer is kept small, so a
 * frame that can't go waits in the sender, where it can be dropped, not in the kernel.
 *
 * CONTRACT: the bodies below are the core-live piece's to write; the signatures are fixed.
 */
class LiveChannel private constructor() : Closeable {

    enum class Role { SOURCE, WATCHER }

    class Frame(val track: Int, val flags: Int, val pts: Long, val payload: ByteArray)

    /** Sends a frame: [pts] in microseconds of the source's own clock. */
    @Throws(IOException::class)
    fun send(track: Int, flags: Int, pts: Long, payload: ByteArray, offset: Int = 0, length: Int = payload.size) {
        TODO("core-live")
    }

    /** A control or input message: one JSON object, UTF-8. */
    @Throws(IOException::class)
    fun sendJson(track: Int, json: String) {
        TODO("core-live")
    }

    /** The next frame; throws when the connection ends. */
    @Throws(IOException::class)
    fun receive(): Frame = TODO("core-live")

    /** Bytes written to the socket but not yet sent, as far as can be told: for dropping late frames. */
    val queued: Int get() = TODO("core-live")

    override fun close() {
        TODO("core-live")
    }

    /** A source's listening end for one session: one watcher, once, under the session's key. */
    class Listener @Throws(IOException::class) constructor(session: String, key: ByteArray) : Closeable {
        val port: Int get() = TODO("core-live")

        /** Waits for the watcher; throws after [timeoutMs] or if someone without the key connects. */
        @Throws(IOException::class)
        fun accept(timeoutMs: Int = ACCEPT_MS): LiveChannel = TODO("core-live")

        override fun close() {
            TODO("core-live")
        }
    }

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

        /** The watcher's end: connects to the first of [hosts] that answers. */
        @Throws(IOException::class)
        fun connect(hosts: List<String>, port: Int, session: String, key: ByteArray, timeoutMs: Int = 5_000): LiveChannel = TODO("core-live")
    }
}
