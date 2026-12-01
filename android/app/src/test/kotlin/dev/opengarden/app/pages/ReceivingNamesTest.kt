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

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** A file sent into a folder never writes over one already there, in either build. */
class ReceivingNamesTest {

    @Test
    fun aTakenNameGetsANumber() {
        assertEquals("May.pdf", Receiving.unique("May.pdf") { false })
        assertEquals("May (2).pdf", Receiving.unique("May.pdf") { it == "May.pdf" })
        assertEquals("May (3).pdf", Receiving.unique("May.pdf") { it in setOf("May.pdf", "May (2).pdf") })
        assertEquals("notes (2)", Receiving.unique("notes") { it == "notes" })
        assertEquals(".profile (2)", Receiving.unique(".profile") { it == ".profile" })
    }

    @Test
    fun inAFolderOnDiskTooAsBefore() {
        val folder = Files.createTempDirectory("receiving").toFile()
        try {
            assertEquals(File(folder, "a.txt"), Receiving.unique(folder, "a.txt"))
            File(folder, "a.txt").writeText("x")
            File(folder, "a (2).txt").writeText("x")
            assertEquals(File(folder, "a (3).txt"), Receiving.unique(folder, "a.txt"))
        } finally {
            folder.deleteRecursively()
        }
    }
}
