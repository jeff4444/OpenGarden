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

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import me.kavishdevar.librepods.LibrePodsApplication

/**
 * Android's own folder picker, and nothing of its own: opened by Add folder on the phone's own
 * page, and by the notification another device's "Ask" puts up. The folder chosen there joins
 * the ones the garden can see, for good (until it is taken off the list).
 */
class FolderPickActivity : ComponentActivity() {

    private val pages get() = (applicationContext as LibrePodsApplication).garden.pages

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            // Kept across restarts: read and write where the provider allows both, else read only.
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val kept = runCatching { contentResolver.takePersistableUriPermission(tree, flags) }.isSuccess ||
                runCatching { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess
            if (kept) {
                val pages = pages
                // The folder's name is asked of its provider, which may be slow: not on this thread.
                pages.worker.post { (pages.files.access as PickedFolders).added(tree) }
            } else {
                Log.w(PhoneSources.TAG, "files: the picked folder's access couldn't be kept")
            }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        try {
            pick.launch(null)
        } catch (e: ActivityNotFoundException) {
            Log.w(PhoneSources.TAG, "files: no folder picker on this phone")
            finish()
        }
    }
}
