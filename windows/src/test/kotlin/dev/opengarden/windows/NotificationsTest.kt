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

/** What the PC shows while other devices do something with it. */
class NotificationsTest {
    @Test
    fun theBusyMarkHasADotWithAClearRingRoundIt() {
        val side = 64
        val busy = WindowsHost.busyIcon(side)
        // The dot, in the bottom right corner: red, as something is going on.
        assertEquals(0xFFB3261E.toInt(), busy.getRGB(50, 50))
        // Between it and the mark, nothing: it stands apart however small the icon is drawn.
        assertEquals(0, busy.getRGB(34, 50) ushr 24)
        // The rest is the mark as ever.
        assertEquals(WindowsHost.icon(side).getRGB(20, 20), busy.getRGB(20, 20))
    }
}
