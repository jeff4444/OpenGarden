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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.PageWords
import dev.opengarden.ui.ShareTarget
import dev.opengarden.ui.ShareTargets
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sending what another app shared, in the background: the share sheet hands it here and closes,
 * this copies it into OpenGarden's own folder (the sharing app's permission to read it lasts only
 * while this runs), queues it with the same transfers a device's page uses, and stays in the
 * foreground (Android lets a phone keep sending only then) until nothing of it is still going.
 * [ShareNotices] says how it goes.
 */
class ShareService : Service() {

    private val garden get() = (applicationContext as LibrePodsApplication).garden

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notices = garden.shareNotices
        val device = intent?.getStringExtra(EXTRA_DEVICE)
        val target = device?.let { id -> ShareTargets.of(garden.state.value, garden.services.pages).firstOrNull { it.id == id } }
        val shared = intent?.let(::shared).orEmpty()
        if (target == null || shared.isEmpty()) {
            // Android wants the service in the foreground once, even when there is nothing to do.
            runCatching { startForeground(ShareNotices.NOTHING, notices.nothing(target, device, garden.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }
            stopForeground(STOP_FOREGROUND_DETACH)
            stopIfIdle()
            return START_NOT_STICKY
        }
        val batch = notices.preparing(target, shared.size)
        try {
            startForeground(batch, notices.notification(batch), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            // Android may refuse from the background: it still goes, with the notification alone.
            Log.i(TAG, "share: not in the foreground: ${e.javaClass.simpleName}")
            notices.post(batch)
        }
        notices.onActive = { active -> if (active == null) stopIfIdle() else runCatching { startForeground(active, notices.notification(active), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) } }
        Thread({
            val files = runCatching { garden.shareCopies.copy(shared, contentResolver) }.getOrDefault(emptyList())
            if (files.isEmpty()) {
                notices.failed(batch, "Couldn’t read what was shared.")
            } else {
                val plan = ShareTargets.plan(target, files.map { it.name })
                val transfers = ShareTargets.send(garden.services.pages, target, files)
                garden.shareCopies.sent(transfers, files)
                notices.started(batch, transfers, plan.refused.size)
                Log.i(TAG, "share sheet: ${transfers.size} file(s) queued for a device ${if (target.here) "here" else "away"}")
            }
            // It may already be done; otherwise the notices say when it is.
            notices.changed()
        }, "share-copy").start()
        return START_NOT_STICKY
    }

    private fun stopIfIdle() {
        if (garden.shareNotices.active() != null) return
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    /** Android's time for sending in the background is up: what is left goes on as the app can. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    override fun onDestroy() {
        garden.shareNotices.onActive = null
        super.onDestroy()
    }

    /** What was handed over: files, or failing those, a piece of text. */
    private fun shared(intent: Intent): List<Shared> {
        val clip = intent.clipData
        val streams = (0 until (clip?.itemCount ?: 0)).mapNotNull { clip!!.getItemAt(it).uri }
        if (streams.isNotEmpty()) return streams.map { Shared.Stream(it) }
        val text = intent.getStringExtra(EXTRA_TEXT)?.takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(Shared.Text(text, intent.getStringExtra(EXTRA_SUBJECT)))
    }

    companion object {
        private const val TAG = "OpenGarden"
        const val EXTRA_DEVICE = "dev.opengarden.share.DEVICE"
        private const val EXTRA_TEXT = "dev.opengarden.share.TEXT"
        private const val EXTRA_SUBJECT = "dev.opengarden.share.SUBJECT"

        /**
         * Hands what [shared] holds to the service, for [device]. The streams go with their read
         * permission, which then lasts while the service runs rather than the share screen.
         */
        internal fun start(context: Context, shared: List<Shared>, device: String) {
            val intent = Intent(context, ShareService::class.java).putExtra(EXTRA_DEVICE, device)
            val streams = shared.filterIsInstance<Shared.Stream>().map { it.uri }
            if (streams.isNotEmpty()) {
                val clip = ClipData.newRawUri("shared", streams.first())
                streams.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                intent.clipData = clip
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                shared.filterIsInstance<Shared.Text>().firstOrNull()?.let {
                    intent.putExtra(EXTRA_TEXT, it.text).putExtra(EXTRA_SUBJECT, it.subject)
                }
            }
            context.startForegroundService(intent)
        }
    }
}

/**
 * The notification for each thing sent from the share sheet: "Sending to Pixel 10 Pro" with how
 * far it is (and Cancel), then "Sent to Pixel 10 Pro", "Waiting for Jeff's MacBook Pro" while it is
 * away, or "Couldn't send to …" with why and Try again. It follows the transfers themselves, so it
 * keeps up after the service has stopped (a device that was away coming back).
 */
internal class ShareNotices(private val context: Context, private val transfers: () -> List<Transfer>) {

    private class Batch(
        val id: Int,
        val target: ShareTarget,
        val count: Int,
        @Volatile var ids: List<String> = emptyList(),
        @Volatile var refused: Int = 0,
        @Volatile var problem: String? = null,
        @Volatile var ready: Boolean = false,
        /** What its notification last said, so it is posted again only when that changes (and one swiped away stays away). */
        @Volatile var shown: String? = null,
        /** Since when everything of it still to send has been paused (0: it isn't). */
        @Volatile var pausedSince: Long = 0L,
    )

    private val batches = ConcurrentHashMap<Int, Batch>()
    private val later = android.os.Handler(android.os.Looper.getMainLooper())
    private val next = AtomicInteger(0)
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    /** Hears which batch is still going, so the service stays in the foreground for it; null when none is. */
    @Volatile var onActive: ((Int?) -> Unit)? = null
    @Volatile private var lastActive: Int? = null

    /** A new batch for [target], being got ready. Returns its notification's id. */
    fun preparing(target: ShareTarget, count: Int): Int {
        channels()
        val id = BASE + (next.getAndIncrement() % 1000)
        batches[id] = Batch(id, target, count)
        return id
    }

    fun started(id: Int, sent: List<Transfer>, refused: Int) {
        val batch = batches[id] ?: return
        batch.ids = sent.map { it.id }
        batch.refused = refused
        batch.ready = true
        if (sent.isEmpty()) batch.problem = ShareTargets.said(batch.target, 0)
    }

    fun failed(id: Int, problem: String) {
        val batch = batches[id] ?: return
        batch.problem = problem
        batch.ready = true
    }

    /**
     * The batch still sending, if any: the one the service stays in the foreground for. One paused
     * for [PAUSED_HOLD] no longer counts: the phone doesn't stay in the foreground for a transfer
     * nobody resumes. Its notification stays, and resuming carries on as the app can.
     */
    fun active(): Int? {
        val all = transfers()
        val now = System.currentTimeMillis()
        return batches.values.filter { batch -> !batch.ready || ShareTargets.settled(all.filter { it.id in batch.ids }) == null && batch.problem == null }
            .filter { batch -> batch.pausedSince == 0L || now - batch.pausedSince < PAUSED_HOLD }
            .maxByOrNull { it.id }?.id
    }

    /** The transfers changed: every batch's notification follows. */
    fun changed() {
        val all = transfers()
        for (batch in batches.values) {
            if (!batch.ready) continue
            val mine = all.filter { it.id in batch.ids }
            val paused = mine.any { it.state == Transfer.State.PAUSED } &&
                mine.none { it.state == Transfer.State.QUEUED || it.state == Transfer.State.RUNNING }
            if (!paused) {
                batch.pausedSince = 0L
            } else if (batch.pausedSince == 0L) {
                batch.pausedSince = System.currentTimeMillis()
                // Nothing else changes while it stays paused: look again once the hold is over.
                later.postDelayed({ changed() }, PAUSED_HOLD + 1_000)
            }
            val settled = if (batch.problem != null) Transfer.State.FAILED else ShareTargets.settled(mine)
            if (settled == Transfer.State.CANCELLED) {
                manager.cancel(batch.id)
                batches.remove(batch.id)
                continue
            }
            val size = mine.sumOf { it.size.coerceAtLeast(0) }
            val shown = "$settled:${if (size > 0) mine.sumOf { it.done.coerceAtLeast(0) } * 50 / size else 0}"
            if (batch.shown != shown) {
                batch.shown = shown
                post(batch.id)
            }
            // Done, or failed with nothing to try again: nothing more will change it.
            if (settled == Transfer.State.DONE || (settled == Transfer.State.FAILED && mine.none { it.state == Transfer.State.FAILED })) batches.remove(batch.id)
        }
        val active = active()
        if (active != lastActive) {
            lastActive = active
            onActive?.invoke(active)
        }
    }

    fun post(id: Int) {
        runCatching { manager.notify(id, notification(id)) }
    }

    fun notification(id: Int): Notification {
        val batch = batches[id] ?: return Notification.Builder(context, PROGRESS).setSmallIcon(R.drawable.ic_opengarden).setContentTitle("Sending").build()
        val target = batch.target
        val mine = transfers().filter { it.id in batch.ids }
        val what = if (mine.isNotEmpty()) PageWords.things(mine.map { it.name }) else if (batch.count == 1) "1 file" else "${batch.count} files"
        val them = if (batch.count == 1) "it" else "them"
        val settled = if (batch.problem != null) Transfer.State.FAILED else if (batch.ready) ShareTargets.settled(mine) else null
        val builder = when (settled) {
            Transfer.State.DONE -> Notification.Builder(context, PROGRESS)
                .setContentTitle("Sent to ${target.name}")
                .setContentText(what + refusedWords(batch))
                .setAutoCancel(true)
            Transfer.State.WAITING_FOR_DEVICE -> Notification.Builder(context, PROGRESS)
                .setContentTitle("Waiting for ${target.name}")
                .setContentText("${target.name} is away. It gets $them when it’s back.")
                .setStyle(Notification.BigTextStyle().bigText("${target.name} is away. It gets $what when it’s back." + refusedWords(batch)))
                .addAction(action(batch, CANCEL, "Cancel"))
            Transfer.State.FAILED -> Notification.Builder(context, PROBLEMS)
                .setContentTitle("Couldn’t send to ${target.name}")
                .setContentText(batch.problem ?: mine.firstNotNullOfOrNull { it.problem } ?: "Try again when it’s nearby.")
                .setStyle(Notification.BigTextStyle().bigText(batch.problem ?: mine.firstNotNullOfOrNull { it.problem } ?: "Try again when it’s nearby."))
                .setAutoCancel(true)
                .also { if (batch.problem == null) it.addAction(action(batch, RETRY, "Try again")) }
            else -> {
                val size = mine.sumOf { it.size.coerceAtLeast(0) }
                val done = mine.sumOf { it.done.coerceAtLeast(0) }
                val percent = if (size > 0) (done * 100 / size).toInt().coerceIn(0, 100) else 0
                Notification.Builder(context, PROGRESS)
                    .setContentTitle("Sending to ${target.name}")
                    .setContentText(if (!batch.ready) "Getting $what ready…" else if (size > 0) "$what · $percent%" else what)
                    .setProgress(100, percent, !batch.ready || size <= 0)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .also { if (batch.ready) it.addAction(action(batch, CANCEL, "Cancel")) }
            }
        }
        return builder.setSmallIcon(R.drawable.ic_opengarden).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS).build()
    }

    private fun refusedWords(batch: Batch): String =
        if (batch.refused > 0) " ${if (batch.refused == 1) "One file was" else "${batch.refused} files were"} left out: ${batch.target.name} takes only photos and videos." else ""

    /** For a service that started with nothing to send: why. */
    fun nothing(target: ShareTarget?, device: String?, state: dev.opengarden.core.Member.State): Notification {
        channels()
        val name = state.devices.firstOrNull { it.id == device }?.name
        val words = when {
            target == null && name != null -> "$name doesn’t take files."
            target == null -> "That device isn’t in your garden any more."
            else -> "There was nothing to send."
        }
        return Notification.Builder(context, PROBLEMS).setSmallIcon(R.drawable.ic_opengarden).setContentTitle("Nothing was sent").setContentText(words).setAutoCancel(true).build()
    }

    private fun action(batch: Batch, what: String, label: String): Notification.Action {
        val intent = Intent(context, ShareActionReceiver::class.java).setAction(what).putExtra(ShareActionReceiver.BATCH, batch.id)
        val pending = PendingIntent.getBroadcast(context, batch.id * 4 + what.hashCode().and(3), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null, label, pending).build()
    }

    /** Cancel or Try again, from a notification. */
    fun act(id: Int, what: String, cancel: (String) -> Unit, retry: (String) -> Unit) {
        val batch = batches[id] ?: return
        val mine = transfers().filter { it.id in batch.ids }
        when (what) {
            CANCEL -> mine.filter { it.state !in setOf(Transfer.State.DONE, Transfer.State.CANCELLED) }.forEach { cancel(it.id) }
            RETRY -> mine.filter { it.state == Transfer.State.FAILED }.forEach { retry(it.id) }
        }
    }

    private fun channels() {
        val manager = manager
        if (manager.getNotificationChannel(PROGRESS) == null) {
            manager.createNotificationChannel(NotificationChannel(PROGRESS, "Sending to your other devices", NotificationManager.IMPORTANCE_LOW).apply {
                description = "What you send from the share sheet: how far it is, and when it has arrived"
            })
        }
        if (manager.getNotificationChannel(PROBLEMS) == null) {
            manager.createNotificationChannel(NotificationChannel(PROBLEMS, "Couldn’t send", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When something you sent from the share sheet didn’t arrive"
            })
        }
    }

    companion object {
        const val PROGRESS = "share-sending"
        const val PROBLEMS = "share-problems"
        const val CANCEL = "dev.opengarden.share.CANCEL"
        const val RETRY = "dev.opengarden.share.RETRY"
        private const val BASE = 0x6f67_0400
        const val NOTHING = BASE + 999
        /** How long the phone stays in the foreground for a transfer left paused. */
        const val PAUSED_HOLD = 10 * 60_000L
    }
}

/** Cancel and Try again on a sending notification. */
class ShareActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val garden = (context.applicationContext as LibrePodsApplication).garden
        val transfers = garden.services.pages.transfers
        garden.shareNotices.act(intent.getIntExtra(BATCH, -1), intent.action ?: return, transfers::cancel, transfers::retry)
    }

    companion object {
        const val BATCH = "batch"
    }
}
