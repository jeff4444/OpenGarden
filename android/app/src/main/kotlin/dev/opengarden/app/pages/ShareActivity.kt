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

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import dev.opengarden.app.GardenSurface
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.Card
import dev.opengarden.ui.DeviceLine
import dev.opengarden.ui.DeviceRow
import dev.opengarden.ui.Hairline
import dev.opengarden.ui.Icons
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.RoundButton
import dev.opengarden.ui.Say
import dev.opengarden.ui.ShareTargets
import me.kavishdevar.librepods.LibrePodsApplication
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * OpenGarden in Android's share sheet: any app can send files to a device in the garden.
 *
 * Each device that takes files is its own target at the top of the sheet (see [ShareShortcuts]).
 * Either way OpenGarden's screen lists those devices (the ones here first, an away one saying it
 * gets it when it's back; a device chosen in the sheet comes first), and nothing goes until the
 * person chooses one there: any app may hand things to this screen, so it never sends on an app's
 * word alone (security #11). [ShareService] then does the sending in the background, with a
 * notification, and this closes.
 *
 * Only what the sharing app could hand over goes: never a `file://` path (read as OpenGarden, it
 * could be one of OpenGarden's own private files) nor an item of OpenGarden's own providers.
 */
class ShareActivity : ComponentActivity() {

    private val garden get() = (applicationContext as LibrePodsApplication).garden

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // From the home screen's long press: the system's file chooser, then straight to that device.
        if (intent.action == PICK) {
            val device = intent.getStringExtra(DEVICE)
            if (device == null || savedInstanceState != null) {
                if (device == null) finish()
                return
            }
            choose.launch(arrayOf("*/*"))
            return
        }
        // Not the app's own files (no other app may get it to send them), except the hand-off log
        // the person just shared from this app.
        val logToken = intent.getStringExtra(dev.opengarden.app.HandoffLogShare.EXTRA_TOKEN)
        val shared = shared(intent).filter { it !is Shared.Stream || Shared.allowed(this, it.uri) || dev.opengarden.app.HandoffLogShare.isOffered(it.uri, logToken) }
        if (shared.isEmpty()) {
            Toast.makeText(this, "There’s nothing OpenGarden can send in what was shared.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        // A device's own target in the sheet: first in the list, still to be chosen here.
        val chosen = ShareShortcuts.device(intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID))
        chosen?.let { getSystemService(android.content.pm.ShortcutManager::class.java)?.reportShortcutUsed(ShareShortcuts.ID + it) }
        setContent {
            GardenSurface {
                SendTo(shared, chosen, onClose = ::finish)
            }
        }
    }

    private val choose = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val device = intent.getStringExtra(DEVICE)
        // Chosen by the person in the system's own file chooser, just now.
        if (uris.isNotEmpty() && device != null) send(uris.map { Shared.Stream(it) }, device)
        finish()
    }

    private fun send(shared: List<Shared>, device: String) {
        try {
            ShareService.start(this, shared, device)
        } catch (e: Exception) {
            Log.i(PhoneSources.TAG, "share sheet: couldn't start sending: ${e.javaClass.simpleName}")
            Toast.makeText(this, "OpenGarden couldn’t start sending. Open it, then share again.", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        /** Choose files for [DEVICE]: what a device's shortcut on the home screen does. */
        const val PICK = "dev.opengarden.share.PICK"
        const val DEVICE = "dev.opengarden.share.DEVICE"
    }

    /** What was shared: files, or failing those, a piece of text. */
    private fun shared(intent: Intent): List<Shared> {
        val streams = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        if (streams.isNotEmpty()) return streams.map { Shared.Stream(it) }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(Shared.Text(text, intent.getStringExtra(Intent.EXTRA_SUBJECT)))
    }

    @Composable
    private fun SendTo(shared: List<Shared>, chosen: String?, onClose: () -> Unit) {
        val look = LocalLook.current
        val state by garden.state.collectAsState()
        val devices = remember(state) { ShareTargets.of(state, garden.services.pages).sortedByDescending { it.id == chosen } }
        val what = if (shared.size == 1) shared.single().describe(contentResolver) else "${shared.size} files"

        Column(Modifier.fillMaxSize().background(look.colors.ground).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundButton(Icons.Close, "Close", onClose)
                Say("Send to", look.type.label, Modifier.weight(1f), color = look.colors.quiet, align = TextAlign.Center)
                Spacer(Modifier.size(44.dp))
            }
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Say(what, look.type.name)
                when {
                    state.inGarden != true -> Say("This phone isn’t in a garden yet. Open OpenGarden to start one or join yours.", look.type.body, color = look.colors.quiet)
                    devices.isEmpty() -> Say("No device in your garden takes files yet. Add a phone or a computer in OpenGarden, then send this again.", look.type.body, color = look.colors.quiet)
                    else -> Card {
                        devices.forEachIndexed { index, target ->
                            if (index > 0) Hairline(84.dp)
                            val line = if (target.here) DeviceLine(target.id, target.picture, target.name, live = target.line)
                            else DeviceLine(target.id, target.picture, target.name, detail = "${target.line} · gets it when it’s back")
                            DeviceRow(line) {
                                send(shared, target.id)
                                onClose()
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One thing handed over by the share sheet. */
internal sealed interface Shared {
    fun describe(resolver: ContentResolver): String

    data class Stream(val uri: Uri) : Shared {
        override fun describe(resolver: ContentResolver) = nameOf(resolver, uri) ?: "1 file"
    }

    data class Text(val text: String, val subject: String?) : Shared {
        override fun describe(resolver: ContentResolver) = subject?.takeIf { it.isNotBlank() } ?: "Text"
    }

    companion object {
        /**
         * Whether [uri], handed over by another app, is something OpenGarden may read for it: a
         * `content://` item of another app's provider. Never a `file://` path, which OpenGarden
         * would read as itself (its own private files, its helper's key), nor an item of one of
         * OpenGarden's own providers, which the other app couldn't read itself.
         */
        fun allowed(context: Context, uri: Uri): Boolean {
            if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) return false
            val authority = uri.authority ?: return false
            val owner = runCatching { context.packageManager.resolveContentProvider(authority, 0)?.packageName }.getOrNull()
            return owner != null && owner != context.packageName && !authority.startsWith(context.packageName + ".")
        }

        fun nameOf(resolver: ContentResolver, uri: Uri): String? = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }
}

/**
 * Copies of what other apps shared, in OpenGarden's own folder until they have gone: each is
 * deleted once its transfer is done or cancelled, and any left over after a week regardless.
 */
internal class ShareCopies(private val context: Context) {

    private val folder = File(context.filesDir, "shared")

    /** Each transfer's copy, while it is on its way. */
    private val copies = ConcurrentHashMap<String, File>()

    init {
        Thread {
            val weekAgo = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1000L
            folder.listFiles()?.filter { it.lastModified() < weekAgo }?.forEach { it.deleteRecursively() }
        }.start()
    }

    fun copy(shared: List<Shared>, resolver: ContentResolver): List<File> = shared.mapNotNull { item ->
        // Checked where it was shared; again here, where it is read as OpenGarden.
        if (item is Shared.Stream && !Shared.allowed(context, item.uri)) return@mapNotNull null
        val into = File(folder, UUID.randomUUID().toString()).apply { mkdirs() }
        runCatching {
            when (item) {
                is Shared.Stream -> {
                    val name = Receiving.clean(Shared.nameOf(resolver, item.uri) ?: "File")
                    File(into, name).also { file ->
                        resolver.openInputStream(item.uri)!!.use { input -> file.outputStream().use { input.copyTo(it, 256 * 1024) } }
                    }
                }
                is Shared.Text -> File(into, Receiving.clean((item.subject?.take(60) ?: "Text") + ".txt")).also { it.writeText(item.text) }
            }
        }.onFailure { into.deleteRecursively() }.getOrNull()
    }

    fun sent(transfers: List<Transfer>, files: List<File>) {
        transfers.forEach { transfer -> files.firstOrNull { it.name == transfer.name }?.let { copies[transfer.id] = it } }
    }

    fun settled(transfers: List<Transfer>) {
        for (transfer in transfers) {
            if (transfer.state != Transfer.State.DONE && transfer.state != Transfer.State.CANCELLED) continue
            copies.remove(transfer.id)?.parentFile?.deleteRecursively()
        }
    }
}
