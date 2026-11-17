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

package dev.opengarden.app.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.ActivityWords
import dev.opengarden.core.activity.Doing
import dev.opengarden.core.pages.Destination
import me.kavishdevar.librepods.LibrePodsApplication
import java.io.File

/**
 * Debug builds only: tells this phone's activities hub made-up things another device of the
 * garden did here, so their notifications can be tried with no other device. Logs under the tag
 * ActivityProbe.
 *
 *     adb shell am broadcast -n dev.opengarden.dev/dev.opengarden.app.activity.ActivityProbe --es doing sent_files
 *
 *     --es doing sent_files [--ei count 3] [--ez folder true]
 *         that many small text files written into Download (opengarden-probe-N.txt) the way a
 *         file sent from another device is, each told to the hub as it lands: one notice. With
 *         folder, into Download/opengarden-probe instead (needs All files access).
 *     --es doing taking [--ei count 2]      "… is copying 2 files from here" while it lasts; 0 ends it
 *     --es doing looked [--es thing "your photos"]   (said again for a thing only after 30 minutes)
 *     --es doing sent_text
 *     --es doing answered [--ez replied true]
 *     --es doing screen     a live one: the hub has it, and no notice of its own is shown
 *     --es doing list       what the hub holds now, by kind
 *     --es doing end        ends every made-up one
 *     --es doing clean      deletes the files sent_files wrote
 *
 * and with any of them --es from "Jeff's MacBook Pro" (the device's name, "Probe Mac" if not
 * given) and --es device <id> ("probe" if not given). Two dashes before es, ei and ez.
 */
class ActivityProbe : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val activities = (context.applicationContext as LibrePodsApplication).garden.activities
        val device = intent.getStringExtra("device") ?: "probe"
        val name = intent.getStringExtra("from") ?: "Probe Mac"
        val count = intent.getIntExtra("count", 1)
        when (val doing = intent.getStringExtra("doing") ?: "list") {
            "sent_files" -> {
                val pending = goAsync()
                // Off the main thread: writing goes through MediaStore.
                Thread {
                    try {
                        sendFiles(context, count, intent.getBooleanExtra("folder", false)) { file, path -> activities.sentFile(device, name, file, path) }
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
            "taking" -> activities.taking(device, name, intent.getIntExtra("count", 1))
            "looked" -> activities.looked(device, name, intent.getStringExtra("thing") ?: "your photos")
            "sent_text" -> activities.sentText(device, name, null, imessage = false)
            "answered" -> activities.answered(device, name, null, intent.getBooleanExtra("replied", true))
            "screen" -> activities.show(
                Activity("live:probe-$device", device, name, Doing.SCREEN, ActivityWords.showing(name, "this phone", false), ongoing = true, stoppable = true),
            ) { say("stopped the made-up screen") }
            "end" -> activities.current.filter { it.device == device }.forEach { activities.gone(it.key) }.also { say("ended") }
            "clean" -> {
                val pending = goAsync()
                Thread {
                    try {
                        clean(context)
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
            "list" -> Unit
            else -> say("doing: sent_files, taking, looked, sent_text, answered, screen, list, end or clean (not $doing)")
        }
        say("the hub holds: " + activities.current.groupingBy { it.doing.name.lowercase() }.eachCount())
    }

    /** [count] small files, written as one sent from another device is ([Destination.DOWNLOADS]), each told to [arrived]. */
    private fun sendFiles(context: Context, count: Int, inFolder: Boolean, arrived: (String, String) -> Unit) {
        val files = (context.applicationContext as LibrePodsApplication).garden.pages.files
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        if (inFolder) folder.mkdirs()
        for (n in 1..count.coerceIn(1, 50)) {
            val bytes = "A test file from OpenGarden's ActivityProbe, $n of $count.\n".toByteArray()
            try {
                val incoming = files.write("$PREFIX$n.txt", bytes.size.toLong(), "text/plain", if (inFolder) Destination.FOLDER else Destination.DOWNLOADS, if (inFolder) folder.path else null)
                incoming.stream.write(bytes)
                val entry = incoming.commit()
                arrived(entry.name, entry.path)
                say("file $n of $count placed")
            } catch (e: Exception) {
                say("file $n couldn't be written: ${e.javaClass.simpleName}: ${e.message}")
                return
            }
        }
    }

    private fun clean(context: Context) {
        val deleted = runCatching {
            context.contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("$PREFIX%"))
        }.getOrDefault(0)
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        val inFolder = folder.listFiles()?.count { it.name.startsWith(PREFIX) && it.delete() } ?: 0
        folder.delete()
        say("deleted $deleted from Download and $inFolder from its probe folder")
    }

    companion object {
        const val TAG = "ActivityProbe"
        private const val PREFIX = "opengarden-probe-"
        private const val FOLDER = "opengarden-probe"

        fun say(line: String) {
            Log.i(TAG, line)
        }
    }
}
