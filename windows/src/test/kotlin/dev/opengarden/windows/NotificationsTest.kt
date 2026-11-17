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

package dev.opengarden.windows

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The opengarden: links a notification's buttons open, as Windows hands them to OpenGarden.exe. */
class NotificationsTest {
    @Test
    fun linksSayWhatAndWhich() {
        assertEquals(WindowsLinks.Link("open", ""), WindowsLinks.parse("opengarden://open/"))
        assertEquals(WindowsLinks.Link("open", ""), WindowsLinks.parse("OpenGarden://Open"))
        // The native layer %-encodes the key's UTF-8, colons and all.
        assertEquals(WindowsLinks.Link("stop", "taking:f13f273b"), WindowsLinks.parse("opengarden://stop/taking%3Af13f273b"))
        assertEquals(WindowsLinks.Link("clear", "sent:Jeff’s 6a+1"), WindowsLinks.parse("opengarden://clear/sent%3AJeff%E2%80%99s%206a%2B1"))
    }

    @Test
    fun otherLinksAreNotOurs() {
        assertNull(WindowsLinks.parse("opengarden://stop/"))
        assertNull(WindowsLinks.parse("opengarden://delete/x"))
        assertNull(WindowsLinks.parse("https://example.com"))
        assertNull(WindowsLinks.parse("--hidden"))
    }

    @Test
    fun theLinkIsFoundAmongWhatTheAppWasStartedWith() {
        assertEquals("stop", WindowsLinks.asked(listOf("--hidden", "opengarden://stop/a%3Ab"))?.action)
        assertNull(WindowsLinks.asked(listOf("--send-to", "f13f273b", "C:\\file.txt")))
    }
}
