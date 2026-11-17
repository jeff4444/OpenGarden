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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Question
import me.kavishdevar.librepods.LibrePodsApplication

/**
 * Debug builds only: the question asked before another device sees this phone (LiveQuestions),
 * with a made-up device, so its notification and buttons can be tried without one. Logs under
 * QuestionProbe; an answer goes to the live service, which has no such question and ignores it.
 *
 *   adb shell am broadcast -n dev.opengarden.dev/dev.opengarden.app.live.QuestionProbe -es what see|use|camera|clear
 */
class QuestionProbe : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val questions = (context.applicationContext as LibrePodsApplication).garden.liveQuestions
        val what = intent.getStringExtra("what") ?: "see"
        val question = Question(
            id = "probe-$what",
            device = "00000000000000000000000000000000",
            name = "Jeff’s MacBook Pro",
            kind = if (what == "camera") Kind.CAMERA else Kind.SCREEN,
            control = what == "use",
            remember = intent.getStringExtra("every") == null,
            since = System.currentTimeMillis(),
        )
        questions.showForProbe(if (what == "clear") emptyList() else listOf(question))
        Log.i("QuestionProbe", if (what == "clear") "cleared" else "asked: ${question.id}")
    }
}
