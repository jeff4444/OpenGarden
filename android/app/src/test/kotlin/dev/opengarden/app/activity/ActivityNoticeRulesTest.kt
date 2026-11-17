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

package dev.opengarden.app.activity

import dev.opengarden.app.activity.ActivityNoticeRules.Tap
import dev.opengarden.core.activity.Activities
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.Doing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivityNoticeRulesTest {

    private val downloads = "/storage/emulated/0/Download"
    private var now = 1_000_000L
    private val hub = Activities { now }

    /** The one [device] is doing now: the hub's current, sorted by time, may tie. */
    private fun of(doing: Doing, device: String = "mac"): Activity = hub.current.first { it.doing == doing && it.device == device }

    // ---- What is shown, and how loudly

    @Test
    fun theLiveOnesAreLeftToTheLiveNotificationEverythingElseIsShown() {
        for (doing in Doing.entries) {
            val activity = Activity("k", "mac", "Mac", doing, "title")
            assertEquals(doing !in setOf(Doing.SCREEN, Doing.SOUND, Doing.CAMERA, Doing.CONTROL), ActivityNoticeRules.shown(activity), doing.name)
        }
    }

    @Test
    fun filesSentAndTextsSoundLooksAnswersAndCopyingAreQuiet() {
        hub.sentFile("mac", "Mac", "a.pdf", "$downloads/a.pdf")
        assertFalse(ActivityNoticeRules.quiet(of(Doing.SENT_FILES)), "files sent")
        hub.sentText("mac", "Mac", null, imessage = false)
        assertFalse(ActivityNoticeRules.quiet(of(Doing.SENT_TEXT)), "a text sent")
        hub.looked("mac", "Mac", "your photos")
        assertTrue(ActivityNoticeRules.quiet(of(Doing.LOOKED)), "looked")
        hub.answered("mac", "Mac", null, replied = true)
        assertTrue(ActivityNoticeRules.quiet(of(Doing.ANSWERED_NOTIFICATION)), "answered")
        hub.taking("mac", "Mac", 2)
        assertTrue(ActivityNoticeRules.quiet(of(Doing.TAKING_FILES)), "copying off here, ongoing")
    }

    @Test
    fun filesGatheredIntoTheNoticeDontSoundAgainFilesSentLaterDo() {
        hub.sentFile("mac", "Mac", "a.pdf", "$downloads/a.pdf")
        val first = of(Doing.SENT_FILES)
        assertTrue(ActivityNoticeRules.alertsAgain(null, first), "a new notice sounds")
        now += 2_000
        hub.sentFile("mac", "Mac", "b.pdf", "$downloads/b.pdf")
        val gathered = of(Doing.SENT_FILES)
        assertEquals(2, gathered.placed.size)
        assertFalse(ActivityNoticeRules.alertsAgain(first, gathered), "gathered into the one out")
        now += Activities.GATHER_MS + 1
        hub.sentFile("mac", "Mac", "c.pdf", "$downloads/c.pdf")
        val later = of(Doing.SENT_FILES)
        assertEquals(1, later.placed.size)
        assertTrue(ActivityNoticeRules.alertsAgain(gathered, later), "sent later: a new notice under the same key")
    }

    @Test
    fun otherUpdatesDontSoundAgain() {
        hub.taking("mac", "Mac", 1)
        val one = of(Doing.TAKING_FILES)
        hub.taking("mac", "Mac", 2)
        assertFalse(ActivityNoticeRules.alertsAgain(one, of(Doing.TAKING_FILES)))
    }

    // ---- What tapping opens

    @Test
    fun oneFileOpensItself() {
        hub.sentFile("mac", "Mac", "a.pdf", "$downloads/a.pdf")
        assertEquals(Tap.File("$downloads/a.pdf"), ActivityNoticeRules.tap(of(Doing.SENT_FILES), downloads))
    }

    @Test
    fun severalFilesOpenDownloadsOrTheOneFolderTheyWentTo() {
        hub.sentFile("mac", "Mac", "a.pdf", "$downloads/a.pdf")
        hub.sentFile("mac", "Mac", "b.pdf", "$downloads/b.pdf")
        assertEquals(Tap.Downloads, ActivityNoticeRules.tap(of(Doing.SENT_FILES), downloads))
        assertEquals(Tap.Downloads, ActivityNoticeRules.tap(of(Doing.SENT_FILES), "$downloads/"), "a slash at the end is the same folder")

        hub.sentFile("pc", "PC", "1.jpg", "/storage/emulated/0/Pictures/OpenGarden/1.jpg")
        hub.sentFile("pc", "PC", "2.jpg", "/storage/emulated/0/Pictures/OpenGarden/2.jpg")
        assertEquals(Tap.Folder("/storage/emulated/0/Pictures/OpenGarden"), ActivityNoticeRules.tap(of(Doing.SENT_FILES, "pc"), downloads))

        hub.sentFile("pc", "PC", "c.pdf", "$downloads/c.pdf")
        assertEquals(Tap.Downloads, ActivityNoticeRules.tap(of(Doing.SENT_FILES, "pc"), downloads), "photos in the gallery and a file in Download")
        assertEquals(listOf("1.jpg", "2.jpg", "c.pdf"), ActivityNoticeRules.names(of(Doing.SENT_FILES, "pc")))
    }

    @Test
    fun everythingElseOpensTheApp() {
        hub.sentText("mac", "Mac", null, imessage = true)
        assertEquals(Tap.App, ActivityNoticeRules.tap(of(Doing.SENT_TEXT), downloads))
        hub.looked("mac", "Mac", "your files")
        assertEquals(Tap.App, ActivityNoticeRules.tap(of(Doing.LOOKED), downloads))
        assertEquals(Tap.App, ActivityNoticeRules.tap(Activity("k", "mac", "Mac", Doing.SENT_FILES, "sent"), downloads), "files with nowhere they were put")
    }

    @Test
    fun aFolderIsADocumentOfTheSharedStorage() {
        val storage = "/storage/emulated/0"
        assertEquals("primary:Pictures/OpenGarden", ActivityNoticeRules.documentId("$storage/Pictures/OpenGarden", storage))
        assertEquals("primary:Download/x", ActivityNoticeRules.documentId("$storage/Download/x/", "$storage/"))
        assertEquals("primary:", ActivityNoticeRules.documentId(storage, storage))
        assertNull(ActivityNoticeRules.documentId("/storage/emulated/01/Download", storage), "only inside it")
        assertNull(ActivityNoticeRules.documentId("/data/user/0/dev.opengarden.dev/files", storage))
    }

    // ---- Tapped or swiped away

    @Test
    fun whatWasPostedAWhileAgoAndNoLongerShowsWasDismissed() {
        val a = Activity("a", "mac", "Mac", Doing.SENT_TEXT, "t")
        val posted = mapOf(
            "a" to ActivityNoticeRules.Posted(a, 0),
            "b" to ActivityNoticeRules.Posted(a.copy(key = "b"), 0),
            "c" to ActivityNoticeRules.Posted(a.copy(key = "c"), 9_900),
        )
        assertEquals(listOf("b"), ActivityNoticeRules.dismissed(posted, showing = setOf("a"), now = 10_000, settle = 1_000), "c was only just posted")
    }

    // ---- Changes waiting to be shown

    @Test
    fun onlyTheNewestChangeOfEachKeyIsShownAndAQuickComeAndGoIsNothing() {
        val changes = ActivityChanges()
        val one = Activity("taking:mac", "mac", "Mac", Doing.TAKING_FILES, "1", ongoing = true)
        val two = one.copy(title = "2")
        val text = Activity("text:mac:1", "mac", "Mac", Doing.SENT_TEXT, "t")
        assertTrue(changes.put(one.key, one), "the first asks for a take")
        assertFalse(changes.put(text.key, text))
        assertFalse(changes.put(two.key, two))
        assertEquals(listOf(text.key to text, two.key to two), changes.take())
        assertTrue(changes.take().isEmpty())

        assertTrue(changes.put(one.key, one), "nothing waits after a take")
        changes.put(one.key, null)
        assertEquals(listOf(one.key to null), changes.take(), "came and went: only its end")
    }
}
