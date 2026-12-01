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

package dev.opengarden.app.pages

import java.io.FilterInputStream
import java.io.InputStream

/**
 * Leaving out where a photo was taken, when the person turns off Keep where photos were taken.
 * A JPEG says it in its Exif block, under the GPS tag: that block and the values it points to are
 * sent as zeros, an empty GPS block that every reader takes as "no location". Nothing moves and
 * the file keeps its size, so a copy can still carry on from where it got to.
 *
 * Only JPEGs are read here. For the rest (HEIC, videos), Android itself leaves the location out
 * of what it hands an app that doesn't ask for the original, which the photos source then doesn't.
 */
internal object PhotoPlaces {
    /** How much of the start of a file is looked at: Exif comes first, and is at most 64 KB. */
    const val HEAD = 256 * 1024

    private const val GPS_IFD = 0x8825

    /**
     * The bytes of a JPEG that say where it was taken, as ranges within the file, read from its
     * first bytes ([head]). Empty for anything else, or a JPEG that doesn't say.
     */
    fun ranges(head: ByteArray): List<LongRange> {
        if (head.size < 4 || u8(head, 0) != 0xFF || u8(head, 1) != 0xD8) return emptyList()
        val found = ArrayList<LongRange>()
        var at = 2
        while (at + 4 <= head.size) {
            if (u8(head, at) != 0xFF) break
            val marker = u8(head, at + 1)
            when {
                // Fill before a marker.
                marker == 0xFF -> { at++; continue }
                // Markers without a length.
                marker == 0x01 || marker in 0xD0..0xD7 -> { at += 2; continue }
                // The picture itself (or its end): no more metadata.
                marker == 0xDA || marker == 0xD9 -> break
            }
            val length = u16(head, at + 2, big = true)
            if (length < 2) break
            val start = at + 4
            val end = at + 2 + length
            if (marker == 0xE1 && end <= head.size && exif(head, start)) found += gps(head, start + 6, end)
            at = end
        }
        return found
    }

    /** [stream], whose next byte is [offset] in its file, with [ranges] read as zeros. */
    fun leftOut(stream: InputStream, offset: Long, ranges: List<LongRange>): InputStream =
        if (ranges.isEmpty()) stream else LeftOut(stream, offset, ranges)

    private fun exif(b: ByteArray, at: Int): Boolean =
        at + 6 <= b.size && b[at] == 'E'.code.toByte() && b[at + 1] == 'x'.code.toByte() && b[at + 2] == 'i'.code.toByte() &&
            b[at + 3] == 'f'.code.toByte() && b[at + 4] == 0.toByte() && b[at + 5] == 0.toByte()

    /** The GPS block of the Exif whose TIFF header is at [tiff], within the segment ending at [end]. */
    private fun gps(b: ByteArray, tiff: Int, end: Int): List<LongRange> {
        if (tiff + 8 > end) return emptyList()
        val big = when {
            u8(b, tiff) == 'M'.code && u8(b, tiff + 1) == 'M'.code -> true
            u8(b, tiff) == 'I'.code && u8(b, tiff + 1) == 'I'.code -> false
            else -> return emptyList()
        }
        if (u16(b, tiff + 2, big) != 42) return emptyList()
        val first = tiff.toLong() + u32(b, tiff + 4, big)
        if (first + 2 > end) return emptyList()
        val entries = u16(b, first.toInt(), big)
        var pointer: Long? = null
        for (i in 0 until entries) {
            val entry = first.toInt() + 2 + 12 * i
            if (entry + 12 > end) return emptyList()
            if (u16(b, entry, big) == GPS_IFD) pointer = u32(b, entry + 8, big)
        }
        val block = tiff.toLong() + (pointer ?: return emptyList())
        if (block + 2 > end) return emptyList()
        val count = u16(b, block.toInt(), big)
        val blockEnd = block + 2 + 12L * count + 4
        if (blockEnd > end) return emptyList()
        val ranges = ArrayList<LongRange>()
        // Values too long to sit in their entry are elsewhere in the Exif: those go too.
        for (i in 0 until count) {
            val entry = block.toInt() + 2 + 12 * i
            val size = typeSize(u16(b, entry + 2, big)) * u32(b, entry + 4, big)
            if (size <= 4) continue
            val value = tiff.toLong() + u32(b, entry + 8, big)
            if (value >= tiff && value + size <= end) ranges += value until value + size
        }
        // The block itself: its count, its entries and its link to the next, all zero.
        ranges += block until blockEnd
        return ranges
    }

    private fun typeSize(type: Int): Long = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 0
    }

    private fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF

    private fun u16(b: ByteArray, at: Int, big: Boolean): Int =
        if (big) (u8(b, at) shl 8) or u8(b, at + 1) else (u8(b, at + 1) shl 8) or u8(b, at)

    private fun u32(b: ByteArray, at: Int, big: Boolean): Long =
        if (big) (u16(b, at, true).toLong() shl 16) or u16(b, at + 2, true).toLong()
        else (u16(b, at + 2, false).toLong() shl 16) or u16(b, at, false).toLong()

    /** Reads through, writing zeros over [ranges] as they pass. [at] is where the next byte is in the file. */
    private class LeftOut(input: InputStream, private var at: Long, private val ranges: List<LongRange>) : FilterInputStream(input) {
        override fun read(): Int {
            val b = super.read()
            if (b < 0) return b
            val hidden = ranges.any { at in it }
            at++
            return if (hidden) 0 else b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n <= 0) return n
            for (range in ranges) {
                val from = maxOf(range.first, at)
                val to = minOf(range.last, at + n - 1)
                for (i in from..to) b[off + (i - at).toInt()] = 0
            }
            at += n
            return n
        }

        override fun skip(n: Long): Long = super.skip(n).also { at += it }

        override fun markSupported() = false
    }
}
