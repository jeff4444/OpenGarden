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

import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.Doing

/*
 * The activity notifications' rules that need nothing of Android, for the unit tests: which
 * activities the phone shows (the live ones have a notification of their own), how loudly,
 * whether an update sounds again, what tapping one opens, which were tapped or swiped away, and
 * the changes waiting to be shown. ActivityNotices does the rest.
 */

internal object ActivityNoticeRules {

    /**
     * Shown already by the notification that stays while this phone sends something live
     * ([dev.opengarden.app.live.LiveNotice]), with its Stop or Bring back: not shown twice.
     */
    val LIVE = setOf(Doing.SCREEN, Doing.SOUND, Doing.CAMERA, Doing.CONTROL)

    fun shown(activity: Activity): Boolean = activity.doing !in LIVE

    /**
     * On the quiet channel: no sound, no banner. What lasts (files being copied off here) is
     * quiet too: it is there to be seen while it goes, not heard each time its count changes.
     */
    fun quiet(activity: Activity): Boolean = activity.quiet || activity.ongoing

    /**
     * Whether [now], replacing [before] (what its key showed, null if nothing still shows), sounds
     * again. Files gathered into the notice that is out ("sent you 2 files", then 3) don't; files
     * sent later, a new notice under the same key, do. Other updates don't.
     */
    fun alertsAgain(before: Activity?, now: Activity): Boolean = when {
        before == null -> true
        now.doing == Doing.SENT_FILES -> !(now.placed.size > before.placed.size && now.placed.subList(0, before.placed.size) == before.placed)
        else -> false
    }

    /** What tapping a notice opens. */
    sealed interface Tap {
        /** The one file sent, with the app that opens it here. */
        data class File(val path: String) : Tap

        /** The one folder they were all put in, in the Files app. */
        data class Folder(val path: String) : Tap

        /** Downloads, in the Files app. */
        data object Downloads : Tap

        /** OpenGarden. */
        data object App : Tap
    }

    /**
     * Files sent here open the file, if one was sent, or else where they were put: Downloads,
     * where they go unless the sender chose otherwise, or the one other folder they all went to.
     * Anything else opens OpenGarden. [downloads] is the phone's Download folder.
     */
    fun tap(activity: Activity, downloads: String): Tap {
        val placed = activity.placed
        if (activity.doing != Doing.SENT_FILES || placed.isEmpty()) return Tap.App
        if (placed.size == 1) return Tap.File(placed[0])
        val folder = placed.map { it.substringBeforeLast('/', "") }.distinct().singleOrNull()
        return if (folder.isNullOrEmpty() || folder == downloads.trimEnd('/')) Tap.Downloads else Tap.Folder(folder)
    }

    /**
     * [folder] as a document of Android's own storage provider ("primary:Pictures/OpenGarden"),
     * which the Files app opens, if it lies in the shared storage at [storage].
     */
    fun documentId(folder: String, storage: String): String? {
        val root = storage.trimEnd('/')
        val path = folder.trimEnd('/')
        if (path == root) return "primary:"
        if (!path.startsWith("$root/")) return null
        return "primary:" + path.removePrefix("$root/")
    }

    /** The names of the files sent, for the notice's longer text. */
    fun names(activity: Activity): List<String> = activity.placed.map { it.substringAfterLast('/') }

    /** A notice posted for [activity] at [at]. */
    class Posted(val activity: Activity, val at: Long)

    /**
     * The keys of what was posted that no longer shows: tapped (which says nothing of itself) or
     * swiped away. Only what was posted at least [settle] ms before [now] counts; Android takes a
     * moment to show what it is given.
     */
    fun dismissed(posted: Map<String, Posted>, showing: Set<String>, now: Long, settle: Long): List<String> =
        posted.filter { (key, it) -> key !in showing && now - it.at >= settle }.keys.toList()
}

/**
 * Changes waiting to be shown: the newest for each key. What comes and goes within a moment (a
 * photo opened full size, copied off here in a blink) is never shown, and a quick run of changes
 * is one update, so Android's limit on updates a second isn't reached.
 */
internal class ActivityChanges {
    private val waiting = LinkedHashMap<String, Activity?>()

    /** Notes a change (null: it is over). True if nothing was waiting: the caller arranges a [take]. */
    @Synchronized
    fun put(key: String, activity: Activity?): Boolean {
        val first = waiting.isEmpty()
        waiting.remove(key)
        waiting[key] = activity
        return first
    }

    /** Everything waiting, oldest change first, and nothing waits any more. */
    @Synchronized
    fun take(): List<Pair<String, Activity?>> = waiting.entries.map { it.key to it.value }.also { waiting.clear() }
}
