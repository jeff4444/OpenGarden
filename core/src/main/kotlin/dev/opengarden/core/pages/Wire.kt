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

package dev.opengarden.core.pages

import dev.opengarden.core.SecureChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.CompletableFuture

/*
 * The frames of channel 16 (docs/PROTOCOL.md, "Device pages"). Each is one byte saying what it
 * is, two bytes giving the length of a short JSON header, the header, and then raw bytes when
 * there is content: a result, a picture, a piece of a file. A frame is never more than the link's
 * own limit, so anything larger goes in several.
 */
internal object Wire {
    const val CATALOGUE = 1
    const val ASK = 2
    const val ANSWER = 3
    const val MORE = 4
    const val CANCEL = 5
    const val WATCH = 6
    const val UNWATCH = 7
    const val EVENT = 8
    const val PIECE = 9
    const val WINDOW = 10
    const val END = 11
    /** "Tell me your catalogue and overview": sent on every link, since one sent unasked can arrive before the other end listens. */
    const val HELLO = 12

    /** How much of a file goes in one piece. */
    const val PIECE_SIZE = 256 * 1024

    /** How many pieces a sender may have on their way before it hears from the receiver. */
    const val WINDOW_PIECES = 16

    /** How many items a list sends at a time. */
    const val PAGE = 200

    /** The most content one frame carries (an answer's first part, or a MORE). */
    const val CONTENT_MAX = SecureChannel.MAX_BODY - 4096

    /** The largest answer that isn't a stream: a preview, a long list. */
    const val ANSWER_MAX = 32 * 1024 * 1024

    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    private val EMPTY = ByteArray(0)

    class Frame(val kind: Int, val header: JsonObject, private val body: ByteArray, val offset: Int) {
        val length: Int get() = body.size - offset
        fun content(): ByteArray = if (offset == body.size) EMPTY else body.copyOfRange(offset, body.size)
        fun text(): String = String(body, offset, body.size - offset, Charsets.UTF_8)
        fun copyTo(into: ByteArray, at: Int) = System.arraycopy(body, offset, into, at, length)
        fun write(out: java.io.OutputStream) = out.write(body, offset, length)
        fun update(digest: java.security.MessageDigest) = digest.update(body, offset, length)

        fun string(key: String): String? = (header[key] as? JsonPrimitive)?.contentOrNull
        fun long(key: String): Long? = (header[key] as? JsonPrimitive)?.longOrNull
        fun int(key: String): Int? = (header[key] as? JsonPrimitive)?.intOrNull
        fun bool(key: String): Boolean = (header[key] as? JsonPrimitive)?.booleanOrNull == true
    }

    fun encode(kind: Int, header: JsonObject, content: ByteArray = EMPTY, from: Int = 0, length: Int = content.size - from): ByteArray {
        val head = header.toString().toByteArray(Charsets.UTF_8)
        require(head.size <= 0xFFFF) { "header too long" }
        val out = ByteArray(3 + head.size + length)
        out[0] = kind.toByte()
        out[1] = (head.size shr 8).toByte()
        out[2] = head.size.toByte()
        System.arraycopy(head, 0, out, 3, head.size)
        System.arraycopy(content, from, out, 3 + head.size, length)
        require(out.size <= SecureChannel.MAX_BODY) { "frame too large" }
        return out
    }

    fun decode(body: ByteArray): Frame? {
        if (body.size < 3) return null
        val length = ((body[1].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF)
        if (3 + length > body.size) return null
        val header = runCatching { json.parseToJsonElement(String(body, 3, length, Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return null
        return Frame(body[0].toInt() and 0xFF, header, body, 3 + length)
    }

    /** A header from pairs, leaving out those whose value is null. */
    fun header(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(
        pairs.mapNotNull { (key, value) -> value?.let { key to element(it) } }.toMap(),
    )

    fun element(value: Any): JsonElement = when (value) {
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Enum<*> -> JsonPrimitive(value.name)
        else -> throw IllegalArgumentException("can't put ${value::class.simpleName} in a header")
    }

    /** How a [ServiceError.Code] is written: "not-offered", "needs-permission". */
    fun code(code: ServiceError.Code): String = code.name.lowercase().replace('_', '-')

    fun code(text: String?): ServiceError.Code =
        ServiceError.Code.entries.firstOrNull { code(it) == text } ?: ServiceError.Code.FAILED

    fun category(text: String?): Category? = Category.entries.firstOrNull { it.wire == text }

    fun sha(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).hex()
}

/** A category as the frames write it: "files", "photos". */
internal val Category.wire: String get() = name.lowercase()

internal fun ByteArray.hex(): String {
    val digits = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val b = this[i].toInt() and 0xFF
        out[2 * i] = digits[b shr 4]
        out[2 * i + 1] = digits[b and 0xF]
    }
    return String(out)
}

/** A future that has already failed with [error]. */
internal fun <T> failed(error: Throwable): CompletableFuture<T> = CompletableFuture<T>().apply { completeExceptionally(error) }

internal fun <T> done(value: T): CompletableFuture<T> = CompletableFuture.completedFuture(value)

/** What a category is called in a sentence, with its verb: "Files are", "Overview is". */
internal fun Category.said(): String = when (this) {
    Category.OVERVIEW -> "The overview is"
    Category.FILES -> "Files are"
    Category.PHOTOS -> "Photos are"
    Category.CONTACTS -> "Contacts are"
    Category.NOTIFICATIONS -> "Notifications are"
    Category.MESSAGES -> "Messages are"
}

internal fun Category.word(): String = when (this) {
    Category.OVERVIEW -> "its overview"
    Category.FILES -> "files"
    Category.PHOTOS -> "photos"
    Category.CONTACTS -> "contacts"
    Category.NOTIFICATIONS -> "notifications"
    Category.MESSAGES -> "messages"
}
