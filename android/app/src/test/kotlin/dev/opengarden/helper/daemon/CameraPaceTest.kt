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

import dev.opengarden.helper.daemon.CameraPace.Move
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CameraPaceTest {
    /** The Pixel 6a's back camera: ISO 444 at the top of its analog gain. */
    private val maxAnalog = 444

    /**
     * A camera fed to [pace]: a result every frame at the rate it is at, which follows a switch
     * [pipeline] results later (the requests already on their way), as a real one does.
     */
    private class Camera(val pace: CameraPace, val pipeline: Int = 4) {
        var t = 0L
        var fast = pace.fast()
        private var switchIn = -1
        val moves = mutableListOf<Pair<Double, Move>>()

        fun run(seconds: Double, exposureMs: Double, iso: Int, boost: Int = 100) {
            val end = t + (seconds * 1e9).toLong()
            while (t < end) {
                val m = pace.result(t, (exposureMs * 1e6).toLong(), iso, boost, fast)
                if (m != Move.STAY) {
                    moves += t / 1e9 to m
                    switchIn = pipeline
                }
                if (switchIn > 0 && --switchIn == 0) fast = pace.fast()
                t += if (fast) 16_666_667L else 33_333_333L
            }
        }
    }

    private fun assertNear(expected: Double, actual: Double, what: String) =
        assertTrue(Math.abs(expected - actual) < 0.1, "$what: expected about $expected s, was $actual s")

    @Test
    fun goodLightGoesTo60AfterSettlingAndTwoSeconds() {
        val camera = Camera(CameraPace(maxAnalog))
        camera.run(10.0, exposureMs = 8.0, iso = 120)
        assertEquals(1, camera.moves.size, "once, and it stays: ${camera.moves}")
        assertEquals(Move.UP, camera.moves[0].second)
        assertNear(2.55, camera.moves[0].first, "half a second to settle, then 2 s")
        assertTrue(camera.fast)
    }

    @Test
    fun aDimRoomStaysAt30() {
        // As the 6a measured its room: the frame's whole 33 ms, top analog gain and 8.6x digital boost.
        val dim = Camera(CameraPace(maxAnalog))
        dim.run(60.0, exposureMs = 33.3, iso = 441, boost = 864)
        assertEquals(emptyList(), dim.moves)
        // A short exposure, but no gain to spare: 60 fps would have to darken it soon.
        val noGain = Camera(CameraPace(maxAnalog))
        noGain.run(60.0, exposureMs = 12.0, iso = 420)
        assertEquals(emptyList(), noGain.moves)
        // The ISP's digital boost counts with the gain.
        val boosted = Camera(CameraPace(maxAnalog))
        boosted.run(60.0, exposureMs = 12.0, iso = 300, boost = 200)
        assertEquals(emptyList(), boosted.moves)
        // Between the thresholds: 15.5 ms fits 60 fps, but without the room going up asks for.
        val between = Camera(CameraPace(maxAnalog))
        between.run(60.0, exposureMs = 15.5, iso = 100)
        assertEquals(emptyList(), between.moves)
    }

    @Test
    fun oneDarkerFrameStartsTheWaitAgain() {
        val camera = Camera(CameraPace(maxAnalog))
        camera.run(2.0, exposureMs = 8.0, iso = 120)
        camera.run(0.03, exposureMs = 20.0, iso = 120)
        camera.run(5.0, exposureMs = 8.0, iso = 120)
        assertEquals(1, camera.moves.size)
        assertNear(4.07, camera.moves[0].first, "2 s after the darker frame")
    }

    @Test
    fun backTo30WhenTheFrameFillsOrTheGainTops() {
        for ((exposure, iso) in listOf(16.6 to 200, 10.0 to 440)) {
            val camera = Camera(CameraPace(maxAnalog))
            camera.run(3.0, exposureMs = 8.0, iso = 120)
            val up = camera.moves.single().first
            camera.run(5.0, exposureMs = exposure, iso = iso)
            assertEquals(Move.DOWN, camera.moves.last().second, "at $exposure ms, ISO $iso")
            // The camera at 60 four results later, half a second to settle, then 1 s.
            assertNear(up + 4 * 0.0333 + 0.5 + 1.0, camera.moves.last().first, "back down at $exposure ms, ISO $iso")
            assertTrue(!camera.fast)
        }
        // Inside the frame with gain to spare: it stays at 60.
        val camera = Camera(CameraPace(maxAnalog))
        camera.run(3.0, exposureMs = 8.0, iso = 120)
        camera.run(20.0, exposureMs = 15.5, iso = 380)
        assertEquals(listOf(Move.UP), camera.moves.map { it.second })
    }

    @Test
    fun resultsStillAtTheOldRateDontCount() {
        val pace = CameraPace(maxAnalog)
        var t = 0L
        // Good light: up.
        while (pace.result(t, 8_000_000, 120, 100, false) == Move.STAY) t += 33_333_333
        assertTrue(pace.fast())
        // Results taken before the switch keep coming, dark ones: they say nothing about 60 fps.
        repeat(300) {
            t += 33_333_333
            assertEquals(Move.STAY, pace.result(t, 33_300_000, 441, 864, false))
        }
        assertTrue(pace.fast())
    }

    @Test
    fun goingBackAndForthWaitsLongerEachTime() {
        val camera = Camera(CameraPace(maxAnalog))
        assertEquals(2.0, camera.pace.upHold() / 1e9)
        camera.run(3.0, exposureMs = 8.0, iso = 120) // up at about 2.55 s
        camera.run(3.0, exposureMs = 16.6, iso = 300) // down 1.6 s later: too soon
        assertEquals(4.0, camera.pace.upHold() / 1e9)
        val brightAgain = camera.t / 1e9
        camera.run(6.0, exposureMs = 8.0, iso = 120) // up 4 s after the light came back
        val moves = camera.moves.map { it.second }
        assertEquals(listOf(Move.UP, Move.DOWN, Move.UP), moves)
        assertNear(brightAgain + 4.0, camera.moves[2].first, "up again after 4 s")
        camera.run(3.0, exposureMs = 16.6, iso = 300) // down again, soon: 8 s
        assertEquals(8.0, camera.pace.upHold() / 1e9)
        camera.run(10.0, exposureMs = 8.0, iso = 120)
        camera.run(20.0, exposureMs = 8.0, iso = 120) // up, and it lasts
        camera.run(3.0, exposureMs = 16.6, iso = 300) // down after more than 10 s at 60: the wait is 2 s again
        assertEquals(listOf(Move.UP, Move.DOWN, Move.UP, Move.DOWN, Move.UP, Move.DOWN), camera.moves.map { it.second })
        assertEquals(2.0, camera.pace.upHold() / 1e9)
        // Never longer than about a minute.
        val flapping = Camera(CameraPace(maxAnalog))
        repeat(8) {
            val n = flapping.moves.size
            while (flapping.moves.size == n) flapping.run(0.1, exposureMs = 8.0, iso = 120)
            flapping.run(3.0, exposureMs = 16.6, iso = 300)
        }
        assertEquals(64.0, flapping.pace.upHold() / 1e9)
    }

    @Test
    fun aForcedRateStartsCountingAfresh() {
        val pace = CameraPace(maxAnalog)
        var t = 0L
        repeat(60) {
            pace.result(t, 8_000_000, 120, 100, false)
            t += 33_333_333
        }
        pace.set(true, t)
        assertTrue(pace.fast())
        // At 60 now, the light good: nothing to do, however long.
        repeat(600) {
            assertEquals(Move.STAY, pace.result(t, 8_000_000, 120, 100, true))
            t += 16_666_667
        }
    }
}
