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

package dev.opengarden.core.activity

import dev.opengarden.core.AdmissionProof
import dev.opengarden.core.Removal
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What another device of the garden is doing with this one, for the person here to see at all
 * times: a device showing this screen or using this camera, playing this device's sound, using
 * it with the mouse and keys, opening its photos or texts, copying files off it, sending it files,
 * sending a text or replying to a notification from it.
 *
 * Raised where it happens (the device pages' server, the live sessions) and shown by each app in
 * its own way: a notification on a phone, a notification and a line in the panel on a Mac or PC.
 * The words are made here, once, so every device says the same thing.
 */
enum class Doing {
    /** Showing this device's screen there (a phone's screen, a computer's). Ongoing. */
    SCREEN,
    /** Playing this device's sound there (a phone's app). Ongoing. */
    SOUND,
    /** Using this device's camera. Ongoing. */
    CAMERA,
    /** Using this device with its mouse and keyboard, or by touch. Ongoing, beside [SCREEN]. */
    CONTROL,
    /** Copying files off this device, or opening one there. Ongoing while they go. */
    TAKING_FILES,
    /** Sent files here. Once. */
    SENT_FILES,
    /** Opened this device's photos, files, texts, contacts or notifications. Once, quietly. */
    LOOKED,
    /** Sent a text or an iMessage from this device. Once. */
    SENT_TEXT,
    /** Replied to, or pressed a button on, one of this device's notifications. Once, quietly. */
    ANSWERED_NOTIFICATION,
    /** A device joined the garden, let in by another member. Once, with Remove. */
    JOINED,
    /** This device took out a device that couldn't show it was let into the garden. Once. */
    TURNED_AWAY,
    /** This device's garden was merged into another, by one of its devices: it followed. Once. */
    MERGED,
}

/**
 * One thing to show. [key] stays the same while it is the same thing (the same session, the same
 * device sending files), so a new [Activity] with the key replaces what is shown, and [Activities.gone]
 * takes it away.
 */
data class Activity(
    val key: String,
    val device: String,
    val deviceName: String,
    val doing: Doing,
    val title: String,
    val text: String? = null,
    /** Shown until it is gone, and can't be swiped away while it lasts. */
    val ongoing: Boolean = false,
    /** Can be stopped from here ([Activities.stop]): a session, files being taken. */
    val stoppable: Boolean = false,
    /** Low priority: no sound, no banner where the platform has that choice. */
    val quiet: Boolean = false,
    /** For [Doing.SENT_FILES]: where they were put here, for an Open or Show button. */
    val placed: List<String> = emptyList(),
    val at: Long = System.currentTimeMillis(),
    /** What the button that stops it says, when it can be stopped: "Stop", or [ActivityWords.REMOVE] for a device that joined. */
    val stopLabel: String = ActivityWords.STOP,
)

fun interface ActivityListener {
    /** [activity] is new, or replaces the one with its key. Null: the one with [key] is over. */
    fun changed(key: String, activity: Activity?)
}

/**
 * The feed. Thread-safe; listeners hear on the caller's thread and must be quick.
 *
 * What would be noise is held back here, the same on every device: a device opening the same kind
 * of thing again within [LOOK_AGAIN_MS] says nothing new; files arriving from one device within
 * [GATHER_MS] of each other are one notice ("sent 3 files").
 */
class Activities(private val clock: () -> Long = System::currentTimeMillis) {
    private val listeners = CopyOnWriteArrayList<ActivityListener>()
    private val now = ConcurrentHashMap<String, Activity>()
    private val stoppers = ConcurrentHashMap<String, () -> Unit>()
    private val lastLook = ConcurrentHashMap<String, Long>()
    private val firstSent = ConcurrentHashMap<String, String>()

    fun listen(listener: ActivityListener): Closeable {
        listeners += listener
        for ((key, activity) in now) runCatching { listener.changed(key, activity) }
        return Closeable { listeners -= listener }
    }

    /** What is being shown now, ongoing or not yet cleared. */
    val current: List<Activity> get() = now.values.sortedByDescending { it.at }

    /** Shows [activity], replacing what has its key; [stop] is what Stop does, where it can be stopped. */
    fun show(activity: Activity, stop: (() -> Unit)? = null) {
        if (stop != null) stoppers[activity.key] = stop else stoppers.remove(activity.key)
        now[activity.key] = activity
        tell(activity.key, activity)
        forgetOld()
    }

    /**
     * Notices that are over (not ongoing) and that nobody shows or clears (notifications off, a
     * phone that never lets the person see them) aren't kept for ever: older than [KEEP_MS], or
     * beyond the newest [KEEP_COUNT], they are forgotten here without a word. What a platform
     * already shows stays shown until the person clears it.
     */
    private fun forgetOld() {
        val at = clock()
        // A device that joined keeps its Remove until the person clears it.
        val over = now.values.filter { !it.ongoing && it.doing != Doing.JOINED }.sortedByDescending { it.at }
        for ((index, activity) in over.withIndex()) {
            if (index >= KEEP_COUNT || at - activity.at > KEEP_MS) {
                now.remove(activity.key, activity)
                stoppers.remove(activity.key)
            }
        }
    }

    /** It is over. */
    fun gone(key: String) {
        stoppers.remove(key)
        if (now.remove(key) != null) tell(key, null)
    }

    /**
     * The person here pressed Stop on it (or Remove). A device that joined is taken out by it only
     * for [REMOVE_FOR_MS]: after that a stray press on a notice still shown just clears it, and the
     * device's own page, which asks first, is the way to take it out.
     */
    fun stop(key: String) {
        val activity = now[key]
        if (activity != null && !stoppable(activity, clock())) {
            stoppers.remove(key)
            gone(key)
            return
        }
        val stop = stoppers.remove(key)
        runCatching { stop?.invoke() }
        gone(key)
    }

    /** The person here cleared it (a notice that isn't ongoing): only forgotten, nothing is stopped. */
    fun cleared(key: String) {
        val activity = now[key] ?: return
        if (!activity.ongoing) gone(key)
    }

    // ---- What the pages' server says ---------------------------------------------------------

    /** [device] opened [what] here ("your photos"); said again only after [LOOK_AGAIN_MS]. */
    fun looked(device: String, name: String, what: String) {
        val key = "looked:$device:$what"
        val at = clock()
        val last = lastLook[key]
        if (last != null && at - last < LOOK_AGAIN_MS) return
        lastLook[key] = at
        // One notice per device, naming everything it opened lately.
        val earlier = now["looked:$device"]?.takeIf { at - it.at < LOOK_AGAIN_MS }
        val things = (earlier?.text?.removePrefix("Opened ")?.split(" and ", ", ").orEmpty() + what).distinct()
        show(Activity("looked:$device", device, name, Doing.LOOKED, ActivityWords.looked(name), "Opened " + ActivityWords.list(things), quiet = true, at = at))
    }

    /** A file from here started on its way to [device]; [count] files are going there now. */
    fun taking(device: String, name: String, count: Int, stop: (() -> Unit)? = null) {
        val key = "taking:$device"
        if (count <= 0) {
            gone(key)
            return
        }
        show(Activity(key, device, name, Doing.TAKING_FILES, ActivityWords.taking(name, count), null, ongoing = true, stoppable = stop != null, at = clock()), stop)
    }

    /** [file] (its name) arrived here from [device] and was put at [placedAt]. */
    fun sentFile(device: String, name: String, file: String, placedAt: String) {
        val key = "sent:$device"
        val at = clock()
        val earlier = now[key]?.takeIf { at - it.at < GATHER_MS }
        val placed = earlier?.placed.orEmpty() + placedAt
        val first = earlier?.let { firstSent[key] } ?: file
        firstSent[key] = first
        val text = if (placed.size == 1) file else "$first and ${placed.size - 1} more"
        show(Activity(key, device, name, Doing.SENT_FILES, ActivityWords.sentFiles(name, placed.size), text, placed = placed, at = at))
    }

    /** A text (or an iMessage, [imessage]) went to [to] from here, sent by [device]. */
    fun sentText(device: String, name: String, to: String?, imessage: Boolean) {
        show(Activity("text:$device:${clock()}", device, name, Doing.SENT_TEXT, ActivityWords.sentText(name, imessage), to?.let { "To $it" }, at = clock()))
    }

    /** [device] replied to, or pressed a button on, a notification here from [app]. */
    fun answered(device: String, name: String, app: String?, replied: Boolean) {
        show(Activity("answered:$device", device, name, Doing.ANSWERED_NOTIFICATION, ActivityWords.answered(name, replied), app, quiet = true, at = clock()))
    }

    // ---- What the garden itself says --------------------------------------------------------

    /**
     * [device] ([name]) joined the garden, let in by [byName] (null if this device doesn't know it)
     * [how] ([AdmissionProof]): said on every device but the one that let it in, with Remove,
     * which [remove] does. The person sees every device that comes in, whoever let it in.
     */
    fun joined(device: String, name: String, byName: String?, how: String, remove: () -> Unit) {
        show(
            Activity("joined:$device", device, name, Doing.JOINED, ActivityWords.joined(name), ActivityWords.addedBy(byName, how), stoppable = true, at = clock(), stopLabel = ActivityWords.REMOVE),
            remove,
        )
    }

    /** [device] isn't in the garden any more: a notice that it joined has nothing left to remove. */
    fun left(device: String) = gone("joined:$device")

    /**
     * This device's garden was merged into another by [by] ([byName]), and it followed: it is now
     * with [others] (their names). Said so a merge nobody here asked for (a member taken over) is
     * seen; Remove on the merging device's page takes it out.
     */
    fun merged(by: String, byName: String?, others: List<String>) {
        show(Activity("merged:$by", by, byName ?: "", Doing.MERGED, ActivityWords.merged(byName), ActivityWords.mergedWith(others), at = clock()))
    }

    /** This device took [device] ([name]) out, as it couldn't show it was let in ([why], one of [Removal]'s). */
    fun turnedAway(device: String, name: String, why: String) {
        gone("joined:$device")
        show(Activity("turned:$device", device, name, Doing.TURNED_AWAY, ActivityWords.turnedAway(name), ActivityWords.turnedAwayWhy(why), at = clock()))
    }

    private fun tell(key: String, activity: Activity?) {
        for (listener in listeners) runCatching { listener.changed(key, activity) }
    }

    companion object {
        /** How long a notice that a device joined can take it out with its Remove. */
        const val REMOVE_FOR_MS = 30 * 60_000L

        /** Whether [activity]'s Stop (or Remove) does anything at [at]: see [stop]. */
        fun stoppable(activity: Activity, at: Long): Boolean =
            activity.stoppable && (activity.doing != Doing.JOINED || at - activity.at <= REMOVE_FOR_MS)

        const val LOOK_AGAIN_MS = 30 * 60_000L
        const val GATHER_MS = 15_000L
        const val KEEP_MS = 6 * 60 * 60_000L
        const val KEEP_COUNT = 30
    }
}

/** The words, the same on every device. [here] is "this phone", "this Mac", "this PC". */
object ActivityWords {
    fun looked(device: String) = "$device looked at your things"

    fun taking(device: String, count: Int) =
        if (count == 1) "$device is copying a file from here" else "$device is copying $count files from here"

    fun sentFiles(device: String, count: Int) =
        if (count == 1) "$device sent you a file" else "$device sent you $count files"

    fun sentText(device: String, imessage: Boolean) =
        if (imessage) "An iMessage was sent from $device" else "A message was sent from $device"

    fun answered(device: String, replied: Boolean) =
        if (replied) "A notification was replied to from $device" else "A notification was answered from $device"

    /** The live sessions' words: what [device] is doing with [here]. */
    fun showing(device: String, here: String, control: Boolean) =
        if (control) "$device is showing and using $here" else "$device is showing $here’s screen"

    fun playing(device: String) = "Playing on $device"

    fun camera(device: String, here: String) = "$device is using $here’s camera"

    /** "Pixel 6a joined your garden". */
    fun joined(device: String) = "$device joined your garden"

    /** Who let it in, under [joined]: "Added by MacBook Pro". */
    fun addedBy(by: String?, how: String): String = when (how) {
        AdmissionProof.MERGE -> if (by != null) "Brought in by $by, with the rest of its garden" else "Brought in from another garden"
        AdmissionProof.KEY -> "Let in through a device on an older version"
        else -> if (by != null) "Added by $by" else "Added by another of your devices"
    }

    /** "Your garden was merged with another, by MacBook Pro". */
    fun merged(by: String?) = if (by != null) "Your garden was merged with another, by $by" else "Your garden was merged with another"

    /** "It now has Pixel 6a and Pixel Tablet too". */
    fun mergedWith(others: List<String>) = if (others.isEmpty()) "Your devices are all in one garden now" else "It now has ${list(others)} too"

    /** "Pixel 6a was taken out of your garden". */
    fun turnedAway(device: String) = "${device.ifEmpty { "A device" }} was taken out of your garden"

    fun turnedAwayWhy(why: String) = when (why) {
        Removal.FORGED -> "What it showed to join was forged"
        else -> "None of your devices could show it was let in"
    }

    /** The button that stops something. */
    const val STOP = "Stop"

    /** The button that takes a device that joined out again. */
    const val REMOVE = "Remove"

    fun list(things: List<String>): String = when (things.size) {
        0 -> ""
        1 -> things[0]
        2 -> "${things[0]} and ${things[1]}"
        else -> things.dropLast(1).joinToString(", ") + " and " + things.last()
    }

    /** Where a computer's panel lists them, above everything else while there are any. */
    const val HAPPENING = "Happening here"

    /** When a finished one happened: "just now", "5 minutes ago", "yesterday". */
    fun ago(at: Long, now: Long): String {
        val minutes = ((now - at) / 60_000).coerceAtLeast(0)
        return when {
            minutes < 1 -> "just now"
            minutes == 1L -> "a minute ago"
            minutes < 60 -> "$minutes minutes ago"
            minutes < 120 -> "an hour ago"
            minutes < 24 * 60 -> "${minutes / 60} hours ago"
            minutes < 48 * 60 -> "yesterday"
            else -> "${minutes / (24 * 60)} days ago"
        }
    }

    /** When an ongoing one began: "Started just now", "Started 5 minutes ago". */
    fun started(at: Long, now: Long) = "Started " + ago(at, now)
}
