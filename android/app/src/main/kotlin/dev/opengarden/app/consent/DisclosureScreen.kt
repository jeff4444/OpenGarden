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

package dev.opengarden.app.consent

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.opengarden.app.pages.PermissionActivity
import dev.opengarden.core.pages.Category
import dev.opengarden.ui.Card
import dev.opengarden.ui.Hairline
import dev.opengarden.ui.Icon
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.MainButton
import dev.opengarden.ui.PlainButton
import dev.opengarden.ui.Say

/**
 * [kind]'s disclosure, a whole screen: what is read, where it goes, how to take it back, then
 * Continue (on to Android's question) or Not now. [asker] is the device that asked for it, when
 * one did. Nothing is asked of Android from here: the caller does that after Continue.
 */
@Composable
fun DisclosureScreen(kind: Disclosure, asker: String?, onContinue: () -> Unit, onNotNow: () -> Unit) {
    val look = LocalLook.current
    Column(Modifier.fillMaxSize().background(look.colors.ground).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 40.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(Modifier.padding(start = 4.dp).size(56.dp).clip(CircleShape).background(look.colors.tint), contentAlignment = Alignment.Center) {
                Icon(kind.icon, look.colors.accent, 26.dp)
            }
            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (asker != null) Say("$asker asked for this", look.type.noteStrong, color = look.colors.accent)
                Say(kind.title, look.type.heading, Modifier.semantics { heading() })
            }
            Card {
                Point("What OpenGarden reads", kind.reads)
                Hairline(inset = 18.dp)
                Point("Where it goes", kind.goes)
                Hairline(inset = 18.dp)
                Point("Your choice", kind.takeBack)
            }
            Say(kind.next, look.type.small, Modifier.padding(horizontal = 8.dp), color = look.colors.quiet)
        }
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            MainButton("Continue", onContinue)
            PlainButton("Not now", onNotNow)
        }
    }
}

@Composable
private fun Point(title: String, text: String) {
    val look = LocalLook.current
    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Say(title, look.type.cardTitle)
        Say(text, look.type.body, color = look.colors.quiet)
    }
}

/**
 * Starting a disclosure from anywhere in the app. Each opens [PermissionActivity] over the screen
 * it is called from and hears how it ended, as Android's own permission question is heard.
 */
object Disclosures {
    /**
     * Shows [kind]'s disclosure; [then] hears true once the person taps Continue, false for Not
     * now or Back. Call it just before Android's own question, which the caller then puts.
     */
    fun show(context: Context, kind: Disclosure, then: (Boolean) -> Unit) {
        val activity = context.componentActivity() ?: return then(false)
        launch(activity, Intent(activity, PermissionActivity::class.java).putExtra(PermissionActivity.DISCLOSURE, kind.name), then)
    }

    /**
     * Shares [category] from this phone, as the person chooses: its disclosure, then (on Continue)
     * it is switched on and Android is asked for what it needs. [then] hears whether it is shared.
     */
    fun share(context: Context, category: Category, then: (Boolean) -> Unit = {}) {
        val activity = context.componentActivity() ?: return then(false)
        launch(activity, Intent(activity, PermissionActivity::class.java).putExtra(PermissionActivity.CATEGORY, category.name), then)
    }

    private fun launch(activity: ComponentActivity, intent: Intent, then: (Boolean) -> Unit) {
        var launcher: ActivityResultLauncher<Intent>? = null
        launcher = activity.activityResultRegistry.register("opengarden.disclosure.${SystemClock.elapsedRealtimeNanos()}", ActivityResultContracts.StartActivityForResult()) { result ->
            launcher?.unregister()
            then(result.resultCode == Activity.RESULT_OK)
        }
        launcher.launch(intent)
    }
}

/** The activity a Compose screen's context stands for, under whatever wraps it. */
internal fun Context.componentActivity(): ComponentActivity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }.firstNotNullOfOrNull { it as? ComponentActivity }
