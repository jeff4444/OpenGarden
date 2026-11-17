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

package dev.opengarden.ui

import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Session
import dev.opengarden.core.pages.Access
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Ringer
import dev.opengarden.core.pages.Service
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** How device pages say things, so every device says them alike. See the plan's "States, in words". */
object PageWords {

    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    private val dayMonth = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
    private val dayMonthYear = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
    private val longDay = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH)
    private val longDayYear = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)
    private val weekday = DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH)

    // ---- Amounts ----

    /** "2,431". */
    fun count(n: Int): String = String.format(Locale.ENGLISH, "%,d", n)

    /** A file's size, as Finder says it: "4 KB", "3.1 MB", "38.4 MB", "412 GB". */
    fun size(bytes: Long): String = when {
        bytes < 1_000 -> if (bytes == 1L) "1 byte" else "$bytes bytes"
        bytes < 1_000_000 -> "${(bytes + 500) / 1_000} KB"
        bytes < 1_000_000_000 -> decimal(bytes / 1e6) + " MB"
        bytes < 1_000_000_000_000 -> decimal(bytes / 1e9) + " GB"
        else -> decimal(bytes / 1e12) + " TB"
    }

    /** One decimal under 100, none above, and none that is only ".0". */
    private fun decimal(value: Double): String {
        if (value >= 99.95) return Math.round(value).toString()
        val tenths = Math.round(value * 10)
        return if (tenths % 10 == 0L) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
    }

    /** A disk, in whole amounts: "92 GB", "1 TB", "1.5 TB". */
    fun disk(bytes: Long): String = when {
        bytes >= 1_000_000_000_000 -> decimal(bytes / 1e12) + " TB"
        bytes >= 10_000_000_000 -> "${Math.round(bytes / 1e9)} GB"
        else -> size(bytes)
    }

    /** "92 GB free of 256 GB". */
    fun storage(free: Long, total: Long?): String = if (total != null) "${disk(free)} free of ${disk(total)}" else "${disk(free)} free"

    /** "78%, charging", "100%, plugged in", "41%". */
    fun battery(level: Int, charging: Boolean?): String = when {
        charging == true && level >= 100 -> "$level%, plugged in"
        charging == true -> "$level%, charging"
        else -> "$level%"
    }

    /** Under the battery's level on an overview: "Plugged in", "Charging", "On battery". */
    fun batteryState(level: Int, charging: Boolean?): String = when {
        charging == true && level >= 100 -> "Plugged in"
        charging == true -> "Charging"
        else -> "On battery"
    }

    fun ringer(ringer: Ringer): String = when (ringer) {
        Ringer.RING -> "Ring"
        Ringer.VIBRATE -> "Vibrate"
        Ringer.SILENT -> "Silent"
    }

    fun network(network: Network): String = when (network) {
        Network.WIFI -> "Wi-Fi"
        Network.ETHERNET -> "Ethernet"
        Network.CELLULAR -> "Mobile data"
        Network.NONE -> "Not connected"
    }

    /** "12 items". */
    fun items(n: Int): String = if (n == 1) "1 item" else "${count(n)} items"

    /** A video's length: "0:24", "1:12", "1:02:03". */
    fun length(ms: Long): String {
        val seconds = (ms + 500) / 1000
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format(Locale.ENGLISH, "%d:%02d:%02d", h, m, s) else String.format(Locale.ENGLISH, "%d:%02d", m, s)
    }

    /** "2,431 photos and videos", "1,204 photos and videos, as of 14:05". */
    fun photos(total: Int, asOf: String? = null): String =
        (if (total == 1) "1 photo" else "${count(total)} photos and videos") + (asOf?.let { ", as of $it" } ?: "")

    // ---- Times ----

    private fun date(at: Long, zone: ZoneId) = Instant.ofEpochMilli(at).atZone(zone)

    private fun daysAgo(at: Long, now: Long, zone: ZoneId) = ChronoUnit.DAYS.between(date(at, zone).toLocalDate(), date(now, zone).toLocalDate())

    /** "14:20". */
    fun clock(at: Long, zone: ZoneId = ZoneId.systemDefault()): String = date(at, zone).format(clock)

    /** A time that may not be today: "14:05", "yesterday at 14:05", "12 Nov". */
    fun moment(at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String = when (daysAgo(at, now, zone)) {
        0L -> clock(at, zone)
        1L -> "yesterday at ${clock(at, zone)}"
        else -> date(at, zone).format(if (date(at, zone).year == date(now, zone).year) dayMonth else dayMonthYear)
    }

    /** When a file was changed: "Today, 09:12", "Yesterday", "12 Nov", "3 Nov 2025". */
    fun modified(at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String = when (daysAgo(at, now, zone)) {
        0L -> "Today, ${clock(at, zone)}"
        1L -> "Yesterday"
        else -> date(at, zone).format(if (date(at, zone).year == date(now, zone).year) dayMonth else dayMonthYear)
    }

    /** When a conversation last moved: "14:31", "Yesterday", "Tue", "8 Nov". */
    fun last(at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val days = daysAgo(at, now, zone)
        return when {
            days == 0L -> clock(at, zone)
            days == 1L -> "Yesterday"
            days < 7 -> date(at, zone).format(weekday)
            date(at, zone).year == date(now, zone).year -> date(at, zone).format(dayMonth)
            else -> date(at, zone).format(dayMonthYear)
        }
    }

    /** A day, as a heading over the photos or messages of that day: "Today", "Yesterday", "11 November". */
    fun day(at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String = when (daysAgo(at, now, zone)) {
        0L -> "Today"
        1L -> "Yesterday"
        else -> date(at, zone).format(if (date(at, zone).year == date(now, zone).year) longDay else longDayYear)
    }

    /** Whether two times fall on the same day. */
    fun sameDay(a: Long, b: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean = date(a, zone).toLocalDate() == date(b, zone).toLocalDate()

    // ---- Where a device is ----

    /** Its live state: "Here · Wi-Fi", "Away since 14:05", "Away since 12 Nov". */
    fun where(here: Boolean, network: Network?, lastHere: Long?, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String = when {
        here -> "Here · " + (network?.takeIf { it != Network.NONE }?.let(::network) ?: "Wi-Fi")
        lastHere == null -> "Not seen yet"
        daysAgo(lastHere, now, zone) == 0L -> "Away since ${clock(lastHere, zone)}"
        daysAgo(lastHere, now, zone) == 1L -> "Away since yesterday"
        else -> "Away since ${date(lastHere, zone).format(dayMonth)}"
    }

    /** "As it was at 14:05", above an away device's last facts. */
    fun asItWas(at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String = when (daysAgo(at, now, zone)) {
        0L -> "As it was at ${clock(at, zone)}"
        1L -> "As it was yesterday at ${clock(at, zone)}"
        else -> "As it was on ${date(at, zone).format(dayMonth)}"
    }

    /** "Joined today", "Joined 3 Nov": under an overview's title, the year only when it isn't this one. */
    fun joined(at: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String = "Joined " + when (daysAgo(at, now, zone)) {
        0L -> "today"
        1L -> "yesterday"
        else -> date(at, zone).format(if (date(at, zone).year == date(now, zone).year) dayMonth else dayMonthYear)
    }

    /** "Pixel 10 Pro’s". */
    fun whose(name: String): String = if (name.endsWith("s")) "$name’" else "$name’s"

    // ---- Tabs ----

    fun tab(category: Category): String = when (category) {
        Category.OVERVIEW -> "Overview"
        Category.FILES -> "Files"
        Category.PHOTOS -> "Photos"
        Category.CONTACTS -> "Contacts"
        Category.NOTIFICATIONS -> "Notifications"
        Category.MESSAGES -> "Messages"
    }

    /** What a tab is fetching, never a bare spinner: "Getting photos from Pixel 10 Pro". */
    fun getting(category: Category?, device: String): String = when (category) {
        null, Category.OVERVIEW -> "Getting what $device offers"
        else -> "Getting ${tab(category).lowercase()} from $device"
    }

    /** What an away device's tab says under "Pixel 6a is away", given when it was last heard from. */
    fun awayTab(category: Category, at: String?): String {
        val seen = at?.let { "You’re looking at what it had at $it. " } ?: ""
        return seen + when (category) {
            Category.PHOTOS -> "Opening a photo full size needs it back; anything you drop here waits for it."
            Category.FILES -> "Opening a file needs it back; anything you drop here waits for it."
            Category.MESSAGES -> "Messages you send wait for it."
            Category.NOTIFICATIONS -> "Its notifications show when it’s back."
            Category.CONTACTS, Category.OVERVIEW -> "It shows the rest when it’s back."
        }
    }

    // ---- Messages ----

    /** Under "Messages": "Texts on Pixel 10 Pro", "iMessage on Jeff’s MacBook Pro". */
    fun messagesOn(services: Set<Service>, device: String): String = when {
        Service.IMESSAGE in services -> "iMessage on $device"
        Service.RCS in services -> "RCS and texts on $device"
        else -> "Texts on $device"
    }

    /** Under a conversation's name: who sends and receives it. */
    fun thread(service: Service, device: String): String = when (service) {
        Service.SMS -> "Texts · sent and received by $device"
        Service.RCS -> "RCS chat · sent and received by $device"
        Service.IMESSAGE -> "iMessage · through $device"
    }

    /** What the box to type in says, naming the service. */
    fun box(service: Service): String = when (service) {
        Service.SMS -> "Text message"
        Service.RCS -> "RCS message"
        Service.IMESSAGE -> "iMessage"
    }

    /** A face's initials: "M", "SD"; none for a bare number, whose face is a plain person instead. */
    fun initials(name: String): String {
        val words = name.split(' ', '-').filter { it.isNotEmpty() && it[0].isLetter() }
        return when {
            words.isEmpty() -> ""
            words.size == 1 -> words[0].take(1).uppercase()
            else -> (words[0].take(1) + words[1].take(1)).uppercase()
        }
    }

    // ---- Moving things ----

    private val pictures = setOf("jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "dng", "mp4", "mov", "m4v", "3gp", "webm")

    /** Whether a name is a photo or a video, by its ending. */
    fun isPicture(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in pictures

    /** What a set of copies is: "boarding-pass.pdf", "3 photos", "2 files". */
    fun things(names: List<String>): String = when {
        names.size == 1 -> names[0]
        names.all(::isPicture) -> "${names.size} photos"
        else -> "${names.size} files"
    }

    /** The pill under a drag: "Drop to copy 2 files to Download on Pixel 10 Pro". [count] 0 when it can't be told. */
    fun dropPill(count: Int, folder: String?, device: String, away: Boolean): String {
        val what = when (count) {
            0 -> "files"
            1 -> "1 file"
            else -> "$count files"
        }
        return when {
            away -> "Drop to send $what to $device when it’s back"
            folder != null -> "Drop to copy $what to $folder on $device"
            else -> "Drop to copy $what to $device"
        }
    }

    /** The dashed zone under photos: "Drop photos here to put them in Pixel 10 Pro’s gallery". */
    fun photoZone(device: String, away: Boolean): String =
        if (away) "Drop photos here; they go to $device when it’s back" else "Drop photos here to put them in ${whose(device)} gallery"

    /** The dashed zone under files. */
    fun fileZone(folder: String?, device: String, away: Boolean): String = when {
        away -> "Drop files here; they go to $device when it’s back"
        folder != null -> "Drop files here to copy them to $folder on $device"
        else -> "Drop files here to copy them to $device"
    }

    /** "Pixel 10 Pro is away; it gets these when it’s back." */
    fun queued(device: String): String = "$device is away; it gets these when it’s back."

    /** "Jeff’s MacBook Pro opened Photos, 14:02". */
    fun looked(access: Access, name: String, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String =
        "$name opened ${tab(access.category)}, " + when (daysAgo(access.at, now, zone)) {
            0L -> clock(access.at, zone)
            1L -> "yesterday"
            else -> date(access.at, zone).format(dayMonth)
        }

    // ---- Live sessions ----

    /**
     * A session running with another device, said on its row and its page: "Showing on this
     * Mac", "Playing on this Mac", "Showing this Mac’s screen". [here] is what this device calls
     * itself. Null for a camera, which the Camera feature says its own way.
     */
    fun session(session: Session, here: String): String? = when {
        session.kind == Kind.CAMERA -> null
        session.sending && session.kind == Kind.APP -> "Its sound plays there"
        session.sending -> "Showing ${whose(here)} screen"
        session.kind == Kind.APP -> "Playing on $here"
        session.kind == Kind.SCREEN && session.request.display == Request.NEW_DISPLAY -> "Its apps on $here"
        else -> "Showing on $here"
    }

    /** While a session is asked for: "Asking Pixel 10 Pro…". */
    fun asking(device: String): String = "Asking $device…"

    /** Why a session didn't start, in the device's own words where it gave some. */
    fun liveFailed(error: Throwable, device: String): String {
        var cause: Throwable = error
        while ((cause is java.util.concurrent.CompletionException || cause is java.util.concurrent.ExecutionException) && cause.cause != null) cause = cause.cause!!
        return (cause as? LiveError)?.words ?: "Couldn’t start that with $device. Try again in a moment."
    }

    /** Under the Screen switch on a device's own page. [phone] when this device is a phone. */
    /** After "Ask on Jeff's MacBook Pro": what happens there. */
    fun askedToAllow(device: String): String = "Asked on $device: switch on OpenGarden there, then come back"

    /** Whether other devices may use this one: the line under its switch. */
    fun controlLine(on: Boolean, self: String, phone: Boolean): String = when {
        !on -> "They can only watch ${whose(self)} screen"
        phone -> "They can use ${self} by touch, once you allow it"
        else -> "They can use the mouse and keyboard of ${self}, once you allow it"
    }

    /** Asking first: the line under the switch. */
    fun askLine(every: Boolean, allowed: Int): String = when {
        every -> "You’re asked each time a device wants to see or use it"
        allowed == 0 -> "You’re asked the first time each device wants to see or use it"
        allowed == 1 -> "You’re asked once for each device; 1 device allowed so far"
        else -> "You’re asked once for each device; $allowed devices allowed so far"
    }

    /**
     * The question put to the person before another device sees this one: "Let Jeff’s MacBook
     * Pro see this phone’s screen?", "… see and use …", "… use this phone’s camera?".
     */
    fun question(question: dev.opengarden.core.live.Question, self: String): String {
        val what = when (question.kind) {
            dev.opengarden.core.live.Kind.CAMERA -> "use ${whose(self)} camera"
            dev.opengarden.core.live.Kind.APP -> "play an app from $self"
            else -> if (question.control) "see and use ${whose(self)} screen" else "see ${whose(self)} screen"
        }
        return "Let ${question.name} $what?"
    }

    /** Under the question: whether a yes holds from now on. */
    fun questionLine(question: dev.opengarden.core.live.Question): String =
        if (question.remember) "If you allow it, ${question.name} won’t need to ask again. You can change this under Shared with your garden."
        else "Only this time: you’re asked every time."

    fun screenLine(on: Boolean, self: String, phone: Boolean): String = when {
        !on -> "Not shared: your other devices can’t show ${whose(self)} screen"
        phone -> "Your computers can show ${whose(self)} screen and play its sound"
        else -> "Your phones can show ${whose(self)} screen"
    }

    /** Where a phone's files start, a Mac's, a PC's: the breadcrumb's first step. */
    fun storageName(kind: dev.opengarden.core.DeviceKind): String = when (kind) {
        dev.opengarden.core.DeviceKind.PHONE -> "Phone storage"
        dev.opengarden.core.DeviceKind.MAC -> "Home folder"
        else -> "User folders"
    }
}
