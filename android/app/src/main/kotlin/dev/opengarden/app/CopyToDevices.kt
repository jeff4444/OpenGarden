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

package dev.opengarden.app

import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.PillButton
import dev.opengarden.ui.Say
import me.kavishdevar.librepods.LibrePodsApplication
import kotlin.concurrent.thread

/**
 * "Copy to your devices", where the person picks text to send: in the menu over selected text
 * (Copy, Share, Select all…) and in the share sheet, which is also where the Share button Android
 * shows right after a copy leads. One tap more than the helper, which sends every copy by itself,
 * and allowed on Google Play: the text is handed over, nothing reads the clipboard.
 *
 * It asks first, showing what goes, because any app can open it: none may put something on the
 * person's computers' clipboards without them seeing it.
 */
class CopyToDevices : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val text = given(intent)
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "There’s no text to copy", Toast.LENGTH_SHORT).show()
            return finish()
        }
        val garden = (application as LibrePodsApplication).garden
        if (!garden.shareClipboard.value) {
            Toast.makeText(this, "Sharing what you copy is off. Turn it on in OpenGarden.", Toast.LENGTH_LONG).show()
            return finish()
        }
        setContent {
            GardenSurface {
                Ask(text, onCopy = { send(text) }, onCancel = ::finish)
            }
        }
    }

    private fun send(text: String) {
        val garden = (application as LibrePodsApplication).garden
        val context = applicationContext
        finish()
        thread(name = "copy-to-devices", isDaemon = true) {
            val read = runCatching { garden.phoneClipboard.read(ClipData.newPlainText("text", text), garden.helper.clips) }.getOrNull()
            val words = if (read == null) {
                "OpenGarden couldn’t send that"
            } else {
                // The same way as a copy the helper saw, or one sent with Send clipboard.
                garden.clipboard.copied(read.items, read.files, read.sensitive)
                if (garden.sharingWith.value.isEmpty()) "Your devices get it when they’re nearby" else "Copied to your devices"
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(context, words, Toast.LENGTH_SHORT).show() }
        }
    }

    private companion object {
        /** The text handed over: selected text (PROCESS_TEXT), or shared text (SEND). */
        fun given(intent: Intent?): String? = when (intent?.action) {
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            else -> null
        }
    }
}

@androidx.compose.runtime.Composable
private fun Ask(text: String, onCopy: () -> Unit, onCancel: () -> Unit) {
    val look = LocalLook.current
    // A sheet at the bottom over a dimmed screen; a tap outside it is Cancel.
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f))
            .clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = onCancel),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp)
                .clip(RoundedCornerShape(24.dp)).background(look.colors.card)
                .clickable(interactionSource = MutableInteractionSource(), indication = null, onClick = {})
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Say("Copy to your devices?", look.type.cardTitle)
            Say(text.trim(), look.type.small, color = look.colors.quiet, lines = 4)
            Say("Your other devices in your garden can paste it.", look.type.small, color = look.colors.quiet)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                PillButton("Cancel", onCancel, strong = false)
                PillButton("Copy", onCopy, strong = true)
            }
        }
    }
}
