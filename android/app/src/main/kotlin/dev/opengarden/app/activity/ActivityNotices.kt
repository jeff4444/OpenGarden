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

import android.Manifest
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.FileProvider
import dev.opengarden.app.activity.ActivityNoticeRules.Tap
import dev.opengarden.app.pages.Receiving
import dev.opengarden.core.activity.Activities
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.ActivityWords
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import java.io.File
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * What the garden's other devices do with this phone, as notifications ([Activities]): "Jeff's
 * MacBook Pro sent you 3 files", "A message was sent from Jeff's MacBook Pro", quietly "Jeff's
 * MacBook Pro looked at your things", and while it lasts "… is copying 2 files from here". The
 * phone's screen, sound or camera on another device has its own notification
 * ([dev.opengarden.app.live.LiveNotice], with Stop): those aren't shown twice.
 *
 * Each activity is one notification, tagged with its key, so a new one with the key replaces it
 * and one that is over is taken away. Swiping one away, or tapping it, tells the hub it was seen
 * ([Activities.cleared]). Changes settle for a moment before they are shown ([ActivityChanges]).
 * The notifications name devices and files; the log says only what kind of thing happened.
 */
internal class ActivityNotices(private val context: Context, private val activities: Activities) {

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val worker = ScheduledThreadPoolExecutor(1) { Thread(it, "activity-notices").apply { isDaemon = true } }
    private val waiting = ActivityChanges()

    /** What is posted now, by key. Only the worker touches it. */
    private val posted = HashMap<String, ActivityNoticeRules.Posted>()

    init {
        // Notices from before the app last stopped: nothing will take them away now.
        worker.execute { runCatching { leftovers() } }
        activities.listen { key, activity ->
            if (waiting.put(key, activity)) worker.schedule({ runCatching { flush() }.onFailure { Log.w(TAG, "activity: ${it.javaClass.simpleName}") } }, SETTLE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun flush() {
        val now = System.currentTimeMillis()
        val changes = waiting.take()
        val changed = changes.mapTo(HashSet()) { it.first }
        // Tapped or swiped away since (a tap says nothing of itself): the hub forgets them too.
        // What changed under such a key is shown, or taken away, below.
        showing()?.let { showing ->
            for (key in ActivityNoticeRules.dismissed(posted, showing, now, SETTLE_MS * 4)) {
                if (key in changed) continue
                val gone = posted.remove(key) ?: continue
                Log.i(TAG, "activity: ${gone.activity.doing.name.lowercase()} was tapped or cleared")
                activities.cleared(key)
            }
        }
        for ((key, activity) in changes) {
            if (activity == null || !ActivityNoticeRules.shown(activity)) {
                posted.remove(key)?.let {
                    runCatching { manager.cancel(key, ID) }
                    Log.i(TAG, "activity: ${it.activity.doing.name.lowercase()} is over")
                }
                continue
            }
            post(key, activity, now)
        }
    }

    private fun post(key: String, activity: Activity, now: Long) {
        if (!allowed()) {
            posted.remove(key)
            return
        }
        channels()
        val before = posted[key]?.activity
        val builder = Notification.Builder(context, if (ActivityNoticeRules.quiet(activity)) QUIET else NOTICE)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle(activity.title)
            .setWhen(activity.at)
            .setShowWhen(true)
            .setCategory(if (activity.ongoing) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
            .setOnlyAlertOnce(!ActivityNoticeRules.alertsAgain(before, activity))
            .setDeleteIntent(broadcast(ActivityActions.CLEARED, key))
        tap(activity)?.let(builder::setContentIntent)
        activity.text?.let { text ->
            val names = ActivityNoticeRules.names(activity)
            builder.setContentText(text).setStyle(Notification.BigTextStyle().bigText(if (names.size > 1) ActivityWords.list(names) else text))
        }
        if (activity.ongoing) builder.setOngoing(true) else builder.setAutoCancel(true)
        // Stop, or Remove for a device that joined.
        if (activity.stoppable) builder.addAction(Notification.Action.Builder(null, activity.stopLabel, broadcast(ActivityActions.STOP, key)).build())
        try {
            manager.notify(key, ID, builder.build())
            posted[key] = ActivityNoticeRules.Posted(activity, now)
            Log.i(TAG, "activity: ${activity.doing.name.lowercase()}${if (activity.placed.size > 1) " (${activity.placed.size})" else ""}${if (before != null) ", updated" else ""}")
        } catch (e: Exception) {
            Log.i(TAG, "activity: not shown: ${e.javaClass.simpleName}")
        }
    }

    /** The notification permission, and the app's notifications not turned off. */
    private fun allowed(): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED && manager.areNotificationsEnabled()

    /** The keys of this app's activity notices still up, or null if Android won't say. */
    private fun showing(): Set<String>? = runCatching {
        manager.activeNotifications.filter { it.id == ID && it.tag != null }.mapTo(HashSet()) { it.tag }
    }.getOrNull()

    private fun leftovers() {
        for (notice in manager.activeNotifications) if (notice.id == ID) manager.cancel(notice.tag, ID)
    }

    // ---- What tapping opens

    private fun tap(activity: Activity): PendingIntent? {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).path
        val intent = when (val tap = ActivityNoticeRules.tap(activity, downloads)) {
            is Tap.File -> view(tap.path) ?: Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
            is Tap.Folder -> folder(tap.path) ?: Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
            Tap.Downloads -> Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
            Tap.App -> context.packageManager.getLaunchIntentForPackage(context.packageName)
        } ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** The file, with the app that opens it here, through the app's FileProvider (shared storage is in res/xml/file_paths.xml). */
    private fun view(path: String): Intent? = runCatching {
        val file = File(path)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, Receiving.mimeOf(file.name) ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.getOrNull()

    /** The folder, in the Files app. */
    private fun folder(path: String): Intent? {
        val id = ActivityNoticeRules.documentId(path, Environment.getExternalStorageDirectory().path) ?: return null
        val uri = DocumentsContract.buildDocumentUri(STORAGE, id)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
    }

    /** [what] for the notice with [key]: the key goes as the intent's data, so each notice has its own. */
    private fun broadcast(what: String, key: String): PendingIntent {
        val intent = Intent(context, ActivityActions::class.java).setAction(what).setData(Uri.fromParts(ActivityActions.SCHEME, key, null))
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun channels() {
        if (manager.getNotificationChannel(NOTICE) == null) {
            manager.createNotificationChannel(NotificationChannel(NOTICE, "What your other devices do here", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Files sent to this phone, and messages sent from it, by your other devices"
            })
        }
        if (manager.getNotificationChannel(QUIET) == null) {
            manager.createNotificationChannel(NotificationChannel(QUIET, "What your other devices look at here", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Quietly: your other devices opening this phone’s photos, files, contacts, notifications or messages, copying files off it, or answering its notifications"
            })
        }
    }

    companion object {
        private const val TAG = "OpenGarden"
        const val NOTICE = "activity"
        const val QUIET = "activity-quiet"

        /** Every activity notice has this id and its key as its tag. */
        const val ID = 0x6f67_0300

        private const val SETTLE_MS = 300L
        private const val STORAGE = "com.android.externalstorage.documents"
    }
}

/** An activity notice swiped away, or its Stop. */
class ActivityActions : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.data?.takeIf { it.scheme == SCHEME }?.schemeSpecificPart ?: return
        val activities = (context.applicationContext as LibrePodsApplication).garden.activities
        when (intent.action) {
            CLEARED -> activities.cleared(key)
            STOP -> {
                val pending = goAsync()
                // Off the main thread: stopping can talk to the garden.
                Thread {
                    try {
                        activities.stop(key)
                    } finally {
                        pending.finish()
                    }
                }.start()
            }
        }
    }

    companion object {
        const val SCHEME = "opengarden-activity"
        const val CLEARED = "dev.opengarden.activity.CLEARED"
        const val STOP = "dev.opengarden.activity.STOP"
    }
}
