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

package dev.opengarden.helper.daemon

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UprightTest {
    /** A camera as the Pixel 6a has them: its sensor's orientation, and whether it faces the person. */
    private data class Camera(val name: String, val sensor: Int, val front: Boolean)

    private val back = Camera("back", 90, false)
    private val front = Camera("front", 270, true)

    /** The 6a's SurfaceTexture sizes and their top rates (CameraTest orient), the back camera's. */
    private val backSizes = sizes(
        "4032x3024@30 4000x3000@30 4032x2268@60 3840x2160@60 4000x2000@30 3264x2448@30 3264x1836@60 2560x1920@30 " +
            "2688x1512@60 1920x1920@30 2560x1280@30 2048x1536@30 1920x1440@30 1920x1080@60 1600x1200@30 1920x960@30 " +
            "1792x1008@60 1440x1080@30 1344x1008@30 1280x960@30 1080x1080@30 1280x720@60 1024x768@30 1024x576@60 " +
            "800x600@30 720x480@30 640x480@30 640x360@60 352x288@30 320x240@30 176x144@30",
    )
    private val frontSizes = sizes(
        "3264x2448@30 3264x1836@30 2560x1920@30 2688x1512@30 1920x1920@30 2560x1280@30 2048x1536@30 1920x1440@30 " +
            "1920x1080@30 1600x1200@30 1920x960@30 1792x1008@30 1440x1080@30 1344x1008@30 1280x960@30 1080x1080@30 " +
            "1280x720@30 1024x768@30 1024x576@30 800x600@30 720x480@30 640x480@30 640x360@30 352x288@30 320x240@30 " +
            "176x144@30 3280x2464@30",
    )

    private fun sizes(listed: String) = listed.split(" ").map { s ->
        val (size, fps) = s.split("@")
        val (w, h) = size.split("x")
        intArrayOf(w.toInt(), h.toInt(), fps.toInt())
    }.toTypedArray()

    private fun stream(c: Camera, turn: Int, w: Int, h: Int): IntArray {
        val total = Upright.total(c.sensor, c.front, turn)
        val i = Upright.choose(if (c.front) frontSizes else backSizes, w, h, 30, total % 180 != 0)
        return (if (c.front) frontSizes else backSizes)[i]
    }

    @Test
    fun theTurnAddsForTheBackCameraAndTakesAwayForTheFront() {
        assertEquals(listOf(90, 180, 270, 0), listOf(0, 90, 180, 270).map { Upright.total(90, false, it) })
        assertEquals(listOf(270, 180, 90, 0), listOf(0, 90, 180, 270).map { Upright.total(270, true, it) })
    }

    @Test
    fun theStreamSuitsTheWayThePhoneIsHeld() {
        for (turn in listOf(0, 90, 180, 270)) {
            val sideways = turn % 180 != 0
            // Back, 1280x720: on its side the stream's long side runs across, so 1280x720 itself
            // (60 fps in good light); upright, 1280 across needs a 4:3 stream's long side.
            assertEquals(if (sideways) listOf(1280, 720) else listOf(1920, 1440), stream(back, turn, 1280, 720).take(2), "back 1280x720 at $turn")
            // 1920x1080: on its side 1920x1080; upright 1920 across needs a short side of 1920: the
            // square 1920x1920, the smallest (not 3840x2160, though that streams at 60).
            assertEquals(if (sideways) listOf(1920, 1080) else listOf(1920, 1920), stream(back, turn, 1920, 1080).take(2), "back 1920x1080 at $turn")
            assertEquals(if (sideways) listOf(1280, 720) else listOf(1920, 1440), stream(front, turn, 1280, 720).take(2), "front 1280x720 at $turn")
            assertEquals(if (sideways) listOf(1920, 1080) else listOf(1920, 1920), stream(front, turn, 1920, 1080).take(2), "front 1920x1080 at $turn")
        }
        // The smallest with enough pixels, not a bigger one that streams at 60 (the 6a's camera
        // gave 48.6 a second of 60 at 2688x1512): upright, 1024 across from the square 1080x1080.
        assertEquals(listOf(1080, 1080), backSizes[Upright.choose(backSizes, 1024, 576, 30, true)].take(2))
        assertEquals(listOf(1024, 576), backSizes[Upright.choose(backSizes, 1024, 576, 30, false)].take(2))
    }

    /**
     * Where an output point (texture coordinates, y up) comes from in the stream (fractions, top
     * left 0,0), through CameraFrames' matrix and then SurfaceTexture's, which takes the picture
     * the camera marks upright for the phone held naturally (the sensor's picture turned its
     * orientation clockwise; a front camera's mirrored, as a preview is) to the stream.
     */
    private fun throughGl(m: FloatArray, x: Float, yUp: Float, c: Camera): FloatArray {
        val qx = m[0] * x + m[4] * yUp + m[12]
        val qy = m[1] * x + m[5] * yUp + m[13]
        var u = qx
        val v = 1 - qy
        if (c.front) u = 1 - u
        return Upright.streamPoint(u, v, 1.0, 1.0, c.sensor)
    }

    @Test
    fun theOutputIsTheSizeAskedFromAnUprightCropOfTheStream() {
        for (c in listOf(back, front)) for (turn in listOf(0, 90, 180, 270)) for ((w, h) in listOf(1280 to 720, 1920 to 1080)) {
            val what = "${c.name} held at $turn, ${w}x$h"
            val s = stream(c, turn, w, h)
            val total = Upright.total(c.sensor, c.front, turn)
            val r = Upright.rect(s[0], s[1], total, w, h)
            // Inside the stream, about its middle.
            assertTrue(r[0] >= -1e-6 && r[1] >= -1e-6 && r[0] + r[2] <= s[0] + 1e-6 && r[1] + r[3] <= s[1] + 1e-6, "$what: $r inside ${s[0]}x${s[1]}")
            assertEquals(s[0] / 2.0, r[0] + r[2] / 2, 1e-6, what)
            assertEquals(s[1] / 2.0, r[1] + r[3] / 2, 1e-6, what)
            // Upright, the kept part has the output's shape (no squashing), and fills the stream one way (no borders).
            val across = if (total % 180 != 0) r[3] else r[2]
            val down = if (total % 180 != 0) r[2] else r[3]
            assertEquals(w.toDouble() / h, across / down, 1e-9, "$what: shape")
            assertTrue(abs(r[2] - s[0]) < 1e-6 || abs(r[3] - s[1]) < 1e-6, "$what: fills the stream one way")

            // CameraFrames' matrix, for an output of exactly w x h: its corners come from the kept
            // part's corners, and every point from where focusing (Plan.streamPoint) says.
            val m = FloatArray(16)
            Upright.glCrop(m, c.sensor % 180 != 0, c.front, turn, s[0], s[1], w, h)
            val k = Upright.keep(s[0], s[1], total, w, h)
            val corners = mutableSetOf<Pair<Long, Long>>()
            for ((x, yUp) in listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.25f to 0.75f, 0.5f to 0.5f)) {
                val gl = throughGl(m, x, yUp, c)
                val focus = Upright.streamPoint(x, 1 - yUp, k[0], k[1], total)
                assertEquals(focus[0].toDouble(), gl[0].toDouble(), 1e-5, "$what: ($x, $yUp) across")
                assertEquals(focus[1].toDouble(), gl[1].toDouble(), 1e-5, "$what: ($x, $yUp) down")
                if ((x == 0f || x == 1f) && (yUp == 0f || yUp == 1f)) corners += Math.round(gl[0] * s[0].toDouble()) to Math.round(gl[1] * s[1].toDouble())
            }
            val expected = setOf(
                Math.round(r[0]) to Math.round(r[1]), Math.round(r[0] + r[2]) to Math.round(r[1]),
                Math.round(r[0]) to Math.round(r[1] + r[3]), Math.round(r[0] + r[2]) to Math.round(r[1] + r[3]),
            )
            assertEquals(expected, corners, "$what: the output's corners are the kept part's")
        }
    }

    @Test
    fun uprightMeansTheSceneTopIsTheOutputTop() {
        // The back camera (sensor at 90, JPEG_ORIENTATION = 90 + turn): its picture turns 90
        // clockwise to stand with the phone upright, so the scene's top is at its left edge; at
        // its bottom with the phone's left edge up (90), its right upside down, and its own top
        // with the phone's right edge up (270), the sensor's own landscape.
        val sceneTopInSensor = mapOf(0 to (0f to 0.5f), 90 to (0.5f to 1f), 180 to (1f to 0.5f), 270 to (0.5f to 0f))
        for ((turn, top) in sceneTopInSensor) {
            val m = FloatArray(16)
            Upright.glCrop(m, true, false, turn, 1920, 1440, 1280, 720)
            val p = throughGl(m, 0.5f, 1f, back)
            // The output's top middle comes from toward that edge of the sensor's picture.
            val dx = p[0] - 0.5f
            val dy = p[1] - 0.5f
            val tx = top.first - 0.5f
            val ty = top.second - 0.5f
            assertTrue(dx * tx + dy * ty > 0.1, "held at $turn: the top comes from ($dx, $dy), not toward ($tx, $ty)")
        }
    }
}
