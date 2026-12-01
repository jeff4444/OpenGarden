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

package dev.opengarden.app.live

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.opengarden.app.GardenSurface
import dev.opengarden.app.pages.phoneName
import dev.opengarden.ui.Icon
import dev.opengarden.ui.Icons
import dev.opengarden.ui.LinkButton
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.MainButton
import dev.opengarden.ui.Say
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService

/**
 * What OpenGarden's accessibility service does, said in full before Android's settings, where it
 * is turned on (Google Play wants this in the app, with a choice): another of the person's
 * devices using this phone while they allow it, and the AirPods head mouse; what it reads (only
 * the field being typed in); and that nothing goes anywhere else. "Turn on in Settings" opens
 * Android's accessibility settings; "Not now", or going back, leaves it off.
 */
class ControlDisclosure : ComponentActivity() {

    private var answered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val name = phoneName(this)
        setContent {
            GardenSurface {
                Disclosure(name, onTurnOn = {
                    answer(true)
                    openSettings(this)
                    finish()
                }, onNotNow = {
                    answer(false)
                    finish()
                })
            }
        }
    }

    override fun onDestroy() {
        // Gone back from, or closed: not now. (Turned round, it is the same question still.)
        if (!isChangingConfigurations) answer(false)
        super.onDestroy()
    }

    private fun answer(yes: Boolean) {
        if (answered) return
        answered = true
        waiting?.let {
            waiting = null
            it(yes)
        }
    }

    companion object {
        /** Who asked, until the person answers. Only ever touched on the main thread. */
        private var waiting: ((Boolean) -> Unit)? = null

        /**
         * Shows the explanation; [then] hears whether the person chose to turn the service on
         * (they are in Android's settings by then, and may still not), or not now.
         */
        fun ask(context: Context, then: (Boolean) -> Unit) {
            waiting?.invoke(false)
            waiting = then
            context.startActivity(intent(context))
        }

        fun intent(context: Context): Intent = Intent(context, ControlDisclosure::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** Android's accessibility settings, with OpenGarden's row picked out where the phone does that. */
        fun openSettings(context: Context) {
            val service = ComponentName(context, LibrePodsAccessibilityService::class.java).flattenToString()
            val settings = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(":settings:fragment_args_key", service)
                .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", service) })
            runCatching { context.startActivity(settings) }.onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
        }
    }
}

@Composable
private fun Disclosure(name: String, onTurnOn: () -> Unit, onNotNow: () -> Unit) {
    val look = LocalLook.current
    Column(Modifier.fillMaxSize().background(look.colors.ground).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 40.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Say("Let your other devices control this phone", look.type.heading, Modifier.semantics { heading() })
                Say("OpenGarden uses an Android accessibility service for this. You turn it on in Android’s settings.", look.type.lead, color = look.colors.quiet)
            }
            Point(Icons.PhoneScreen, "What it does",
                "When you let one of your devices use $name, the taps, swipes, Back, Home and typing it sends happen here. You’re asked first, and you can stop it at any time.")
            Point(Icons.Earbuds, "The head mouse",
                "With AirPods, the head mouse taps where you point your head. It needs the same service.")
            Point(Icons.Lock, "What it reads",
                "Only the text field you’re typing in, so it can type there. Nothing is kept, and nothing is sent anywhere else.")
        }
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            MainButton("Turn on in Settings", onTurnOn)
            LinkButton("Not now", onNotNow)
        }
    }
}

@Composable
private fun Point(icon: ImageVector, title: String, words: String) {
    val look = LocalLook.current
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(icon, look.colors.accent, 22.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Say(title, look.type.bodyStrong)
            Say(words, look.type.body, color = look.colors.quiet)
        }
    }
}
