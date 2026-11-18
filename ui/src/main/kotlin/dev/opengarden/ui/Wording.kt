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

import dev.opengarden.core.Clipboard
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.LinkHealth
import dev.opengarden.core.Refusal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** How the screens say things that depend on the garden, so the phone and the Mac say them alike. */
object Wording {

    private val numbers = listOf("No", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten")

    fun counted(n: Int): String = numbers.getOrElse(n) { n.toString() }

    /**
     * The line under "Your garden". [away] are the phones and computers this device can't reach
     * now; [why], for one, is the reason ([reason]).
     */
    fun summary(devices: Int, away: List<String>, self: DeviceKind = DeviceKind.PHONE, why: String? = null): String = when {
        devices <= 1 -> "Just ${device(self)} so far."
        away.isEmpty() -> "${counted(devices)} devices, all in sync."
        away.size == 1 && why != null -> "${counted(devices)} devices. ${away[0]} isn’t connected: $why."
        away.size == 1 -> "${counted(devices)} devices. ${away[0]} isn’t connected."
        else -> "${counted(devices)} devices. ${counted(away.size)} aren’t connected."
    }

    /**
     * Why a phone or computer isn't connected, in a few words to follow "isn't connected: ", or
     * null when it is, or nothing is known. A device that turned this one away says why.
     */
    fun reason(health: LinkHealth?): String? = when (health?.state) {
        null, LinkHealth.State.LINKED, LinkHealth.State.OTHER_KEY -> null
        LinkHealth.State.UNREACHABLE -> "can’t reach it"
        LinkHealth.State.NOT_FOUND -> "not found on this network"
        LinkHealth.State.NO_KEY_IN_COMMON -> "too far behind to catch up, so add it again"
        LinkHealth.State.REFUSED_HERE -> "refused, " + when (health.why) {
            Refusal.REMOVED -> "as it was removed"
            Refusal.NOT_ITSELF -> "as it isn’t the device it says it is"
            Refusal.UNPROVEN -> "as nothing shows it was let in"
            Refusal.FORGED -> "as what it showed to join was forged"
            Refusal.TOO_OLD -> "as its app is too old"
            else -> "for a reason it didn’t say"
        }
        LinkHealth.State.REFUSED_THERE -> "it refused this device, " + when (health.why) {
            Refusal.REMOVED -> "as it has this one as removed"
            Refusal.NOT_ITSELF -> "as it knows this one by another key"
            Refusal.UNPROVEN -> "as nothing shows it this one was let in"
            Refusal.FORGED -> "as it takes this one’s proof of joining for forged"
            Refusal.TOO_OLD -> "as it takes this one’s app for too old"
            else -> "for a reason it didn’t say"
        }
    }

    /** The same, as a line of its own on a device's row: "Can’t reach it". */
    fun reasonLine(health: LinkHealth?): String? = reason(health)?.replaceFirstChar { it.uppercase() }

    /** When a member was last linked: "Last here yesterday". */
    fun lastHere(at: Long?, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (at == null) return "Not seen yet"
        val minutes = (now - at) / 60_000
        val then = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return "Last here " + when {
            minutes < 2 -> "just now"
            minutes < 60 -> "$minutes minutes ago"
            then == today -> "today"
            ChronoUnit.DAYS.between(then, today) == 1L -> "yesterday"
            else -> "on " + then.format(DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH))
        }
    }

    /** "Joined today", for a device's page. */
    fun joined(record: DeviceRecord, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String? {
        val at = record.details["joined"]?.toLongOrNull() ?: return null
        val then = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return "Joined " + when (ChronoUnit.DAYS.between(then, today)) {
            0L -> "today"
            1L -> "yesterday"
            else -> then.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH))
        }
    }

    /** Battery as one quiet line: "L 82%  ·  R 87%  ·  Case 53%". Parts that aren't known are left out. */
    fun battery(left: Int?, right: Int?, case: Int?, whole: Int? = null): String? =
        listOfNotNull(whole?.let { "$it%" }, left?.let { "L $it%" }, right?.let { "R $it%" }, case?.let { "Case $it%" })
            .takeIf { it.isNotEmpty() }
            ?.joinToString("  ·  ")

    /** Who the clipboard is shared with right now: "Shared with Pixel 10 Pro". */
    fun sharedWith(names: List<String>): String = when (names.size) {
        0 -> "Nobody connected to share with"
        1 -> "Shared with ${names[0]}"
        // Two names fit only when they are short.
        2 -> if (names[0].length + names[1].length <= 26) "Shared with ${names[0]} and ${names[1]}" else "Shared with two devices"
        else -> "Shared with ${counted(names.size).lowercase()} devices"
    }

    /**
     * Why a copy won't reach devices that are nearby: they aren't sharing their clipboard. Null
     * when every nearby device is. A phone usually hasn't done its one-time step yet.
     */
    fun notSharing(devices: List<DeviceRecord>): String? = when {
        devices.isEmpty() -> null
        devices.size > 1 -> "${counted(devices.size)} connected devices aren’t sharing their clipboard yet"
        devices[0].kind == DeviceKind.PHONE -> "${devices[0].name} isn’t sharing yet: set up Clipboard on its own page"
        else -> "${devices[0].name} has clipboard sharing switched off"
    }

    /** The last thing shared: "An image, 2 minutes ago, from this Mac". [from] is null when it was copied here. */
    fun lastShared(clip: Clipboard.Clip, from: String?, at: Long, here: String, now: Long = System.currentTimeMillis()): String {
        val files = clip.items.filter { it.kind == Clipboard.Kind.FILE }
        val what = when {
            clip.sensitive -> "A password"
            files.size == 1 && files[0].mime.startsWith("image/") -> "An image"
            files.size == 1 -> "A file"
            files.size > 1 -> "${counted(files.size)} files"
            else -> "Text"
        }
        val minutes = (now - at) / 60_000
        val whenText = when {
            minutes < 1 -> "just now"
            minutes == 1L -> "a minute ago"
            minutes < 60 -> "$minutes minutes ago"
            minutes < 120 -> "an hour ago"
            minutes < 24 * 60 -> "${minutes / 60} hours ago"
            else -> "earlier"
        }
        return "$what, $whenText, from ${from ?: here}"
    }

    fun kind(kind: DeviceKind): String = when (kind) {
        DeviceKind.PHONE -> "Phone"
        DeviceKind.MAC, DeviceKind.PC -> "Computer"
        DeviceKind.EARBUDS -> "Earbuds"
    }

    /** What a device calls itself: "this Mac", "this PC", "this phone". */
    fun device(self: DeviceKind): String = when (self) {
        DeviceKind.MAC -> "this Mac"
        DeviceKind.PC -> "this PC"
        DeviceKind.EARBUDS -> "these earbuds"
        DeviceKind.PHONE -> "this phone"
    }

    /** What a new member already knows, for the welcome after joining: "your Mac, your PC and both pairs of earbuds". */
    fun knows(others: List<DeviceRecord>): String? {
        fun some(n: Int, one: String, many: String) = when (n) {
            0 -> null
            1 -> one
            2 -> "both $many"
            else -> "${counted(n).lowercase()} $many"
        }
        val parts = listOfNotNull(
            others.filter { it.kind == DeviceKind.PHONE }.let { phones -> if (phones.size == 1) phones[0].name else some(phones.size, "", "phones") },
            others.filter { it.kind == DeviceKind.MAC }.let { macs -> if (macs.size == 1) "your Mac" else some(macs.size, "", "your Macs") },
            others.filter { it.kind == DeviceKind.PC }.let { pcs -> if (pcs.size == 1) "your PC" else some(pcs.size, "", "your PCs") },
            some(others.count { it.kind == DeviceKind.EARBUDS }, "your earbuds", "pairs of earbuds"),
        )
        return when (parts.size) {
            0 -> null
            1 -> parts[0]
            else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
        }
    }
}
