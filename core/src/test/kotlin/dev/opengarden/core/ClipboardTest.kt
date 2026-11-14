package dev.opengarden.core

import dev.opengarden.core.Clipboard.Stamp
import dev.opengarden.core.Clipboard.Turn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ClipboardTest {
    @Test
    fun theNewerCopyIsSentIfItsOwnerStillHasIt() {
        val older = Stamp(id = 1, time = 100)
        val newer = Stamp(id = 2, time = 200)
        assertEquals(Turn.MINE, Clipboard.whoSends(newer, true, older, true))
        assertEquals(Turn.THEIRS, Clipboard.whoSends(older, true, newer, true))
        // Newer, but only a stamp from start-up with nothing behind it: nobody sends.
        assertEquals(Turn.NEITHER, Clipboard.whoSends(newer, false, older, true))
        assertEquals(Turn.NEITHER, Clipboard.whoSends(older, true, newer, false))
    }

    @Test
    fun theSameCopyOnBothSidesIsNotSentAgain() {
        val same = Stamp(id = 7, time = 100)
        assertEquals(Turn.NEITHER, Clipboard.whoSends(same, true, same.copy(), true))
    }

    @Test
    fun copiesAtTheSameInstantPickTheSameWinnerOnBothDevices() {
        val a = Stamp(id = 5, time = 100)
        val b = Stamp(id = 9, time = 100)
        assertEquals(Turn.THEIRS, Clipboard.whoSends(a, true, b, true))
        assertEquals(Turn.MINE, Clipboard.whoSends(b, true, a, true))
    }

    @Test
    fun aDeviceWithASlowClockStillStampsLaterThanWhatItSaw() {
        val clock = Clipboard.Clock()
        clock.saw(time = 5_000_000_000_000)
        val mine = clock.next(wallClock = 1_000)
        assertTrue(mine.time > 5_000_000_000_000)
        val again = clock.next(wallClock = 1_000)
        assertTrue(again.time > mine.time)
        assertNotEquals(mine.id, again.id)
    }
}
