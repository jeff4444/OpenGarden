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

package dev.opengarden.core.pages

/**
 * How large a picture from another device may be to be decoded here (security #22). A few
 * hundred bytes can say a picture is 100 000 pixels a side, which would take gigabytes to decode:
 * each platform reads the size a picture says first, and decodes only one that fits.
 */
object PictureLimits {
    /** The longest side. */
    const val SIDE = 16_384

    /** All of it: a 48-megapixel camera's photo fits. */
    const val PIXELS = 50_000_000L

    fun fits(width: Int, height: Int): Boolean =
        width in 1..SIDE && height in 1..SIDE && width.toLong() * height <= PIXELS

    /** The size a PNG says it is, from its header, or null if it isn't one. */
    fun pngSize(png: ByteArray): Pair<Int, Int>? {
        if (png.size < 24 || png[12] != 'I'.code.toByte() || png[13] != 'H'.code.toByte() || png[14] != 'D'.code.toByte() || png[15] != 'R'.code.toByte()) return null
        fun int(at: Int) = ((png[at].toInt() and 0xFF) shl 24) or ((png[at + 1].toInt() and 0xFF) shl 16) or ((png[at + 2].toInt() and 0xFF) shl 8) or (png[at + 3].toInt() and 0xFF)
        return int(16) to int(20)
    }
}
