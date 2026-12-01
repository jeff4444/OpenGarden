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

package dev.opengarden.app.consent

import dev.opengarden.core.pages.Category
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a new install shares at first, and that an install from before keeps what it has. */
class FirstSharesTest {
    private val folder: File = Files.createTempDirectory("first-shares").toFile()

    @AfterTest
    fun stop() {
        folder.deleteRecursively()
    }

    private fun json(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject

    private fun names(value: Any?): Set<String> = (value as JsonArray).map { it.jsonPrimitive.content }.toSet()

    @Test
    fun `a new install's private categories wait, and its Screen and Camera switches start off`() {
        assertTrue(FirstShares.isNew(folder))
        FirstShares.apply(folder)
        val sharing = json(File(folder, "pages/sharing.json"))
        val personal = setOf("messages", "contacts", "photos", "files", "notifications")
        assertEquals(personal, names(sharing["waiting"]))
        assertEquals(personal, names(sharing["off"]), "off too, for a version that doesn't know waiting")
        val live = json(File(folder, "live/switches.json"))["shared"]!!.jsonObject
        assertEquals(setOf("screen", "app", "computer", "camera"), live.keys)
        assertTrue(live.values.all { it.jsonPrimitive.content == "false" })
        assertFalse(FirstShares.isNew(folder))
        assertTrue(Category.OVERVIEW !in FirstShares.CATEGORIES, "the overview is shared from the start")
    }

    @Test
    fun `an install from before keeps its choices, even one that never switched anything`() {
        // A device-pages folder from an earlier run, with no switches written: everything shared.
        File(folder, "pages/kept").mkdirs()
        assertFalse(FirstShares.isNew(folder))
        FirstShares.apply(folder)
        assertFalse(File(folder, "pages/sharing.json").exists())
        assertFalse(File(folder, "live/switches.json").exists())

        // Its own switches stay as they are, applied again or not.
        File(folder, "pages/sharing.json").writeText("""{"off":["photos"]}""")
        FirstShares.apply(folder)
        assertEquals("""{"off":["photos"]}""", File(folder, "pages/sharing.json").readText())
    }

    @Test
    fun `every disclosure says what it reads, where it goes, and how to take it back`() {
        for (kind in Disclosure.entries) {
            assertTrue(kind.title.endsWith("?"), "$kind asks")
            assertTrue(kind.reads.isNotBlank() && kind.next.isNotBlank(), "$kind says what it reads and what comes next")
            assertTrue(kind.takeBack.isNotBlank())
        }
        for (kind in Disclosure.entries - Disclosure.HEART_RATE) {
            assertTrue("end-to-end encrypted" in kind.goes && "Never to a server" in kind.goes, "$kind goes only to the garden")
        }
        assertTrue("stays on this phone" in Disclosure.HEART_RATE.goes)
        assertTrue("where it was taken" in Disclosure.PHOTOS.reads, "photos say they keep where they were taken")
        assertTrue("send texts" in Disclosure.TEXTS.reads)
        assertEquals(Disclosure.PLAYING, Disclosure.of(Category.OVERVIEW))
        assertEquals(Disclosure.TEXTS, Disclosure.of(Category.MESSAGES))
    }
}
