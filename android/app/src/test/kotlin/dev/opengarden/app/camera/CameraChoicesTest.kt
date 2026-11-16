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

package dev.opengarden.app.camera

import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.VideoWant
import dev.opengarden.core.pages.Destination
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraChoicesTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun asksForTheCamerasOwnSizeInASixteenByNineBox() {
        val ask = CameraChoices.ask("0", VideoWant(maxSide = 1280, fps = 30))
        assertEquals(Ask("0", 1280, 30), ask)
        assertFalse(ask.exact)
        assertEquals(1280, ask.planWidth)
        assertEquals(720, ask.planHeight)
    }

    @Test
    fun anExactPictureIsAskedForExactly() {
        val ask = CameraChoices.ask("1", VideoWant(maxSide = 1920, fps = 60, exact = Format(1920, 1080, 30)))
        assertTrue(ask.exact)
        assertEquals(1920 to 1080, ask.planWidth to ask.planHeight)
        // The exact format's own rate wins.
        assertEquals(30, ask.fps)
    }

    @Test
    fun outOfRangeWantsAreKeptInRange() {
        val ask = CameraChoices.ask("0", VideoWant(maxSide = 99_999, fps = 500))
        assertEquals(4096, ask.maxSide)
        assertEquals(120, ask.fps)
        assertEquals(160, CameraChoices.ask("0", VideoWant(maxSide = 10)).maxSide)
    }

    @Test
    fun aSwitchChangesOnlyWhatItNames() {
        val ask = Ask("0", 1920, 30)
        assertEquals(Ask("1", 1920, 30), CameraChoices.switched(ask, json("""{"t":"switch","camera":"1"}""")))
        assertEquals(Ask("0", 640, 30), CameraChoices.switched(ask, json("""{"t":"switch","maxSide":640}""")))
        assertEquals(Ask("0", 1920, 15), CameraChoices.switched(ask, json("""{"t":"switch","fps":15}""")))
        assertEquals(ask, CameraChoices.switched(ask, json("""{"t":"switch","camera":null}""")))
        assertEquals(ask, CameraChoices.switched(ask, json("""{"t":"switch","camera":""}""")))
    }

    @Test
    fun aSwitchSetsAndClearsExact() {
        val ask = Ask("0", 1920, 30)
        val exact = CameraChoices.switched(ask, json("""{"t":"switch","exact":{"width":1280,"height":720,"fps":24}}"""))
        assertEquals(Ask("0", 1920, 24, 1280, 720), exact)
        assertEquals(Ask("0", 1920, 24), CameraChoices.switched(exact, json("""{"t":"switch","exact":null}""")))
        // Left out, exact stays.
        assertEquals(Ask("1", 1920, 24, 1280, 720), CameraChoices.switched(exact, json("""{"t":"switch","camera":"1"}""")))
    }

    @Test
    fun h265OnlyWhenPreferredAndEncoded() {
        val both = setOf(Codec.H264, Codec.H265)
        assertEquals(Codec.H265, CameraChoices.codec(listOf(Codec.H265, Codec.H264), both))
        assertEquals(Codec.H264, CameraChoices.codec(listOf(Codec.H264, Codec.H265), both))
        assertEquals(Codec.H264, CameraChoices.codec(listOf(Codec.H265, Codec.H264), setOf(Codec.H264)))
        assertEquals(Codec.H265, CameraChoices.codec(listOf(Codec.AV1, Codec.H265), both))
        assertEquals(Codec.H264, CameraChoices.codec(listOf(Codec.AV1), both))
        assertEquals(Codec.H264, CameraChoices.codec(emptyList(), both))
    }

    @Test
    fun bitrateScalesWithTheAreaUnderTheWatchersLimits() {
        assertEquals(12_000_000, CameraChoices.bitrate(Codec.H264, 1920, 1080, null, null))
        assertEquals(8_000_000, CameraChoices.bitrate(Codec.H265, 1920, 1080, null, null))
        // 1280x720 is 0.44 of 1080p.
        assertEquals((12_000_000 * (1280.0 * 720 / (1920.0 * 1080))).toInt(), CameraChoices.bitrate(Codec.H264, 1280, 720, null, null))
        // Small pictures get no less than 0.3 of it, large ones no more than 1.6.
        assertEquals(3_600_000, CameraChoices.bitrate(Codec.H264, 320, 240, null, null))
        assertEquals(19_200_000, CameraChoices.bitrate(Codec.H264, 4000, 3000, null, null))
        assertEquals(4_000_000, CameraChoices.bitrate(Codec.H264, 1920, 1080, 4_000_000, null))
        assertEquals(2_000_000, CameraChoices.bitrate(Codec.H264, 1920, 1080, 4_000_000, 2_000_000))
        assertEquals(250_000, CameraChoices.bitrate(Codec.H264, 1920, 1080, null, 1000))
    }

    @Test
    fun theFirstBackCameraUnlessOneIsNamed() {
        assertEquals("0", CameraChoices.firstCamera(listOf("1" to "front", "0" to "back", "0:3" to "back")))
        assertEquals("1", CameraChoices.firstCamera(listOf("1" to "front", "5" to "external")))
        assertNull(CameraChoices.firstCamera(emptyList()))
    }

    private val sixA = listOf(4032 to 3024, 4032 to 2268, 3024 to 3024, 2560 to 1920, 1920 to 1440, 1920 to 1080, 1280 to 960, 640 to 480)

    @Test
    fun aPhotoIsTheSensorsShapeAtTheSizeAsked() {
        assertEquals(4032 to 3024, CameraChoices.stillSize(sixA, full = true, longSide = 1920))
        assertEquals(1920 to 1440, CameraChoices.stillSize(sixA, full = false, longSide = 1920))
        assertEquals(1920 to 1440, CameraChoices.stillSize(sixA, full = false, longSide = 1280))
        assertEquals(2560 to 1920, CameraChoices.stillSize(sixA, full = false, longSide = 2560))
        assertNull(CameraChoices.stillSize(emptyList(), full = true, longSide = 1920))
    }

    @Test
    fun settlingFramesAreSmallAndTheSameShape() {
        val yuv = listOf(4032 to 3024, 1920 to 1080, 1280 to 960, 800 to 600, 640 to 480, 640 to 360, 320 to 240, 176 to 144)
        assertEquals(640 to 480, CameraChoices.settleSize(yuv, 4032 to 3024))
        assertEquals(640 to 360, CameraChoices.settleSize(yuv, 1920 to 1080))
        assertNull(CameraChoices.settleSize(emptyList(), 4032 to 3024))
    }

    @Test
    fun photosGoToTheGalleryOnlyWhenAsked() {
        assertEquals(Destination.GALLERY, CameraChoices.destination("gallery"))
        assertEquals(Destination.DOWNLOADS, CameraChoices.destination("downloads"))
        assertEquals(Destination.DOWNLOADS, CameraChoices.destination(null))
    }

    @Test
    fun photoNamesSayWhen() {
        val at = LocalDateTime.of(2026, 11, 16, 14, 5, 33)
        assertEquals("Photo 2026-11-16 at 14.05.33.jpg", CameraChoices.photoName(at))
        assertEquals("Photo 2026-11-16 at 14.05.33 2.jpg", CameraChoices.photoName(at, 2))
    }

    @Test
    fun stateAndTakenMessages() {
        assertEquals("""{"t":"camera.state","zoom":2.35,"torch":false}""", CameraChoices.state(2.3456f, false).toString())
        assertEquals("""{"t":"camera.taken","id":"p1","transfer":"abc"}""", CameraChoices.taken(JsonPrimitive("p1"), "abc", null).toString())
        assertEquals("""{"t":"camera.taken","id":7,"error":"No."}""", CameraChoices.taken(JsonPrimitive(7), null, "No.").toString())
    }

    @Test
    fun wordsNameThePhone() {
        assertTrue("Pixel 6a" in CameraChoices.background("Pixel 6a"))
        assertTrue(CameraChoices.background("Pixel 6a").startsWith("Open OpenGarden on Pixel 6a"))
        assertTrue("Pixel 6a" in CameraChoices.noPermission("Pixel 6a"))
        assertEquals("Pixel 6a is already showing its camera on Jeff’s MacBook Pro.", CameraChoices.busy("Pixel 6a", "Jeff’s MacBook Pro"))
    }

    @Test
    fun fieldsAreReadLeniently() {
        val m = json("""{"a":"x","b":3,"c":2.5,"d":true,"e":null}""")
        assertEquals("x", CameraChoices.string(m["a"]))
        assertNull(CameraChoices.string(m["e"]))
        assertEquals(3, CameraChoices.int(m["b"]))
        assertEquals(2, CameraChoices.int(m["c"]))
        assertEquals(2.5f, CameraChoices.float(m["c"]))
        assertEquals(true, CameraChoices.bool(m["d"]))
        assertNull(CameraChoices.bool(m["missing"]))
    }
}
