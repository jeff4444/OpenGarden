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

import java.io.File

/** Names for files that arrive from another device, for the core and for sources that write them. */
object Names {
    /**
     * A name from another device made safe to put in a folder: only its last part, with nothing
     * that could reach outside the folder or hide the file ("../../x" becomes "x", ".x" stays
     * ".x" only if it isn't all dots). Never empty.
     */
    fun safe(name: String): String {
        val last = name.replace('\\', '/').substringAfterLast('/')
        val cleaned = last.filter { it >= ' ' && it != ':' && it != '*' && it != '?' && it != '"' && it != '<' && it != '>' && it != '|' }.trim()
        return when {
            cleaned.isEmpty() || cleaned.all { it == '.' } -> "file"
            cleaned.length > 200 -> cleaned.take(160) + cleaned.takeLast(40)
            else -> cleaned
        }
    }

    /** A free place for [name] in [folder]: the name itself if nothing has it, else "name (2).ext", "name (3).ext" and so on. */
    fun free(folder: File, name: String): File {
        val safe = safe(name)
        val first = File(folder, safe)
        if (!first.exists()) return first
        val dot = safe.lastIndexOf('.').takeIf { it > 0 } ?: safe.length
        val stem = safe.substring(0, dot)
        val ext = safe.substring(dot)
        var n = 2
        while (true) {
            val next = File(folder, "$stem ($n)$ext")
            if (!next.exists()) return next
            n++
        }
    }
}
