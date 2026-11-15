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
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Playing
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Mac's facts: from this Mac's own native layer, and from made-up answers for what is playing. */
class OverviewTest {
    private val scratch = Scratch()

    @AfterTest
    fun after() = scratch.close()

    @Test
    fun `this Mac's facts come from macOS`() {
        val pages = MacPages(TestLayer(), scratch.home, scratch.folder, name = { "Test Mac" })
        val overview = pages.overview.overview()
        assertTrue(overview.system!!.matches(Regex("macOS \\d+")), overview.system)
        assertTrue(overview.storageTotal!! > overview.storageFree!!)
        assertTrue(overview.storageFree!! > 0)
        assertNull(overview.ringer)
        overview.battery?.let { assertTrue(it in 0..100) }
        assertTrue(overview.at > 0)
        assertTrue(Abilities.MEDIA in pages.overview.abilities())
        // No Ring on a Mac.
        assertEquals(ServiceError.Code.NOT_OFFERED, assertFailsWith<ServiceError> { pages.overview.ring() }.code)
    }

    @Test
    fun `the facts it can give without the native layer`() {
        val overview = MacPages(null, scratch.home, scratch.folder, name = { "Test Mac" }).overview.overview()
        assertTrue(overview.system!!.startsWith("macOS "))
        assertNotNull(overview.storageFree)
        assertNull(overview.battery)
        assertNull(overview.playing)
    }

    @Test
    fun `battery, charging and network are read as macOS says`() {
        val layer = TestLayer(real = null).apply {
            answer("device.info") {
                json {
                    put("network", "ethernet")
                    putJsonObject("power") { put("level", 80); put("charging", false); put("plugged", true) }
                    putJsonObject("disk") { put("free", 210_000_000_000); put("total", 494_000_000_000) }
                    put("system", 27)
                    putJsonArray("apps") {}
                }
            }
        }
        val overview = MacPages(layer, scratch.home, scratch.folder, name = { "Test Mac" }).overview.overview()
        assertEquals(80, overview.battery)
        // Held at 80% on its adapter: still plugged in, so charging.
        assertEquals(true, overview.charging)
        assertEquals(Network.ETHERNET, overview.network)
        assertEquals("macOS 27", overview.system)
        assertEquals(210_000_000_000, overview.storageFree)
    }

    @Test
    fun `since macOS 15_4 only that something is playing is known`() {
        val playing = MacOverview.playing(json {
            putJsonArray("apps") {
                addJsonObject { put("id", "com.apple.systemsoundserverd"); put("name", "systemsoundserverd") }
                addJsonObject { put("id", "com.google.Chrome.helper"); put("name", "Google Chrome Helper (Renderer)") }
            }
            putJsonObject("output") { put("name", "MacBook Pro Speakers"); put("builtIn", true) }
        })
        assertEquals(Playing(title = null, app = "Google Chrome", output = "its speakers", playing = true), playing)
    }

    @Test
    fun `a title is shown where macOS still says it`() {
        val playing = MacOverview.playing(json {
            putJsonArray("apps") { addJsonObject { put("id", "com.apple.WebKit.GPU"); put("name", "Safari Graphics and Media") } }
            putJsonObject("nowPlaying") { put("title", "Morning playlist"); put("artist", "Various"); put("rate", 0.0) }
            putJsonObject("output") { put("name", "AirPods Pro"); put("builtIn", false); put("bluetooth", true) }
        })
        assertEquals(Playing(title = "Morning playlist", artist = "Various", app = "Safari", output = "AirPods Pro", playing = false), playing)
    }

    @Test
    fun `system sounds aren't something playing`() {
        assertNull(MacOverview.playing(json {
            putJsonArray("apps") {
                addJsonObject { put("id", "com.apple.systemsoundserverd") }
                addJsonObject { put("id", "dev.opengarden.mac") }
                addJsonObject { put("id", "pid 123") }
            }
        }))
    }

    @Test
    fun `play and pause go through the native layer`() {
        val layer = TestLayer(real = null).apply {
            answer("media.available") { json { put("available", true) } }
            answer("media.control") { json { put("sent", true) } }
        }
        val overview = MacPages(layer, scratch.home, scratch.folder, name = { "Test Mac" }).overview
        overview.media(MediaAction.NEXT)
        assertEquals("next", layer.asked.last { it.first == "media.control" }.second["action"]?.jsonPrimitive?.content)
        layer.answer("media.control") { json { put("sent", false) } }
        assertEquals(ServiceError.Code.FAILED, assertFailsWith<ServiceError> { overview.media(MediaAction.PAUSE) }.code)
    }

    @Test
    fun `a change macOS tells of is passed on`() {
        val heard = Heard()
        var level = 50
        val layer = TestLayer(real = null).apply {
            answer("device.info") { json { putJsonObject("power") { put("level", level); put("charging", true) }; put("system", 27) } }
        }
        val pages = MacPages(layer, scratch.home, scratch.folder, name = { "Test Mac" }).also { it.changes = heard }
        pages.overview.overview()
        level = 51
        layer.say("device.changed")
        assertTrue(eventually { heard.overviews.any { it.battery == 51 } })
    }

    @Test
    fun `the catalogue offers what this Mac has, and asks nobody to make it`() {
        val layer = TestLayer()
        val pages = MacPages(layer, scratch.home, scratch.folder, chatDb = File(scratch.home, "Library/Messages/chat.db"), name = { "Test Mac" })
        val catalogue = MacPages.catalogue(pages.sources)
        assertEquals(listOf(Category.OVERVIEW, Category.FILES, Category.PHOTOS, Category.CONTACTS, Category.MESSAGES), catalogue.offers.map { it.category })
        assertEquals(Readiness.READY, catalogue.offer(Category.FILES)!!.readiness)
        assertEquals(Readiness.NEEDS_PERMISSION, catalogue.offer(Category.PHOTOS)!!.readiness)
        assertEquals(setOf(Abilities.IMESSAGE), catalogue.offer(Category.MESSAGES)!!.abilities)
        assertNull(pages.sources.notifications)
        assertTrue(layer.asked.none { it.first.endsWith(".ask") || it.first == "settings.open" })
    }
}
