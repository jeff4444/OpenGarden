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

import java.io.FileOutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Marks a file that came from another device as downloaded from elsewhere, as a browser marks
 * what it downloads (security #12): on a Mac the `com.apple.quarantine` attribute, on Windows the
 * Mark of the Web (a `Zone.Identifier` stream saying the Internet zone). So opening one is asked
 * about as any download is: macOS checks an app or a script first, Office opens a document in
 * Protected View and blocks its macros, and Windows warns before running a program. Nothing on a
 * phone, which has no such mark. Never fails: a file that can't be marked is kept as it is.
 */
object Downloaded {
    private val system = System.getProperty("os.name").orEmpty()
    private val mac = system.startsWith("Mac")
    private val windows = system.startsWith("Windows")

    /** What a Windows file downloaded from the Internet carries. */
    internal const val ZONE = "[ZoneTransfer]\r\nZoneId=3\r\n"

    /** The quarantine value macOS reads: flags, when (seconds, hex), and which app downloaded it. */
    internal fun quarantine(seconds: Long): String = "0081;%08x;OpenGarden;".format(seconds)

    fun mark(path: Path) {
        runCatching {
            when {
                // Java's own attribute view would name it "user.com.apple.quarantine": xattr writes the real one.
                mac -> {
                    val process = ProcessBuilder("/usr/bin/xattr", "-w", "com.apple.quarantine", quarantine(System.currentTimeMillis() / 1000), path.toString())
                        .redirectErrorStream(true).start()
                    process.inputStream.readAllBytes()
                    if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy()
                }
                // An alternate data stream: java.io takes the name as it is, where a Path refuses the colon.
                windows -> FileOutputStream("$path:Zone.Identifier").use { it.write(ZONE.toByteArray(Charsets.US_ASCII)) }
            }
        }
    }
}
