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

package dev.opengarden.mac

import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.ActivityWords
import dev.opengarden.desktop.ActivityAnswers
import dev.opengarden.desktop.ActivityNotices
import dev.opengarden.desktop.DesktopActivities
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.File

/**
 * What other devices do with this Mac, as OpenGarden's own notifications ([ActivityNotices] says
 * which): each one once as it starts, Stop on the ones that can be stopped, Show in Finder on
 * files sent here, quiet ones without sound or banner. macOS keeps no notification on screen
 * while something goes on: the panel does.
 *
 * They are posted by OpenGarden Notices (mac/notices), a small app of its own inside
 * OpenGarden.app (Contents/Helpers), called OpenGarden and with its icon, which asks the person
 * the first time. Not by the app or its native layer: the JVM's menu bar mark (java.awt.TrayIcon)
 * made OpenGarden an old kind of notification client as it started, and macOS goes on refusing
 * the new kind in its name ("Notifications are not allowed for this application") on a Mac that
 * has run it, even now that [AppKit.noOldNotifications] keeps the mark from registering.
 *
 * Notices is started with the first notification, and again if it has stopped (at most every few
 * seconds). What the person does with a notification goes to [answers]; why one couldn't be
 * shown, and what Notices says went wrong, to [log].
 */
class MacNotices(
    /** OpenGarden Notices' program; when it isn't there nothing is shown. */
    private val program: File?,
    private val log: File?,
    /** For tests: notifications go quietly to Notification Center, without asking anyone. */
    private val provisional: Boolean = false,
) : Closeable {
    /** Where Stop, Show in Finder, a press on a notification and its closing go. */
    @Volatile var answers: ActivityAnswers? = null

    private val noticing = ActivityNotices(post = ::post, remove = ::remove)
    @Volatile private var notices: Native? = null
    @Volatile private var startedAt = 0L

    /** A change of the activity feed: see [dev.opengarden.desktop.Host.notify]. */
    fun changed(key: String, activity: Activity?) = noticing.changed(key, activity)

    private fun post(activity: Activity, again: Boolean) {
        val layer = current() ?: return
        layer.tell("notice.post") {
            put("key", activity.key)
            put("title", activity.title)
            activity.text?.let { put("body", it) }
            put("quiet", activity.quiet)
            // In the place of the one shown (more files): it says so without ringing again.
            put("silent", again)
            put("thread", "device:" + activity.device)
            when {
                activity.stoppable -> {
                    // Stop, or Remove for a device that joined: a button of its own, since Notices
                    // keeps one title per button.
                    put("button", if (activity.stopLabel == ActivityWords.REMOVE) "remove" else "stop")
                    put("buttonTitle", activity.stopLabel)
                }
                DesktopActivities.files(activity).isNotEmpty() -> {
                    put("button", "show")
                    put("buttonTitle", "Show in Finder")
                }
            }
        }
    }

    private fun remove(key: String) {
        current()?.tell("notice.remove") { put("key", key) }
    }

    /** Notices as it runs, started if it isn't. Only told things, never waited for: the feed's thread mustn't be held up. */
    private fun current(): Native? {
        notices?.takeIf { !it.stopped }?.let { return it }
        synchronized(this) {
            notices?.takeIf { !it.stopped }?.let { return it }
            val now = System.currentTimeMillis()
            if (now - startedAt < RESTART_AFTER_MS) return null
            startedAt = now
            val binary = program?.takeIf { it.canExecute() } ?: return null
            val fresh = Native.start(binary, log) ?: return null
            fresh.on("notice.answered") { said ->
                val key = said["key"]?.jsonPrimitive?.content ?: return@on
                val answers = answers ?: return@on
                when (said["action"]?.jsonPrimitive?.content) {
                    "stop", "remove" -> answers.stop(key)
                    "show" -> answers.show(key)
                    "open" -> answers.open(key)
                    "dismissed" -> answers.cleared(key)
                }
            }
            fresh.on("notice.trouble") { said ->
                val why = said["why"]?.jsonPrimitive?.content ?: return@on
                note(why)
            }
            if (provisional) fresh.tell("notice.allow") { put("provisional", true) }
            notices?.close()
            notices = fresh
            return fresh
        }
    }

    /** Stops Notices (the notifications it posted stay); it starts again with the next one. */
    override fun close() {
        notices?.close()
    }

    private fun note(what: String) {
        val file = log ?: return
        runCatching { file.appendText("${java.time.LocalDateTime.now().withNano(0)} $what\n") }
    }

    companion object {
        private const val RESTART_AFTER_MS = 5_000L

        /**
         * Where OpenGarden Notices is: -Dopengarden.notices, or inside the app beside the native
         * layer (OpenGarden.app/Contents/Helpers/OpenGarden Notices.app).
         */
        fun program(): File? {
            System.getProperty("opengarden.notices")?.let { return File(it) }
            val contents = System.getProperty("opengarden.native")?.let(::File)?.parentFile?.parentFile ?: return null
            return File(contents, "Helpers/OpenGarden Notices.app/Contents/MacOS/OpenGarden Notices")
        }
    }
}
