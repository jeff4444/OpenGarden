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

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.opengarden.core.Member
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Session
import dev.opengarden.ui.CameraChoices
import dev.opengarden.ui.CameraDesk
import dev.opengarden.ui.CameraWords
import dev.opengarden.ui.LocalLive
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.LocalWebcam
import dev.opengarden.ui.Pressable
import dev.opengarden.ui.Say
import dev.opengarden.ui.Shot
import dev.opengarden.ui.cameraSessions
import dev.opengarden.ui.liveChanges
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val look @Composable get() = LocalLook.current
private val desktop @Composable get() = LocalDesktop.current

/*
 * The menu bar panel's camera card, while another device's camera is this computer's camera for
 * other apps: a session this computer watches into Output.WEBCAM, which the platform's Webcam
 * starts when an app opens the camera. The drawing is Mac-Menu-Camera.
 */

/** A card for each camera feeding this computer's camera now; nothing while none does. */
@Composable
internal fun MenuCamera(state: Member.State) {
    val live = LocalLive.current ?: return
    @Suppress("UNUSED_VARIABLE") val changes = liveChanges(live)
    for (session in live.cameraSessions(output = Output.WEBCAM)) key(session.id) {
        CameraCard(live, session, state.devices.firstOrNull { it.id == session.peer }?.name ?: "Another device")
    }
}

/**
 * Its live view small, whose camera it is and which app uses it, the lenses, Take a photo and
 * Stop, which also switches this computer's camera off so it doesn't start again.
 */
@Composable
private fun CameraCard(live: Live, session: Session, name: String) {
    val desk = remember(live) { CameraDesk.of(live) }
    val view = desk.view(session)
    val webcam = LocalWebcam.current
    val scope = rememberCoroutineScope()
    var webcamChanges by remember(webcam) { mutableIntStateOf(0) }
    DisposableEffect(webcam) {
        val listening = webcam?.listen { scope.launch { webcamChanges++ } }
        onDispose { listening?.close() }
    }
    @Suppress("UNUSED_EXPRESSION") webcamChanges
    // Its small pictures, where the platform gives them for a webcam's session too.
    val self = desktop
    val decoder = remember(self) { DesktopPageHost(self) }
    var picture by remember(session.id) { mutableStateOf<ImageBitmap?>(null) }
    DisposableEffect(session.id) {
        val preview = live.preview(session.id) { jpeg ->
            desk.frame(session.id, jpeg)
            scope.launch {
                withContext(Dispatchers.Default) { decoder.image(jpeg) }?.let { picture = it }
            }
        }
        onDispose { preview.close() }
    }
    val cameras = live.offer(session.peer)?.cameras.orEmpty()
    val current = cameras.firstOrNull { it.id == view.camera }
    val format = CameraChoices.format(current, session.request.video, view.format)
    val chips = CameraChoices.lenses(cameras)
    val photo = view.photo
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(look.colors.card).padding(14.dp)
            .semantics { contentDescription = "${dev.opengarden.ui.PageWords.whose(name)} camera" },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(width = 96.dp, height = 54.dp).clip(RoundedCornerShape(10.dp)).background(look.colors.ink)) {
                picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                Box(Modifier.padding(6.dp).size(7.dp).clip(CircleShape).background(Color(0xFF34C759)))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Say(CameraWords.asCamera(name, desktop.self), look.type.tiny, color = look.colors.quiet, lines = 1)
                Say(webcam?.user?.let { "In use by $it" } ?: "In use", look.type.bodyStrong, color = look.colors.accent, lines = 1)
                format?.let { Say(CameraWords.shortFormat(it), look.type.small, color = look.colors.quiet, lines = 1) }
            }
        }
        if (chips.size > 1) {
            Row(Modifier.semantics { contentDescription = "Lens" }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (chip in chips) {
                    val chosen = CameraChoices.chosen(chip, view.camera, view.zoom)
                    Pressable(
                        { desk.switch(view, chip.camera) },
                        RoundedCornerShape(17.dp),
                        if (chosen) look.colors.tint else look.colors.well,
                        Modifier.weight(1f).height(34.dp),
                        gives = false,
                        says = chip.label + if (chosen) ", chosen" else "",
                    ) {
                        Say(
                            chip.label,
                            look.type.small.copy(fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium),
                            color = if (chosen) look.colors.onTint else look.colors.text,
                            lines = 1,
                        )
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pressable({ desk.photo(view, phone = false) }, RoundedCornerShape(20.dp), look.colors.accent, Modifier.weight(1f).height(40.dp)) {
                Say("Take a photo", look.type.noteStrong, color = look.colors.onAccent)
            }
            Pressable(
                {
                    webcam?.takeIf { it.device == session.peer }?.use(null)
                    live.stop(session.id)
                },
                RoundedCornerShape(20.dp),
                look.colors.well,
                Modifier.weight(1f).height(40.dp),
            ) {
                Say("Stop", look.type.noteStrong)
            }
        }
        if (photo != null) {
            Say(
                when (photo.state) {
                    Shot.State.TAKING -> CameraWords.TAKING
                    Shot.State.SAVED -> CameraWords.saved(phone = false)
                    Shot.State.FAILED -> photo.error?.takeIf { it.isNotBlank() } ?: CameraWords.photoFailed(name)
                },
                look.type.tiny,
                Modifier.padding(horizontal = 4.dp),
                color = look.colors.quiet,
            )
        }
    }
}

/** " · camera in use" after a device's line on the panel, while a camera session runs with it, either way. */
internal fun cameraInUse(live: Live?, device: String): String =
    if (live?.sessions?.any { it.peer == device && it.kind == Kind.CAMERA } == true) " · camera in use" else ""
