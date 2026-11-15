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

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.LruCache
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Note
import dev.opengarden.core.pages.NoteAction
import dev.opengarden.core.pages.NotificationsSource
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import me.kavishdevar.librepods.LibrePodsApplication

/**
 * What is showing in the phone's notifications, through its notification listener: newest
 * first, with dismiss, the notification's own reply box and its buttons. Left out are the ones a
 * person doesn't read as news: ongoing ones (music, navigation, a running timer), the phone's
 * own, group summaries that only repeat their children, and OpenGarden's. Android hides one-time
 * codes and other sensitive text from listeners, and they stay hidden here.
 */
class PhoneNotifications(private val phone: PhoneSources) : NotificationsSource {

    private val context = phone.context
    private val component = ComponentName(context, PagesListener::class.java)

    fun allowed(): Boolean = context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)

    override fun readiness(): Pair<Readiness, String?> =
        if (allowed()) Readiness.READY to null
        else Readiness.NEEDS_PERMISSION to "Notifications need Notification access on ${phone.name()}"

    override fun abilities(): Set<String> = setOf(Abilities.REPLY)

    private fun listener(): PagesListener? {
        phone.need(this)
        val running = PagesListener.running
        // Allowed, but Android hasn't connected it yet (just allowed, or the app was updated).
        if (running == null) runCatching { NotificationListenerService.requestRebind(component) }
        return running
    }

    override fun list(): List<Note> {
        val listener = listener() ?: return emptyList()
        val showing = runCatching { listener.activeNotifications }.getOrNull().orEmpty()
        return showing.filter(::shown).sortedByDescending { it.postTime }.map(::note)
    }

    private fun find(key: String): Pair<PagesListener, StatusBarNotification> {
        val listener = listener() ?: throw ServiceError(ServiceError.Code.BUSY, "Notifications on ${phone.name()} are starting. Try again in a moment.")
        val found = runCatching { listener.getActiveNotifications(arrayOf(key)) }.getOrNull()?.firstOrNull()
            ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That notification is gone from ${phone.name()}.")
        return listener to found
    }

    override fun dismiss(key: String) {
        val (listener, _) = find(key)
        listener.cancelNotification(key)
    }

    override fun reply(key: String, action: Int, text: String) {
        val (_, sbn) = find(key)
        val button = sbn.notification.actions?.getOrNull(action) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That reply box is gone from ${phone.name()}.")
        val inputs = button.remoteInputs?.filter { it.allowFreeFormInput }.orEmpty()
        val input = inputs.firstOrNull() ?: throw ServiceError(ServiceError.Code.FAILED, "That button doesn’t take a reply.")
        // What the notification's own reply box would hand its app.
        val filled = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(arrayOf(input), filled, Bundle().apply { putCharSequence(input.resultKey, text) })
        RemoteInput.setResultsSource(filled, RemoteInput.SOURCE_FREE_FORM_INPUT)
        press(button.actionIntent, filled)
        Log.i(PhoneSources.TAG, "notifications: replied, ${text.length} characters")
    }

    override fun action(key: String, action: Int) {
        val (_, sbn) = find(key)
        val button = sbn.notification.actions?.getOrNull(action) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That button is gone from ${phone.name()}.")
        press(button.actionIntent, null)
    }

    private fun press(intent: PendingIntent?, filled: Intent?) {
        intent ?: throw ServiceError(ServiceError.Code.FAILED, "That button does nothing.")
        // A button that opens an app can only do so while OpenGarden may show over other apps.
        if (intent.isActivity && !Settings.canDrawOverlays(context)) {
            throw ServiceError(ServiceError.Code.FAILED, "That button opens an app, which Android only allows on ${phone.name()} itself.")
        }
        val options = ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
            .toBundle()
        try {
            intent.send(context, 0, filled, null, null, null, options)
        } catch (e: PendingIntent.CanceledException) {
            throw ServiceError(ServiceError.Code.NOT_FOUND, "That button no longer works on ${phone.name()}.", e)
        }
    }

    private val icons = LruCache<String, ByteArray>(64)

    override fun icon(app: String): ByteArray? {
        icons[app]?.let { return it }
        val drawable = runCatching { context.packageManager.getApplicationIcon(app) }.getOrNull()
            // An app this phone can't see the icon of: the small one from one of its notifications.
            ?: PagesListener.running?.let { listener ->
                runCatching { listener.activeNotifications }.getOrNull()?.firstOrNull { it.packageName == app }
                    ?.notification?.smallIcon?.loadDrawable(context)
            }
            ?: return null
        val bitmap = Bitmap.createBitmap(ICON, ICON, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, ICON, ICON)
        drawable.draw(Canvas(bitmap))
        return bitmap.png().also { icons.put(app, it) }
    }

    // ---- From the listener ----

    // The listener is called on the main thread; the work is done on the pages' own.
    internal fun posted(sbn: StatusBarNotification) {
        phone.worker.post { if (shown(sbn)) phone.out.notePosted(note(sbn)) }
    }

    internal fun removed(key: String) {
        phone.worker.post { phone.out.noteRemoved(key) }
    }

    private fun shown(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        if (sbn.packageName == context.packageName || sbn.packageName in SYSTEM) return false
        if (sbn.isOngoing || n.flags and (Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_GROUP_SUMMARY) != 0) return false
        if (n.category == Notification.CATEGORY_TRANSPORT || n.category == Notification.CATEGORY_PROGRESS) return false
        val extras = n.extras
        return extras.getCharSequence(Notification.EXTRA_TITLE) != null || extras.getCharSequence(Notification.EXTRA_TEXT) != null
    }

    private fun note(sbn: StatusBarNotification): Note {
        val n = sbn.notification
        val extras = n.extras
        fun text(key: String) = extras.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }?.take(MAX_TEXT)
        return Note(
            key = sbn.key,
            app = sbn.packageName,
            appName = appName(sbn.packageName),
            title = text(Notification.EXTRA_TITLE) ?: text(Notification.EXTRA_CONVERSATION_TITLE),
            text = text(Notification.EXTRA_BIG_TEXT) ?: text(Notification.EXTRA_TEXT),
            posted = sbn.postTime,
            actions = n.actions.orEmpty().mapIndexedNotNull { index, action ->
                val title = action.title?.toString()?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                NoteAction(index, title, reply = action.remoteInputs?.any { it.allowFreeFormInput } == true)
            },
            dismissable = sbn.isClearable,
        )
    }

    private val appNames = LruCache<String, String>(128)

    private fun appName(app: String): String = appNames[app] ?: runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(app, 0)).toString()
    }.getOrDefault(app).also { appNames.put(app, it) }

    private companion object {
        val SYSTEM = setOf("android", "com.android.systemui", "com.android.providers.downloads")
        const val ICON = 96
        const val MAX_TEXT = 2_000
    }
}

/**
 * The phone's notification listener, allowed under Notification access. It also lets the
 * overview see what is playing (media sessions are shown only to a listener).
 */
class PagesListener : NotificationListenerService() {

    private val pages get() = (applicationContext as LibrePodsApplication).garden.pages

    override fun onListenerConnected() {
        running = this
        Log.i(PhoneSources.TAG, "notification listener connected")
        pages.listenerChanged()
    }

    override fun onListenerDisconnected() {
        if (running === this) running = null
        Log.i(PhoneSources.TAG, "notification listener disconnected")
        pages.listenerChanged()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        pages.notifications.posted(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        pages.notifications.removed(sbn.key)
    }

    companion object {
        @Volatile var running: PagesListener? = null
            private set
    }
}
