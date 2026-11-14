/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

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
package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import me.kavishdevar.librepods.audio.SystemMicrophone
import me.kavishdevar.librepods.audio.SystemMicrophone.HelperStatus
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle

/** Roadmap #13: the AirPods' high-quality mic as the phone's microphone, with the music left alone. */
@Composable
fun SystemMicrophoneSettings(modifier: Modifier = Modifier) {
    val s = SystemMicrophone.state.collectAsState().value
    LaunchedEffect(Unit) { SystemMicrophone.refresh() }

    StyledList(
        modifier = modifier,
        key = s,
        title = "AirPods as this phone's mic (experimental)",
        description = "Apps that record (voice memos, video, voice typing) hear your AirPods' own high-quality mic, " +
            "and your music keeps playing in full quality. Calls still use the AirPods' call mic. " +
            "It uses the same one-time step as sharing what you copy."
    ) {
        styledToggle(
            label = "Use the AirPods' mic",
            description = when {
                !s.enabled -> "Off: apps record from the phone's mic"
                s.helper == HelperStatus.NOT_SET_UP -> "Needs the one-time step first: on this phone’s page in your garden, under Clipboard, tap Set up"
                s.helper == HelperStatus.NOT_RUNNING -> "Not running: on this phone’s page in your garden, under Clipboard, tap Reconnect"
                !s.airPods -> "Waiting for your AirPods to connect"
                !s.here -> "Waiting for the AirPods' sound to come to this phone"
                !s.worn -> "Waiting for you to put an AirPod in"
                s.callMic -> "Stepping aside: a call, or an app that chose the AirPods' call mic, is using them"
                s.gaveUp -> "No sound came from the AirPods' mic, so apps have the phone's mic for now; trying again shortly"
                !s.inPlace -> if (s.failed) "Couldn't make the AirPods the mic; retrying" else "Making the AirPods the mic…"
                s.recording && s.streaming -> "An app is recording from your AirPods"
                s.recording -> "An app is recording; starting the AirPods' mic…"
                else -> "Ready: apps that record will hear your AirPods"
            },
            checked = s.enabled,
            onCheckedChange = { SystemMicrophone.setEnabled(it) },
        )
    }
}
