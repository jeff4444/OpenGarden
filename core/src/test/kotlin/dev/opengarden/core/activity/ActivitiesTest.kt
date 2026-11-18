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

package dev.opengarden.core.activity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivitiesTest {
    private var now = 1_000_000L
    private val activities = Activities { now }
    private val heard = ArrayList<Pair<String, Activity?>>()

    init {
        activities.listen { key, activity -> heard += key to activity }
    }

    @Test
    fun `opening the same thing again soon says nothing new, and one device's looks are one notice`() {
        activities.looked("mac", "Jeff's MacBook Pro", "your photos")
        activities.looked("mac", "Jeff's MacBook Pro", "your photos")
        assertEquals(1, heard.size)
        assertEquals("Opened your photos", heard.last().second!!.text)
        assertTrue(heard.last().second!!.quiet)
        now += 60_000
        activities.looked("mac", "Jeff's MacBook Pro", "your messages")
        assertEquals(1, activities.current.size)
        assertEquals("Opened your photos and your messages", activities.current.single().text)
        now += Activities.LOOK_AGAIN_MS + 1
        activities.looked("mac", "Jeff's MacBook Pro", "your photos")
        assertEquals("Opened your photos", activities.current.single().text)
    }

    @Test
    fun `files arriving together are one notice, counted, with where each went`() {
        activities.sentFile("phone", "Pixel 6a", "a.jpg", "/Downloads/a.jpg")
        assertEquals("Pixel 6a sent you a file", activities.current.single().title)
        assertEquals("a.jpg", activities.current.single().text)
        now += 2_000
        activities.sentFile("phone", "Pixel 6a", "b.pdf", "/Downloads/b.pdf")
        activities.sentFile("phone", "Pixel 6a", "c.txt", "/Downloads/c.txt")
        val shown = activities.current.single()
        assertEquals("Pixel 6a sent you 3 files", shown.title)
        assertEquals("a.jpg and 2 more", shown.text)
        assertEquals(listOf("/Downloads/a.jpg", "/Downloads/b.pdf", "/Downloads/c.txt"), shown.placed)
        now += Activities.GATHER_MS + 1
        activities.sentFile("phone", "Pixel 6a", "d.mov", "/Downloads/d.mov")
        assertEquals("Pixel 6a sent you a file", activities.current.single().title)
    }

    @Test
    fun `files being taken last while they go, and Stop ends what was started`() {
        var stopped = false
        activities.taking("mac", "Jeff's MacBook Pro", 2) { stopped = true }
        val shown = activities.current.single()
        assertTrue(shown.ongoing)
        assertEquals("Jeff's MacBook Pro is copying 2 files from here", shown.title)
        // Clearing an ongoing one does nothing; Stop stops it.
        activities.cleared(shown.key)
        assertEquals(1, activities.current.size)
        activities.stop(shown.key)
        assertTrue(stopped)
        assertTrue(activities.current.isEmpty())
        assertNull(heard.last().second)
        activities.taking("mac", "Jeff's MacBook Pro", 1)
        activities.taking("mac", "Jeff's MacBook Pro", 0)
        assertTrue(activities.current.isEmpty())
    }

    @Test
    fun `when it happened is said in words`() {
        val at = 10_000_000L
        assertEquals("just now", ActivityWords.ago(at, at + 30_000))
        assertEquals("a minute ago", ActivityWords.ago(at, at + 90_000))
        assertEquals("12 minutes ago", ActivityWords.ago(at, at + 12 * 60_000))
        assertEquals("an hour ago", ActivityWords.ago(at, at + 61 * 60_000))
        assertEquals("5 hours ago", ActivityWords.ago(at, at + 5 * 3_600_000))
        assertEquals("yesterday", ActivityWords.ago(at, at + 30 * 3_600_000))
        assertEquals("3 days ago", ActivityWords.ago(at, at + 3 * 86_400_000L))
        // A clock that went back a little isn't "-1 minutes ago".
        assertEquals("Started just now", ActivityWords.started(at, at - 5_000))
    }

    @Test
    fun `a listener that comes late hears what is already shown`() {
        activities.sentText("mac", "Jeff's MacBook Pro", null, imessage = false)
        val late = ArrayList<Activity?>()
        activities.listen { _, activity -> late += activity }
        assertEquals("A message was sent from Jeff's MacBook Pro", late.single()!!.title)
    }

    @Test
    fun `notices nobody clears are forgotten in time, and never the ongoing ones`() {
        activities.taking("mac", "Jeff's MacBook Pro", 1)
        repeat(Activities.KEEP_COUNT + 5) {
            now += 1_000
            activities.sentText("mac", "Jeff's MacBook Pro", null, imessage = false)
        }
        assertEquals(Activities.KEEP_COUNT, activities.current.count { !it.ongoing })
        assertTrue(activities.current.any { it.ongoing })
        now += Activities.KEEP_MS + 1
        activities.sentText("mac", "Jeff's MacBook Pro", null, imessage = false)
        assertEquals(1, activities.current.count { !it.ongoing })
        assertTrue(activities.current.any { it.ongoing })
    }

    @Test
    fun `a device that joined is told of with Remove, kept until cleared, and gone once it is out`() {
        var removed = 0
        activities.joined("6a", "Jeff's Pixel 6a", "Jeff's MacBook Pro", dev.opengarden.core.AdmissionProof.INVITE) { removed++ }
        val shown = activities.current.single()
        assertEquals("Jeff's Pixel 6a joined your garden", shown.title)
        assertEquals("Added by Jeff's MacBook Pro", shown.text)
        assertEquals(ActivityWords.REMOVE, shown.stopLabel)
        assertTrue(shown.stoppable && !shown.ongoing)
        // Remove, while it is fresh, takes the device out.
        activities.stop("joined:6a")
        assertEquals(1, removed)
        assertTrue(activities.current.none { it.key == "joined:6a" })
        // Still there long after, unlike a notice that is over (its Remove no longer does anything then).
        activities.joined("tab", "Pixel Tablet", "Jeff's MacBook Pro", dev.opengarden.core.AdmissionProof.INVITE) { removed++ }
        now += Activities.KEEP_MS * 2
        activities.looked("mac", "Jeff's MacBook Pro", "your photos")
        assertTrue(activities.current.any { it.key == "joined:tab" })
        // Out some other way: the notice goes.
        activities.joined("pc", "Desktop", null, dev.opengarden.core.AdmissionProof.MERGE) {}
        assertEquals("Brought in from another garden", activities.current.first { it.key == "joined:pc" }.text)
        activities.left("pc")
        assertTrue(activities.current.none { it.key == "joined:pc" })
        // Turned away.
        activities.turnedAway("x", "Sneaky phone", dev.opengarden.core.Removal.UNPROVEN)
        assertEquals("Sneaky phone was taken out of your garden", activities.current.first { it.key == "turned:x" }.title)
    }

    @Test
    fun `a join notice's Remove takes the device out only while it is fresh`() {
        var removed = 0
        activities.joined("6a", "Jeff's Pixel 6a", "Jeff's MacBook Pro", dev.opengarden.core.AdmissionProof.INVITE) { removed++ }
        val shown = activities.current.single { it.key == "joined:6a" }
        assertTrue(Activities.stoppable(shown, now))
        now += Activities.REMOVE_FOR_MS + 1
        assertTrue(!Activities.stoppable(shown, now))
        // A stray press on the notice still shown: it goes, and the phone stays in the garden.
        activities.stop("joined:6a")
        assertEquals(0, removed)
        assertTrue(activities.current.none { it.key == "joined:6a" })
        // A fresh one is removed by it.
        activities.joined("pc", "Desktop", "Jeff's MacBook Pro", dev.opengarden.core.AdmissionProof.INVITE) { removed++ }
        activities.stop("joined:pc")
        assertEquals(1, removed)
    }
}
