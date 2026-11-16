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

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Facing
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Offer

/*
 * The phone's camera window: any app on this phone, opened inside OpenGarden's window, with
 * another garden device's camera as its front camera. The drawings are Phone-Camera-Pick (choose a
 * camera, then an app) and Phone-Camera-Window (the app under a bar that says whose camera it is).
 * The phone's app does the rest: the helper's virtual camera and display, and the picture.
 */

/** One camera the window can use: one of a linked device's cameras, as its row names it. */
data class WindowCamera(val device: String, val deviceName: String, val camera: Camera, val title: String, val line: String)

/** An app on this phone that can be opened in the window. */
data class WindowApp(val pkg: String, val label: String, val icon: ImageBitmap? = null)

/** Which cameras the picker lists. */
object CameraWindowChoices {
    /**
     * Each of [devices] (id and name, those linked now) that sends its camera now: its main back
     * and front cameras and any external ones (the other lenses come through zoom). A device with
     * one camera is a row of its own named after the device ("Jeff’s MacBook Pro", "FaceTime HD
     * Camera · Connected"); one with several has a row for each ("Pixel 6a, back camera").
     */
    fun cameras(devices: List<Pair<String, String>>, offer: (String) -> Offer?): List<WindowCamera> = devices.flatMap { (id, name) ->
        val sent = offer(id)?.takeIf { Kind.CAMERA in it.sends }?.cameras.orEmpty()
        val main = listOfNotNull(CameraChoices.main(sent, Facing.BACK), CameraChoices.main(sent, Facing.FRONT)) + sent.filter { it.facing == Facing.EXTERNAL }
        val listed = main.ifEmpty { sent }.distinctBy { it.id }
        if (listed.size == 1) {
            val only = listed[0]
            listOf(WindowCamera(id, name, only, name, "${only.name} · Connected"))
        } else {
            listed.map { WindowCamera(id, name, it, "$name, ${CameraWindowWords.which(it)}", "Connected") }
        }
    }

    /** The row chosen: [device]'s [camera] if it is still listed, else the first. */
    fun chosen(cameras: List<WindowCamera>, device: String?, camera: String?): WindowCamera? =
        cameras.firstOrNull { it.device == device && it.camera.id == camera } ?: cameras.firstOrNull { it.device == device } ?: cameras.firstOrNull()
}

/** The camera window's words. */
object CameraWindowWords {
    const val TITLE = "Use another camera in an app"
    const val LEAD = "The app opens inside OpenGarden, and its front camera is the one you choose."
    const val SYSTEM_LEAD = "Every app on this phone lists the camera you choose, as another camera. Open one and choose it there."
    const val FOOT = "Apps opened from your home screen keep this phone’s own cameras. The camera runs only while the app uses it."
    const val NONE = "No device in your garden is sharing its camera now. On one that is here, turn on Camera under Shared with your garden."
    const val ROW_LINE = "An app on this phone sees another device’s camera"

    /** "back camera", "front camera", or a camera's own name. */
    fun which(camera: Camera): String = when (camera.facing) {
        Facing.BACK -> if (camera.lens == null || camera.lens == "wide") "back camera" else camera.name
        Facing.FRONT -> "front camera"
        Facing.EXTERNAL -> camera.name
    }

    /** The bar's first line: "Jeff’s MacBook Pro’s camera", "Pixel 6a’s back camera". */
    fun whose(camera: WindowCamera): String =
        if (camera.title == camera.deviceName) "${PageWords.whose(camera.deviceName)} camera" else "${PageWords.whose(camera.deviceName)} ${which(camera.camera)}"

    /** The bar's second line: "In Meet, inside OpenGarden". */
    fun inApp(app: String): String = "In $app, inside OpenGarden"

    const val SYSTEM_LINE = "Every app on this phone lists it now"

    fun opening(app: String): String = "Opening $app…"
}

/**
 * Choosing a camera from the garden, then an app to open with it (drawing Phone-Camera-Pick).
 * [systemWide] when every app lists the camera anyway: the app then opens as it always does.
 * [note] says something first: why the last window ended, or what's missing.
 */
@Composable
fun CameraWindowPickScreen(
    cameras: List<WindowCamera>,
    chosen: WindowCamera?,
    onChoose: (WindowCamera) -> Unit,
    apps: List<WindowApp>,
    onApp: (WindowApp) -> Unit,
    onBack: () -> Unit,
    systemWide: Boolean = false,
    note: String? = null,
) {
    Ground {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(Icons.Back, "Back", onBack)
            Say("Camera", look.type.label, Modifier.weight(1f), color = look.colors.quiet, align = TextAlign.Center)
            Spacer(Modifier.size(44.dp))
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Say(CameraWindowWords.TITLE, look.type.pageTitle, Modifier.semantics { heading() })
                Say(if (systemWide) CameraWindowWords.SYSTEM_LEAD else CameraWindowWords.LEAD, look.type.note, color = look.colors.quiet)
            }
            if (note != null) Note(Icons.Camera, note)
            if (cameras.isEmpty()) {
                Note(Icons.Camera, CameraWindowWords.NONE)
            } else {
                Section("Camera") { CameraRows(cameras, chosen, onChoose) }
            }
            Section("Open with it") { AppGrid(apps, enabled = chosen != null, onApp) }
            Say(CameraWindowWords.FOOT, look.type.small, Modifier.padding(horizontal = 8.dp), color = look.colors.quiet)
        }
    }
}

/** The cameras as radio rows: the chosen one in the accent's tint. */
@Composable
private fun ColumnScope.CameraRows(cameras: List<WindowCamera>, chosen: WindowCamera?, onChoose: (WindowCamera) -> Unit) {
    cameras.forEachIndexed { index, camera ->
        if (index > 0) Hairline(inset = 16.dp)
        val on = camera == chosen
        Pressable(
            { onChoose(camera) },
            RoundedCornerShape(0.dp),
            if (on) look.colors.tint else look.colors.card,
            Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics(mergeDescendants = true) {
                role = Role.RadioButton
                selected = on
            },
            gives = false,
            align = Alignment.CenterStart,
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Say(camera.title, if (on) look.type.bodyStrong else look.type.point, lines = 2)
                    Say(camera.line, look.type.small, color = if (on) look.colors.onTint else look.colors.quiet, lines = 1)
                }
                Radio(on)
            }
        }
    }
}

@Composable
private fun Radio(on: Boolean) {
    if (on) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(look.colors.accent), contentAlignment = Alignment.Center) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(look.colors.card))
        }
    } else {
        Box(Modifier.size(22.dp).clip(CircleShape).border(2.dp, look.colors.track, CircleShape))
    }
}

/** The apps, four to a row: the first seven, then More for the rest. */
@Composable
private fun AppGrid(apps: List<WindowApp>, enabled: Boolean, onApp: (WindowApp) -> Unit) {
    var all by remember { mutableStateOf(false) }
    if (apps.isEmpty()) {
        Say("Finding the apps on this phone…", look.type.note, Modifier.padding(16.dp), color = look.colors.quiet)
        return
    }
    val folded = !all && apps.size > FIRST_APPS + 1
    val shown: List<WindowApp?> = if (folded) apps.take(FIRST_APPS) + null else apps
    Column(Modifier.padding(horizontal = 12.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        for (row in shown.chunked(4)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (app in row) {
                    Box(Modifier.weight(1f)) {
                        if (app == null) AppTile("More", null, enabled = true, more = true) { all = true }
                        else AppTile(app.label, app.icon, enabled) { onApp(app) }
                    }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

private const val FIRST_APPS = 7

@Composable
private fun AppTile(label: String, icon: ImageBitmap?, enabled: Boolean, more: Boolean = false, onClick: () -> Unit) {
    Pressable(onClick, RoundedCornerShape(16.dp), Color.Transparent, Modifier.fillMaxWidth(), enabled = enabled, gives = true, says = if (more) "More apps" else label) {
        Column(Modifier.padding(vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(if (more) look.colors.well else look.colors.track.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                when {
                    more -> Icon(Icons.Plus, look.colors.quiet, 20.dp)
                    icon != null -> Image(icon, null, Modifier.size(52.dp))
                    else -> Say(label.take(1).uppercase(), look.type.rowTitle, color = look.colors.quiet)
                }
            }
            Say(label, look.type.tiny, lines = 1, align = TextAlign.Center)
        }
    }
}

/**
 * The window an app runs in (drawing Phone-Camera-Window): the bar saying whose camera it is,
 * with Switch and Close, and under it [picture], with rounded corners. [status], when there is
 * one, is said over the picture (the app opening, or the camera every app lists now).
 */
@Composable
fun CameraWindowFrame(
    title: String,
    line: String,
    onSwitch: () -> Unit,
    onClose: () -> Unit,
    status: String? = null,
    picture: @Composable BoxScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(look.colors.ink).windowInsetsPadding(WindowInsets.safeDrawing)) {
        CameraWindowBar(title, line, onSwitch, onClose, Modifier.padding(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 8.dp))
        Box(Modifier.weight(1f).fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) {
            picture()
            // The picture is often a surface of its own, under the window: rounding it is drawing
            // the ground over its corners.
            val ground = look.colors.ink
            Canvas(Modifier.fillMaxSize()) {
                val r = 22.dp.toPx()
                val path = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(androidx.compose.ui.geometry.Rect(Offset.Zero, size))
                    addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r, r)))
                }
                drawPath(path, ground)
            }
            if (status != null) {
                Say(status, look.type.note, Modifier.align(Alignment.Center).padding(24.dp), color = look.colors.onInk, align = TextAlign.Center)
            }
        }
    }
}

/** The bar over the app: the accent's camera mark, whose camera, in which app, Switch and Close. */
@Composable
fun CameraWindowBar(title: String, line: String, onSwitch: () -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card)
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            .semantics(mergeDescendants = false) { contentDescription = "OpenGarden camera window" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(28.dp).clip(RoundedCornerShape(9.dp)).background(look.colors.accent), contentAlignment = Alignment.Center) {
            Icon(Icons.Camera, look.colors.onAccent, 16.dp)
        }
        Column(Modifier.weight(1f)) {
            Say(title, look.type.label, lines = 1)
            Say(line, look.type.tiny, color = look.colors.quiet, lines = 1)
        }
        Pressable(onSwitch, RoundedCornerShape(17.dp), look.colors.well, Modifier.height(34.dp)) {
            Say("Switch", look.type.label, Modifier.padding(horizontal = 12.dp))
        }
        Pressable(onClose, CircleShape, look.colors.well, Modifier.size(34.dp), says = "Close") {
            Icon(Icons.Cancel, look.colors.text, 14.dp)
        }
    }
}

/** Switch: the picker's camera list on its own, over the window. */
@Composable
fun CameraWindowSwitchSheet(cameras: List<WindowCamera>, chosen: WindowCamera?, onChoose: (WindowCamera) -> Unit, onDismiss: () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.clip(RoundedCornerShape(28.dp)).background(look.colors.ground).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Say("Switch camera", look.type.name, Modifier.semantics { heading() })
            if (cameras.isEmpty()) Note(Icons.Camera, CameraWindowWords.NONE)
            else Card { CameraRows(cameras, chosen, onChoose) }
            PlainButton("Cancel", onDismiss)
        }
    }
}

/**
 * On this phone's own page, beside the Camera switch: the way into the camera window, where the
 * phone's [PageHost] has one. [first] when it is the card's first row.
 */
@Composable
internal fun ColumnScope.CameraWindowRow(first: Boolean) {
    val open = LocalPageHost.current?.cameraWindow ?: return
    if (!first) Hairline(inset = 16.dp)
    Pressable(open, RoundedCornerShape(0.dp), look.colors.card, Modifier.fillMaxWidth().heightIn(min = 64.dp), gives = false, align = Alignment.CenterStart) {
        Row(
            Modifier.padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Camera, look.colors.quiet, 18.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say(CameraWindowWords.TITLE, look.type.bodyStrong)
                Say(CameraWindowWords.ROW_LINE, look.type.small, color = look.colors.quiet)
            }
            Icon(Icons.Forward, look.colors.faint, 18.dp)
        }
    }
}
