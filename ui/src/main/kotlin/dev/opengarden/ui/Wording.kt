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

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** How the screens say things that depend on the garden, so the phone and the Mac say them alike. */
object Wording {

    private val numbers = listOf("No", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten")

    fun counted(n: Int): String = numbers.getOrElse(n) { n.toString() }

    /** The line under "Your garden". [away] are the phones and computers this device can't reach now. */
    fun summary(devices: Int, away: List<String>, self: DeviceKind = DeviceKind.PHONE): String = when {
        devices <= 1 -> "Just this ${if (self == DeviceKind.MAC) "Mac" else "phone"} so far."
        away.isEmpty() -> "${counted(devices)} devices, all in sync."
        away.size == 1 -> "${counted(devices)} devices. ${away[0]} isn’t nearby."
        else -> "${counted(devices)} devices. ${counted(away.size)} aren’t nearby."
    }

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

    fun kind(kind: DeviceKind): String = when (kind) {
        DeviceKind.PHONE -> "Phone"
        DeviceKind.MAC -> "Computer"
        DeviceKind.EARBUDS -> "Earbuds"
    }

    /** What a new member already knows, for the welcome after joining: "your Mac and both pairs of earbuds". */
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
            some(others.count { it.kind == DeviceKind.EARBUDS }, "your earbuds", "pairs of earbuds"),
        )
        return when (parts.size) {
            0 -> null
            1 -> parts[0]
            else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
        }
    }
}
