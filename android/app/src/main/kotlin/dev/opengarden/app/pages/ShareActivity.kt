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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import dev.opengarden.app.GardenSurface
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.Card
import dev.opengarden.ui.DeviceRow
import dev.opengarden.ui.Hairline
import dev.opengarden.ui.Icons
import dev.opengarden.ui.Lines
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.RoundButton
import dev.opengarden.ui.Say
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.LibrePodsApplication
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * OpenGarden in Android's share sheet: any app can send files to a device in the garden. It lists
 * the garden's phones and computers; choosing one copies what was shared into the app's own
 * folder (the sharing app's permission to read it ends when this screen closes) and hands it to
 * the transfer engine, which sends it now or when that device is back.
 */
class ShareActivity : ComponentActivity() {

    private val garden get() = (applicationContext as LibrePodsApplication).garden

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val shared = shared(intent)
        if (shared.isEmpty()) {
            finish()
            return
        }
        setContent {
            GardenSurface {
                SendTo(shared, onClose = ::finish)
            }
        }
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
    private fun SendTo(shared: List<Shared>, onClose: () -> Unit) {
        val look = LocalLook.current
        val state by garden.state.collectAsState()
        val scope = rememberCoroutineScope()
        var working by remember { mutableStateOf<String?>(null) }
        val devices = Lines.members(state).filter { it.id != state.selfId }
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
                    working != null -> Say(working!!, look.type.body, color = look.colors.quiet)
                    state.inGarden != true -> Say("This phone isn’t in a garden yet. Open OpenGarden to start one or join yours.", look.type.body, color = look.colors.quiet)
                    devices.isEmpty() -> Say("There’s no other device in your garden yet. Add one in OpenGarden, then send this again.", look.type.body, color = look.colors.quiet)
                    else -> Card {
                        devices.forEachIndexed { index, record ->
                            if (index > 0) Hairline(84.dp)
                            DeviceRow(Lines.member(record, state)) {
                                working = "Getting ${if (shared.size == 1) "it" else "them"} ready for ${record.name}…"
                                scope.launch {
                                    val words = send(shared, record.id, record.name, record.kind, state)
                                    Toast.makeText(this@ShareActivity, words, Toast.LENGTH_LONG).show()
                                    onClose()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** Copies what was shared and queues it for the device. Returns what to tell the person. */
    private suspend fun send(shared: List<Shared>, device: String, name: String, kind: DeviceKind, state: Member.State): String {
        val files = withContext(Dispatchers.IO) { garden.shareCopies.copy(shared, contentResolver) }
        if (files.isEmpty()) return "Couldn’t read what was shared."
        withContext(Dispatchers.IO) {
            val transfers = garden.services.pages.transfers
            // On a phone, photos and videos go to its gallery and the rest to Download; a computer keeps all in Downloads.
            val (media, others) = files.partition { kind == DeviceKind.PHONE && Receiving.mimeOf(it.name)?.let { m -> m.startsWith("image/") || m.startsWith("video/") } == true }
            if (media.isNotEmpty()) garden.shareCopies.sent(transfers.send(device, media, Destination.GALLERY), media)
            if (others.isNotEmpty()) garden.shareCopies.sent(transfers.send(device, others, Destination.DOWNLOADS), others)
        }
        Log.i(PhoneSources.TAG, "share sheet: ${files.size} file(s) queued")
        val them = if (files.size == 1) "it" else "these"
        return if (device in state.linked) "Sending to $name." else "$name is away; it gets $them when it’s back."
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
internal class ShareCopies(context: Context) {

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
