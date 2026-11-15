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
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Photos and Contacts, against made-up answers from the native layer: these tests never ask
 * this Mac's own library or Contacts anything (see [TestLayer]).
 */
class PhotosContactsTest {
    private val scratch = Scratch()
    private val heard = Heard()
    private val layer = TestLayer()
    private var photoStatus = "unasked"
    private var contactStatus = "unasked"

    init {
        layer.answer("photos.status") { json { put("read", photoStatus); put("add", "unasked") } }
        layer.answer("photos.watch") { json { put("watching", true) } }
        layer.answer("contacts.status") { json { put("status", contactStatus) } }
        layer.answer("contacts.watch") { json { put("watching", true) } }
        layer.answer("settings.open") { json { put("opened", true) } }
    }

    private val pages = MacPages(layer, scratch.home, scratch.folder, chatDb = File(scratch.home, "none.db"), name = { "Test Mac" }).also { it.changes = heard }
    private val photos = pages.photos!!
    private val contacts = pages.contacts!!

    @AfterTest
    fun after() = scratch.close()

    @Test
    fun `Photos asks once, and after a no says where to allow it`() {
        assertEquals(Readiness.NEEDS_PERMISSION to "Photos need a permission on Test Mac", photos.readiness())
        assertEquals(emptySet(), photos.abilities())
        layer.answer("photos.ask") {
            photoStatus = "allowed"
            json { put("read", "allowed") }
        }
        pages.asker.ask(Category.PHOTOS)
        assertTrue(eventually { heard.catalogue.get() == 1 })
        assertEquals(1, layer.count("photos.ask"))
        assertEquals(Readiness.READY to null, photos.readiness())
        assertEquals(setOf(Abilities.WRITE), photos.abilities())

        photoStatus = "denied"
        assertEquals(
            Readiness.NEEDS_PERMISSION to "Photos need a permission on Test Mac. Turn on OpenGarden in System Settings, Privacy & Security, Photos.",
            photos.readiness(),
        )
        pages.asker.ask(Category.PHOTOS)
        assertTrue(eventually { layer.count("settings.open") == 1 })
        assertEquals("Privacy_Photos", layer.asked.last { it.first == "settings.open" }.second["pane"]?.jsonPrimitive?.content)
        assertEquals(1, layer.count("photos.ask"))
    }

    @Test
    fun `the library comes newest first, a page at a time`() {
        photoStatus = "allowed"
        layer.answer("photos.list") { asked ->
            val offset = asked["offset"]!!.jsonPrimitive.int
            json {
                put("total", 3)
                putJsonArray("items") {
                    for (i in offset until minOf(3, offset + asked["limit"]!!.jsonPrimitive.int)) addJsonObject {
                        put("id", "p$i"); put("video", i == 2); put("taken", 1_000L - i); put("width", 4032); put("height", 3024)
                        if (i == 2) put("durationMs", 12_000)
                    }
                }
            }
        }
        val first = photos.list(null, null, 2)
        assertEquals(listOf("p0", "p1"), first.items.map { it.id })
        assertEquals(3, first.total)
        val second = photos.list(null, first.next, 2)
        assertEquals(listOf("p2"), second.items.map { it.id })
        assertTrue(second.items[0].video)
        assertEquals(12_000, second.items[0].durationMs)
        assertNull(second.next)
    }

    @Test
    fun `an original is written out once and read from where a copy left off`() {
        photoStatus = "allowed"
        layer.answer("photos.original") { asked ->
            val file = File(asked["folder"]!!.jsonPrimitive.content, "x.heic").apply { writeBytes(ByteArray(100) { it.toByte() }) }
            json { put("path", file.absolutePath); put("name", "IMG_0001.HEIC"); put("mime", "image/heic"); put("size", 100); put("fromCloud", true) }
        }
        assertContentEquals(ByteArray(100) { it.toByte() }, photos.read("p0", 0).use { it.readBytes() })
        assertContentEquals(ByteArray(30) { (it + 70).toByte() }, photos.read("p0", 70).use { it.readBytes() })
        assertEquals(1, layer.count("photos.original"))
    }

    @Test
    fun `a photo sent here is added to the library`() {
        photoStatus = "allowed"
        var added: File? = null
        layer.answer("photos.add") { asked ->
            added = File(asked["path"]!!.jsonPrimitive.content)
            assertTrue(added!!.isFile)
            assertEquals("true", asked["video"]?.jsonPrimitive?.content)
            json { put("id", "new-asset") }
        }
        val incoming = photos.write("clip.mov", 3, "video/quicktime")
        incoming.stream.write(byteArrayOf(1, 2, 3))
        val entry = incoming.commit()
        assertEquals("new-asset", entry.path)
        assertEquals(3, entry.size)
        assertTrue(added != null && !added!!.exists(), "the copy is gone once Photos has it")
    }

    @Test
    fun `thumbnails and previews come as Photos made them`() {
        photoStatus = "allowed"
        val jpeg = byteArrayOf(-1, -40, -1, -32)
        layer.answer("photos.picture") { json { put("data", Base64.getEncoder().encodeToString(jpeg)) } }
        assertContentEquals(jpeg, photos.thumbnail("p0", 256))
        assertContentEquals(jpeg, photos.preview("p0", 2048))
        assertEquals(2048, layer.asked.last { it.first == "photos.picture" }.second["size"]?.jsonPrimitive?.int)
        layer.answer("photos.picture") { json { put("error", "missing") } }
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { photos.thumbnail("gone", 256) }.code)
    }

    @Test
    fun `contacts come in the person's order, and are searched by name, number and address`() {
        contactStatus = "allowed"
        layer.answer("contacts.all") {
            json {
                putJsonArray("people") {
                    addJsonObject {
                        put("id", "1"); put("name", "Alex Doe"); put("organization", ""); put("photo", true)
                        putJsonArray("phones") { addJsonObject { put("value", "+44 7700 900123"); put("label", "mobile") } }
                        putJsonArray("emails") {}
                    }
                    addJsonObject {
                        put("id", "2"); put("name", ""); put("organization", "Corner Bakery"); put("photo", false)
                        putJsonArray("phones") {}
                        putJsonArray("emails") { addJsonObject { put("value", "hello@bakery.example"); put("label", "work") } }
                    }
                    addJsonObject {
                        put("id", "3"); put("name", ""); put("organization", ""); put("photo", false)
                        putJsonArray("phones") { addJsonObject { put("value", "555 0100") } }
                        putJsonArray("emails") {}
                    }
                }
            }
        }
        val all = contacts.list(null, null, 50)
        assertEquals(listOf("Alex Doe", "Corner Bakery", "555 0100"), all.items.map { it.name })
        assertEquals("mobile", all.items[0].phones[0].label)
        assertTrue(all.items[0].photo)
        assertEquals(listOf("1"), contacts.list("alex", null, 50).items.map { it.id })
        assertEquals(listOf("1"), contacts.list("07700 900123", null, 50).items.map { it.id })
        assertEquals(listOf("2"), contacts.list("BAKERY.example", null, 50).items.map { it.id })
        assertEquals(listOf("Alex Doe", "Corner Bakery"), contacts.list(null, null, 2).items.map { it.name })
        assertEquals("Alex Doe", contacts.nameFor("07700900123"))
        assertEquals("Corner Bakery", contacts.nameFor("Hello@Bakery.example"))
        assertNull(contacts.nameFor("+15550100009"))
        // Read once, until Contacts says it changed.
        contacts.list(null, null, 50)
        assertEquals(1, layer.count("contacts.all"))
        layer.say("contacts.changed")
        contacts.list(null, null, 50)
        assertEquals(2, layer.count("contacts.all"))
    }

    @Test
    fun `without leave Contacts asks, and gives Messages no names`() {
        assertEquals(Readiness.NEEDS_PERMISSION to "Contacts need a permission on Test Mac", contacts.readiness())
        assertNull(contacts.nameFor("+447700900123"))
        assertEquals(0, layer.count("contacts.all"))
        val error = assertFailsWith<ServiceError> { contacts.list(null, null, 50) }
        assertEquals(ServiceError.Code.NEEDS_PERMISSION, error.code)
    }
}
