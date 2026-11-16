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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live

/** Whether this device has a Camera switch to show: it has a camera to share, or the switch is on. */
fun Live.hasCameraSwitch(): Boolean {
    val offer = ownOffer()
    return offer.cameras.isNotEmpty() || Kind.CAMERA in offer.sends || Kind.CAMERA in offer.needs || sharing(Kind.CAMERA)
}

/**
 * This device's Camera switch, under "Shared with your garden", after the Screen row: off at
 * first, and apart from Screen. While another device uses the camera the row says which, in the
 * accent's tint, as the Phone-Camera-In-Use drawing has it. [names] are the garden's devices by
 * id; [first] when it is the card's first row.
 */
@Composable
internal fun ColumnScope.CameraSwitch(live: Live, self: String, names: Map<String, String>, first: Boolean) {
    // The switch isn't observable; this counts changes so the row draws again.
    var changes by remember { mutableIntStateOf(0) }
    val heard = liveChanges(live)
    @Suppress("UNUSED_EXPRESSION") changes
    @Suppress("UNUSED_EXPRESSION") heard
    val on = live.sharing(Kind.CAMERA)
    val users = live.sessions.filter { it.sending && it.kind == Kind.CAMERA }.map { it.peer }.distinct().map { names[it] ?: "Another device" }
    val needs = live.ownOffer().needs[Kind.CAMERA]
    val inUse = on && users.isNotEmpty()
    if (!first) Hairline(inset = 16.dp)
    Row(
        Modifier.fillMaxWidth().background(if (inUse) look.colors.tint else Color.Transparent).heightIn(min = 64.dp)
            .padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Camera, if (inUse) look.colors.onTint else look.colors.quiet, 18.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Say("Camera", look.type.bodyStrong)
            Say(CameraWords.switchLine(on, self, users, needs), look.type.small, color = if (inUse) look.colors.onTint else look.colors.quiet)
        }
        val host = LocalPageHost.current
        Toggle(on, "Share the camera", { want ->
            if (want && host != null) {
                // On a phone without its helper, Android asks first; it stays off if the answer is no.
                host.cameraTurningOn { allowed ->
                    if (allowed) live.share(Kind.CAMERA, true)
                    changes++
                }
            } else {
                live.share(Kind.CAMERA, want)
                changes++
            }
        })
    }
}
