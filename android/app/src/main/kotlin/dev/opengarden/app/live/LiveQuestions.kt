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

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.LiveService
import dev.opengarden.core.live.Question
import dev.opengarden.ui.PageWords
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R

/**
 * The questions put to the person at this phone before another device sees or uses it
 * ([Live.questions], security #6), as notifications that ask: Don't allow and Allow. Swiping one
 * away is a no, and one nobody answers goes after a minute, as a no. Without the notification
 * permission nothing can be asked, so nothing is shown: every question then ends as a no.
 */
internal class LiveQuestions(private val context: Context, live: Live) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    /** The questions posted now, by id. */
    private val posted = HashSet<String>()

    init {
        live.listen(object : LiveListener {
            override fun questionsChanged(questions: List<Question>) = shown(questions)
        })
    }

    /** Debug builds' QuestionProbe: shows [questions] as if the garden had put them. */
    internal fun showForProbe(questions: List<Question>) = shown(questions)

    @Synchronized
    private fun shown(questions: List<Question>) {
        val now = questions.map { it.id }.toSet()
        for (gone in posted - now) runCatching { manager.cancel(gone, ID) }
        posted.retainAll(now)
        for (question in questions) if (posted.add(question.id)) post(question)
    }

    private fun post(question: Question) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED || !manager.areNotificationsEnabled()) {
            Log.i(TAG, "live: a device asked to see this phone, and notifications are off: nobody can say yes")
            return
        }
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Asked before your other devices see this phone", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Before another of your devices sees this phone’s screen or camera, or uses it, you’re asked here"
            })
        }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle(PageWords.question(question, "this phone"))
            .setContentText(PageWords.questionLine(question))
            .setStyle(Notification.BigTextStyle().bigText(PageWords.questionLine(question)))
            .setCategory(Notification.CATEGORY_CALL)
            .setTimeoutAfter(LiveService.ASKED_MS)
            .setDeleteIntent(answer(question.id, false))
            .addAction(Notification.Action.Builder(null, "Don’t allow", answer(question.id, false)).build())
            .addAction(Notification.Action.Builder(null, "Allow", answer(question.id, true)).build())
            .build()
        try {
            manager.notify(question.id, ID, notification)
            Log.i(TAG, "live: asking whether a device may ${if (question.control) "see and use" else "see"} this phone (${question.kind.name.lowercase()})")
        } catch (e: Exception) {
            Log.i(TAG, "live: the question couldn't be shown: ${e.javaClass.simpleName}")
        }
    }

    private fun answer(question: String, allow: Boolean): PendingIntent {
        val intent = Intent(context, LiveQuestionAnswers::class.java)
            .setAction(if (allow) LiveQuestionAnswers.ALLOW else LiveQuestionAnswers.DENY)
            .setData(Uri.fromParts(LiveQuestionAnswers.SCHEME, question, null))
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        private const val TAG = "OpenGarden"
        private const val CHANNEL = "live-questions"
        /** Every question's notification has this id, and the question's id as its tag. */
        const val ID = 0x6f67_0400
    }
}

/** A question's Allow or Don't allow, or its notification swiped away. Only the app's own notifications reach it. */
class LiveQuestionAnswers : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val question = intent.data?.takeIf { it.scheme == SCHEME }?.schemeSpecificPart ?: return
        val allow = intent.action == ALLOW
        context.getSystemService(NotificationManager::class.java)?.cancel(question, LiveQuestions.ID)
        (context.applicationContext as LibrePodsApplication).garden.live.answer(question, allow)
    }

    companion object {
        const val SCHEME = "opengarden-question"
        const val ALLOW = "dev.opengarden.live.ALLOW"
        const val DENY = "dev.opengarden.live.DENY"
    }
}
