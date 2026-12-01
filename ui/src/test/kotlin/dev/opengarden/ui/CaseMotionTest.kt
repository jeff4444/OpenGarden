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

package dev.opengarden.ui

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CaseMotionTest {
    private fun CasePose.values() = listOf(caseIn, caseAlpha, budsIn, budsAlpha, float, glow)

    /** The largest difference between two poses in any one of their numbers. */
    private fun gap(a: CasePose, b: CasePose) = a.values().zip(b.values()).maxOf { (x, y) -> abs(x - y) }

    @Test
    fun startsWithNothingShowing() {
        val first = CaseMotion.pose(0L)
        assertEquals(0f, first.caseAlpha)
        assertEquals(0f, first.budsAlpha)
        assertEquals(0f, first.glow)
    }

    @Test
    fun theStillIsWhereTheEntranceComesToRestAndTheLoopStarts() {
        assertTrue(gap(CaseMotion.REST, CaseMotion.pose(CaseMotion.LOOP_FROM_MS - 1)) < 1e-3f)
        assertTrue(gap(CaseMotion.REST, CaseMotion.pose(CaseMotion.LOOP_FROM_MS)) < 1e-6f)
    }

    @Test
    fun theLoopHasNoSeam() {
        val from = CaseMotion.LOOP_FROM_MS
        for (step in 0L until CaseMotion.PERIOD_MS step 37L) {
            val once = CaseMotion.pose(from + step)
            for (round in 1..5) {
                assertTrue(gap(once, CaseMotion.pose(from + step + round * CaseMotion.PERIOD_MS)) < 1e-4f, "at $step ms into round $round")
            }
        }
        // The last frame of a breath and the first of the next are as close as any two frames.
        val end = CaseMotion.pose(from + CaseMotion.PERIOD_MS - 16)
        val next = CaseMotion.pose(from + CaseMotion.PERIOD_MS)
        assertTrue(gap(end, next) < 0.01f)
    }

    @Test
    fun nothingJumpsFromOneFrameToTheNext() {
        // At 60 frames a second, through the entrance and two loops: the springs are the fastest
        // part, and still move less than a sixth of their way in one frame.
        var before = CaseMotion.pose(0L)
        for (ms in 16L..(CaseMotion.LOOP_FROM_MS + 2 * CaseMotion.PERIOD_MS) step 16L) {
            val now = CaseMotion.pose(ms)
            assertTrue(gap(before, now) < 0.17f, "at $ms ms")
            before = now
        }
    }

    @Test
    fun theBudsComeOutAfterTheCase() {
        val early = CaseMotion.pose(CaseMotion.BUDS_FROM_MS)
        assertTrue(early.caseIn > 0.9f)
        assertEquals(0f, early.budsIn)
    }
}
