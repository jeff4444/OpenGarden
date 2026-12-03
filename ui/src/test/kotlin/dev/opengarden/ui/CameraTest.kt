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

import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Output
import dev.opengarden.ui.FakeDevicePages.Role
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraTest {
    private val roles = mapOf("mac" to Role.MACBOOK, "pro" to Role.PIXEL_10_PRO, "six" to Role.PIXEL_6A, "pc" to Role.ZEPHYRUS)

    private fun live(self: Role, off: Set<Role> = emptySet(), needing: Set<Role> = emptySet(), camera: Boolean = false) =
        FakeCameraLive(FakeLive(roles, self), roles, self, off, needing, camera)

    @Test
    fun theTabShowsWhatTheDeviceOffersAndOnlyWhereThisDeviceShowsACamera() {
        val mac = live(Role.MACBOOK, off = setOf(Role.PIXEL_6A))
        assertIs<CameraOffer.Ready>(CameraChoices.tab(mac, "pro"))
        assertEquals(CameraOffer.Off, CameraChoices.tab(mac, "six"))
        assertNull(CameraChoices.tab(mac, "pc"), "a device with no camera has no Camera tab")
        val waiting = live(Role.MACBOOK, needing = setOf(Role.PIXEL_10_PRO))
        assertEquals("The camera needs a permission on Pixel 10 Pro", (CameraChoices.tab(waiting, "pro") as CameraOffer.Needs).words)
        assertNull(CameraChoices.tab(live(Role.ZEPHYRUS), "pro"), "the PC doesn't show a camera yet")
    }

    @Test
    fun theChipsAreTheZoomStopsThenTheOtherSide() {
        val cameras = (CameraChoices.tab(live(Role.MACBOOK), "pro") as CameraOffer.Ready).cameras
        val back = assertNotNull(CameraChoices.first(cameras, null))
        assertEquals("0", back.id)
        assertEquals(listOf("0.6×", "1×", "2×", "Front"), CameraChoices.chips(cameras, back).map { it.label })
        val front = cameras.first { it.id == "1" }
        assertEquals(listOf("1×", "2×", "Back"), CameraChoices.chips(cameras, front).map { it.label })
        assertEquals(listOf("Ultra wide", "Wide", "Front"), CameraChoices.lenses(cameras).map { it.label })
        assertEquals("1", CameraChoices.first(cameras, "1")?.id, "the camera last used comes first")
        val one = CameraChoices.chips(cameras, back)[1]
        assertTrue(CameraChoices.chosen(one, "0", null), "1× until the camera says otherwise")
        assertFalse(CameraChoices.chosen(one, "0", 2f))
    }

    @Test
    fun theFormatIsWhatTheSourceKeepsOfWhatWasAsked() {
        val cameras = (CameraChoices.tab(live(Role.MACBOOK), "pro") as CameraOffer.Ready).cameras
        val format = CameraChoices.format(cameras[0], CameraAsk.preview("0").video, null)
        assertEquals(Format(1280, 720, 30), format)
        assertEquals("Back camera · 1280×720 · 30 fps · the phone’s screen can stay off", CameraWords.line(cameras[0], format, dev.opengarden.core.DeviceKind.PHONE))
        assertEquals("720p · 30 fps", CameraWords.shortFormat(Format(1280, 720, 30)))
        assertEquals(Format(720, 1280, 30), CameraChoices.format(cameras[0], null, Format(720, 1280, 30)), "what the source said wins")
    }

    @Test
    fun aPhotoIsAskedForAndItsAnswerFindsIt() {
        val live = live(Role.MACBOOK)
        val id = live.start("pro", CameraAsk.preview("0"), CameraAsk.output).get()
        val session = live.sessions.first { it.id == id }
        assertEquals(Output.PREVIEW, session.output)
        assertNull(session.request.audio)
        val desk = CameraDesk.of(live)
        val view = desk.view(session)
        desk.frame(id, byteArrayOf(1, 2, 3))
        val shot = desk.photo(view, phone = false)
        val (to, message) = live.controls.last()
        assertEquals(id, to)
        assertEquals("camera.photo", (message["t"] as JsonPrimitive).content)
        assertEquals("downloads", (message["to"] as JsonPrimitive).content)
        assertEquals(shot.id, (message["id"] as JsonPrimitive).content)
        assertEquals(true, (message["full"] as JsonPrimitive).content.toBoolean())
        assertEquals(Shot.State.TAKING, view.photo?.state)
        assertEquals(3, shot.thumbnail?.size, "the live view's picture stands for it")

        live.push(id, buildJsonObject { put("t", "camera.taken"); put("id", shot.id); put("transfer", "t-1") })
        assertEquals(Shot.State.SAVED, view.photo?.state)
        assertEquals("t-1", desk.shots("pro").single().transfer)

        val second = desk.photo(view, phone = true)
        assertEquals("gallery", (live.controls.last().second["to"] as JsonPrimitive).content)
        live.push(id, buildJsonObject { put("t", "camera.taken"); put("id", second.id); put("error", "Pixel 10 Pro is out of space.") })
        assertEquals(Shot.State.FAILED, view.photo?.state)
        assertEquals("Pixel 10 Pro is out of space.", view.photo?.error)
    }

    @Test
    fun aPhotoNeverAnsweredFailsInTimeOrWhenItsSessionEnds() {
        val live = live(Role.MACBOOK)
        val id = live.start("pro", CameraAsk.preview("0"), CameraAsk.output).get()
        val desk = CameraDesk.of(live)
        val view = desk.view(live.sessions.first { it.id == id })
        val first = desk.photo(view, phone = false)
        desk.failed(first.id) // as the time-out does
        assertEquals(Shot.State.FAILED, view.photo?.state)
        assertNull(view.photo?.error, "the tab says it in its own words")
        assertEquals("The photo didn’t come from Pixel 10 Pro. Try again.", CameraWords.photoFailed("Pixel 10 Pro"))
        live.push(id, buildJsonObject { put("t", "camera.taken"); put("id", first.id); put("transfer", "t-late") })
        assertEquals(Shot.State.SAVED, view.photo?.state, "a photo that comes after all is saved")

        val second = desk.photo(view, phone = false)
        live.stop(id)
        assertEquals(Shot.State.FAILED, desk.shots("pro").first { it.id == second.id }.state, "its session gone, no answer can come")
        desk.failed(second.id)
        assertEquals(Shot.State.FAILED, desk.shots("pro").first { it.id == second.id }.state)
    }

    @Test
    fun theTabSaysWhenTheCameraFeedsThisComputers() {
        assertEquals("In use as this Mac’s camera", CameraWords.feeding("this Mac"))
        val live = live(Role.MACBOOK)
        val id = live.start("pro", CameraAsk.preview("0"), Output.WEBCAM).get()
        assertEquals(id, live.cameraSessions("pro", Output.WEBCAM).single().id, "the tab finds the webcam's session to show")
        assertTrue(live.cameraSessions("pro", Output.PREVIEW).isEmpty())
    }

    @Test
    fun theControlsSayWhatTheProtocolSays() {
        val live = live(Role.MACBOOK)
        val id = live.start("pro", CameraAsk.preview("0"), CameraAsk.output).get()
        val desk = CameraDesk.of(live)
        val view = desk.view(live.sessions.first { it.id == id })
        desk.zoom(view, 2f)
        desk.torch(view, true)
        desk.focus(view, 0.4f, 0.6f)
        desk.switch(view, "1")
        assertEquals(
            listOf(
                """{"t":"camera.zoom","ratio":2.0}""",
                """{"t":"camera.torch","on":true}""",
                """{"t":"camera.focus","x":0.4,"y":0.6}""",
                """{"t":"switch","camera":"1"}""",
            ),
            live.controls.map { it.second.toString() },
        )
        assertEquals("1", view.camera)
        assertEquals("1", desk.last("pro"))
        live.push(id, buildJsonObject { put("t", "camera.state"); put("zoom", 1.5f); put("torch", false) })
        assertEquals(1.5f, view.zoom)
        assertFalse(view.torch)
        live.stop(id)
        assertEquals("", desk.ended(id), "stopped here, it ended without words")
    }

    @Test
    fun theCameraSwitchIsOffAtFirstAndSaysWhoUsesIt() {
        val phone = live(Role.PIXEL_10_PRO)
        assertTrue(phone.hasCameraSwitch())
        assertFalse(phone.sharing(Kind.CAMERA))
        assertFalse(Kind.CAMERA in phone.ownOffer().sends)
        phone.share(Kind.CAMERA, true)
        assertTrue(Kind.CAMERA in phone.ownOffer().sends)
        assertFalse(live(Role.ZEPHYRUS).hasCameraSwitch(), "no camera, no switch")
        assertEquals("Jeff’s MacBook Pro is using it now", CameraWords.switchLine(true, "this phone", listOf("Jeff’s MacBook Pro"), null))
        assertEquals("Other devices can use this phone’s camera", CameraWords.switchLine(true, "this phone", emptyList(), null))
        assertEquals("Not shared: your other devices can’t use this phone’s camera", CameraWords.switchLine(false, "this phone", emptyList(), null))
        assertEquals("Camera is off on Pixel 10 Pro", CameraWords.offTitle("Pixel 10 Pro"))
        assertEquals("Use as this Mac’s camera", CameraWords.webcamTitle("this Mac"))
    }
}
