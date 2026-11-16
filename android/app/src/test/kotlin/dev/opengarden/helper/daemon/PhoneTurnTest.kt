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

import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhoneTurnTest {
    private val g = 9.81f

    /** The accelerometer, 20 readings a second, as TurnSensor feeds PhoneTurn. */
    private class Phone {
        val turn = PhoneTurn()
        var t = 0L
        val changes = mutableListOf<Pair<Double, Int>>()

        fun hold(seconds: Double, ax: Float, ay: Float, az: Float) {
            val end = t + (seconds * 1e9).toLong()
            while (t < end) {
                if (turn.sample(ax, ay, az, t)) changes += t / 1e9 to turn.turn()
                t += 50_000_000L
            }
        }

        /** Upright in its screen's plane, turned [degrees] clockwise, tipped back [tiltDegrees] from vertical. */
        fun at(seconds: Double, degrees: Double, tiltDegrees: Double = 10.0, g: Float = 9.81f) {
            val r = Math.toRadians(degrees)
            val inPlane = g * cos(Math.toRadians(tiltDegrees))
            hold(seconds, (-inPlane * sin(r)).toFloat(), (inPlane * cos(r)).toFloat(), (g * sin(Math.toRadians(tiltDegrees))).toFloat())
        }
    }

    @Test
    fun eachWayRound() {
        for ((degrees, expected) in listOf(0.0 to 0, 90.0 to 90, 180.0 to 180, 270.0 to 270, 80.0 to 90, 350.0 to 0)) {
            val phone = Phone()
            phone.at(1.0, degrees)
            assertEquals(expected, phone.turn.turn(), "held at $degrees")
            assertTrue(phone.turn.known())
        }
        // The left edge up is 90, the right edge up 270 (OrientationEventListener's way).
        val left = Phone()
        left.hold(1.0, -g, 0f, 0.5f)
        assertEquals(90, left.turn.turn())
        val right = Phone()
        right.hold(1.0, g, 0f, 0.5f)
        assertEquals(270, right.turn.turn())
    }

    @Test
    fun aTurnCountsOnceItHolds() {
        val phone = Phone()
        phone.at(1.0, 0.0)
        phone.at(0.2, 90.0) // turned, and straight back
        phone.at(1.0, 0.0)
        assertEquals(emptyList(), phone.changes.drop(1), "a fifth of a second isn't a turn")
        val from = phone.t / 1e9
        phone.at(2.0, 90.0)
        assertEquals(90, phone.turn.turn())
        val at = phone.changes.last().first
        assertTrue(at - from in 0.29..0.41, "after 0.3 s held: ${at - from}")
    }

    @Test
    fun nearTheDiagonalItDoesntFlicker() {
        val phone = Phone()
        phone.at(1.0, 0.0)
        val first = phone.changes.size
        // Rocking across the diagonal, 40 to 60 degrees: neither within 25 of 90.
        repeat(20) {
            phone.at(0.5, 40.0)
            phone.at(0.5, 60.0)
        }
        assertEquals(0, phone.turn.turn())
        assertEquals(first, phone.changes.size)
        // Past 65: on its side.
        phone.at(1.0, 66.0)
        assertEquals(90, phone.turn.turn())
        // Back to 30 and 40: still on its side; only within 25 of upright does it count.
        repeat(20) {
            phone.at(0.5, 30.0)
            phone.at(0.5, 40.0)
        }
        assertEquals(90, phone.turn.turn())
        phone.at(1.0, 24.0)
        assertEquals(0, phone.turn.turn())
    }

    @Test
    fun flatOrShakenKeepsTheLastWayRound() {
        val phone = Phone()
        phone.at(1.0, 270.0)
        assertEquals(270, phone.turn.turn())
        // Laid flat on the table, screen up, a little tipped toward upright and toward its side.
        phone.hold(10.0, 0.5f, 3.0f, 9.3f)
        phone.hold(10.0, -3.0f, 0.5f, 9.3f)
        assertEquals(270, phone.turn.turn())
        // Shaken: gravity far off, whichever way it points.
        phone.hold(2.0, 0f, 15f, 0f)
        phone.hold(2.0, -4f, 0f, 0f)
        assertEquals(270, phone.turn.turn())
        // Tipped back 60 degrees still counts: the screen is well off level.
        phone.at(1.0, 0.0, tiltDegrees = 60.0)
        assertEquals(0, phone.turn.turn())
    }

    @Test
    fun flatFromTheStartIsUprightUntilItIsntFlat() {
        val phone = Phone()
        phone.hold(3.0, 0.2f, 0.3f, 9.8f)
        assertFalse(phone.turn.known())
        assertEquals(0, phone.turn.turn())
        // The first clear reading counts at once: there is no last way round to keep.
        phone.at(0.05, 90.0)
        assertTrue(phone.turn.known())
        assertEquals(90, phone.turn.turn())
    }
}
