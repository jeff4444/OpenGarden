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

import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Session
import dev.opengarden.ui.FakeDevicePages.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveChoicesTest {
    private val roles = mapOf("mac" to Role.MACBOOK, "pro" to Role.PIXEL_10_PRO, "six" to Role.PIXEL_6A, "pc" to Role.ZEPHYRUS)

    @Test
    fun aMacShowsAPhonesScreenAndItsAppsWhereThePhoneAllows() {
        val live = FakeLive(roles, Role.MACBOOK)
        val screen = assertNotNull(LiveChoices.screen(live, "pro", here = true))
        assertTrue(screen.ready)
        assertEquals(Request.MAIN_DISPLAY, screen.request.display)
        assertTrue(screen.request.control)
        assertEquals(true, screen.request.audio?.divert)
        assertEquals(Request.NEW_DISPLAY, LiveChoices.apps(live, "pro", here = true)?.request?.display)
        assertNull(LiveChoices.apps(FakeLive(roles, Role.MACBOOK, separate = false), "pro", here = true))
        // A computer's screen isn't something a Mac shows.
        assertNull(LiveChoices.screen(live, "pc", here = true))
        assertNull(LiveChoices.computer(live, "pc", here = true))
    }

    @Test
    fun anAwayPhoneWaitsAndOneWithoutItsHelperSaysWhy() {
        assertFalse(LiveChoices.screen(FakeLive(roles, Role.MACBOOK), "six", here = false)!!.ready)
        val waiting = FakeLive(roles, Role.MACBOOK, needing = mapOf(Role.PIXEL_6A to setOf(Kind.SCREEN, Kind.APP)))
        val screen = assertNotNull(LiveChoices.screen(waiting, "six", here = true))
        assertFalse(screen.ready)
        assertTrue(screen.needs!!.startsWith("Pixel 6a"))
        // Apps on this Mac hides rather than waits: Show its screen already says what's needed.
        assertNull(LiveChoices.apps(waiting, "six", here = true))
        assertNull(LiveChoices.withPicture(waiting, "six", here = true))
    }

    @Test
    fun playHereIsSoundOnlyAndWithThePictureIsItsOwnWindow() {
        val live = FakeLive(roles, Role.MACBOOK)
        val sound = assertNotNull(LiveChoices.playHere(live, "pro", here = true))
        assertEquals(Kind.APP, sound.request.kind)
        assertNull(sound.request.video)
        assertEquals(Output.NONE, sound.output)
        val picture = assertNotNull(LiveChoices.withPicture(live, "pro", here = true))
        assertNotNull(picture.request.video)
        assertEquals(Output.WINDOW, picture.output)
    }

    @Test
    fun aPhoneShowsAComputersScreenFromItsFirstDisplay() {
        val live = FakeLive(roles, Role.PIXEL_10_PRO)
        val mac = assertNotNull(LiveChoices.computer(live, "mac", here = true))
        assertEquals("1", mac.request.display)
        assertEquals(false, mac.request.audio?.divert)
        assertNull(LiveChoices.screen(live, "six", here = true), "a phone doesn't show another phone")
        val off = FakeLive(roles, Role.PIXEL_10_PRO, needing = mapOf(Role.MACBOOK to setOf(Kind.COMPUTER)))
        assertEquals("Screen Recording is off on Jeff’s MacBook Pro", LiveChoices.computer(off, "mac", here = true)?.needs)
    }

    @Test
    fun aStartedSessionShowsOnItsButtonAndStopEndsIt() {
        val live = FakeLive(roles, Role.MACBOOK)
        val choice = LiveChoices.screen(live, "pro", here = true)!!
        val id = live.start("pro", choice.request, choice.output).get()
        val running = assertNotNull(LiveChoices.screen(live, "pro", here = true)?.running)
        assertEquals(id, running.id)
        assertNull(LiveChoices.apps(live, "pro", here = true)?.running, "the mirror isn't the separate screen")
        assertEquals("Showing on this Mac", PageWords.session(running, "this Mac"))
        live.stop(id)
        assertNull(LiveChoices.screen(live, "pro", here = true)?.running)
    }

    @Test
    fun theScreenSwitchTakesEveryScreenKindOut() {
        val live = FakeLive(roles, Role.PIXEL_10_PRO)
        assertTrue(live.hasScreenSwitch())
        for (kind in ScreenKinds) live.share(kind, false)
        assertTrue(live.ownOffer().sends.isEmpty())
        assertTrue(live.hasScreenSwitch(), "switched off, it stays to be switched on again")
        assertFalse(live.sharing(Kind.CAMERA), "the Camera switch is the Camera feature's, off at first")
    }

    @Test
    fun sessionWords() {
        fun session(kind: Kind, sending: Boolean, display: String? = null) = Session("s", "d", kind, sending, Request(kind, display = display), 0)
        assertEquals("Playing on this Mac", PageWords.session(session(Kind.APP, false), "this Mac"))
        assertEquals("Its apps on this Mac", PageWords.session(session(Kind.SCREEN, false, Request.NEW_DISPLAY), "this Mac"))
        assertEquals("Showing this Mac’s screen", PageWords.session(session(Kind.COMPUTER, true), "this Mac"))
        assertEquals("Showing on this phone", PageWords.session(session(Kind.COMPUTER, false), "this phone"))
        assertNull(PageWords.session(session(Kind.CAMERA, false), "this Mac"))
        assertEquals("Your phones can show this Mac’s screen", PageWords.screenLine(on = true, self = "this Mac", phone = false))
        assertEquals("Not shared: your other devices can’t show this phone’s screen", PageWords.screenLine(on = false, self = "this phone", phone = true))
    }
}
