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

import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Facing
import dev.opengarden.ui.FakeDevicePages.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CameraWindowTest {
    private val roles = mapOf("mac" to Role.MACBOOK, "pro" to Role.PIXEL_10_PRO, "six" to Role.PIXEL_6A, "pc" to Role.ZEPHYRUS)
    private val names = listOf("mac" to "Jeff’s MacBook Pro", "pro" to "Pixel 10 Pro", "six" to "Pixel 6a", "pc" to "Jeff’s Zephyrus")

    private fun live(off: Set<Role> = emptySet(), needing: Set<Role> = emptySet()) =
        FakeCameraLive(FakeLive(roles, Role.PIXEL_6A), roles, Role.PIXEL_6A, off, needing)

    @Test
    fun theCamerasAreTheLinkedDevicesThatSendTheirsAsTheDrawingNamesThem() {
        val live = live()
        val cameras = CameraWindowChoices.cameras(names.filter { it.first != "six" }, live::offer)
        assertEquals(
            listOf("Jeff’s MacBook Pro", "Pixel 10 Pro, back camera", "Pixel 10 Pro, front camera"),
            cameras.map { it.title },
            "one camera: the device's name; several: its back and front, the ultra wide left to zoom; none for the PC",
        )
        assertEquals("FaceTime HD Camera · Connected", cameras[0].line)
        assertEquals("Connected", cameras[1].line)
        assertEquals(listOf("mac", "0", "1"), cameras.map { it.camera.id })
    }

    @Test
    fun aDeviceThatDoesntSendItsCameraNowIsntListed() {
        val live = live(off = setOf(Role.MACBOOK), needing = setOf(Role.PIXEL_10_PRO))
        assertTrue(CameraWindowChoices.cameras(names.filter { it.first != "six" }, live::offer).isEmpty())
        assertTrue(CameraWindowChoices.cameras(listOf("gone" to "Old phone")) { null }.isEmpty(), "nothing heard, nothing listed")
    }

    @Test
    fun theChosenCameraIsTheLastOneWhileItIsThere() {
        val cameras = CameraWindowChoices.cameras(names, live()::offer)
        assertEquals("1", CameraWindowChoices.chosen(cameras, "pro", "1")?.camera?.id)
        assertEquals("pro" to "0", CameraWindowChoices.chosen(cameras, "pro", "gone")?.let { it.device to it.camera.id }, "the same device's first, if that camera went")
        assertEquals("mac", CameraWindowChoices.chosen(cameras, null, null)?.device, "else the first listed")
        assertEquals(null, CameraWindowChoices.chosen(emptyList(), "pro", "1"))
    }

    @Test
    fun theBarSaysWhoseCameraItIs() {
        val cameras = CameraWindowChoices.cameras(names, live()::offer)
        assertEquals("Jeff’s MacBook Pro’s camera", CameraWindowWords.whose(cameras[0]))
        assertEquals("Pixel 10 Pro’s back camera", CameraWindowWords.whose(cameras[1]))
        assertEquals("In Meet, inside OpenGarden", CameraWindowWords.inApp("Meet"))
        val usb = Camera("u", "Logitech C920", Facing.EXTERNAL)
        assertEquals("Logitech C920", CameraWindowWords.which(usb))
        assertEquals("Back ultra wide", CameraWindowWords.which(Camera("0:2", "Back ultra wide", Facing.BACK, "ultrawide")))
    }
}
