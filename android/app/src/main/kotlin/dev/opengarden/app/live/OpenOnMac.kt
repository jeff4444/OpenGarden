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

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.Patterns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.IntentCompat
import dev.opengarden.app.GardenSurface
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.pages.Destination
import me.kavishdevar.librepods.LibrePodsApplication
import kotlin.concurrent.thread

/**
 * "Open on Mac" in any app's Share (drawing Phone-Play-On-Mac). A link opens on the Mac; a video
 * playing on the phone from the app that shared it opens where it was up to (YouTube's `t=`),
 * and the phone pauses. A file goes to the Mac's Downloads, as the share sheet's other target
 * sends it, and opens there once it has arrived.
 *
 * The person always picks where (security #11): any app can share a link to this screen, and a
 * computer shouldn't open one on an app's word alone. The one that last showed this phone (else
 * the one linked most recently) is the first choice. A file is only one another app's provider
 * hands over: never a `file://` path nor one of OpenGarden's own (see [dev.opengarden.app.pages.ShareActivity]).
 */
class OpenOnMac : ComponentActivity() {

    private val garden get() = (applicationContext as LibrePodsApplication).garden

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val live = PhoneLive.of(this)
        val url = link(intent)
        val files = streams(intent).filter { dev.opengarden.app.pages.Shared.allowed(this, it) }
        if (url == null && files.isEmpty()) {
            Toast.makeText(this, "There’s no link or file in what was shared.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        // The app that shared it: its player, if it is playing, is where a video is up to.
        val from = referrer?.takeIf { it.scheme == "android-app" }?.host
        setContent {
            GardenSurface {
                Chooser(
                    title = "Open on",
                    what = url?.let { Uri.parse(it).host ?: it } ?: if (files.size == 1) "1 file" else "${files.size} files",
                    devices = {
                        val all = live.computers()
                        val first = live.target()
                        listOfNotNull(first) + all.filter { it.id != first?.id }
                    },
                    none = "No Mac or PC is nearby. Open OpenGarden on it, on the same Wi-Fi as this phone.",
                    onClose = ::finish,
                ) { device -> go(live, device, url, files, from) }
            }
        }
    }

    private fun go(live: PhoneLive, device: DeviceRecord, url: String?, files: List<Uri>, from: String?) {
        live.remember(device.id)
        if (url != null) {
            openLink(live, device, url, from)
            finish()
        } else {
            // Read before this screen closes: the sharing app's permission to read ends with it.
            sendFiles(live, device, files)
        }
    }

    private fun openLink(live: PhoneLive, device: DeviceRecord, url: String, from: String?) {
        val player = Playing.now(this, from)
        val at = player?.let(Playing::position)
        val service = live.live
        if (service == null) {
            Toast.makeText(this, "Live sessions aren’t ready on this phone yet.", Toast.LENGTH_LONG).show()
            return
        }
        val opening = try {
            service.open(device.id, Playing.at(url, at), at)
        } catch (t: Throwable) {
            Toast.makeText(this, "Couldn’t open it on ${device.name}.", Toast.LENGTH_LONG).show()
            Log.i(TAG, "open on: ${t.javaClass.simpleName}")
            return
        }
        Toast.makeText(this, "Opening on ${device.name}…", Toast.LENGTH_SHORT).show()
        val context = applicationContext
        opening.whenComplete { _, error ->
            if (error == null) {
                // It's on the Mac now, where it was up to: the phone stops playing it.
                player?.transportControls?.pause()
            } else {
                android.os.Handler(context.mainLooper).post {
                    Toast.makeText(context, (error.cause ?: error).message ?: "Couldn’t open it on ${device.name}.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun sendFiles(live: PhoneLive, device: DeviceRecord, streams: List<Uri>) {
        val resolver = contentResolver
        val shared = streams.map { dev.opengarden.app.pages.Shared.Stream(it) }
        Toast.makeText(this, "Sending to ${device.name}; it opens there when it has arrived.", Toast.LENGTH_SHORT).show()
        thread {
            val copies = garden.shareCopies.copy(shared, resolver)
            runOnUiThread { finish() }
            if (copies.isEmpty()) return@thread
            val transfers = garden.services.pages.transfers.send(device.id, copies, Destination.DOWNLOADS)
            garden.shareCopies.sent(transfers, copies)
            live.openWhenSent(device.id, transfers.map { it.id })
            Log.i(TAG, "open on: ${copies.size} file(s) queued to open")
        }
    }

    /** The first web address in what was shared. */
    private fun link(intent: Intent): String? {
        if (intent.action != Intent.ACTION_SEND) return null
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: return null
        val match = Patterns.WEB_URL.matcher(text)
        while (match.find()) {
            val found = match.group()
            if (found.startsWith("http://", true) || found.startsWith("https://", true)) return found
        }
        return null
    }

    private fun streams(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }

    private companion object {
        const val TAG = "OpenGarden"
    }
}
