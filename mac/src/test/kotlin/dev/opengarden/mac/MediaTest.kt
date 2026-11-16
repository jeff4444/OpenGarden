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

package dev.opengarden.mac

import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.Grant
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveChannel
import dev.opengarden.core.live.Offer
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * OpenGarden Media (mac/media) against the spec and against core: its own self-test (the
 * greeting, keys and frames, core's test vectors, the Mac's encoder and decoder), then core's
 * Kotlin LiveChannel talking to Media's Swift one both ways round, then MacLive watching a real
 * picture into small previews. Over the loopback only: no window, no permission, no phone.
 */
class MediaTest {
    private val media = File(System.getProperty("opengarden.media") ?: error("the build sets opengarden.media"))
    private val random = SecureRandom()

    private fun bytes(count: Int) = ByteArray(count).also(random::nextBytes)

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    @Test
    fun mediaPassesItsSelfTest() {
        val vectors = System.getProperty("opengarden.live.vectors")
        val process = ProcessBuilder(listOfNotNull(media.absolutePath, "--self-test", vectors?.let { "--vectors" }, vectors))
            .redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(180, TimeUnit.SECONDS), "the self-test finishes")
        println(said)
        assertEquals(0, process.exitValue(), "the self-test passes:\n" + said.lines().filter { it.startsWith("FAILED") }.joinToString("\n"))
        assertTrue("vectors: the source's whole stream" in said, "core's test vectors were checked")
    }

    /** The source is Media, the watcher core's Kotlin channel. */
    @Test
    fun kotlinWatchesMedia() {
        val native = assertNotNull(Native.start(media))
        try {
            val heard = LinkedBlockingQueue<JsonObject>()
            native.on("test.heard") { heard.add(it) }
            val session = b64(bytes(16))
            val key = bytes(32)
            val port = assertNotNull(native.ask("test.serve") {
                put("session", session)
                put("key", b64(key))
                put("frames", 5)
            })["port"]!!.jsonPrimitive.int
            LiveChannel.connect(listOf("127.0.0.1"), port, session, key).use { channel ->
                val format = channel.receive()
                assertEquals(LiveChannel.Companion.Track.CONTROL, format.track)
                assertEquals("format", Json.parseToJsonElement(format.payload.decodeToString()).jsonObject["t"]!!.jsonPrimitive.content)
                val config = channel.receive()
                assertEquals(LiveChannel.Companion.Track.VIDEO to LiveChannel.Companion.Flags.CONFIG, config.track to config.flags)
                for (i in 0 until 5) {
                    val picture = channel.receive()
                    assertEquals(LiveChannel.Companion.Track.VIDEO, picture.track)
                    assertEquals(if (i == 0) LiveChannel.Companion.Flags.KEY else 0, picture.flags)
                    assertEquals(i * 16_667L, picture.pts)
                    val size = if (i == 0) 200_000 else 1_000 + i * 37
                    assertEquals(size, picture.payload.size)
                    assertTrue(picture.payload.withIndex().all { (at, value) -> value == (at * 31 + i).toByte() }, "picture $i arrives as sent")
                    val sound = channel.receive()
                    assertEquals(LiveChannel.Companion.Track.AUDIO to 3_840, sound.track to sound.payload.size)
                }
                val ended = channel.receive()
                assertEquals("ended", Json.parseToJsonElement(ended.payload.decodeToString()).jsonObject["t"]!!.jsonPrimitive.content)

                channel.sendJson(LiveChannel.Companion.Track.INPUT, """{"t":"touch","a":"down","id":0,"x":0.25,"y":0.75}""")
                val back = assertNotNull(heard.poll(5, TimeUnit.SECONDS), "Media heard the touch")
                assertEquals(3, back["track"]!!.jsonPrimitive.int)
                assertEquals(0.25, back["message"]!!.jsonObject["x"]!!.jsonPrimitive.double)
            }
        } finally {
            native.close()
        }
    }

    /** The source is core's Kotlin channel, the watcher Media. */
    @Test
    fun mediaWatchesKotlin() {
        val native = assertNotNull(Native.start(media))
        try {
            val heard = LinkedBlockingQueue<JsonObject>()
            native.on("test.heard") { heard.add(it) }
            val session = b64(bytes(16))
            val key = bytes(32)
            LiveChannel.Listener(session, key).use { listener ->
                var source: LiveChannel? = null
                val accepting = thread { source = listener.accept(10_000) }
                val answer = assertNotNull(native.ask("test.connect") {
                    putJsonArray("hosts") { add(JsonPrimitive("127.0.0.1")) }
                    put("port", listener.port)
                    put("session", session)
                    put("key", b64(key))
                })
                accepting.join(10_000)
                assertEquals("source", answer["peer"]!!.jsonObject["role"]!!.jsonPrimitive.content, "Media heard the Kotlin source's hello")
                val channel = assertNotNull(source)
                channel.use {
                    val keyframe = it.receive()
                    assertEquals(LiveChannel.Companion.Track.CONTROL, keyframe.track)
                    assertEquals("keyframe", Json.parseToJsonElement(keyframe.payload.decodeToString()).jsonObject["t"]!!.jsonPrimitive.content)
                    val touch = it.receive()
                    assertEquals(LiveChannel.Companion.Track.INPUT, touch.track)
                    assertEquals(0.75, Json.parseToJsonElement(touch.payload.decodeToString()).jsonObject["y"]!!.jsonPrimitive.double)
                    val config = it.receive()
                    assertEquals(LiveChannel.Companion.Flags.CONFIG, config.flags)
                    val picture = it.receive()
                    assertEquals(200_000, picture.payload.size)

                    val sent = ByteArray(1_234_567) { at -> (at * 7).toByte() }
                    it.send(LiveChannel.Companion.Track.VIDEO, LiveChannel.Companion.Flags.KEY, 42, sent)
                    it.sendJson(LiveChannel.Companion.Track.CONTROL, """{"t":"camera.state","zoom":2.0,"torch":false}""")
                    val video = assertNotNull(heard.poll(5, TimeUnit.SECONDS), "Media heard the picture")
                    assertEquals(listOf(1, 1, 42, 1_234_567), listOf("track", "flags", "pts", "size").map { name -> video[name]!!.jsonPrimitive.int })
                    val sum = sent.fold(0) { total, byte -> (total * 31 + (byte.toInt() and 0xFF)) and 0xFFFFFF }
                    assertEquals(sum, video["sum"]!!.jsonPrimitive.int, "byte for byte")
                    val control = assertNotNull(heard.poll(5, TimeUnit.SECONDS), "Media heard the control message")
                    assertEquals("camera.state", control["message"]!!.jsonObject["t"]!!.jsonPrimitive.content)
                }
            }
        } finally {
            native.close()
        }
    }

    /** MacLive has Media watch a real picture (the Mac's own encoder, from a second Media) into small previews. */
    @Test
    fun macLiveWatchesIntoPreviews() {
        val source = assertNotNull(Native.start(media))
        val live = MacLive(media)
        try {
            val session = b64(bytes(16))
            val key = bytes(32)
            val port = assertNotNull(source.ask("test.serve") {
                put("session", session)
                put("key", b64(key))
                put("frames", 90)
                put("real", true)
            })["port"]!!.jsonPrimitive.int
            val pictures = LinkedBlockingQueue<ByteArray>()
            live.preview(session) { pictures.add(it) }
            live.watch(session, Grant(session, listOf("127.0.0.1"), port, b64(key), video = Codec.H264), "phone",
                Request(kind = Kind.SCREEN, audio = null), Output.PREVIEW)
            val first = assertNotNull(pictures.poll(10, TimeUnit.SECONDS), "a preview came")
            val image = assertNotNull(ImageIO.read(first.inputStream()), "a JPEG")
            assertEquals(384 to 640, image.width to image.height, "at most 640 pixels a side, the picture's shape")
            val more = (1..3).mapNotNull { pictures.poll(2, TimeUnit.SECONDS) }
            assertEquals(3, more.size, "about 15 a second")
            live.end(session, null)
        } finally {
            source.close()
        }
    }

    /**
     * However a session ends, its mirror window leaves the screen within 3 s: the source says
     * ended, the source's connection just closes, the app ends it (a STOP from the phone), the
     * person presses Stop. The window server is asked, not only AppKit: on the first real phone
     * session a closing animation stalled and left the window on the screen after AppKit had let
     * it go. The windows are see-through here, so a test run doesn't take over the screen.
     */
    @Test
    fun aSessionsWindowGoesWhenItEnds() {
        for (how in listOf("said", "closed", "app", "stop")) {
            val source = assertNotNull(Native.start(media))
            val watcher = assertNotNull(Native.start(media))
            try {
                val ended = LinkedBlockingQueue<JsonObject>()
                watcher.on("ended") { ended.add(it) }
                val session = b64(bytes(16))
                val key = bytes(32)
                val port = assertNotNull(source.ask("test.serve") {
                    put("session", session)
                    put("key", b64(key))
                    put("real", true)
                    put("width", 1080)
                    put("height", 2400)
                    put("frames", if (how == "said" || how == "closed") 30 else 900)
                    if (how == "said" || how == "closed") put("end", how)
                })["port"]!!.jsonPrimitive.int
                assertNotNull(watcher.ask("watch") {
                    put("session", session)
                    putJsonArray("hosts") { add(JsonPrimitive("127.0.0.1")) }
                    put("port", port)
                    put("key", b64(key))
                    put("kind", "screen")
                    put("output", "window")
                    put("video", "h264")
                    put("control", true)
                    put("title", "Test phone")
                    put("hidden", true)
                })
                fun shown() = assertNotNull(watcher.ask("test.windows"))
                val until = System.currentTimeMillis() + 5_000
                while ((shown()["server"] as? kotlinx.serialization.json.JsonArray).isNullOrEmpty() && System.currentTimeMillis() < until) Thread.sleep(100)
                assertTrue(!(shown()["server"] as? kotlinx.serialization.json.JsonArray).isNullOrEmpty(), "$how: the window is on the screen")
                when (how) {
                    "app" -> watcher.ask("end") { put("session", session) }
                    "stop" -> watcher.ask("test.stop")
                    else -> assertNotNull(ended.poll(10, TimeUnit.SECONDS), "$how: the session ended")
                }
                val since = System.currentTimeMillis()
                var now = shown()
                while (System.currentTimeMillis() - since < 3_000 &&
                    (now["mirrors"]!!.jsonPrimitive.int > 0 || !(now["server"] as? kotlinx.serialization.json.JsonArray).isNullOrEmpty())) {
                    Thread.sleep(100)
                    now = shown()
                }
                assertEquals(0, now["mirrors"]!!.jsonPrimitive.int, "$how: AppKit let the window go")
                assertTrue((now["server"] as? kotlinx.serialization.json.JsonArray).isNullOrEmpty(), "$how: the window server shows it no more: $now")
            } finally {
                watcher.close()
                source.close()
            }
        }
    }

    @Test
    fun theOfferSaysWhatThisMacCanDo() {
        assertEquals(Offer(), MacLive(null).offer(), "without Media, nothing")
        val offer = MacLive(media) { "Test Mac" }.offer()
        assertEquals(setOf(Kind.COMPUTER), offer.sends)
        assertEquals(setOf(Kind.SCREEN, Kind.APP, Kind.CAMERA), offer.shows)
        // A test's process hasn't connected to the window server, so it may see no displays; the app has.
        assertTrue(offer.displays.all { it.width > 0 && it.height > 0 }, "this Mac's displays: ${offer.displays}")
        val asked = MacLive(media)
        asked.open("about:nothing", null, "test") // starts Media (which opens nothing that isn't a web link), and Media names the displays
        assertTrue(asked.offer().displays.isNotEmpty(), "with Media running, its displays: ${asked.offer().displays}")
        assertEquals(AppKit.accessibility(), offer.control)
        if (!AppKit.screenRecording()) assertTrue("Screen Recording is off on Test Mac" in offer.needs[Kind.COMPUTER].orEmpty())
    }
}
