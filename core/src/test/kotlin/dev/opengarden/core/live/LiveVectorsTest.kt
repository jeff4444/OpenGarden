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
import dev.opengarden.core.hexToBytes
import dev.opengarden.core.live.LiveChannel.Companion.Flags
import dev.opengarden.core.live.LiveChannel.Companion.Track
import dev.opengarden.core.toBase64Url
import dev.opengarden.core.toHex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * docs/live-vectors.json: a session's opening and first frames, byte for byte, for OpenGarden
 * Media (Swift) and the PC (C++) to check themselves against. Made here from the protocol's words
 * alone (HKDF and AES-GCM straight from the platform), checked against the file, and the file
 * checked against [LiveChannel] at both ends.
 *
 * If the protocol changes on purpose, the test writes what it makes to
 * core/build/live-vectors.json: copy that over docs/live-vectors.json.
 */
class LiveVectorsTest {
    private val key = ByteArray(32) { it.toByte() }
    private val session = ByteArray(16) { (0xA0 + it).toByte() }
    private val watcherNonce = ByteArray(16) { (0x40 + it).toByte() }
    private val sourceNonce = ByteArray(16) { (0x80 + it).toByte() }
    private val app = "OpenGarden test"

    private class Made(val track: Int, val flags: Int, val pts: Long, val payload: ByteArray, val text: String? = null)

    private val watcherSays = listOf(
        Made(Track.CONTROL, 0, 0, hello("watcher")),
        text(Track.INPUT, """{"t":"touch","a":"down","id":0,"x":0.5,"y":0.25}"""),
    )

    // A made-up access unit (an IDR slice's start), not a real picture.
    private val picture = "00000001658884000ff2a3b4c5d6e7f8".hexToBytes()

    private val sourceSays = listOf(
        Made(Track.CONTROL, 0, 0, hello("source")),
        Made(Track.VIDEO, Flags.KEY, 33_333, picture),
    )

    private fun hello(role: String) = """{"t":"hello","role":"$role","app":"$app"}""".toByteArray()
    private fun text(track: Int, json: String) = Made(track, 0, 0, json.toByteArray(), json)

    private fun greeting(role: Int, nonce: ByteArray) =
        ByteBuffer.allocate(40).put("OGLV".toByteArray()).put(1).put(role.toByte()).putShort(0).put(session).put(nonce).array()

    /** One frame as the protocol's words say: length, then AES-256-GCM of the header and payload. */
    private fun seal(key: ByteArray, counter: Long, frame: Made): Pair<ByteArray, ByteArray> {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()
        val plain = ByteBuffer.allocate(10 + frame.payload.size).put(frame.track.toByte()).put(frame.flags.toByte()).putLong(frame.pts).put(frame.payload).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val sealed = cipher.doFinal(plain)
        return nonce to (ByteBuffer.allocate(4).putInt(sealed.size).array() + sealed)
    }

    private fun made(): JsonObject {
        val salt = watcherNonce + sourceNonce
        val w2s = Crypto.hkdf(key, salt, "opengarden live w2s".toByteArray(), 32)
        val s2w = Crypto.hkdf(key, salt, "opengarden live s2w".toByteArray(), 32)
        val watcherGreeting = greeting(1, watcherNonce)
        val sourceGreeting = greeting(2, sourceNonce)
        var watcherStream = watcherGreeting
        var sourceStream = sourceGreeting
        fun frames(key: ByteArray, says: List<Made>, out: (ByteArray) -> Unit) = buildJsonArray {
            says.forEachIndexed { counter, frame ->
                val (nonce, wire) = seal(key, counter.toLong(), frame)
                out(wire)
                add(buildJsonObject {
                    put("counter", counter)
                    put("nonce", nonce.toHex())
                    put("track", frame.track)
                    put("flags", frame.flags)
                    put("pts", frame.pts)
                    put("payload", frame.payload.toHex())
                    if (frame.track == Track.CONTROL || frame.track == Track.INPUT) put("text", frame.payload.toString(Charsets.UTF_8))
                    put("wire", wire.toHex())
                })
            }
        }
        val watcherFrames = frames(w2s, watcherSays) { watcherStream += it }
        val sourceFrames = frames(s2w, sourceSays) { sourceStream += it }
        return buildJsonObject {
            put("about", "A live session's opening and first two frames each way (docs/PROTOCOL.md, \"The session's connection\"). All bytes are hex. " +
                "The watcher sends watcherStream, the source sends sourceStream; each is its greeting followed by its frames. " +
                "w2s and s2w are HKDF-SHA256(ikm = sessionKey, salt = watcherNonce || sourceNonce, info = \"opengarden live w2s\" or \"opengarden live s2w\"). " +
                "A frame's wire is length (uint32, big endian) || AES-256-GCM(key, nonce, track || flags || pts (int64, big endian) || payload) || tag. " +
                "Checked by core/src/test/kotlin/dev/opengarden/core/live/LiveVectorsTest.kt.")
            put("sessionKey", key.toHex())
            put("session", session.toBase64Url())
            put("sessionHex", session.toHex())
            put("watcherNonce", watcherNonce.toHex())
            put("sourceNonce", sourceNonce.toHex())
            put("watcherGreeting", watcherGreeting.toHex())
            put("sourceGreeting", sourceGreeting.toHex())
            put("salt", salt.toHex())
            put("w2s", w2s.toHex())
            put("s2w", s2w.toHex())
            put("watcherFrames", watcherFrames)
            put("sourceFrames", sourceFrames)
            put("watcherStream", watcherStream.toHex())
            put("sourceStream", sourceStream.toHex())
        }
    }

    private val pretty = Json { prettyPrint = true }

    private fun file(): JsonObject {
        val made = made()
        File("build").mkdirs()
        File("build/live-vectors.json").writeText(pretty.encodeToString(JsonObject.serializer(), made) + "\n")
        val docs = File("../docs/live-vectors.json")
        val kept = Json.parseToJsonElement(docs.readText()).jsonObject
        assertEquals(made, kept, "docs/live-vectors.json isn't what the protocol makes: see core/build/live-vectors.json")
        return kept
    }

    private fun JsonObject.hex(name: String) = this[name]!!.jsonPrimitive.content.hexToBytes()

    @Test
    fun `the file is what the protocol makes`() {
        val vectors = file()
        assertEquals(40, vectors.hex("watcherGreeting").size)
        assertEquals("oKGio6SlpqeoqaqrrK2urw", vectors["session"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a watcher says exactly the file's bytes, and reads the source's`() {
        val vectors = file()
        val heard = ByteArrayInputStream(vectors.hex("sourceStream"))
        val said = ByteArrayOutputStream()
        val watcher = LiveChannel.handshake(null, heard, said, LiveChannel.Role.WATCHER, vectors.hex("sessionHex"), vectors.hex("sessionKey"), vectors.hex("watcherNonce"), app)
        val second = vectors["watcherFrames"]!!.jsonArray[1].jsonObject
        watcher.sendJson(second["track"]!!.jsonPrimitive.int, second["text"]!!.jsonPrimitive.content)
        assertEquals(vectors["watcherStream"]!!.jsonPrimitive.content, said.toByteArray().toHex())

        val video = vectors["sourceFrames"]!!.jsonArray[1].jsonObject
        val frame = watcher.receive()
        assertEquals(video["track"]!!.jsonPrimitive.int, frame.track)
        assertEquals(video["flags"]!!.jsonPrimitive.int, frame.flags)
        assertEquals(video["pts"]!!.jsonPrimitive.long, frame.pts)
        assertContentEquals(video.hex("payload"), frame.payload)
        assertFailsWith<IOException> { watcher.receive() }
    }

    @Test
    fun `a source says exactly the file's bytes, and reads the watcher's`() {
        val vectors = file()
        val heard = ByteArrayInputStream(vectors.hex("watcherStream"))
        val said = ByteArrayOutputStream()
        val source = LiveChannel.handshake(null, heard, said, LiveChannel.Role.SOURCE, vectors.hex("sessionHex"), vectors.hex("sessionKey"), vectors.hex("sourceNonce"), app)
        val video = vectors["sourceFrames"]!!.jsonArray[1].jsonObject
        source.send(video["track"]!!.jsonPrimitive.int, video["flags"]!!.jsonPrimitive.int, video["pts"]!!.jsonPrimitive.long, video.hex("payload"))
        assertEquals(vectors["sourceStream"]!!.jsonPrimitive.content, said.toByteArray().toHex())

        val touch = source.receive()
        assertEquals(Track.INPUT, touch.track)
        assertEquals("""{"t":"touch","a":"down","id":0,"x":0.5,"y":0.25}""", touch.payload.toString(Charsets.UTF_8))
    }

    @Test
    fun `a byte changed on the way ends the connection`() {
        val vectors = file()
        val stream = vectors.hex("sourceStream")
        // The last byte is the video frame's tag.
        stream[stream.size - 1] = (stream[stream.size - 1].toInt() xor 1).toByte()
        val watcher = LiveChannel.handshake(null, ByteArrayInputStream(stream), ByteArrayOutputStream(), LiveChannel.Role.WATCHER, vectors.hex("sessionHex"), vectors.hex("sessionKey"), vectors.hex("watcherNonce"), app)
        assertFailsWith<IOException> { watcher.receive() }
        assertFailsWith<IOException> { watcher.send(Track.CONTROL, 0, 0, ByteArray(0)) }
    }

    @Test
    fun `a stranger's session id is hung up on before anything is said`() {
        val vectors = file()
        val said = ByteArrayOutputStream()
        val other = ByteArray(16)
        assertFailsWith<IOException> {
            LiveChannel.handshake(null, ByteArrayInputStream(vectors.hex("watcherStream")), said, LiveChannel.Role.SOURCE, other, vectors.hex("sessionKey"), vectors.hex("sourceNonce"), app)
        }
        assertEquals(0, said.size())
        // And a watcher of the right session without the key hears the source's hello, can't open it, and stops.
        assertFailsWith<IOException> {
            LiveChannel.handshake(null, ByteArrayInputStream(vectors.hex("sourceStream")), ByteArrayOutputStream(), LiveChannel.Role.WATCHER, vectors.hex("sessionHex"), ByteArray(32), vectors.hex("watcherNonce"), app)
        }
    }

    @Test
    fun `the hello the channel says is the file's`() {
        val vectors = file()
        assertEquals(vectors["watcherFrames"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content, LiveChannel.hello(LiveChannel.Role.WATCHER, app))
        assertEquals(vectors["sourceFrames"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content, LiveChannel.hello(LiveChannel.Role.SOURCE, app))
    }
}
