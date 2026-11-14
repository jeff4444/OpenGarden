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

package dev.opengarden.core

import kotlinx.serialization.Serializable

/**
 * Clipboard sync: copy on one device, paste on any other. The rules for which copy wins live
 * here, once (they come from ClipBridge, where they were written twice, in Swift and in Java).
 * Reading and writing the actual clipboard is each platform's job.
 */
object Clipboard {
    /**
     * Names one copy. [id] is random, so two devices never confuse different copies; [time] says
     * which is newer, on a clock that only moves forward (see [Clock]), so devices whose wall
     * clocks disagree still agree on the order.
     */
    @Serializable
    data class Stamp(val id: Long, val time: Long)

    /** What kind of thing was copied. A clip is text (with or without rich text), or one or more files. */
    @Serializable
    enum class Kind { TEXT, HTML, FILE }

    @Serializable
    data class Item(val kind: Kind, val mime: String = "", val name: String = "", val size: Long = 0)

    /**
     * A copy, described; its bytes follow separately. [sensitive] (a password manager marked it)
     * is kept so the receiving device hides it from previews and clipboard history too.
     */
    @Serializable
    data class Clip(
        val stamp: Stamp,
        val items: List<Item>,
        val sensitive: Boolean = false,
        /** Names the copy by its contents (see [ClipboardSync.digest]), so the same thing copied or delivered twice is known. */
        val digest: String = "",
    )

    /** Stamps this device's copies with times later than any time it has seen from anyone. */
    class Clock {
        private var latest = 0L

        /** Another device's stamp was seen. */
        @Synchronized
        fun saw(time: Long) {
            latest = maxOf(latest, time)
        }

        /** The stamp for something just copied here. */
        @Synchronized
        fun next(wallClock: Long = System.currentTimeMillis()): Stamp {
            latest = maxOf(latest + 1, wallClock)
            return Stamp(Crypto.randomBytes(8).fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xFF) }, latest)
        }
    }

    enum class Turn { MINE, THEIRS, NEITHER }

    /**
     * When two devices meet (again), who sends what they hold: the one with the newer copy, if
     * it still has the contents. Whatever was on a clipboard when a device started is stamped
     * "now" with no contents, so a restart neither sends nor accepts stale data.
     */
    fun whoSends(mine: Stamp, iHaveContents: Boolean, theirs: Stamp, theyHaveContents: Boolean): Turn = when {
        mine.id == theirs.id -> Turn.NEITHER
        mine.time > theirs.time -> if (iHaveContents) Turn.MINE else Turn.NEITHER
        theirs.time > mine.time -> if (theyHaveContents) Turn.THEIRS else Turn.NEITHER
        // The same instant from two devices: pick the same winner on both.
        mine.id > theirs.id -> if (iHaveContents) Turn.MINE else Turn.NEITHER
        else -> if (theyHaveContents) Turn.THEIRS else Turn.NEITHER
    }

    /** The most one copy may carry, and how many files. */
    const val MAX_BYTES = 100L * 1024 * 1024
    const val MAX_FILES = 20
}
