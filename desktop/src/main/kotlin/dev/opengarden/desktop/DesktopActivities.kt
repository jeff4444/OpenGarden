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

package dev.opengarden.desktop

import dev.opengarden.core.Member
import dev.opengarden.core.activity.Activities
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.ActivityWords
import dev.opengarden.core.activity.Doing
import dev.opengarden.core.activity.follow
import dev.opengarden.core.live.Live
import dev.opengarden.core.pages.DeviceServices
import java.io.Closeable
import java.io.File
import kotlin.concurrent.thread

/**
 * What the person here did with a notification of an activity (see [Host.notify]), told back by
 * the platform. Each takes the activity's key; any thread will do.
 */
interface ActivityAnswers {
    /** Stop was pressed on one that can be stopped: the session ends. */
    fun stop(key: String)

    /** Show in Finder (or Explorer) was pressed on files sent here: their folder opens, with one chosen. */
    fun show(key: String)

    /** The notification itself was pressed: the panel opens, with everything happening here at its top. */
    fun open(key: String)

    /**
     * It was closed or swiped away. What is over is forgotten here too (it leaves the panel);
     * what still goes on stays there until it ends.
     */
    fun cleared(key: String)
}

/**
 * Which of the feed's changes a computer's notifications show, the same on a Mac and a PC. Their
 * notifications can't stay on screen the way a phone's ongoing ones do, so each activity is shown
 * once, as it starts, and the panel keeps it in view while it lasts. One that isn't ongoing is
 * shown again, in the place of the first, when there is more in it (another file sent, something
 * else looked at); an ongoing one again only when what it does changes. Each is taken away when
 * it is over or cleared.
 *
 * [post] shows an activity, or (again) replaces the one shown with its key, which shouldn't make
 * a sound a second time: ten photos arriving together ring once. [remove] takes one away. Called
 * on the thread that changed the feed: neither may wait long.
 */
class ActivityNotices(private val post: (activity: Activity, again: Boolean) -> Unit, private val remove: (String) -> Unit) {
    private val shown = HashMap<String, Activity>()

    @Synchronized
    fun changed(key: String, activity: Activity?) {
        if (activity == null) {
            if (shown.remove(key) != null) remove(key)
            return
        }
        val before = shown.put(key, activity)
        val worth = when {
            before == null -> true
            activity.ongoing -> before.doing != activity.doing
            else -> before.title != activity.title || before.text != activity.text
        }
        if (worth) post(activity, before != null)
    }
}

/**
 * What other devices are doing with this computer: the one feed ([feed]) that its device services
 * and live sessions raise, the panel shows and the platform's notifications ([Host.notify]) tell,
 * and what the person answers from those notifications.
 */
class DesktopActivities(
    private val host: Host,
    /** Shows a file in its folder (Finder, Explorer). */
    private val reveal: (File) -> Unit,
    /** Opens the menu bar panel, as a notification was pressed. */
    private val opened: () -> Unit,
) : ActivityAnswers {
    val feed = Activities()

    /**
     * Gives [host] the answers, then tells it every change; makes [services] raise what other
     * devices do through the pages, and follows [live]'s sessions that send from here. [here] is
     * "this Mac" or "this PC"; [names] names a device by its id.
     */
    fun start(services: DeviceServices, live: Live, here: String, member: Member, names: (String) -> String?): Closeable {
        host.activityAnswers(this)
        val telling = feed.listen { key, activity -> runCatching { host.notify(key, activity) } }
        services.activities = feed
        // Every device that joins the garden, with Remove; every device this computer turns away.
        val joining = feed.follow(member)
        val following = feed.follow(live, here, names)
        return Closeable {
            joining.close()
            following.close()
            services.activities = null
            telling.close()
        }
    }

    override fun stop(key: String) {
        said("stop", key)
        feed.stop(key)
    }

    override fun show(key: String) {
        said("show", key)
        files(feed.current.firstOrNull { it.key == key }).firstOrNull()?.let(reveal)
    }

    override fun open(key: String) {
        said("open", key)
        opened()
    }

    override fun cleared(key: String) {
        said("cleared", key)
        feed.cleared(key)
    }

    /** For tests: what the person answered, as the app heard it. */
    private fun said(what: String, key: String) {
        if (debug) println("ACTIVITY-ANSWER $what $key")
    }

    /**
     * For trying the notifications and the panel out on a real app (-Dopengarden.debug=true): a
     * file named "activity" beside the garden is read, deleted, and each of its lines raises a
     * made-up activity, as if a device named "Test phone" (or the name after the word) did it:
     *
     *     screen | control | sound | camera [name]   a session sending from here starts (Stop ends it)
     *     end screen | control | sound | camera      it ends
     *     taking N [name]                            N files being copied off here; taking 0 ends it
     *     files N [name]                             N files arrive (made in the folder's debug-sent)
     *     looked photos | files | messages | contacts | notifications [name]
     *     text [name]   answered [name]              a message sent, a notification answered
     *     open                                       as if a notification was pressed
     *     clear                                      everything goes
     *
     * What happens is printed: ACTIVITY-SHOWN, ACTIVITY-GONE, ACTIVITY-STOPPED, ACTIVITY-ANSWER.
     */
    fun debug(folder: File, here: String): Closeable {
        val printing = feed.listen { key, activity -> println(if (activity == null) "ACTIVITY-GONE $key" else "ACTIVITY-SHOWN $key ${activity.title}") }
        val reading = thread(name = "activity-debug", isDaemon = true) {
            val ask = File(folder, "activity")
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(500)
                } catch (e: InterruptedException) {
                    break
                }
                if (!ask.exists()) continue
                val lines = runCatching { ask.readLines() }.getOrDefault(emptyList())
                ask.delete()
                for (line in lines) runCatching { feedLine(line.trim(), folder, here) }.onFailure { println("ACTIVITY-FAILED $line: $it") }
            }
        }
        return Closeable {
            reading.interrupt()
            printing.close()
        }
    }

    private fun feedLine(line: String, folder: File, here: String) {
        val words = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val what = words.firstOrNull()?.lowercase() ?: return
        fun name(from: Int) = words.drop(from).joinToString(" ").ifEmpty { "Test phone" }
        fun device(name: String) = "debug-" + name.lowercase().replace(' ', '-')
        fun stopping(key: String): () -> Unit = { println("ACTIVITY-STOPPED $key") }
        when (what) {
            "screen", "control", "sound", "camera" -> {
                val name = name(1)
                val key = "debug:$what"
                val activity = when (what) {
                    "camera" -> Activity(key, device(name), name, Doing.CAMERA, ActivityWords.camera(name, here), null, ongoing = true, stoppable = true)
                    "sound" -> Activity(key, device(name), name, Doing.SOUND, ActivityWords.playing(name), "Its sound is quiet here", ongoing = true, stoppable = true)
                    else -> Activity(key, device(name), name, if (what == "control") Doing.CONTROL else Doing.SCREEN, ActivityWords.showing(name, here, what == "control"), null, ongoing = true, stoppable = true)
                }
                feed.show(activity, stopping(key))
            }
            "end" -> feed.gone("debug:" + (words.getOrNull(1)?.lowercase() ?: return))
            "taking" -> {
                val count = words.getOrNull(1)?.toIntOrNull() ?: 1
                val name = name(2)
                feed.taking(device(name), name, count, stopping("taking:" + device(name)))
            }
            "files" -> {
                val count = words.getOrNull(1)?.toIntOrNull() ?: 1
                val name = name(2)
                val into = File(folder, "debug-sent").apply { mkdirs() }
                repeat(count) {
                    val file = File(into, "IMG_${(System.currentTimeMillis() % 10_000).toString().padStart(4, '0')}_${it + 1}.jpg").apply { writeText("made up for a test\n") }
                    feed.sentFile(device(name), name, file.name, file.absolutePath)
                }
            }
            "looked" -> {
                val thing = words.getOrNull(1)?.lowercase() ?: "photos"
                val name = name(2)
                feed.looked(device(name), name, "your $thing")
            }
            "text" -> name(1).let { feed.sentText(device(it), it, "Sam", imessage = false) }
            "answered" -> name(1).let { feed.answered(device(it), it, "Messages", replied = true) }
            "open" -> opened()
            "clear" -> feed.current.forEach { feed.gone(it.key) }
            else -> println("ACTIVITY-FAILED $line: no such activity")
        }
    }

    companion object {
        private val debug = System.getProperty("opengarden.debug") == "true"

        /**
         * The files [activity] put here that are still where they were put, for Show in Finder.
         * Photos added to a library have no such file, and nothing to show.
         */
        fun files(activity: Activity?): List<File> =
            activity?.takeIf { it.doing == Doing.SENT_FILES }?.placed.orEmpty().map(::File).filter { it.isAbsolute && it.isFile }
    }
}
