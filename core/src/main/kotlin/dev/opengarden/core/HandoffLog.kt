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

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * What hand-off did on this device, and why, kept in a small file beside the garden, so that
 * when the earbuds go somewhere they shouldn't, the reason is still there to read afterwards.
 * Nothing private goes in: device ids are cut short, and no names or contents are written.
 * At most about [max] bytes, in this file and one earlier one ("<name>.1").
 */
class HandoffLog(private val file: File, private val max: Long = 256 * 1024) {

    @Synchronized
    fun write(line: String) {
        runCatching {
            file.parentFile?.mkdirs()
            if (file.length() > max) {
                val old = File(file.path + ".1")
                old.delete()
                file.renameTo(old)
            }
            file.appendText(LocalDateTime.now().format(STAMP) + " " + line.replace('\n', ' ') + "\n")
        }
    }

    /** The last [lines] lines, newest last. */
    @Synchronized
    fun tail(lines: Int = 20): List<String> = runCatching { file.readLines().takeLast(lines) }.getOrDefault(emptyList())

    private companion object {
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    }
}
