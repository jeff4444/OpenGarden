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

package dev.opengarden.mac.pages

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sort
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The home folder's places, on a made-up home folder. */
class FilesTest {
    private val scratch = Scratch()
    private val home = scratch.home
    private val heard = Heard()
    private val layer = TestLayer()

    init {
        for (place in MacFiles.PLACES) File(home, place).mkdirs()
        File(home, "Library/Preferences").mkdirs()
        File(home, "Library/Preferences/secret.plist").writeText("app data")
        file("Desktop/b.txt", 300, at = 3_000)
        file("Desktop/A.txt", 100, at = 1_000)
        file("Desktop/c.pdf", 200, at = 2_000)
        file("Desktop/.hidden", 10)
        File(home, "Desktop/Folder").mkdirs()
        file("Desktop/Folder/inside.txt", 5)
        file("Desktop/Folder/.DS_Store", 5)
        File(home, "Pictures/Photos Library.photoslibrary/database").mkdirs()
        File(home, "Pictures/Some.app/Contents").mkdirs()
        Files.createSymbolicLink(File(home, "Pictures/out").toPath(), File(home, "Library").toPath())
        Files.createSymbolicLink(File(home, "Pictures/docs").toPath(), File(home, "Movies").toPath())
    }

    private fun file(path: String, size: Int, at: Long? = null) = File(home, path).apply {
        parentFile.mkdirs()
        writeBytes(ByteArray(size) { (it % 251).toByte() })
        if (at != null) setLastModified(1_700_000_000_000 + at)
    }

    private fun pages() = MacPages(layer, home, scratch.folder, chatDb = File(home, "Library/Messages/chat.db"), name = { "Test Mac" }).also { it.changes = heard }

    private val files = pages().files

    private fun path(of: String) = File(home, of).path

    @AfterTest
    fun after() = scratch.close()

    @Test
    fun `the places are the home folder's own, in Finder's order`() {
        assertEquals(MacFiles.PLACES, files.roots().map { it.name })
        assertEquals(path("Desktop"), files.roots()[0].path)
        assertEquals(setOf(Abilities.WRITE, Abilities.SEARCH), files.abilities())
    }

    @Test
    fun `Desktop, Documents and Downloads wait for macOS's question, untouched`() {
        for (place in MacFiles.GUARDED) {
            val error = assertFailsWith<ServiceError> { files.list(path(place), Sort.NAME, null, 50) }
            assertEquals(ServiceError.Code.NEEDS_PERMISSION, error.code)
            assertEquals("$place needs a permission on Test Mac", error.words)
        }
        // The rest need nothing.
        assertTrue(files.list(path("Movies"), Sort.NAME, null, 50).items.isEmpty())
    }

    @Test
    fun `asking opens them, and is remembered`() {
        files.ask()
        assertTrue(heard.catalogue.get() >= 1)
        assertTrue(path("Desktop") in heard.folders)
        assertEquals(4, files.list(path("Desktop"), Sort.NAME, null, 50).items.size)
        // A new run remembers it was asked.
        assertEquals(4, pages().files.list(path("Desktop"), Sort.NAME, null, 50).items.size)
    }

    @Test
    fun `a folder lists folders first, without what's hidden, sorted three ways`() {
        files.ask()
        val byName = files.list(path("Desktop"), Sort.NAME, null, 50)
        assertEquals(listOf("Folder", "A.txt", "b.txt", "c.pdf"), byName.items.map { it.name })
        assertEquals(1, byName.items[0].items)
        assertTrue(byName.items[0].folder)
        assertEquals(4, byName.total)
        assertEquals(listOf("Folder", "b.txt", "c.pdf", "A.txt"), files.list(path("Desktop"), Sort.MODIFIED, null, 50).items.map { it.name })
        assertEquals(listOf("Folder", "b.txt", "c.pdf", "A.txt"), files.list(path("Desktop"), Sort.SIZE, null, 50).items.map { it.name })
        val pdf = byName.items.first { it.name == "c.pdf" }
        assertEquals("application/pdf", pdf.mime)
        assertEquals(200, pdf.size)
        assertTrue(pdf.thumbnail)
        assertEquals(1_700_000_002_000, pdf.modified)
    }

    @Test
    fun `a folder comes a page at a time`() {
        files.ask()
        val first = files.list(path("Desktop"), Sort.NAME, null, 3)
        assertEquals(listOf("Folder", "A.txt", "b.txt"), first.items.map { it.name })
        val second = files.list(path("Desktop"), Sort.NAME, first.next, 3)
        assertEquals(listOf("c.pdf"), second.items.map { it.name })
        assertNull(second.next)
    }

    @Test
    fun `libraries, apps and links that lead out aren't offered`() {
        val pictures = files.list(path("Pictures"), Sort.NAME, null, 50).items.map { it.name }
        assertEquals(listOf("docs", "out"), pictures)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { files.list(path("Pictures/out"), Sort.NAME, null, 50) }.code)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { files.read(path("Pictures/out/Preferences/secret.plist"), 0) }.code)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { files.list(path("Pictures/Photos Library.photoslibrary"), Sort.NAME, null, 50) }.code)
        // A link to another place offered is fine.
        assertTrue(files.list(path("Pictures/docs"), Sort.NAME, null, 50).items.isEmpty())
    }

    @Test
    fun `nothing outside the places is offered`() {
        for (outside in listOf(path("Library/Preferences"), path("Library/Preferences/secret.plist"), "/etc", path("Desktop/../Library"), home.path)) {
            val error = assertFailsWith<ServiceError>(outside) { files.list(outside, Sort.NAME, null, 50) }
            assertEquals(ServiceError.Code.NOT_FOUND, error.code)
            assertEquals("That isn't in a folder Test Mac shares.", error.words)
        }
        files.ask()
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { files.read(path("Desktop/.hidden"), 0) }.code)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { files.stat(path("Desktop/nothing.txt")) }.code)
    }

    @Test
    fun `a file is read from where a copy left off`() {
        files.ask()
        val bytes = files.read(path("Desktop/b.txt"), 250).use { it.readBytes() }
        assertContentEquals(ByteArray(50) { ((it + 250) % 251).toByte() }, bytes)
        assertEquals(300, files.stat(path("Desktop/b.txt")).size)
    }

    @Test
    fun `what is sent here lands in Downloads, never over another file`() {
        file("Downloads/ticket.pdf", 3)
        val first = files.write("ticket.pdf", 4, "application/pdf", Destination.DOWNLOADS, null)
        first.stream.write(byteArrayOf(1, 2, 3, 4))
        // While it arrives, it is hidden beside where it lands.
        assertTrue(File(home, "Downloads").list()!!.any { it.startsWith(".ticket.pdf.") && it.endsWith(".opengarden-part") })
        val entry = first.commit()
        assertEquals("ticket (2).pdf", entry.name)
        assertEquals(4, entry.size)
        assertEquals(3, File(home, "Downloads/ticket.pdf").length())
        val second = files.write("ticket.pdf", 1, null, Destination.GALLERY, null)
        second.stream.write(9)
        assertEquals("ticket (3).pdf", second.commit().name)
        assertEquals(setOf("ticket.pdf", "ticket (2).pdf", "ticket (3).pdf"), File(home, "Downloads").list()!!.toSet())
    }

    @Test
    fun `a copy given up leaves nothing behind`() {
        val incoming = files.write("big.mov", 10, "video/quicktime", Destination.DOWNLOADS, null)
        incoming.stream.write(ByteArray(5))
        incoming.abort()
        assertEquals(emptyList(), File(home, "Downloads").list()!!.toList())
    }

    @Test
    fun `a file can be sent into an open folder, with a name made safe`() {
        File(home, "Movies/Trips").mkdirs()
        val incoming = files.write("../../evil.txt", 2, "text/plain", Destination.FOLDER, path("Movies/Trips"))
        incoming.stream.write(byteArrayOf(1, 2))
        val entry = incoming.commit()
        assertEquals(path("Movies/Trips/-..-evil.txt"), entry.path)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { files.write("x", 1, null, Destination.FOLDER, path("Library")) }.code)
        assertEquals(ServiceError.Code.NEEDS_PERMISSION, assertFailsWith<ServiceError> { files.write("x", 1, null, Destination.FOLDER, path("Documents")) }.code)
    }

    @Test
    fun `QuickLook makes thumbnails of pictures, no bigger than asked`() {
        val image = BufferedImage(800, 400, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply { color = Color(30, 160, 90); fillRect(0, 0, 800, 400); dispose() }
        }
        val png = File(home, "Pictures/wide.png")
        ImageIO.write(image, "png", png)
        val bytes = assertNotNull(files.thumbnail(png.path, 200))
        val thumb = assertNotNull(ImageIO.read(ByteArrayInputStream(bytes)))
        assertTrue(thumb.width <= 200 && thumb.height <= 200, "${thumb.width}x${thumb.height}")
        assertTrue(thumb.width >= 150)
        // Nothing for what has no picture of its own.
        file("Pictures/notes.bin", 10)
        assertNull(files.thumbnail(path("Pictures/notes.bin"), 200))
        assertFalse(MacFiles.thumbnailable("notes.bin"))
    }

    @Test
    fun `names are made safe and never empty`() {
        assertEquals("file", MacFiles.cleanName("..."))
        assertEquals("a-b-c", MacFiles.cleanName("a/b:c"))
        assertEquals("notes.txt", MacFiles.cleanName(".notes.txt"))
    }
}
