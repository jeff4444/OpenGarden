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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import me.kavishdevar.librepods.R

/**
 * Says when the AirPods can't come to this phone because it can't recognise them yet: something
 * plays here, they're elsewhere, and the keys they hand over on connecting are missing (the app was
 * put on since they last connected here, and no member has shared both). Without this the person
 * plays music, nothing happens, and nothing says why. Tapping it opens Bluetooth settings: tapping
 * the AirPods there once is all it takes. Said at most once every [AGAIN_MS], and taken away as soon
 * as the phone has the keys or the AirPods are here.
 */
class ConnectOnceNotice(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var shownAt = 0L
    private var showing = false

    /** Something plays here and [name] can't be taken for want of their keys. */
    fun needed(name: String, now: Long = System.currentTimeMillis()) {
        if (showing || now - shownAt < AGAIN_MS) return
        shownAt = now
        showing = true
        channel()
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle(words(name).first)
            .setContentText(words(name).second)
            .setStyle(Notification.BigTextStyle().bigText(words(name).second))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Open Bluetooth", open).build())
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(ID, notice) }
    }

    /** The keys are here, or the AirPods are: nothing to say. */
    fun notNeeded() {
        if (!showing) return
        showing = false
        runCatching { manager.cancel(ID) }
    }

    private fun channel() {
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Earbuds that can't come here yet", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "When your AirPods can't move to this phone until you connect them to it once"
        })
    }

    companion object {
        private const val CHANNEL = "connect_once"
        private const val ID = 0x0C0E
        const val AGAIN_MS = 30 * 60_000L

        /** The title and the text, for AirPods called [name]. */
        fun words(name: String): kotlin.Pair<String, String> =
            "Connect $name to this phone once" to
                "This phone can't recognise them yet, so they can't come here when you play something. " +
                "Tap them in Bluetooth settings once; after that they move here by themselves."
    }
}
