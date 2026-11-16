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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CameraWindowsTest {
    /** As `cmd companiondevice list 0` says it on a Pixel 6a, Android 17 (shortened). */
    private val listed = """
        Max ID: 6
        Association{mId=5, mUserId=0, mPackageName='com.android.shell', mDeviceMacAddress=02:00:00:00:0a:6a, mDisplayName='x', mDeviceProfile='android.app.role.COMPANION_DEVICE_APP_STREAMING', mSelfManaged=true}
        Association{mId=6, mUserId=0, mPackageName='com.android.shell', mDeviceMacAddress=02:00:00:0c:a3:01, mDisplayName='x', mDeviceProfile='android.app.role.COMPANION_DEVICE_APP_STREAMING', mSelfManaged=true}
        Association{mId=7, mUserId=0, mPackageName='com.example.watch', mDeviceMacAddress=02:00:00:0c:a3:01, mSelfManaged=false}
    """.trimIndent()

    @Test
    fun theWindowsAssociationIsTheShellsWithItsOwnAddress() {
        assertEquals(6, CameraWindows.parseAssociation(listed), "not another shell association, not another app's with the same address")
        assertNull(CameraWindows.parseAssociation("Max ID: 6\n"))
        assertNull(CameraWindows.parseAssociation(listed.lines().filter { "mId=6" !in it }.joinToString("\n")))
    }
}
