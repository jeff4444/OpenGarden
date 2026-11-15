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

/**
 * The app's native layer as a [Layer]. If it stops (macOS quit it, it crashed), the next ask
 * starts another with [start], at most every few seconds, and gives it what the last one had
 * been told: who listens for what, and what it was asked to watch.
 */
class NativeLayer(private val start: () -> Native?, first: Native?, private val log: java.io.File? = null) : Layer {
    constructor(native: Native) : this({ null }, native)

    /**
     * Notes what went wrong, and what was asked about permissions, in [log]: the command and a
     * one-word answer, never what was in it. For finding out why a page said it needs a permission.
     */
    private fun note(what: String) {
        val file = log ?: return
        runCatching {
            if (file.length() > 256 * 1024) file.renameTo(java.io.File(file.path + ".old"))
            file.appendText("${java.time.LocalTime.now().withNano(0)} $what\n")
        }
    }

    @Volatile private var native: Native? = first
    @Volatile private var startedAt = 0L
    private val listeners = java.util.concurrent.ConcurrentHashMap<String, (JsonObject) -> Unit>()
    private val watches = java.util.concurrent.CopyOnWriteArrayList<Pair<String, JsonObjectBuilder.() -> Unit>>()

    private fun current(): Native? {
        native?.takeIf { !it.stopped }?.let { return it }
        synchronized(this) {
            native?.takeIf { !it.stopped }?.let { return it }
            val now = System.currentTimeMillis()
            if (now - startedAt < RESTART_AFTER_MS) return null
            startedAt = now
            val fresh = start()
            note(if (fresh == null) "layer stopped; couldn't start another" else "layer stopped; started another")
            fresh ?: return null
            native?.close()
            native = fresh
            listeners.forEach { (event, heard) -> fresh.on(event, heard) }
            if (watches.isNotEmpty()) kotlin.concurrent.thread(name = "pages-rewatch", isDaemon = true) {
                for ((command, with) in watches) fresh.ask(command, 10, with)
            }
            return fresh
        }
    }

    override fun ask(command: String, seconds: Long, with: JsonObjectBuilder.() -> Unit): JsonObject? {
        val began = System.currentTimeMillis()
        val layer = current()
        val answer = layer?.ask(command, seconds, with)
        when {
            answer == null -> note("$command: no answer after ${System.currentTimeMillis() - began} ms" + if (layer == null) " (no layer)" else if (layer.stopped) " (stopped)" else "")
            answer.error != null -> note("$command: ${answer.error}")
            command.endsWith(".status") || command.endsWith(".ask") || command == "settings.open" ->
                note("$command: " + answer.entries.filter { it.key != "re" && it.key != "ok" }.joinToString(" ") { "${it.key}=${it.value}" }.take(120))
        }
        // A watch is asked once; a layer started again is asked again.
        if (answer != null && command.endsWith(".watch")) watches += command to with
        return answer
    }

    override fun on(event: String, heard: (JsonObject) -> Unit) {
        listeners[event] = heard
        current()?.on(event, heard)
    }

    private companion object {
        const val RESTART_AFTER_MS = 5_000L
    }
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
