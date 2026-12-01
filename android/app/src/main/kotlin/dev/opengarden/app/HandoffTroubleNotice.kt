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
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Trouble
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.services.LibrePodsService

/**
 * Says when hand-off couldn't put something right with the AirPods by itself ([Trouble]): "Your
 * AirPods are connected but not playing here", "Couldn't connect your AirPods to this phone".
 * Tapping it tries again; a second button opens Bluetooth settings. The same kind of trouble is
 * said at most once every [AGAIN_MS] for a pair, and taken away as soon as it's fixed.
 */
class HandoffTroubleNotice(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val shownAt = HashMap<String, Long>()
    private val showing = HashSet<String>()

    /** Shows [trouble] for the AirPods at [address]; null takes it away. */
    @Synchronized
    fun show(address: String, trouble: Trouble?, now: Long = System.currentTimeMillis()) {
        val id = ID + (address.hashCode() and 0xFFF)
        if (trouble == null) {
            if (showing.remove(address)) runCatching { manager.cancel(id) }
            return
        }
        val key = "$address/${trouble.kind}"
        if (now - (shownAt[key] ?: 0L) < AGAIN_MS) return
        shownAt[key] = now
        showing += address
        channel()
        val again = PendingIntent.getService(
            context, id,
            Intent(context, LibrePodsService::class.java)
                .setAction(LibrePodsIntents.ACTION_HANDOFF_TRY_AGAIN)
                .putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, address),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val bluetooth = PendingIntent.getActivity(
            context, id,
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle(trouble.title(DeviceKind.PHONE))
            .setContentText(trouble.text(DeviceKind.PHONE))
            .setStyle(Notification.BigTextStyle().bigText(trouble.text(DeviceKind.PHONE)))
            .setContentIntent(again)
            .addAction(Notification.Action.Builder(null, "Try again", again).build())
            .addAction(Notification.Action.Builder(null, "Open Bluetooth", bluetooth).build())
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(id, notice) }
    }

    private fun channel() {
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Earbuds that didn't come", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "When your AirPods couldn't be connected or brought to this phone by themselves"
        })
    }

    companion object {
        private const val CHANNEL = "handoff_trouble"
        private const val ID = 0x0D000
        const val AGAIN_MS = 10 * 60_000L
    }
}
