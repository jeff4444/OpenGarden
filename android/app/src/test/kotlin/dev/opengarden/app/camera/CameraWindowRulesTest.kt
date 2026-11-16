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

package dev.opengarden.app.camera

import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Facing
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.helper.daemon.CameraWindowPlan
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraWindowRulesTest {

    // ---- Sizes

    @Test
    fun theCameraOffers720pAnd1080pUnlessTheSourceCantReach1080p() {
        val hd = Format(1280, 720, 30)
        val fullHd = Format(1920, 1080, 30)
        assertEquals(listOf(hd, fullHd), CameraWindowSizes.streams(null), "a camera that says nothing is taken to reach 1080p")
        assertEquals(listOf(hd, fullHd), CameraWindowSizes.streams(Camera("mac", "FaceTime HD Camera", Facing.FRONT, formats = listOf(Format(1920, 1080, 30)))))
        assertEquals(listOf(hd, fullHd), CameraWindowSizes.streams(Camera("1", "Front", Facing.FRONT, formats = listOf(Format(1080, 1920, 30)))), "upright counts")
        assertEquals(listOf(hd), CameraWindowSizes.streams(Camera("old", "Old webcam", Facing.EXTERNAL, formats = listOf(Format(1280, 720, 30), Format(640, 480, 30)))))
        assertEquals(listOf(listOf(1280, 720, 30), listOf(1920, 1080, 30)), CameraWindowSizes.wire(listOf(hd, fullHd)))
    }

    @Test
    fun whatIsAskedForIsExactlyTheSizeTheAppOpenedTheCameraAt() {
        val want = CameraWindowSizes.want(1920, 1080)
        assertEquals(Format(1920, 1080, 30), want.exact)
        assertEquals(1920, want.maxSide)
        assertEquals(30, want.fps)
        assertEquals(Format(1280, 720, 30), CameraWindowSizes.want(1281, 721).exact, "odd sides are made even")
        assertEquals(Format(1280, 720, 30), CameraWindowSizes.want(0, 0).exact, "no size: 720p")
        val request = CameraWindowSizes.request("1", 1280, 720)
        assertEquals(Kind.CAMERA, request.kind)
        assertEquals("1", request.camera)
        assertNull(request.audio, "a camera, no sound")
        assertEquals(Format(1280, 720, 30), request.video?.exact)
    }

    // ---- Apps

    @Test
    fun theAppsAreTheLauncherAppsCameraAppsFirstNeverOpenGarden() {
        val all = listOf(
            CameraWindowApps.App("com.example.notes", "Notes", camera = false),
            CameraWindowApps.App("dev.opengarden.dev", "OpenGarden", camera = true),
            CameraWindowApps.App("com.whatsapp", "WhatsApp", camera = true),
            CameraWindowApps.App("com.google.android.apps.meetings", "meet", camera = true),
            CameraWindowApps.App("com.whatsapp", "WhatsApp", camera = true),
            CameraWindowApps.App("com.example.clock", "Clock", camera = false),
            CameraWindowApps.App("", "Nameless", camera = true),
        )
        assertEquals(
            listOf("meet", "WhatsApp", "Clock", "Notes"),
            CameraWindowApps.list(all, self = "dev.opengarden.dev").map { it.label },
        )
    }

    // ---- The mode

    @Test
    fun theSystemWideCameraIsTriedFirstUntilAndroidRefusesIt() {
        assertTrue(CameraWindowPlan.trySystemWide(null, false))
        assertFalse(CameraWindowPlan.trySystemWide(null, true), "refused once: refused again, until the phone is updated")
        assertFalse(CameraWindowPlan.trySystemWide("window", false), "asked for the window")
        assertEquals("system", CameraWindowPlan.mode(true))
        assertEquals("window", CameraWindowPlan.mode(false))
        assertEquals(CameraWindowMode.SYSTEM, CameraWindowMode.of("system"))
        assertEquals(CameraWindowMode.WINDOW, CameraWindowMode.of("window"))
        assertEquals(CameraWindowMode.WINDOW, CameraWindowMode.of(null), "an unknown answer is the window, which always works")
    }

    // ---- The helper's checks

    @Test
    fun theHelperTakesOnlySaneStreamsAndFallsBackTo720pAnd1080p() {
        val streams = CameraWindowPlan.streams(arrayOf(intArrayOf(1280, 720, 30), intArrayOf(1281, 720, 30), intArrayOf(1280, 720, 30), intArrayOf(9000, 720, 30), intArrayOf(640, 480, 0), null, intArrayOf(1920, 1080)))
        assertEquals(1, streams.size, "odd, repeated, huge, still, missing and short ones go")
        assertContentEquals(intArrayOf(1280, 720, 30), streams[0])
        assertEquals(2, CameraWindowPlan.streams(null).size)
        assertContentEquals(intArrayOf(1920, 1080, 30), CameraWindowPlan.streams(arrayOf<IntArray>())[1])
        val many = Array(6) { intArrayOf(320 + 160 * it, 240, 30) }
        assertEquals(4, CameraWindowPlan.streams(many).size, "four at most")
        assertTrue(CameraWindowPlan.saneDisplay(1080, 2200, 420))
        assertFalse(CameraWindowPlan.saneDisplay(0, 2200, 420))
        assertFalse(CameraWindowPlan.saneDisplay(1080, 2200, 20))
        assertTrue((0..3).all(CameraWindowPlan::touchAction))
        assertFalse(CameraWindowPlan.touchAction(5), "pointer down and up come as down and up of one pointer")
    }
}
