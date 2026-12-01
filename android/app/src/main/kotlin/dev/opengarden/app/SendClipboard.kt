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

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import dev.opengarden.core.Clipboard
import me.kavishdevar.librepods.LibrePodsApplication
import kotlin.concurrent.thread

/**
 * "Send clipboard": what is copied on this phone goes to the garden, as the helper would have
 * sent it. Android lets only the app in front read the clipboard, so this is a window of its own,
 * see-through and out of Recents, that reads it once it has the focus, hands it on and closes.
 * Opened from OpenGarden's notification, its Quick Settings tile and its clipboard row.
 *
 * With [COPY_HERE] it does the other way round: puts a copy that arrived, which the phone
 * wouldn't take from the background, on the clipboard (PhoneClipboard.waiting).
 */
class SendClipboard : Activity() {

    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Once per tap: not again if Android makes this window anew.
        if (savedInstanceState != null) {
            done = true
            finish()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        val garden = (application as LibrePodsApplication).garden
        if (intent?.action == COPY_HERE) {
            say(if (garden.phoneClipboard.copyWaiting()) "Copied here" else "There’s nothing new to copy")
            finish()
            return
        }
        if (!garden.shareClipboard.value) {
            say("Sharing what you copy is off. Turn it on in OpenGarden.")
            finish()
            return
        }
        // Read now, while this window has the focus; the copying and sending can follow without it.
        val data = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
        finish()
        if (data == null || data.itemCount == 0) {
            say("Nothing is copied on this phone")
            return
        }
        val context = applicationContext
        thread(name = "send-clipboard", isDaemon = true) {
            val read = runCatching { garden.phoneClipboard.read(data, garden.helper.clips) }.getOrNull()
            if (read == null) {
                say(context, "OpenGarden can’t send that kind of copy")
                return@thread
            }
            if (read.files.sumOf { it.length() } > Clipboard.MAX_BYTES) {
                read.files.forEach { it.delete() }
                say(context, "Too big to send: up to 100 MB")
                return@thread
            }
            // The same way as a copy the helper saw: the garden takes the files from here.
            garden.clipboard.copied(read.items, read.files, read.sensitive)
            say(context, if (garden.sharingWith.value.isEmpty()) "Your devices get it when they’re nearby" else "Sent to your devices")
        }
    }

    private fun say(words: String) = say(applicationContext, words)

    companion object {
        /** Puts a copy that arrived, and waited for a tap, on the clipboard. */
        const val COPY_HERE = "dev.opengarden.clipboard.COPY_HERE"

        fun intent(context: Context): Intent = Intent(context, SendClipboard::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** The same, for a notification's button or a tile. */
        fun pending(context: Context, action: String? = null): PendingIntent =
            PendingIntent.getActivity(context, if (action == null) 0 else 1, intent(context).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun say(context: Context, words: String) {
            Handler(Looper.getMainLooper()).post { Toast.makeText(context, words, Toast.LENGTH_SHORT).show() }
        }
    }
}

/** The Quick Settings tile "Send clipboard": what is copied on this phone, to the garden. */
class SendClipboardTile : TileService() {

    // Remembered, so the app offers to add the tile only while it isn't there.
    override fun onTileAdded() = added(this, true)

    override fun onTileRemoved() = added(this, false)

    companion object {
        private const val STORE = "clipboard-tile"

        private fun added(context: Context, on: Boolean) =
            context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().putBoolean("added", on).apply()

        fun isAdded(context: Context): Boolean = context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getBoolean("added", false)

        /** Android's own question, "Add Send clipboard to Quick Settings?"; [done] hears whether it was added. */
        fun ask(context: Context, done: (Boolean) -> Unit) {
            val bar = context.getSystemService(android.app.StatusBarManager::class.java)
            bar.requestAddTileService(
                android.content.ComponentName(context, SendClipboardTile::class.java),
                "Send clipboard",
                android.graphics.drawable.Icon.createWithResource(context, me.kavishdevar.librepods.R.drawable.ic_send_clipboard),
                context.mainExecutor,
            ) { result ->
                val yes = result == android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                    result == android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                if (yes) added(context, true)
                done(yes)
            }
        }
    }

    override fun onStartListening() {
        val tile = qsTile ?: return
        tile.label = "Send clipboard"
        tile.subtitle = "To your devices"
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        // Only an unlocked phone lets the clipboard be read.
        val open = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivityAndCollapse(SendClipboard.pending(this))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(SendClipboard.intent(this))
            }
        }
        if (isLocked) unlockAndRun(open) else open()
    }
}

/**
 * "Copied on Jeff's MacBook Pro · Tap to copy here": for a copy that arrived and that the phone
 * wouldn't let the app put on the clipboard from the background (PhoneClipboard.waiting).
 */
internal object ClipboardNotice {
    // Clear of the share sheet's, which count up from 0x6f67_0400.
    private const val ID = 0x6f67_0a00

    fun waiting(context: Context, device: String) {
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) return
        dev.opengarden.app.live.LiveNotice.channels(context)
        val notification = android.app.Notification.Builder(context, dev.opengarden.app.live.LiveNotice.READY_CHANNEL)
            .setSmallIcon(me.kavishdevar.librepods.R.drawable.ic_opengarden)
            .setContentTitle("Copied on $device")
            .setContentText("Tap to copy here.")
            .setContentIntent(SendClipboard.pending(context, SendClipboard.COPY_HERE))
            .setAutoCancel(true)
            .setTimeoutAfter(10 * 60 * 1000L)
            .build()
        runCatching { notifications.notify(ID, notification) }
    }
}
