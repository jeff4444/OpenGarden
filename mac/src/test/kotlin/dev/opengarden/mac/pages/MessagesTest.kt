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

import dev.opengarden.core.pages.Delivery
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.Service
import dev.opengarden.core.pages.ServiceError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** iMessage through the Mac, against a made-up Messages database: never this Mac's own. */
class MessagesTest {
    private val scratch = Scratch()
    private val db = File(scratch.home, "Library/Messages/chat.db").also { ChatFixture.make(it, scratch.home) }
    private val layer = TestLayer().apply {
        answer("contacts.status") { json { put("status", "allowed") } }
        answer("contacts.watch") { json { put("watching", false) } }
        answer("contacts.all") {
            json {
                putJsonArray("people") {
                    addJsonObject {
                        put("id", "c1"); put("name", "Sam"); put("organization", ""); put("photo", false)
                        putJsonArray("phones") { addJsonObject { put("value", "(555) 010-0001"); put("label", "mobile") } }
                        putJsonArray("emails") {}
                    }
                    addJsonObject {
                        put("id", "c2"); put("name", "Alex"); put("organization", ""); put("photo", false)
                        putJsonArray("phones") {}
                        putJsonArray("emails") { addJsonObject { put("value", "Alex@Example.com"); put("label", "home") } }
                    }
                }
            }
        }
    }
    private val heard = Heard()
    private val pages = MacPages(layer, scratch.home, scratch.folder, chatDb = db, name = { "Test Mac" }).also { it.changes = heard }
    private val messages = pages.messages!!

    @AfterTest
    fun after() = scratch.close()

    @Test
    fun `conversations come newest first, named from Contacts`() {
        val page = messages.conversations(null, 50)
        assertEquals(listOf("Sam", "Saturday", "+15550100003"), page.items.map { it.title })
        assertNull(page.next)
        val (sam, group, sms) = page.items
        assertEquals("iMessage;-;+15550100001", sam.id)
        assertEquals("Half six outside the station?", sam.snippet)
        assertEquals(false, sam.snippetMine)
        assertEquals(1, sam.unread)
        assertEquals(Service.IMESSAGE, sam.service)
        assertEquals(ChatFixture.at(400) / 1_000_000 + 978_307_200_000L, sam.last)
        assertTrue(group.group)
        assertEquals(listOf("Sam", "Alex"), group.people.map { it.name })
        assertEquals("Attachment", group.snippet)
        assertEquals(true, group.snippetMine)
        assertEquals(0, group.unread)
        assertEquals(Service.SMS, sms.service)
        assertEquals(ChatFixture.LONG_TEXT, sms.snippet)
        assertEquals(1, sms.unread)
    }

    @Test
    fun `conversations come a page at a time`() {
        val first = messages.conversations(null, 2)
        assertEquals(listOf("Sam", "Saturday"), first.items.map { it.title })
        val second = messages.conversations(first.next, 2)
        assertEquals(listOf("+15550100003"), second.items.map { it.title })
        assertNull(second.next)
    }

    @Test
    fun `a thread leaves out tapbacks and what was unsent, and says how each of mine went`() {
        val page = messages.thread("iMessage;-;+15550100001", null, 50)
        assertEquals(listOf("m4", "m2", "m1", "m9"), page.items.map { it.id })
        val (halfSix, cafe, tickets, failed) = page.items
        assertEquals("Half six outside the station?", halfSix.text)
        assertEquals("+15550100001", halfSix.from?.address)
        assertEquals("Sam", halfSix.from?.name)
        assertNull(halfSix.delivery)
        assertEquals("Café 🎟️ tickets", cafe.text)
        assertNull(cafe.from)
        assertEquals(Delivery.READ, cafe.delivery)
        assertEquals("Did you get the tickets?", tickets.text)
        assertEquals(Delivery.FAILED, failed.delivery)
        assertTrue(page.items.all { it.conversation == "iMessage;-;+15550100001" })
    }

    @Test
    fun `a thread goes back a page at a time`() {
        val first = messages.thread("iMessage;-;+15550100001", null, 3)
        assertEquals(listOf("m4", "m2", "m1"), first.items.map { it.id })
        val second = messages.thread("iMessage;-;+15550100001", first.next, 3)
        assertEquals(listOf("m9"), second.items.map { it.id })
        assertNull(second.next)
    }

    @Test
    fun `a group's thread has its attachments, not the hidden ones`() {
        val page = messages.thread("iMessage;+;chat100", null, 50)
        assertEquals(listOf("m7", "m5"), page.items.map { it.id })
        val photo = page.items[0]
        assertNull(photo.text)
        assertEquals(Delivery.SENT, photo.delivery)
        assertEquals(listOf("a1"), photo.attachments.map { it.id })
        assertEquals("image/jpeg", photo.attachments[0].mime)
        assertEquals("photo.jpg", photo.attachments[0].name)
        assertEquals("Alex", page.items[1].from?.name)
    }

    @Test
    fun `an unknown conversation isn't found`() {
        val error = assertFailsWith<ServiceError> { messages.thread("iMessage;-;nobody", null, 50) }
        assertEquals(ServiceError.Code.NOT_FOUND, error.code)
    }

    @Test
    fun `attachments are read from Messages' folder, from an offset, and nothing outside it`() {
        val bytes = messages.attachment("a1", 40).use { it.readBytes() }
        assertContentEquals(ByteArray(60) { (it + 40).toByte() }, bytes)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { messages.attachment("a3", 0) }.code)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { messages.attachment("nope", 0) }.code)
    }

    @Test
    fun `an attachment's picture is made here, small`() {
        val image = java.awt.image.BufferedImage(1200, 900, java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(image, "jpg", File(scratch.home, "Library/Messages/Attachments/ab/01/a1/photo.jpg"))
        val bytes = messages.attachmentPicture("a1", 160)!!
        val picture = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
        assertTrue(picture.width <= 160 && picture.height <= 160)
        assertEquals(ServiceError.Code.NOT_FOUND, assertFailsWith<ServiceError> { messages.attachmentPicture("a3", 160) }.code)
    }

    @Test
    fun `a new message is heard as it lands`() {
        messages.conversations(null, 50)
        ChatFixture.sqlite(
            db,
            """
            INSERT INTO message (ROWID, guid, text, handle_id, service, date, is_from_me, is_read) VALUES (11, 'm11', 'Running late', 3, 'SMS', ${ChatFixture.at(500)}, 0, 0);
            INSERT INTO chat_message_join VALUES (3, 11, ${ChatFixture.at(500)});
            """,
        )
        assertTrue(eventually { heard.messages.any { it.id == "m11" } }, "the new message was heard")
        val message = heard.messages.first { it.id == "m11" }
        assertEquals("SMS;-;+15550100003", message.conversation)
        assertEquals("Running late", message.text)
        assertTrue(eventually { heard.conversations.any { it.id == "SMS;-;+15550100003" && it.snippet == "Running late" && it.unread == 2 } })
    }

    @Test
    fun `one of mine being read is heard`() {
        messages.conversations(null, 50)
        ChatFixture.sqlite(db, "UPDATE message SET date_read = ${ChatFixture.at(600)}, is_delivered = 1 WHERE guid = 'm7';")
        assertTrue(eventually { heard.messages.any { it.id == "m7" && it.delivery == Delivery.READ } })
    }

    @Test
    fun `sending hands the Messages app the conversation, the text and the files, copied into its folder`() {
        layer.answer("messages.send") { json { put("sent", true) } }
        val file = File(scratch.root, "ticket.pdf").apply { writeText("made up") }
        val sent = messages.send("iMessage;-;+15550100001", emptyList(), " On my way ", listOf(file))
        assertEquals(Delivery.SENDING, sent.delivery)
        assertEquals("On my way", sent.text)
        val (_, asked) = layer.asked.last { it.first == "messages.send" }
        assertEquals("iMessage;-;+15550100001", asked["chat"]?.jsonPrimitive?.content)
        assertEquals("On my way", asked["text"]?.jsonPrimitive?.content)
        val staged = File((asked["files"] as JsonArray).single().jsonPrimitive.content)
        assertTrue(staged.path.startsWith(File(scratch.home, "Library/Messages/Attachments/OpenGarden").path))
        assertEquals("made up", staged.readText())
    }

    @Test
    fun `sending to a new person goes to their address`() {
        layer.answer("messages.send") { json { put("sent", true) } }
        messages.send(null, listOf("+15550100009"), "Hello", emptyList())
        val (_, asked) = layer.asked.last { it.first == "messages.send" }
        assertEquals("+15550100009", asked["to"]?.jsonPrimitive?.content)
        assertNull(asked["chat"])
        val group = assertFailsWith<ServiceError> { messages.send(null, listOf("+15550100009", "+15550100008"), "Hi", emptyList()) }
        assertEquals(ServiceError.Code.NOT_OFFERED, group.code)
    }

    @Test
    fun `sending without leave to control Messages says where to give it`() {
        layer.answer("messages.send") { json { put("error", "denied") } }
        val error = assertFailsWith<ServiceError> { messages.send("iMessage;-;+15550100001", emptyList(), "Hi", emptyList()) }
        assertEquals(ServiceError.Code.NEEDS_PERMISSION, error.code)
        assertEquals("Sending needs a permission on Test Mac. Turn on Messages under OpenGarden in System Settings, Privacy & Security, Automation.", error.words)
    }

    @Test
    fun `without Full Disk Access the tab says exactly where to allow it`() {
        assertEquals(Readiness.READY to null, messages.readiness())
        db.setReadable(false)
        val (readiness, needs) = messages.readiness()
        assertEquals(Readiness.NEEDS_PERMISSION, readiness)
        assertEquals("Messages need Full Disk Access on Test Mac. Turn on OpenGarden in System Settings, Privacy & Security, Full Disk Access.", needs)
        assertEquals(ServiceError.Code.NEEDS_PERMISSION, assertFailsWith<ServiceError> { messages.conversations(null, 50) }.code)
    }

    @Test
    fun `asking for Full Disk Access opens its pane of System Settings`() {
        db.setReadable(false)
        messages.ask()
        val (_, asked) = layer.asked.last { it.first == "settings.open" }
        assertEquals("Privacy_AllFiles", asked["pane"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a Mac that never used Messages has nothing to show`() {
        db.delete()
        assertEquals(Readiness.READY to null, messages.readiness())
        assertEquals(emptyList(), messages.conversations(null, 50).items)
    }

    @Test
    fun `marking read does nothing, as Messages can't be told`() {
        messages.markRead("iMessage;-;+15550100001")
        assertEquals(1, messages.conversations(null, 50).items[0].unread)
    }

    @Test
    fun `numbers match across the ways they are written`() {
        assertEquals(MacContacts.key("+1 (555) 010-0001"), MacContacts.key("5550100001"))
        assertEquals("alex@example.com", MacContacts.key(" Alex@Example.com "))
        assertEquals(978_307_200_000L, MacMessages.appleTime(0))
        assertEquals(978_307_200_000L + 1000, MacMessages.appleTime(1))
        // Since macOS 10.13, in nanoseconds: 5 November 2025, 13:20 UTC.
        assertEquals(1_762_348_800_000L, MacMessages.appleTime(ChatFixture.BASE))
        assertEquals(1_762_348_800_000L, MacMessages.appleTime(784_041_600L))
    }

    @Test
    fun `the native layer reads archived texts and refuses SQL it can't run`() {
        val answer = RealNative.layer.ask("sqlite.query") {
            put("path", db.absolutePath)
            put("sql", "SELECT attributedBody AS body FROM message WHERE guid IN ('m2', 'm4', 'm8') ORDER BY ROWID")
            putJsonArray("args") {}
            putJsonArray("decode") { add("body") }
        }!!
        assertEquals(listOf("Café 🎟️ tickets", "Half six outside the station?", ChatFixture.LONG_TEXT), answer.list("rows").map { (it as JsonArray)[0].text() })
        val wrong = RealNative.layer.ask("sqlite.query") {
            put("path", db.absolutePath)
            put("sql", "SELECT nothing FROM nowhere")
        }!!
        assertEquals("failed", wrong.error)
        val write = RealNative.layer.ask("sqlite.query") {
            put("path", db.absolutePath)
            put("sql", "DELETE FROM message")
        }!!
        assertEquals("failed", write.error)
        assertEquals(4, messages.thread("iMessage;-;+15550100001", null, 50).items.size)
        val missing = RealNative.layer.ask("sqlite.query") {
            put("path", File(scratch.root, "none.db").absolutePath)
            put("sql", "SELECT 1")
        }!!
        assertEquals("missing", missing.error)
    }
}
