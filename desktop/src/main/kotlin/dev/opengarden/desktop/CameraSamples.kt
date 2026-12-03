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

package dev.opengarden.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Session
import dev.opengarden.core.live.VideoWant
import dev.opengarden.core.pages.Category
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.opengarden.ui.CameraDesk
import dev.opengarden.ui.CameraWindowChoices
import dev.opengarden.ui.CameraWindowFrame
import dev.opengarden.ui.CameraWindowPickScreen
import dev.opengarden.ui.CameraWindowWords
import dev.opengarden.ui.WindowApp
import dev.opengarden.ui.DevicePageScreen
import dev.opengarden.ui.FakeCameraLive
import dev.opengarden.ui.FakeDevicePages
import dev.opengarden.ui.FakeDevicePages.Role
import dev.opengarden.ui.FakeLive
import dev.opengarden.ui.FakeSharing
import dev.opengarden.ui.Lines
import dev.opengarden.ui.LocalDevicePages
import dev.opengarden.ui.LocalLive
import dev.opengarden.ui.LocalPageHost
import dev.opengarden.ui.LocalSharing
import dev.opengarden.ui.LocalWebcam
import dev.opengarden.ui.PageHost
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.Shot
import dev.opengarden.ui.Webcam
import dev.opengarden.ui.pageNavigation
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.time.LocalDate
import java.time.ZoneId

/**
 * The Camera feature's screens drawn with made-up cameras ([FakeCameraLive]): a phone's Camera
 * tab on the Mac and on a phone, the menu bar's card while a phone is this Mac's camera, and the
 * Camera switch on a phone's own page. Beside the drawings Mac-Phone-Camera, Mac-Menu-Camera and
 * Phone-Camera-In-Use. The live view is a plain gradient drawn here, never a photo.
 */
internal object CameraSamples {
    private const val MAC = "00000000000000000000000000000001"
    private const val PRO = "00000000000000000000000000000002"
    private const val SIX = "00000000000000000000000000000003"
    private const val PC = "00000000000000000000000000000004"
    private val now = System.currentTimeMillis()
    private fun today(hour: Int, minute: Int) = LocalDate.now().atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val roles = mapOf(PRO to Role.PIXEL_10_PRO, SIX to Role.PIXEL_6A, MAC to Role.MACBOOK, PC to Role.ZEPHYRUS)
    private val macRecord = DeviceRecord(MAC, DeviceKind.MAC, "Jeff’s MacBook Pro", model = "Mac15,6", system = "macOS 27", details = mapOf("joined" to now.toString()))
    private val phones = listOf(
        DeviceRecord(PRO, DeviceKind.PHONE, "Pixel 10 Pro", model = "Pixel 10 Pro", system = "Android 17", details = mapOf("joined" to now.toString())),
        DeviceRecord(SIX, DeviceKind.PHONE, "Pixel 6a", model = "Pixel 6a", system = "Android 17", details = mapOf("joined" to (now - 86_400_000L * 3).toString())),
    )
    private val zephyrus = DeviceRecord(PC, DeviceKind.PC, "Jeff’s Zephyrus", model = "ROG Zephyrus G14", system = "Windows 11", details = mapOf("joined" to (now - 86_400_000L * 11).toString(), "form" to "laptop"))
    private val earbuds = listOf(
        DeviceRecord("AA:BB:CC:DD:EE:01", DeviceKind.EARBUDS, "AirPods Pro", model = "AirPods Pro 3", updatedBy = PRO),
        DeviceRecord("AA:BB:CC:DD:EE:02", DeviceKind.EARBUDS, "Pixel Buds Pro 2", model = "Pixel Buds Pro 2", updatedBy = SIX),
    )

    /** The garden on this Mac, as the pages' drawings have it: Pixel 10 Pro and the PC here, the 6a away. */
    private val garden = Member.State(
        inGarden = true,
        selfId = MAC,
        devices = listOf(macRecord, zephyrus) + phones + earbuds,
        linked = setOf(PRO, PC),
        lastHere = mapOf(SIX to today(14, 5)),
    )

    /** The same garden from Pixel 10 Pro, everything here. */
    private val phoneGarden = garden.copy(selfId = PRO, linked = setOf(MAC, SIX, PC))

    /** The menu bar panel's: this Mac and both phones here. */
    private val panelGarden = garden.copy(devices = garden.devices.filter { it.id != PC }, linked = setOf(PRO, SIX))

    private val airPodsElsewhere = DesktopEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On Pixel 10 Pro · Playing", live = true, here = false, choices = listOf(true, true, true))
    private val airPodsHere = DesktopEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On this Mac", live = true, here = true, choices = listOf(true, true, false))

    /** A plain gradient, light from the top left, with a darker band along the foot: what the fakes' cameras see. */
    private fun gradient(width: Int, height: Int, colours: List<Int>, foot: Int? = null): ByteArray {
        val image = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        val stops = FloatArray(colours.size) { it / (colours.size - 1f) }
        g.paint = java.awt.LinearGradientPaint(0f, 0f, width * 0.45f, height.toFloat(), stops, colours.map { java.awt.Color(it) }.toTypedArray())
        g.fillRect(0, 0, width, height)
        if (foot != null) {
            g.color = java.awt.Color(foot)
            g.fillRect(0, (height * 0.66).toInt(), width, height - (height * 0.66).toInt())
        }
        g.dispose()
        return ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    private val view = gradient(640, 360, listOf(0x5D6B76, 0x8E9C9A, 0xC7B9A6), foot = 0x6E5E4E)
    private val thumbnails = listOf(0x8E9C9A, 0xC7B9A6, 0x5D6B76).map { gradient(160, 104, listOf(it, it)) }

    /** This Mac's camera for other apps, fed by Pixel 10 Pro and in use by FaceTime; or by nothing. */
    private fun webcam(device: String?, user: String? = "FaceTime") = object : Webcam {
        override val name = "OpenGarden Camera"
        override val device = device
        override val camera: String? = null
        override val user = user.takeIf { device != null }
        override fun use(device: String?, camera: String?) {}
        override fun listen(changed: () -> Unit) = Closeable {}
    }

    /** Camera sessions as [self] sees them; [camera] is its own Camera switch. */
    private fun live(self: Role, camera: Boolean = false, off: Set<Role> = emptySet(), needing: Set<Role> = emptySet(), sessions: List<Session> = emptyList()) =
        FakeCameraLive(FakeLive(roles, self), roles, self, off, needing, camera, sessions, view)

    /** Three photos taken of Pixel 10 Pro's camera from here today, as the drawing has them. */
    private fun withShots(live: FakeCameraLive, device: String) = live.also {
        val desk = CameraDesk.of(it)
        listOf(today(11, 2), today(14, 30), today(14, 31)).forEachIndexed { i, at ->
            desk.keep(Shot("shot-$i", device, at, thumbnails[2 - i], Shot.State.SAVED))
        }
    }

    /** A device's page with the fakes behind it, on its Camera tab ([camera]) or [tab]. */
    @Composable
    private fun Page(device: String, live: FakeCameraLive, camera: Boolean, tab: Category = Category.OVERVIEW, webcam: Webcam? = null, phone: Boolean = false, content: @Composable () -> Unit) {
        val away = if (phone) emptySet() else setOf(SIX)
        remember {
            pageNavigation(device).apply {
                this.tab = tab
                conversation = null; pairing = false; viewing = null; folder = emptyList(); album = null; contact = null; hovering = null
                stopSelecting()
                this.camera = camera
            }
        }
        val self = LocalDesktop.current
        val host = remember(self, phone) {
            val desktopHost = DesktopPageHost(self)
            if (!phone) desktopHost else object : PageHost {
                override val here: String get() = "this phone"
                override fun image(bytes: ByteArray) = desktopHost.image(bytes)
                override val canPick: Boolean get() = true
                override val cameraWindow: (() -> Unit)? = {}
            }
        }
        val pages = remember(away) { FakeDevicePages(roles, away = away) }
        CompositionLocalProvider(
            LocalDevicePages provides pages,
            LocalSharing provides FakeSharing(),
            LocalPageHost provides host,
            LocalLive provides live,
            LocalWebcam provides webcam,
            content = content,
        )
    }

    private fun macPage(name: String, device: String, live: FakeCameraLive, dark: Boolean = false, width: Int = 1200, height: Int = 780, camera: Boolean = true, tab: Category = Category.OVERVIEW, webcam: Webcam? = null) =
        Sample(name, width, height, dark) {
            Page(device, live, camera, tab, webcam = webcam) { DesktopGardenScreen(garden, Place.Device(device), {}, DesktopAdd(null, null, null), {}, airPods = airPodsElsewhere) }
        }

    private fun phonePage(name: String, device: String, live: FakeCameraLive, dark: Boolean = false, camera: Boolean = true) =
        Sample(name, 390, 844, dark) {
            Page(device, live, camera, phone = true) {
                DevicePageScreen(Lines.memberPage(phoneGarden.devices.first { it.id == device }, phoneGarden), {}, {}, {})
            }
        }

    /** A session this Mac watches from [device] as its camera for other apps, started a few minutes ago. */
    private fun webcamSession(device: String) = Session(
        "webcam-$device", device, Kind.CAMERA, sending = false,
        request = Request(Kind.CAMERA, camera = "0", video = VideoWant(exact = Format(1280, 720, 30), fps = 30), audio = null),
        since = now - 720_000, output = Output.WEBCAM,
    )

    private fun menu(name: String, live: FakeCameraLive, webcam: Webcam?, dark: Boolean = false) = Sample(name, 380, 660, dark) {
        CompositionLocalProvider(LocalLive provides live, LocalWebcam provides webcam) {
            val quick = MenuGarden.quick(FakeDevicePages(roles), panelGarden, null, {}, live = live, here = LocalDesktop.current.self)
            MenuPanel(panelGarden, airPodsHere, null, {}, {}, {}, {}, quick)
        }
    }

    /** The phone's camera window, from Pixel 10 Pro: the garden's cameras, and some apps. */
    private fun windowCameras() = CameraWindowChoices.cameras(listOf(MAC to "Jeff’s MacBook Pro", SIX to "Pixel 6a"), live(Role.PIXEL_10_PRO)::offer)

    private val windowApps = listOf("Meet", "WhatsApp", "Camera", "Instagram", "Zoom", "Teams", "Snapchat", "Signal", "Duo").map { WindowApp(it.lowercase(), it) }

    private fun windowPick(name: String, dark: Boolean = false, note: String? = null) = Sample(name, 390, 844, dark) {
        val cameras = windowCameras()
        CameraWindowPickScreen(cameras, cameras.first(), {}, windowApps, {}, {}, note = note)
    }

    /** A made-up call inside the window, as the drawing has it: a gradient, a small picture of "You", three buttons. */
    @Composable
    private fun FakeCall() {
        Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF3B4652), Color(0xFF5C6B73), Color(0xFF2E3338))))) {
            BasicText("Sam is in the call", Modifier.padding(16.dp), style = TextStyle(color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp))
            Box(
                Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 96.dp).size(112.dp, 150.dp).clip(RoundedCornerShape(16.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF5D6B76), Color(0xFF8E9C9A), Color(0xFFC7B9A6)))),
            )
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                listOf(Color.White.copy(alpha = 0.18f), Color.White.copy(alpha = 0.18f), Color(0xFFD93025)).forEach {
                    Box(Modifier.size(52.dp).clip(CircleShape).background(it))
                }
            }
        }
    }

    private fun windowFrame(name: String, dark: Boolean = false, status: String? = null) = Sample(name, 390, 844, dark) {
        val mac = windowCameras().first()
        CameraWindowFrame(CameraWindowWords.whose(mac), CameraWindowWords.inApp("Meet"), {}, {}, status) { if (status == null) FakeCall() }
    }

    fun mac(): List<Sample> = listOf(
        // The phone's camera window: choosing a camera, then an app; the app inside, under the bar.
        windowPick("phone-camera-pick"),
        windowPick("phone-camera-pick-dark", dark = true, note = "Jeff’s MacBook Pro stopped sending its camera."),
        windowFrame("phone-camera-window"),
        windowFrame("phone-camera-window-opening-dark", dark = true, status = CameraWindowWords.opening("Meet")),
        // Pixel 10 Pro's camera on the Mac, as drawn: live, three photos taken today, feeding FaceTime.
        macPage("mac-camera", PRO, withShots(live(Role.MACBOOK), PRO), webcam = webcam(PRO)),
        macPage("mac-camera-dark", PRO, withShots(live(Role.MACBOOK), PRO), dark = true, webcam = webcam(null)),
        macPage("mac-camera-narrow", PRO, live(Role.MACBOOK), width = 920, height = 700, webcam = webcam(null)),
        // Its Camera switch off there; a permission still to give.
        macPage("mac-camera-off", PRO, live(Role.MACBOOK, off = setOf(Role.PIXEL_10_PRO))),
        // Off there, with "Use as this Mac's camera" left on for it: the switch stays to turn off.
        macPage("mac-camera-off-webcam-on", PRO, live(Role.MACBOOK, off = setOf(Role.PIXEL_10_PRO)), webcam = webcam(PRO, user = null)),
        macPage("mac-camera-needs-dark", PRO, live(Role.MACBOOK, needing = setOf(Role.PIXEL_10_PRO)), dark = true),
        macPage("mac-camera-away", SIX, live(Role.MACBOOK)),
        // The tab in the list, on another tab, while the camera feeds this Mac.
        macPage("mac-camera-tab-photos", PRO, live(Role.MACBOOK, sessions = listOf(webcamSession(PRO))), camera = false, tab = Category.PHOTOS),
        // The menu bar while Pixel 10 Pro is this Mac's camera: in use by FaceTime, and as it is for now (the app not known).
        menu("mac-menu-camera", live(Role.MACBOOK, sessions = listOf(webcamSession(PRO))), webcam(PRO)),
        menu("mac-menu-camera-dark", live(Role.MACBOOK, sessions = listOf(webcamSession(PRO))), null, dark = true),
        // The phone's own page: the Camera switch on, and the Mac using it; off, as it starts. Drawn
        // taller than a phone, so the switches below the Screen row show without scrolling.
        Sample("phone-page-own-camera", 390, 960) {
            Page(PRO, live(Role.PIXEL_10_PRO, camera = true, sessions = listOf(webcamSession(MAC).copy(sending = true))), camera = false, phone = true) {
                DevicePageScreen(Lines.memberPage(phoneGarden.devices.first { it.id == PRO }, phoneGarden), {}, {}, {})
            }
        },
        Sample("phone-page-own-camera-off-dark", 390, 960, dark = true) {
            Page(PRO, live(Role.PIXEL_10_PRO), camera = false, phone = true) {
                DevicePageScreen(Lines.memberPage(phoneGarden.devices.first { it.id == PRO }, phoneGarden), {}, {}, {})
            }
        },
        // This Mac's own page: its FaceTime camera's switch, off at first.
        Sample("mac-page-mine-camera", 1200, 780) {
            Page(MAC, live(Role.MACBOOK), camera = false) { DesktopGardenScreen(garden, Place.Device(MAC), {}, DesktopAdd(null, null, null), {}) }
        },
        // The 6a's camera on Pixel 10 Pro.
        phonePage("phone-camera", SIX, withShots(live(Role.PIXEL_10_PRO), SIX)),
        phonePage("phone-camera-off-dark", SIX, live(Role.PIXEL_10_PRO, off = setOf(Role.PIXEL_6A)), dark = true),
    )
}
