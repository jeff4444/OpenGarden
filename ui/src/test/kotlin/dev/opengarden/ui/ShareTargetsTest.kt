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

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.FakeDevicePages.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ShareTargetsTest {
    private val roles = mapOf("mac" to Role.MACBOOK, "pro" to Role.PIXEL_10_PRO, "six" to Role.PIXEL_6A, "pc" to Role.ZEPHYRUS)
    private val now = 1_000_000_000_000L

    private fun state(linked: Set<String>, vararg extra: DeviceRecord) = Member.State(
        inGarden = true,
        selfId = "six",
        devices = listOf(
            DeviceRecord("six", DeviceKind.PHONE, "Pixel 6a"),
            DeviceRecord("pro", DeviceKind.PHONE, "Pixel 10 Pro"),
            DeviceRecord("mac", DeviceKind.MAC, "Jeff’s MacBook Pro"),
            DeviceRecord("pc", DeviceKind.PC, "Jeff’s Zephyrus"),
            DeviceRecord("pods", DeviceKind.EARBUDS, "AirPods Pro"),
        ) + extra,
        linked = linked,
        lastHere = mapOf("pc" to now - 5 * 60_000),
    )

    @Test
    fun theOthersThatTakeFilesHereFirstThenByName() {
        val targets = ShareTargets.of(state(setOf("mac", "pro")), FakeDevicePages(roles), now)
        assertEquals(listOf("mac", "pro", "pc"), targets.map { it.id })
        assertEquals(listOf(true, true, false), targets.map { it.here })
        assertEquals("Away · last here 5 minutes ago", targets.last().line)
        assertEquals("Connected · Wi-Fi", targets.first().line)
    }

    @Test
    fun aDeviceNotHeardFromYetIsLeftOut() {
        // "new" has no catalogue: nothing is known of what it takes.
        val targets = ShareTargets.of(state(setOf("mac"), DeviceRecord("new", DeviceKind.MAC, "New Mac")), FakeDevicePages(roles), now)
        assertEquals(listOf("mac", "pc", "pro"), targets.map { it.id })
    }

    @Test
    fun aPhoneGetsPhotosInItsGalleryAComputerKeepsAllInDownloads() {
        val phone = ShareTarget("pro", "Pixel 10 Pro", DeviceKind.PHONE, PictureOf(DeviceKind.PHONE), here = true, takesFiles = true, line = "")
        val mac = phone.copy(id = "mac", kind = DeviceKind.MAC)
        val names = listOf("beach.HEIC", "notes.pdf", "clip.mp4")
        assertEquals(mapOf(Destination.GALLERY to listOf(0, 2), Destination.DOWNLOADS to listOf(1)), ShareTargets.plan(phone, names).into)
        assertEquals(mapOf(Destination.DOWNLOADS to listOf(0, 1, 2)), ShareTargets.plan(mac, names).into)
        val photosOnly = phone.copy(takesFiles = false)
        val plan = ShareTargets.plan(photosOnly, names)
        assertEquals(mapOf(Destination.GALLERY to listOf(0, 2)), plan.into)
        assertEquals(listOf(1), plan.refused)
    }

    @Test
    fun wordsSayWhetherItGoesNowOrWhenTheDeviceIsBack() {
        val mac = ShareTarget("mac", "Jeff’s MacBook Pro", DeviceKind.MAC, PictureOf(DeviceKind.MAC), here = true, takesFiles = true, line = "")
        assertEquals("Sending it to Jeff’s MacBook Pro.", ShareTargets.said(mac, 1))
        assertEquals("Sending three files to Jeff’s MacBook Pro.", ShareTargets.said(mac, 3))
        assertEquals("Jeff’s MacBook Pro is away. It gets them when it’s back.", ShareTargets.said(mac.copy(here = false), 2))
    }

    @Test
    fun aSetIsSettledOnlyWhenNoneIsStillGoing() {
        fun t(state: Transfer.State) = Transfer("x", "mac", true, "a", 1, state = state)
        assertNull(ShareTargets.settled(listOf(t(Transfer.State.DONE), t(Transfer.State.RUNNING))))
        assertEquals(Transfer.State.DONE, ShareTargets.settled(listOf(t(Transfer.State.DONE), t(Transfer.State.DONE))))
        assertEquals(Transfer.State.FAILED, ShareTargets.settled(listOf(t(Transfer.State.DONE), t(Transfer.State.FAILED))))
        assertEquals(Transfer.State.WAITING_FOR_DEVICE, ShareTargets.settled(listOf(t(Transfer.State.WAITING_FOR_DEVICE), t(Transfer.State.DONE))))
    }
}
