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

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R

/**
 * The question put to the person here the first time a device of the garden sends a text through
 * this phone ([TextSenders]): a notification with Don't allow and Allow, one per device. Swiping
 * it away answers nothing: the text waiting on it fails, and the next one asks again.
 */
internal class TextSenderQuestions(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** Asks whether [device], called [name], may send texts from here. False if nothing can be shown. */
    fun ask(device: String, name: String): Boolean {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED || !manager.areNotificationsEnabled()) {
            Log.i(PhoneSources.TAG, "texts: a device asked to send a text, and notifications are off: nobody can say yes")
            return false
        }
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Asked before another device sends a text", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "The first time one of your other devices sends a text through this phone, you’re asked here"
            })
        }
        val text = "It’s sending one now, and texts it sends go out from this phone as yours. You can change this later on its page in OpenGarden."
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle("Let $name send texts from this phone?")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setTimeoutAfter(ASKED_MS)
            .setDeleteIntent(answer(device, null))
            .addAction(Notification.Action.Builder(null, "Don’t allow", answer(device, false)).build())
            .addAction(Notification.Action.Builder(null, "Allow", answer(device, true)).build())
            .build()
        return try {
            manager.notify(device, ID, notification)
            Log.i(PhoneSources.TAG, "texts: asking whether a device may send texts from here")
            true
        } catch (e: Exception) {
            Log.i(PhoneSources.TAG, "texts: the question couldn't be shown: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Takes the question about [device] away. */
    fun cancel(device: String) {
        runCatching { manager.cancel(device, ID) }
    }

    private fun answer(device: String, allow: Boolean?): PendingIntent {
        val intent = Intent(context, TextSenderAnswers::class.java)
            .setAction(when (allow) { true -> TextSenderAnswers.ALLOW; false -> TextSenderAnswers.DENY; null -> TextSenderAnswers.DISMISS })
            .setData(Uri.fromParts(TextSenderAnswers.SCHEME, device, null))
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** The answers, kept in the app's own preferences by device id. */
    class Kept(private val prefs: SharedPreferences) : TextSenders.Store {
        override fun get(device: String): Boolean? = if (prefs.contains(device)) prefs.getBoolean(device, false) else null

        override fun set(device: String, allowed: Boolean?) {
            prefs.edit().apply { if (allowed == null) remove(device) else putBoolean(device, allowed) }.apply()
        }
    }

    companion object {
        private const val CHANNEL = "texts-senders"
        /** Every question has this id, and the device's id as its tag. */
        const val ID = 0x6f67_0500
        /** A question nobody answers goes after this long; the next text asks again. */
        private const val ASKED_MS = 10 * 60_000L
    }
}

/** Allow or Don't allow on a text question, or the question swiped away. Only the app's own notifications reach it. */
class TextSenderAnswers : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val device = intent.data?.takeIf { it.scheme == SCHEME }?.schemeSpecificPart ?: return
        val senders = (context.applicationContext as LibrePodsApplication).garden.pages.messages.senders
        when (intent.action) {
            ALLOW -> senders.answered(device, true)
            DENY -> senders.answered(device, false)
            else -> senders.dismissed(device)
        }
        // A button leaves its notification up: it goes once answered.
        if (intent.action != DISMISS) context.getSystemService(NotificationManager::class.java)?.cancel(device, TextSenderQuestions.ID)
        Log.i(PhoneSources.TAG, "texts: a device's sending was ${when (intent.action) { ALLOW -> "allowed"; DENY -> "refused"; else -> "left unanswered" }}")
    }

    companion object {
        const val SCHEME = "opengarden-texts"
        const val ALLOW = "dev.opengarden.texts.ALLOW"
        const val DENY = "dev.opengarden.texts.DENY"
        const val DISMISS = "dev.opengarden.texts.DISMISS"
    }
}
