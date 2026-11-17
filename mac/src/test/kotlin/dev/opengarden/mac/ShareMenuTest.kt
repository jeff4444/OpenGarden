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

package dev.opengarden.mac

import dev.opengarden.core.DeviceKind
import dev.opengarden.desktop.Sent
import dev.opengarden.desktop.ShareSource
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.ShareTarget
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.Socket
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Mac's Share menu as the extension speaks to the app: only with its secret, the devices, and files arriving whole. */
class ShareMenuTest {
    private val folder = createTempDirectory("share-menu").toFile()
    private val secret = File(folder, "secret").apply { writeText("0123456789abcdef0123456789abcdef") }

    private class Source(private val folder: File) : ShareSource {
        val sent = mutableListOf<Triple<String, List<File>, File?>>()
        override val inGarden: Boolean = true
        override fun targets() = listOf(
            ShareTarget("pro", "Pixel 10 Pro", DeviceKind.PHONE, PictureOf(DeviceKind.PHONE), here = true, takesFiles = true, line = "Connected · Wi-Fi"),
            ShareTarget("pc", "Jeff’s Zephyrus", DeviceKind.PC, PictureOf(DeviceKind.PC), here = false, takesFiles = true, line = "Away · last here today"),
        )
        override fun picture(target: ShareTarget, dark: Boolean) = byteArrayOf(1, 2, 3)
        override fun folder() = File(folder, "copies-${sent.size}").apply { mkdirs() }
        override fun send(id: String, files: List<File>, copiesIn: File?): Sent {
            sent += Triple(id, files, copiesIn)
            return Sent(true, "Sending them to Pixel 10 Pro.")
        }
    }

    @AfterTest
    fun tidy() {
        folder.deleteRecursively()
    }

    private fun menu(source: Source) = MacShareMenu(source, secret)

    private class Talk(port: Int) : AutoCloseable {
        val socket = Socket(InetAddress.getLoopbackAddress(), port)
        val input = BufferedInputStream(socket.getInputStream())
        fun say(message: JsonObject) = MacShareMenu.say(socket.getOutputStream(), message)
        fun hear(): JsonObject = assertNotNull(MacShareMenu.read(input))
        override fun close() = socket.close()
    }

    /** The extension's side of the opening: checks the app's proof, then gives its own (or [wrong] instead). */
    private fun Talk.open(wrong: String? = null): JsonObject {
        val mine = MacShareMenu.nonce()
        say(buildJsonObject { put("hello", 2); put("nonce", mine) })
        val answer = hear()
        assertTrue(answer["ok"]!!.jsonPrimitive.boolean)
        val theirs = answer["nonce"]!!.jsonPrimitive.content
        // The app proved it holds the secret, before the extension said anything that could tell it.
        assertEquals(MacShareMenu.prove(secret.readText(), "app", mine, theirs), answer["proof"]!!.jsonPrimitive.content)
        say(buildJsonObject { put("proof", wrong ?: MacShareMenu.prove(secret.readText(), "extension", theirs, mine)) })
        return hear()
    }

    @Test
    fun withoutTheExtensionsSecretNothingIsSaid() {
        val source = Source(folder)
        menu(source).use { menu ->
            Talk(assertNotNull(menu.port)).use { talk ->
                assertFalse(talk.open(wrong = MacShareMenu.prove("not it", "extension", "a", "b"))["ok"]!!.jsonPrimitive.boolean)
                // And nothing more: the app closed it.
                assertEquals(null, MacShareMenu.read(talk.input))
            }
            // The old opening, saying the secret itself, is answered with nothing but a no.
            Talk(assertNotNull(menu.port)).use { talk ->
                talk.say(buildJsonObject { put("hello", 1); put("secret", secret.readText()) })
                assertFalse(talk.hear()["ok"]!!.jsonPrimitive.boolean)
            }
        }
        assertTrue(source.sent.isEmpty())
    }

    @Test
    fun theSecretNeverCrossesTheConnection() {
        // A proof is for those two nonces alone, and isn't the secret.
        val a = MacShareMenu.prove(secret.readText(), "app", "n1", "n2")
        assertFalse(secret.readText() in a)
        assertTrue(a != MacShareMenu.prove(secret.readText(), "app", "n1", "n3"))
        assertTrue(a != MacShareMenu.prove(secret.readText(), "extension", "n1", "n2"))
        // The extension's Swift (Secret.prove) gives exactly this for the same inputs.
        assertEquals("eea632bfb12815245ca5510e729b87e6a9c8fcb8b3efd41feb27496caf3ef218", MacShareMenu.prove("0123456789abcdef0123456789abcdef", "app", "aaaa", "bbbb"))
    }

    @Test
    fun theDevicesThenTheFilesArriveWhole() {
        val source = Source(folder)
        val one = Random.nextBytes(300_000)
        val two = "synthetic".toByteArray()
        menu(source).use { menu ->
            Talk(assertNotNull(menu.port)).use { talk ->
                assertTrue(talk.open()["ok"]!!.jsonPrimitive.boolean)
                talk.say(buildJsonObject { put("op", "devices") })
                val devices = talk.hear()["devices"]!!.jsonArray.map { it.jsonObject }
                assertEquals(listOf("pro", "pc"), devices.map { it["id"]!!.jsonPrimitive.content })
                assertEquals(listOf(true, false), devices.map { it["here"]!!.jsonPrimitive.boolean })
                talk.say(buildJsonObject {
                    put("op", "send")
                    put("to", "pro")
                    put("files", buildJsonArray {
                        add(buildJsonObject { put("name", "../../escape.bin"); put("size", one.size) })
                        add(buildJsonObject { put("name", "note.txt"); put("size", two.size) })
                    })
                })
                talk.socket.getOutputStream().apply { write(one); write(two); flush() }
                val answer = talk.hear()
                assertTrue(answer["ok"]!!.jsonPrimitive.boolean)
                assertEquals("Sending them to Pixel 10 Pro.", answer["words"]!!.jsonPrimitive.content)
            }
        }
        val (to, files, copies) = source.sent.single()
        assertEquals("pro", to)
        // The name keeps nothing of a folder: it stays in the share's own folder.
        assertEquals(listOf("escape.bin", "note.txt"), files.map { it.name })
        assertTrue(files.all { it.parentFile == copies })
        assertContentEquals(one, files[0].readBytes())
        assertContentEquals(two, files[1].readBytes())
    }

    @Test
    fun namesAreMadeSafeAndKeptApart() {
        assertEquals("passwd", MacShareMenu.clean("/etc/passwd"))
        assertEquals("hidden", MacShareMenu.clean(".hidden"))
        assertEquals("File", MacShareMenu.clean(""))
        val used = HashSet<String>()
        assertEquals(listOf("a.txt", "a 2.txt", "A 3.txt"), listOf("a.txt", "a.txt", "A.txt").map { MacShareMenu.unique(it, used) })
    }
}
