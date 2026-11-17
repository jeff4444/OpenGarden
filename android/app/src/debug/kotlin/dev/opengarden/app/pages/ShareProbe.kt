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

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.content.FileProvider
import dev.opengarden.ui.ShareTargets
import me.kavishdevar.librepods.LibrePodsApplication
import java.io.File
import kotlin.random.Random

/**
 * Debug builds only: the share sheet from adb, with a made-up file (random bytes), never one of
 * the person's. Logs under the tag ShareProbe.
 *
 *     adb shell am start -n dev.opengarden.dev/dev.opengarden.app.pages.ShareProbe --es what sheet
 *         Android's own share sheet for a made-up file (--es name og-share-test.bin, --ei size 300000,
 *         --ei count 1): the garden's devices are at its top
 *     ... --es what send --es to <start of a device id>
 *         what the sheet does when one of those is tapped: OpenGarden's share screen, told the device
 *     ... --es what targets     the devices the sheet offers: how many, and how many are here
 *
 * (two dashes before es and ei).
 */
class ShareProbe : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        val garden = (applicationContext as LibrePodsApplication).garden
        val count = intent.getIntExtra("count", 1).coerceIn(1, 20)
        val size = intent.getIntExtra("size", 300_000).coerceIn(0, 200_000_000)
        val name = intent.getStringExtra("name") ?: "og-share-test.bin"
        fun files(): ArrayList<android.net.Uri> {
            val folder = File(cacheDir, "share-probe").apply { deleteRecursively(); mkdirs() }
            return ArrayList((1..count).map { n ->
                val file = File(folder, if (count == 1) name else name.substringBeforeLast('.') + "-$n." + name.substringAfterLast('.', "bin"))
                file.writeBytes(Random.nextBytes(size))
                FileProvider.getUriForFile(this, "$packageName.provider", file)
            })
        }
        fun share(uris: ArrayList<android.net.Uri>) = (if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris))
            .setType("application/octet-stream")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        when (intent.getStringExtra("what") ?: "sheet") {
            "sheet" -> startActivity(Intent.createChooser(share(files()), null))
            "send" -> {
                val prefix = intent.getStringExtra("to") ?: ""
                val target = ShareTargets.of(garden.state.value, garden.services.pages).firstOrNull { it.id.startsWith(prefix) && prefix.isNotEmpty() }
                if (target == null) say("no such device")
                else startActivity(share(files()).setClass(this, ShareActivity::class.java).putExtra(Intent.EXTRA_SHORTCUT_ID, ShareShortcuts.ID + target.id))
            }
            "targets" -> {
                val targets = ShareTargets.of(garden.state.value, garden.services.pages)
                say("targets: ${targets.size}, here: ${targets.count { it.here }}, kinds: ${targets.groupingBy { it.kind }.eachCount()}, ids: ${targets.joinToString { it.id.take(8) + (if (it.here) "+" else "-") }}")
            }
            else -> say("what?")
        }
        finish()
    }

    private fun say(words: String) {
        Log.i("ShareProbe", words)
    }
}
