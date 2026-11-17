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

package dev.opengarden.windows

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Explorer's Send to: entry names Windows allows, icons holding the device's picture, and what an entry asks. */
class SendToTest {
    @Test
    fun namesWindowsAllows() {
        assertEquals("Jeff’s MacBook Pro", WindowsSendTo.fileName("Jeff’s MacBook Pro"))
        assertEquals("Phone 2", WindowsSendTo.fileName("Phone: 2?"))
        assertEquals("Device", WindowsSendTo.fileName("..."))
    }

    @Test
    fun anIconHoldsThePictureAsItIs() {
        // A PNG's first 24 bytes: its signature, then IHDR with 112 by 112.
        val png = ByteBuffer.allocate(40).order(ByteOrder.BIG_ENDIAN)
            .put(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
            .putInt(13).put("IHDR".toByteArray()).putInt(112).putInt(112).array()
        val ico = WindowsSendTo.ico(png)
        val header = ByteBuffer.wrap(ico).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, header.getShort(0).toInt())
        assertEquals(1, header.getShort(2).toInt())
        assertEquals(1, header.getShort(4).toInt())
        assertEquals(112, ico[6].toInt() and 0xFF)
        assertEquals(png.size, header.getInt(14))
        assertEquals(22, header.getInt(18))
        assertContentEquals(png, ico.copyOfRange(22, ico.size))
    }

    @Test
    fun aNameCanOnlyBeWords() {
        // A name that once added a shortcut of its own: a new line, then fields of its choosing.
        val evil = "Phone\r\nC:\\Users\\x\\Startup\\a.lnk\tC:\\Windows\\System32\\cmd.exe\t/c calc\tx\ty"
        val name = WindowsSendTo.fileName(evil)
        assertFalse(name.any { it < ' ' }, name)
        assertFalse('\\' in name || ':' in name, name)
        val description = WindowsSendTo.description(evil)
        assertFalse(description.any { it < ' ' }, description)
        val list = WindowsSendTo.json(listOf(WindowsSendTo.Shortcut("C:\\SendTo\\$name.lnk", "C:\\OpenGarden.exe", "--send-to abc", "C:\\i.ico", description)))
        val read = Json.parseToJsonElement(list.toString()).jsonArray
        assertEquals(1, read.size)
        assertEquals("C:\\SendTo\\$name.lnk", read[0].jsonObject["link"]!!.jsonPrimitive.content)
        assertEquals(description, read[0].jsonObject["description"]!!.jsonPrimitive.content)
        // Text that turns around how a name reads goes too.
        assertEquals("Mac exe.gpj", WindowsSendTo.fileName("Mac\u202Eexe.gpj"))
    }

    @Test
    fun onlyIdsAsDevicesMakeThem() {
        assertTrue(WindowsSendTo.idFits("0123456789abcdef0123456789abcdef"))
        assertFalse(WindowsSendTo.idFits("abc --hidden"))
        assertFalse(WindowsSendTo.idFits("..\\..\\Startup\\x"))
        assertFalse(WindowsSendTo.idFits("abc\"x"))
        assertFalse(WindowsSendTo.idFits(""))
    }

    @Test
    fun anEntryAsksForItsDeviceAndTheFiles() {
        val (device, files) = WindowsSendTo.asked(listOf("--send-to", "abc123", "C:\\one.pdf", "D:\\two.jpg"))!!
        assertEquals("abc123", device)
        assertEquals(listOf(File("C:\\one.pdf"), File("D:\\two.jpg")), files)
        assertNull(WindowsSendTo.asked(listOf("--hidden")))
    }
}
