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

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * Gets the hand-off log off the phone through the share sheet: what hand-off did with the AirPods,
 * and why. A release build's files can't be read over adb, so this is how it reaches whoever is
 * working out why the AirPods went somewhere they shouldn't. Nothing private is in it (see
 * [dev.opengarden.core.HandoffLog]).
 */
object HandoffLogShare {
    /** The log's files, oldest first: the earlier one ("handoff.log.1") and the current one. */
    fun files(context: Context): List<File> {
        val log = File(context.noBackupFilesDir, "handoff.log")
        return listOf(File(log.path + ".1"), log).filter { it.isFile }
    }

    /** Opens the share sheet with the log as one text file; says so when there's nothing yet. */
    fun share(context: Context) {
        val parts = files(context)
        if (parts.isEmpty()) {
            Toast.makeText(context, "Nothing in the hand-off log yet", Toast.LENGTH_SHORT).show()
            return
        }
        val folder = File(context.cacheDir, "handoff").apply { mkdirs() }
        val copy = File(folder, "opengarden-handoff-log.txt")
        runCatching {
            copy.outputStream().use { out -> parts.forEach { part -> part.inputStream().use { it.copyTo(out) } } }
        }.onFailure {
            Toast.makeText(context, "Couldn't read the hand-off log", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", copy)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "OpenGarden hand-off log")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Share hand-off log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
