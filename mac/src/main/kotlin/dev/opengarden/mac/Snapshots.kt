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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import dev.opengarden.core.Qr
import dev.opengarden.ui.Icon
import dev.opengarden.ui.Icons
import dev.opengarden.ui.Palette
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.ClipboardSetupScreen
import dev.opengarden.ui.HelperStep
import dev.opengarden.ui.Step
import dev.opengarden.ui.WelcomeScreen
import org.jetbrains.skia.EncodedImageFormat
import java.io.File

/**
 * Draws screens to pictures without opening a window: for looking at a change, and for holding
 * the built screens up against the agreed design. Run with ./gradlew :mac:snapshots.
 */
fun main(args: Array<String>) {
    val folder = File(args.firstOrNull() ?: "snapshots").apply { mkdirs() }
    fun draw(name: String, width: Int, height: Int, dark: Boolean = false, pointer: Offset? = null, content: @Composable () -> Unit) {
        val scale = 2f
        val scene = ImageComposeScene((width * scale).toInt(), (height * scale).toInt(), Density(scale)) { MacLook(dark) { content() } }
        // Twice: pictures and fonts load on the first pass.
        scene.render()
        // With the pointer resting somewhere, to see what being pointed at looks like.
        if (pointer != null) {
            // As a window does it: the pointer comes in, then moves to where it rests.
            scene.sendPointerEvent(PointerEventType.Enter, pointer * scale)
            scene.sendPointerEvent(PointerEventType.Move, pointer * scale)
            for (frame in 1..30) scene.render(frame * 16_000_000L)
        }
        val picture = scene.render(1_000_000_000L)
        File(folder, "$name.png").writeBytes(picture.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
        println("drew $name")
    }
    Samples.all().forEach { draw(it.name, it.width, it.height, it.dark, it.pointer, it.content) }
}

/** A screen to draw, with made-up contents. */
class Sample(val name: String, val width: Int, val height: Int, val dark: Boolean = false, val pointer: Offset? = null, val content: @Composable () -> Unit)

object Samples {
    private const val MAC = "00000000000000000000000000000001"
    private const val PRO = "00000000000000000000000000000002"
    private const val SIX = "00000000000000000000000000000003"
    private val now = System.currentTimeMillis()

    /** A garden like the one in the design: this Mac, a phone nearby, a phone away, two pairs of earbuds. */
    private val garden = Member.State(
        inGarden = true,
        selfId = MAC,
        devices = listOf(
            DeviceRecord(MAC, DeviceKind.MAC, "Jeff’s MacBook Pro", model = "Mac15,6", system = "macOS 27", details = mapOf("joined" to now.toString())),
            DeviceRecord(PRO, DeviceKind.PHONE, "Pixel 10 Pro", model = "Pixel 10 Pro", system = "Android 17", details = mapOf("joined" to now.toString())),
            DeviceRecord(SIX, DeviceKind.PHONE, "Pixel 6a", model = "Pixel 6a", system = "Android 17", details = mapOf("joined" to (now - 86_400_000L * 3).toString())),
            DeviceRecord("AA:BB:CC:DD:EE:01", DeviceKind.EARBUDS, "AirPods Pro", model = "AirPods Pro 3", updatedBy = PRO),
            DeviceRecord("AA:BB:CC:DD:EE:02", DeviceKind.EARBUDS, "Pixel Buds Pro 2", model = "Pixel Buds Pro 2", updatedBy = SIX),
        ),
        linked = setOf(PRO),
        lastHere = mapOf(SIX to now - 86_400_000L),
    )
    private val code = Qr.encode("OGJ1." + "A".repeat(134))
    private val noAdd = MacAdd(null, null, null)

    fun all(): List<Sample> = listOf(
        Sample("mac-join", 1080, 700) { MacJoinScreen(code, null) {} },
        Sample("mac-join-no-wifi", 1080, 700) { MacJoinScreen(null, "Connect this Mac to Wi-Fi. The phone and the Mac need to be on the same network.") {} },
        Sample("mac-garden", 1080, 700) {
            MacGardenScreen(
                garden, Place.Garden, {}, noAdd, {}, MacClipboardView(true, "Shared with Pixel 10 Pro", "An image, 2 minutes ago, from this Mac"), {},
                MacEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On Pixel 10 Pro · Playing", live = true, here = false, choices = listOf(true, true, true)),
            )
        },
        // A phone that is nearby but hasn't done its one-time clipboard step: the card says so.
        Sample("mac-garden-not-sharing", 1080, 700) {
            MacGardenScreen(
                garden, Place.Garden, {}, noAdd, {},
                MacClipboardView(true, "Not shared with anyone yet", null, waiting = "Pixel 6a isn’t sharing yet: set up Clipboard on its own page"), {},
            )
        },
        // The pointer over a device's tile, and over a button: each says it can be pressed.
        Sample("mac-garden-pointer-on-tile", 1080, 700, pointer = Offset(672f, 473f)) { MacGardenScreen(garden, Place.Garden, {}, noAdd, {}, MacClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-button", 1080, 700, dark = true, pointer = Offset(132f, 661f)) { MacGardenScreen(garden, Place.Garden, {}, noAdd, {}, MacClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-row", 1080, 700, pointer = Offset(132f, 385f)) { MacGardenScreen(garden, Place.Garden, {}, noAdd, {}, MacClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-switch", 1080, 700, pointer = Offset(618f, 164f)) { MacGardenScreen(garden, Place.Garden, {}, noAdd, {}, MacClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-tile-dark", 1080, 700, dark = true, pointer = Offset(672f, 473f)) { MacGardenScreen(garden, Place.Garden, {}, noAdd, {}, MacClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-dark", 1080, 700, dark = true) {
            MacGardenScreen(garden, Place.Garden, {}, noAdd, {}, MacClipboardView(false, "", null))
        },
        Sample("mac-device", 1080, 700) { MacGardenScreen(garden, Place.Device(PRO), {}, noAdd, {}) },
        Sample("mac-airpods", 1080, 700) {
            MacGardenScreen(
                garden, Place.Device("AA:BB:CC:DD:EE:01"), {}, noAdd, {}, null, {},
                MacEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On this Mac", live = true, here = true, choices = listOf(true, true, false)),
            )
        },
        Sample("mac-this-mac", 1080, 700) { MacGardenScreen(garden, Place.Device(MAC), {}, noAdd, {}) },
        Sample("mac-add", 1080, 700) { MacGardenScreen(garden, Place.Add, {}, MacAdd(code, null, "Pixel 10 Pro"), {}) },
        Sample("mac-menu", 380, 560) {
            MenuPanel(
                garden,
                MacEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On Pixel 10 Pro · Playing", live = true, here = false, choices = listOf(true, true, true)),
                MacClipboardView(true, "Shared with Pixel 10 Pro", "An image, 2 minutes ago, from this Mac"),
                {}, {}, {}, {},
            )
        },
        Sample("phone-welcome", 390, 844) { WelcomeScreen({}, {}) },
        Sample("phone-clipboard-setup", 390, 844) { ClipboardSetupScreen(Step(3, 3), HelperStep.ToDo, {}, {}, {}, {}) },
        Sample("phone-clipboard-waiting", 390, 844, dark = true) { ClipboardSetupScreen(Step(3, 3), HelperStep.Problem("That code wasn’t accepted. Open “Pair device with pairing code” again and type the new code."), {}, {}, {}, {}) },
        // The app's icon, on a clear ground: mac/bundle.sh makes OpenGarden.icns from this.
        Sample("icon", 512, 512) { AppIcon() },
    )
}

/** OpenGarden's icon in the shape macOS gives app icons: the mark on the accent, with room around it. */
@Composable
fun AppIcon() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize(0.805f).clip(RoundedCornerShape(percent = 22)).background(Palette.Light.accent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Mark, Color.White, 310.dp)
        }
    }
}
