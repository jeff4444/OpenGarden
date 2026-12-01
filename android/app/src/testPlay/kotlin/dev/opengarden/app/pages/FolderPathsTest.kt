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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FolderPathsTest {

    private val storage = FolderPaths.EXTERNAL_STORAGE

    @Test
    fun aPickedFolderIsARootByItsName() {
        assertEquals("/Camera", FolderPaths.root("Camera"))
        assertEquals("Camera" to emptyList(), FolderPaths.split("/Camera"))
    }

    @Test
    fun whatIsInsideIsFoundStepByStep() {
        val path = FolderPaths.child(FolderPaths.child("/Camera", "2026"), "IMG_1.jpg")
        assertEquals("/Camera/2026/IMG_1.jpg", path)
        assertEquals("Camera" to listOf("2026", "IMG_1.jpg"), FolderPaths.split(path))
    }

    @Test
    fun pathsThatArentOursAreRefused() {
        for (path in listOf("", "Camera", "/", "//", "/Camera/", "/Camera//x", "/Camera/../Download", "/Camera/./x", "/..", "/Camera/x\u0000y")) {
            assertNull(FolderPaths.split(path), path)
        }
    }

    @Test
    fun nothingHiddenIsReached() {
        assertNull(FolderPaths.split("/Camera/.thumbnails/a.jpg"))
        assertNull(FolderPaths.split("/Camera/a/.nomedia"))
        assertFalse(FolderPaths.shown(".nomedia"))
        assertFalse(FolderPaths.shown(""))
        assertTrue(FolderPaths.shown("May.pdf"))
    }

    @Test
    fun aSlashInANameStaysOneStep() {
        val path = FolderPaths.child("/Drive", "Q1/Q2 report.pdf")
        assertEquals("Drive" to listOf("Q1∕Q2 report.pdf"), FolderPaths.split(path))
    }

    @Test
    fun thePhonesOwnStorageIsFoundByPath() {
        assertEquals("primary:Documents", FolderPaths.guessId(storage, "primary:Documents", emptyList()))
        assertEquals("primary:Documents/Scans/May.pdf", FolderPaths.guessId(storage, "primary:Documents", listOf("Scans", "May.pdf")))
        assertEquals("primary:Download/Receipts/a.pdf", FolderPaths.guessId(storage, "primary:Download/Receipts", listOf("a.pdf")))
        // An SD card, and a volume's top (which Android 11 and later won't let be picked, but older pickers did).
        assertEquals("1A2B-3C4D:Music/Live/x.mp3", FolderPaths.guessId(storage, "1A2B-3C4D:Music", listOf("Live", "x.mp3")))
        assertEquals("primary:Scans/x.pdf", FolderPaths.guessId(storage, "primary:", listOf("Scans", "x.pdf")))
    }

    @Test
    fun otherProvidersAreFoundByName() {
        assertNull(FolderPaths.guessId("com.google.android.apps.docs.storage", "acc=1;doc=abc", listOf("x")))
        assertNull(FolderPaths.guessId("com.android.providers.downloads.documents", "raw:/storage/emulated/0/Download/x", listOf("y")))
        assertNull(FolderPaths.guessId(null, "primary:Documents", listOf("x")))
        // An id that isn't a path, even from the phone's storage, isn't guessed at.
        assertNull(FolderPaths.guessId(storage, "home", listOf("x")))
        // Nor a name that had a slash in it.
        assertNull(FolderPaths.guessId(storage, "primary:Documents", listOf("a∕b")))
    }

    @Test
    fun pathsAndIdsGoBothWays() {
        val names = listOf("Trips", "2026 Lisbon", "Day 1 (morning).jpg")
        var path = FolderPaths.root("Camera")
        for (name in names) path = FolderPaths.child(path, name)
        val (root, steps) = FolderPaths.split(path)!!
        assertEquals("Camera", root)
        assertEquals(names, steps)
        val id = FolderPaths.guessId(storage, "primary:DCIM/Camera", steps)!!
        assertEquals("primary:DCIM/Camera/Trips/2026 Lisbon/Day 1 (morning).jpg", id)
        assertEquals("Day 1 (morning).jpg", FolderPaths.lastName(id))
    }

    @Test
    fun aPickedFolderGetsANameOfItsOwn() {
        assertEquals("Scans", FolderPaths.rootName("  Scans "))
        assertEquals("hidden", FolderPaths.rootName(".hidden"))
        assertEquals("a∕b", FolderPaths.rootName("a/b"))
        assertEquals("Folder", FolderPaths.rootName(null))
        assertEquals("Folder", FolderPaths.rootName(" . "))
        assertEquals("Camera", FolderPaths.unique("Camera", emptyList()))
        assertEquals("Camera (2)", FolderPaths.unique("Camera", listOf("Camera")))
        assertEquals("Camera (3)", FolderPaths.unique("Camera", listOf("Camera", "Camera (2)")))
    }

    @Test
    fun aNameIsReadFromAnIdThatIsAPath() {
        assertEquals("Scans", FolderPaths.lastName("primary:Documents/Scans"))
        assertEquals("Documents", FolderPaths.lastName("primary:Documents/"))
        assertEquals("", FolderPaths.lastName("primary:"))
        assertEquals("12", FolderPaths.lastName("msf:12"))
    }

    /** Every device checks a path it is handed lies inside one of its roots (core's Paths): these must pass, and stray ones mustn't. */
    @Test
    fun theCoresOwnCheckAcceptsThesePaths() {
        val paths = Class.forName("dev.opengarden.core.pages.Paths")
        val instance = paths.getField("INSTANCE").get(null)
        val within = paths.getMethod("within", String::class.java, List::class.java)
        fun ok(path: String, roots: List<String>) = within.invoke(instance, path, roots) as Boolean

        val roots = listOf(FolderPaths.root("Camera"), FolderPaths.root("Scans (2)"))
        assertTrue(ok("/Camera", roots))
        assertTrue(ok(FolderPaths.child("/Camera", "IMG_1.jpg"), roots))
        assertTrue(ok(FolderPaths.child(FolderPaths.child("/Scans (2)", "May"), "a.pdf"), roots))
        assertFalse(ok("/Cameras/x", roots))
        assertFalse(ok("/Camera/../Scans (2)", roots))
        assertFalse(ok("/storage/emulated/0/Download/x", roots))
    }
}
