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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import dev.opengarden.core.live.Kind
import me.kavishdevar.librepods.R

/**
 * The notification that stays while this phone sends or plays something live, with its Stop (or
 * Bring back): "Showing this phone on Jeff's MacBook Pro", "Playing on Jeff's MacBook Pro". It is a
 * foreground service's, because Android lets the phone keep sending in the background only then.
 */
class LiveNotice : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val doing = PhoneLive.of(this).doing.value
        if (doing.isEmpty()) {
            // Started to show something that has already ended: Android still wants the service in
            // the foreground once before it goes, or it ends the app.
            if (intent?.getBooleanExtra(FOREGROUND, false) == true) {
                runCatching {
                    channels(this)
                    startForeground(ID, Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_opengarden).setContentTitle("Stopping").build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                }
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (doing.any { it.projection }) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (doing.any { !it.sending }) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (doing.any { it.appCamera }) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        try {
            startForeground(ID, notification(this, doing), types)
        } catch (e: Exception) {
            // Android may refuse from the background; the session goes on, without its notification.
            Log.i(TAG, "live: no notification: ${e.javaClass.simpleName}")
            stopSelf()
        }
        // Screen sharing waits for this before it asks Android for the screen.
        PhoneLive.of(this).projection.inForeground()
        return START_NOT_STICKY
    }

    companion object {
        private const val TAG = "OpenGarden"
        private const val CHANNEL = "live"
        private const val FOREGROUND = "foreground"
        const val READY_CHANNEL = "live-ready"
        const val ID = 0x6f67_0200
        const val READY_ID = 0x6f67_0201
        const val LINK_ID = 0x6f67_0202

        fun channels(context: Context) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (notifications.getNotificationChannel(CHANNEL) == null) {
                notifications.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Showing and playing on your other devices", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "While this phone’s screen or sound is on another device, with Stop"
                    },
                )
            }
            if (notifications.getNotificationChannel(READY_CHANNEL) == null) {
                notifications.createNotificationChannel(
                    NotificationChannel(READY_CHANNEL, "Sent from your other devices", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "A computer’s screen ready to see, or a link sent here"
                    },
                )
            }
        }

        /** Shows [doing] (or takes the notification away), starting the service when something begins. */
        fun update(context: Context, doing: List<Doing>) {
            val intent = Intent(context, LiveNotice::class.java)
            if (doing.isEmpty()) {
                runCatching { context.startService(intent) } // it takes itself away
                return
            }
            channels(context)
            try {
                context.startForegroundService(intent.putExtra(FOREGROUND, true))
            } catch (e: Exception) {
                // From the background, when Android doesn't allow it: the notification alone.
                Log.i(TAG, "live: the notification's service couldn't start: ${e.javaClass.simpleName}")
                runCatching { context.getSystemService(NotificationManager::class.java).notify(ID, notification(context, doing)) }
            }
        }

        /** The newest thing done names the notification; the rest are counted. */
        fun notification(context: Context, doing: List<Doing>): Notification {
            val main = doing.last()
            val (title, text) = words(main)
            val more = doing.size - 1
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_opengarden)
                .setContentTitle(title)
                .setContentText(if (more > 0) "$text And ${if (more == 1) "one more" else "$more more"}." else text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            if (main.kind == Kind.APP && main.sending) {
                builder.addAction(action(context, LiveActions.BRING_BACK, main.session, "Bring back"))
                builder.addAction(action(context, LiveActions.PICTURE, main.session, "Show the picture too"))
            } else {
                builder.addAction(action(context, LiveActions.STOP, main.session, "Stop"))
            }
            return builder.build()
        }

        private fun words(doing: Doing): Pair<String, String> {
            val on = doing.deviceName
            val app = doing.appName ?: "The app"
            return when {
                !doing.sending -> "Playing $on’s sound" to "Its sound plays on this phone."
                doing.kind == Kind.APP -> "Playing on $on" to
                    if (doing.diverted) "$app’s sound is on $on. Calls and alarms stay on this phone."
                    else "$app’s sound plays on $on and on this phone."
                doing.kind == Kind.CAMERA -> "$on is using the camera" to "Stop when you’re done. The screen can stay off."
                doing.newDisplay -> "Showing apps on $on" to "They run on a separate screen, shown only on $on."
                doing.projection && doing.control -> "Showing this phone on $on" to "What’s on this screen is shown on $on, and it can use this phone. It stops when the phone locks."
                doing.projection -> "Showing this phone on $on" to "What’s on this screen is shown on $on. It stops when the phone locks."
                else -> "Showing this phone on $on" to "What’s on this screen is shown on $on."
            }
        }

        private fun action(context: Context, what: String, session: String, label: String): Notification.Action {
            val intent = Intent(context, LiveActions::class.java).setAction(what).putExtra(LiveActions.SESSION, session)
            val pending = PendingIntent.getBroadcast(context, (what + session).hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Action.Builder(null, label, pending).build()
        }
    }
}

/** The live notification's buttons. */
class LiveActions : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = intent.getStringExtra(SESSION) ?: return
        val live = PhoneLive.of(context)
        val pending = goAsync()
        // Off the main thread: stopping talks to the helper and the garden.
        Thread {
            try {
                when (intent.action) {
                    STOP, BRING_BACK -> live.stop(session)
                    PICTURE -> live.showPicture(session)
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val SESSION = "session"
        const val STOP = "dev.opengarden.live.STOP"
        const val BRING_BACK = "dev.opengarden.live.BRING_BACK"
        const val PICTURE = "dev.opengarden.live.PICTURE"
    }
}
