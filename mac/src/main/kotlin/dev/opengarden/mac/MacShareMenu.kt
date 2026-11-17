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

import dev.opengarden.desktop.ShareSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * OpenGarden in the Mac's Share menu. The menu's entry is the Share extension inside the app
 * (mac/share), which macOS runs in a sandbox of its own: it can't read the garden, so it asks the
 * app, over this Mac's own loopback, which devices take files, and hands over what was shared.
 *
 * Only the extension may ask. It keeps a secret in its own container, which other sandboxed apps
 * can't read or write; the app reads the same file (it is by the same developer, so macOS lets
 * it). The secret never crosses the connection: each end proves it holds it with an HMAC over
 * both ends' fresh nonces, the app first (security #9), so a program that took the port first can
 * neither learn it nor be handed what was shared; and the app answers nothing else to anyone who
 * can't prove it.
 *
 * Each message is a line of JSON; what was shared follows a `send` as its bytes, each file after
 * the other. See docs/PROTOCOL.md, "The Mac's Share menu".
 */
internal class MacShareMenu(
    private val share: ShareSource,
    private val secretFile: File = defaultSecret,
    /** In a test run (-Dopengarden.debug=true): where pictures of the sheet go. Null otherwise. */
    private val debugFolder: File? = null,
) : Closeable {

    private val server: ServerSocket? = PORTS.firstNotNullOfOrNull { port ->
        runCatching { ServerSocket(port, 8, InetAddress.getLoopbackAddress()) }.getOrNull()
    }

    /** The port it listens on; null if every one it may use was taken. */
    val port: Int? get() = server?.localPort

    private val pool = Executors.newFixedThreadPool(4) { Thread(it, "share-menu").apply { isDaemon = true } }

    init {
        server?.let { listening ->
            thread(name = "share-menu-accept", isDaemon = true) {
                while (!listening.isClosed) {
                    val socket = runCatching { listening.accept() }.getOrNull() ?: continue
                    pool.execute { socket.use { runCatching { serve(it) } } }
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 60_000
        val input = BufferedInputStream(socket.getInputStream(), 256 * 1024)
        val output = socket.getOutputStream()
        val hello = read(input) ?: return
        val secret = secret()
        val theirs = hello["nonce"]?.jsonPrimitive?.content?.takeIf { it.length in 32..128 }
        if (secret == null || theirs == null) {
            say(output, buildJsonObject { put("ok", false); put("words", "Open OpenGarden once more, then share again.") })
            return
        }
        // The app proves itself first; only then does the extension prove itself, and say anything.
        val mine = nonce()
        say(output, buildJsonObject { put("ok", true); put("v", 2); put("nonce", mine); put("proof", prove(secret, "app", theirs, mine)) })
        val proof = read(input)?.get("proof")?.jsonPrimitive?.content ?: return
        if (!MessageDigest.isEqual(prove(secret, "extension", mine, theirs).toByteArray(), proof.toByteArray())) {
            say(output, buildJsonObject { put("ok", false); put("words", "Open OpenGarden once more, then share again.") })
            return
        }
        say(output, buildJsonObject { put("ok", true) })
        while (true) {
            val ask = read(input) ?: return
            when (ask["op"]?.jsonPrimitive?.content) {
                "devices" -> say(output, devices(dark = ask["dark"]?.jsonPrimitive?.content == "true"))
                "send" -> say(output, send(ask, input))
                // Tests only: a picture of the sheet, kept in the app's folder.
                "snapshot" -> if (debugFolder != null) {
                    ask["png"]?.jsonPrimitive?.content?.let { png ->
                        runCatching { File(debugFolder, "share-sheet-${ask["name"]?.jsonPrimitive?.content?.filter(Char::isLetterOrDigit) ?: "x"}.png").writeBytes(Base64.getDecoder().decode(png)) }
                    }
                    say(output, buildJsonObject { put("ok", true) })
                }
                else -> say(output, buildJsonObject { put("ok", false); put("words", "OpenGarden didn’t understand that. Update it, then try again.") })
            }
        }
    }

    /** The extension's secret, as it keeps it; null if it has none yet. */
    private fun secret(): String? = runCatching { secretFile.readText().trim() }.getOrNull()?.takeIf { it.length >= 32 }

    private fun devices(dark: Boolean): JsonObject = buildJsonObject {
        put("inGarden", share.inGarden == true)
        // Tests only (-Dopengarden.debug=true -Dopengarden.shareChoose=ID): the sheet chooses the device whose id starts so, as a click would.
        if (debugFolder != null) System.getProperty("opengarden.shareChoose")?.let { id -> share.targets().firstOrNull { it.id.startsWith(id) }?.let { put("choose", it.id) } }
        put("devices", buildJsonArray {
            for (target in share.targets()) add(buildJsonObject {
                put("id", target.id)
                put("name", target.name)
                put("kind", target.kind.name.lowercase())
                put("here", target.here)
                put("line", target.line)
                put("takesFiles", target.takesFiles)
                share.picture(target, dark)?.let { put("picture", Base64.getEncoder().encodeToString(it)) }
            })
        })
    }

    /** Takes the files that follow [ask] into a folder of the app's own, then sends them. */
    private fun send(ask: JsonObject, input: InputStream): JsonObject {
        val to = ask["to"]?.jsonPrimitive?.content ?: return refused("Choose a device to send to.")
        val files = ask["files"]?.jsonArray?.map { it.jsonObject } ?: return refused("There was nothing to send.")
        if (files.isEmpty() || files.size > MAX_FILES) return refused("Send at most $MAX_FILES files at a time.")
        val folder = share.folder()
        val copies = mutableListOf<File>()
        try {
            val used = HashSet<String>()
            for (file in files) {
                val size = file["size"]?.jsonPrimitive?.long ?: -1
                if (size < 0) return refused("A file’s size was missing.")
                val name = unique(clean(file["name"]?.jsonPrimitive?.content ?: "File"), used)
                val copy = File(folder, name)
                copy.outputStream().use { out -> copy(input, out, size) }
                copies += copy
            }
        } catch (e: Exception) {
            folder.deleteRecursively()
            throw e
        }
        val sent = share.send(to, copies, copiesIn = folder)
        return buildJsonObject {
            put("ok", sent.ok)
            put("words", sent.words)
            put("count", sent.transfers.size)
        }
    }

    private fun refused(words: String) = buildJsonObject { put("ok", false); put("words", words) }

    override fun close() {
        runCatching { server?.close() }
        pool.shutdownNow()
    }

    companion object {
        /** Where the extension looks, in order: the first is almost always free. */
        val PORTS = listOf(47827, 47837, 47847)

        /** The extension's bundle id, which names its container. */
        const val EXTENSION = "dev.opengarden.mac.share"

        const val MAX_FILES = 500

        /**
         * What [role] ("app" or "extension") says to prove it holds [secret]: HMAC-SHA256 over its
         * role and the two nonces, the other end's first, as hex (the extension's Secret.prove).
         */
        fun prove(secret: String, role: String, theirs: String, mine: String): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal("opengarden share $role\n$theirs\n$mine".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        /** 32 random bytes as hex, made for one connection. */
        fun nonce(): String = ByteArray(32).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

        private const val MAX_LINE = 4 * 1024 * 1024

        /** The extension's bundle inside [app]. */
        fun extensionIn(app: File) = File(app, "Contents/PlugIns/OpenGarden Share.appex")

        /**
         * Tells macOS about the extension inside [app] and, the first time only (a mark in
         * [folder] remembers), switches it on: macOS lists a new Share extension only once it is.
         */
        fun register(app: File, folder: File) {
            val extension = extensionIn(app).takeIf { it.isDirectory } ?: return
            fun run(vararg command: String) = runCatching {
                val process = ProcessBuilder(*command).redirectErrorStream(true).start()
                process.inputStream.readBytes()
                process.waitFor()
            }.getOrDefault(-1)
            run("/usr/bin/pluginkit", "-a", extension.absolutePath)
            val mark = File(folder, "share-extension-on")
            if (mark.exists()) return
            if (run("/usr/bin/pluginkit", "-e", "use", "-i", EXTENSION) == 0) runCatching { mark.writeText("${System.currentTimeMillis()}\n") }
        }

        val defaultSecret: File get() =
            File(System.getProperty("user.home"), "Library/Containers/$EXTENSION/Data/Library/Application Support/OpenGarden/secret")

        private val json = Json { ignoreUnknownKeys = true }

        /** One line of JSON; null at the end. */
        fun read(input: InputStream): JsonObject? {
            val line = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (line.size() == 0) null else throw EOFException()
                if (b == '\n'.code) break
                if (line.size() >= MAX_LINE) throw IllegalStateException("line too long")
                line.write(b)
            }
            return json.parseToJsonElement(line.toString(Charsets.UTF_8)).jsonObject
        }

        fun say(output: OutputStream, message: JsonObject) {
            output.write((message.toString() + "\n").toByteArray(Charsets.UTF_8))
            output.flush()
        }

        private fun copy(input: InputStream, output: OutputStream, size: Long) {
            val buffer = ByteArray(256 * 1024)
            var left = size
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) throw EOFException("the file stopped short")
                output.write(buffer, 0, n)
                left -= n
            }
        }

        /** A name safe to make a file of: no folders, nothing hidden, not too long. */
        fun clean(name: String): String {
            val plain = name.substringAfterLast('/').replace(Regex("[\\u0000-\\u001f:]"), "").trim().trimStart('.')
            return plain.take(200).ifEmpty { "File" }
        }

        /** [name], or "name 2.ext" and so on if a file of this share already has it. */
        fun unique(name: String, used: MutableSet<String>): String {
            var candidate = name
            var n = 2
            val base = name.substringBeforeLast('.', name)
            val ending = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
            while (!used.add(candidate.lowercase())) candidate = "$base ${n++}$ending"
            return candidate
        }
    }
}
