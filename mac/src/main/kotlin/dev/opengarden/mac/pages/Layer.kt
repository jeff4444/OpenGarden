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

import dev.opengarden.core.pages.ServiceError
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Base64

/**
 * How the Mac's sources ask the native layer (mac/native): the app's [Native], or a stand-in in
 * tests. The layer does and reports; what to ask, and what its answers mean, is decided here.
 */
interface Layer {
    /** Asks and waits. Null if the layer has stopped or took longer than [seconds]. */
    fun ask(command: String, seconds: Long = 10, with: JsonObjectBuilder.() -> Unit = {}): JsonObject?

    /** Hears [event] whenever the layer reports it, on the layer's own thread: don't block. */
    fun on(event: String, heard: (JsonObject) -> Unit)
}

/** The app's native layer as a [Layer]. */
class NativeLayer(private val native: Native) : Layer {
    override fun ask(command: String, seconds: Long, with: JsonObjectBuilder.() -> Unit): JsonObject? = native.ask(command, seconds, with)

    override fun on(event: String, heard: (JsonObject) -> Unit) = native.on(event, heard)
}

/** Reading the layer's answers. */
internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.list(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

internal fun JsonObject.bytes(key: String): ByteArray? = str(key)?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }

/** One of the layer's one-word reasons for not doing something ("denied", "missing", "busy", "failed"). */
internal val JsonObject.error: String? get() = str("error")

internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement?.number(): Long? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.longOrNull

internal fun failed(words: String, code: ServiceError.Code = ServiceError.Code.FAILED, cause: Throwable? = null) = ServiceError(code, words, cause)
