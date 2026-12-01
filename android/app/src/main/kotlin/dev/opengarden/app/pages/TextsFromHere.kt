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

package dev.opengarden.app.pages

import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.opengarden.core.pages.Category
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.Say
import dev.opengarden.ui.Section
import dev.opengarden.ui.Toggle
import me.kavishdevar.librepods.LibrePodsApplication

/**
 * On another device's page here: whether it may send texts from this phone, as the person
 * answered the first time it sent one ([TextSenders]), to change or take back. Shown once this
 * phone shares its texts, or once that device has been answered.
 */
@Composable
fun TextsFromHere(device: String, name: String) {
    val context = LocalContext.current
    val garden = (context.applicationContext as LibrePodsApplication).garden
    if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING)) return
    val senders = garden.pages.messages.senders
    var allowed by remember(device) { mutableStateOf(senders.allowed(device)) }
    // Answered on the notification while this page was away: look again on the way back.
    LifecycleResumeEffect(device) {
        allowed = senders.allowed(device)
        onPauseOrDispose {}
    }
    if (allowed == null && !garden.services.sharing.shared(Category.MESSAGES)) return
    val look = LocalLook.current
    Section("Texts from this phone") {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Say("Let $name send texts", look.type.bodyStrong)
                Say(
                    when (allowed) {
                        true -> "It can send texts from this phone, as yours"
                        false -> "It can’t send texts from this phone"
                        null -> "You’re asked the first time it sends one"
                    },
                    look.type.small,
                    color = look.colors.quiet,
                )
            }
            Toggle(allowed == true, "Let $name send texts", { want ->
                senders.set(device, want)
                allowed = want
            })
        }
    }
}
