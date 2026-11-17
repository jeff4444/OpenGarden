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

import dev.opengarden.core.activity.Activities
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.Doing
import dev.opengarden.desktop.ActivityAnswers
import dev.opengarden.desktop.ActivityNotices
import dev.opengarden.desktop.DesktopActivities
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which changes of the feed become notifications on a computer, and the Mac's mark while something goes on. */
class ActivityNoticesTest {
    private var now = 1_000_000L
    private val feed = Activities { now }
    private val posted = ArrayList<Activity>()
    private val again = ArrayList<Boolean>()
    private val removed = ArrayList<String>()
    private val notices = ActivityNotices(post = { activity, replacing -> posted += activity; again += replacing }, remove = { removed += it })

    init {
        feed.listen(notices::changed)
    }

    @Test
    fun `an ongoing one is shown once as it starts, and goes when it ends`() {
        var stopped = false
        val stop = { stopped = true }
        feed.show(Activity("live:1", "pro", "Pixel 10 Pro", Doing.SCREEN, "Pixel 10 Pro is showing this Mac's screen", ongoing = true, stoppable = true), stop)
        // The same session told again, the files' count changing: no new notification.
        feed.show(Activity("live:1", "pro", "Pixel 10 Pro", Doing.SCREEN, "Pixel 10 Pro is showing this Mac's screen", ongoing = true, stoppable = true, at = 5), stop)
        feed.taking("pro", "Pixel 10 Pro", 1)
        feed.taking("pro", "Pixel 10 Pro", 2)
        assertEquals(listOf("live:1", "taking:pro"), posted.map { it.key })
        // Now it is used too, not only shown: that is worth saying.
        feed.show(Activity("live:1", "pro", "Pixel 10 Pro", Doing.CONTROL, "Pixel 10 Pro is showing and using this Mac", ongoing = true, stoppable = true), stop)
        assertEquals(Doing.CONTROL, posted.last().doing)
        feed.stop("live:1")
        assertTrue(stopped)
        feed.taking("pro", "Pixel 10 Pro", 0)
        assertEquals(listOf("live:1", "taking:pro"), removed)
    }

    @Test
    fun `one that is over is shown again when there is more in it, and goes when cleared`() {
        feed.sentFile("six", "Pixel 6a", "a.jpg", "/nowhere/a.jpg")
        now += 1_000
        feed.sentFile("six", "Pixel 6a", "b.jpg", "/nowhere/b.jpg")
        assertEquals(listOf("Pixel 6a sent you a file", "Pixel 6a sent you 2 files"), posted.map { it.title })
        // The second takes the first one's place, without ringing again.
        assertEquals(listOf(false, true), again)
        feed.looked("pro", "Pixel 10 Pro", "your photos")
        feed.looked("pro", "Pixel 10 Pro", "your photos")
        assertEquals(3, posted.size)
        feed.cleared("sent:six")
        assertEquals(listOf("sent:six"), removed)
        // Clearing what was never shown, or twice, takes nothing away again.
        feed.cleared("sent:six")
        assertEquals(1, removed.size)
    }

    @Test
    fun `Show finds only files that are still where they were put`() {
        val folder = createTempDirectory("activity").toFile()
        val here = File(folder, "here.pdf").apply { writeText("x") }
        val sent = Activity("sent:six", "six", "Pixel 6a", Doing.SENT_FILES, "Pixel 6a sent you 3 files", placed = listOf(File(folder, "gone.pdf").path, "photo-asset-id", here.path))
        assertEquals(listOf(here), DesktopActivities.files(sent))
        assertEquals(emptyList(), DesktopActivities.files(sent.copy(doing = Doing.LOOKED)))
        folder.deleteRecursively()
    }

    @Test
    fun `the answers from a notification reach the feed`() {
        var revealed: File? = null
        var opened = 0
        val folder = createTempDirectory("activity").toFile()
        val file = File(folder, "a.jpg").apply { writeText("x") }
        val desktop = DesktopActivities(MacHost, reveal = { revealed = it }, opened = { opened++ })
        desktop.feed.sentFile("six", "Pixel 6a", "a.jpg", file.path)
        val answers: ActivityAnswers = desktop
        answers.show("sent:six")
        assertEquals(file, revealed)
        answers.open("sent:six")
        assertEquals(1, opened)
        answers.cleared("sent:six")
        assertTrue(desktop.feed.current.isEmpty())
        folder.deleteRecursively()
    }

    @Test
    fun `the menu bar mark has a dot at its foot while something goes on`() {
        val plain = MacHost.trayImage(busy = false)
        val busy = MacHost.trayImage(busy = true)
        val middle = busy.width - 15
        // The dot's middle is drawn; the gap that keeps it clear of the ring is clear.
        assertEquals(0xFF, busy.getRGB(middle, middle) ushr 24)
        assertEquals(0, busy.getRGB(middle - 18, middle) ushr 24)
        assertEquals(0, plain.getRGB(middle, middle) ushr 24)
        javax.imageio.ImageIO.write(busy, "png", File("build/tray-busy.png"))
    }

    @Test
    fun `the menu bar mark can't make OpenGarden an old-style notification client`() {
        // NSUserNotificationCenter's default center is none from now on (in this process), and
        // asking again changes nothing. (That the mark then registers nothing shows only in the
        // signed app, in usernoted's log.)
        assertTrue(AppKit.noOldNotifications())
        assertTrue(AppKit.noOldNotifications())
    }

    @Test
    fun `outside its app OpenGarden Notices says notifications can't be posted, and goes on`() {
        // Its program alone, copied out of OpenGarden Notices.app: never run as the real one here,
        // which would ask macOS in its name.
        val built = File(assertNotNull(System.getProperty("opengarden.notices"), "OpenGarden Notices, built for the tests"))
        val folder = createTempDirectory("notices").toFile()
        val program = File(folder, "OpenGarden Notices")
        built.copyTo(program)
        program.setExecutable(true)
        val layer = assertNotNull(Native.start(program), "OpenGarden Notices' program")
        val troubles = CopyOnWriteArrayList<String>()
        layer.on("notice.trouble") { troubles += it["why"]?.jsonPrimitive?.content.orEmpty() }
        try {
            // No answer that it worked, a reason why, and it still answers after.
            assertNull(layer.ask("notice.post", 5) { put("key", "live:1"); put("title", "Test") })
            assertNull(layer.ask("notice.remove", 5) { put("key", "live:1") })
            assertNotNull(layer.ask("hello", 5))
            assertTrue(troubles.single().contains("OpenGarden Notices.app"))
        } finally {
            layer.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun `notifications go to OpenGarden Notices, and what the person does with them comes back`() {
        val folder = createTempDirectory("notices").toFile()
        val told = File(folder, "told")
        val log = File(folder, "notices.log")
        // In OpenGarden Notices' place: writes down what it is told and, once told something, says
        // what the person did and what went wrong.
        val program = File(folder, "notices").apply {
            writeText(
                """
                #!/bin/sh
                read -r line
                printf '%s\n' "${'$'}line" >> '${told.path}'
                printf '%s\n' '{"on":"notice.answered","key":"live:1","action":"stop"}'
                printf '%s\n' '{"on":"notice.answered","key":"sent:six","action":"show"}'
                printf '%s\n' '{"on":"notice.answered","key":"sent:six","action":"open"}'
                printf '%s\n' '{"on":"notice.answered","key":"sent:six","action":"dismissed"}'
                printf '%s\n' '{"on":"notice.trouble","key":"live:1","why":"not allowed: a test"}'
                cat >> '${told.path}'
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val heard = CopyOnWriteArrayList<String>()
        val notices = MacNotices(program, log, provisional = true)
        notices.answers = object : ActivityAnswers {
            override fun stop(key: String) { heard += "stop $key" }
            override fun show(key: String) { heard += "show $key" }
            override fun open(key: String) { heard += "open $key" }
            override fun cleared(key: String) { heard += "cleared $key" }
        }
        try {
            notices.changed("live:1", Activity("live:1", "pro", "Pixel 10 Pro", Doing.SCREEN, "Pixel 10 Pro is showing this Mac’s screen", ongoing = true, stoppable = true))
            notices.changed("live:1", null)
            val until = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < until && (heard.size < 4 || told.readLinesOrEmpty().size < 3 || log.readLinesOrEmpty().isEmpty())) Thread.sleep(50)
            assertEquals(listOf("stop live:1", "show sent:six", "open sent:six", "cleared sent:six"), heard)
            assertTrue(log.readText().contains("not allowed: a test"))
            // Asked quietly first (a test's), then the notification with its Stop, then taken away.
            val lines = told.readLinesOrEmpty().map { Json.parseToJsonElement(it).jsonObject }
            assertEquals(listOf("notice.allow", "notice.post", "notice.remove"), lines.map { it["do"]?.jsonPrimitive?.content })
            assertEquals("true", lines[0]["provisional"]?.jsonPrimitive?.content)
            val post = lines[1]
            assertEquals("live:1", post["key"]?.jsonPrimitive?.content)
            assertEquals("Pixel 10 Pro is showing this Mac’s screen", post["title"]?.jsonPrimitive?.content)
            assertEquals("stop", post["button"]?.jsonPrimitive?.content)
            assertEquals("Stop", post["buttonTitle"]?.jsonPrimitive?.content)
            assertEquals("device:pro", post["thread"]?.jsonPrimitive?.content)
            assertEquals("live:1", lines[2]["key"]?.jsonPrimitive?.content)
        } finally {
            notices.close()
            folder.deleteRecursively()
        }
    }

    private fun File.readLinesOrEmpty(): List<String> = runCatching { readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
}
