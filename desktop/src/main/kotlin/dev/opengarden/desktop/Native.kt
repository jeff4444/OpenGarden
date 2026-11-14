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

package dev.opengarden.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A desktop app's native layer: what only the system's own frameworks can do (mac/native, Swift, on
 * a Mac; windows/native, C++, on Windows). The app starts it, asks it to do things, and hears from
 * it what happens; it makes no decisions. They talk in lines of JSON over the layer's standard
 * input and output, the same lines on both systems, and it stops when the app does.
 */
class Native(binary: File) : Closeable {
    private val process = ProcessBuilder(binary.absolutePath).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val toNative = process.outputStream.bufferedWriter()
    private val asked = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    private val listeners = ConcurrentHashMap<String, (JsonObject) -> Unit>()
    private val nextId = AtomicLong(1)
    /** The native process has ended; whatever it did for the app is off. */
    @Volatile var stopped = false
        private set

    init {
        thread(name = "native-reader", isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine { line ->
                val message = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@forEachLine
                val answerTo = message["re"]?.jsonPrimitive?.long
                if (answerTo != null) {
                    asked.remove(answerTo)?.complete(message)
                } else {
                    message["on"]?.jsonPrimitive?.content?.let { event -> runCatching { listeners[event]?.invoke(message) } }
                }
            }
            // It has stopped: nobody still waiting will get an answer, and nobody asking later waits for one.
            stopped = true
            asked.values.forEach { it.completeExceptionally(IllegalStateException("the native layer stopped")) }
        }
    }

    /** Hears every [event] the native layer reports. Called on the layer's reading thread: don't block. */
    fun on(event: String, heard: (JsonObject) -> Unit) {
        listeners[event] = heard
    }

    /** Asks for something and waits for the answer. Null if it failed, stopped or took too long. */
    fun ask(command: String, seconds: Long = 10, with: JsonObjectBuilder.() -> Unit = {}): JsonObject? {
        if (stopped) return null
        val id = nextId.getAndIncrement()
        val answer = CompletableFuture<JsonObject>()
        asked[id] = answer
        return runCatching {
            write(buildJsonObject { put("id", id); put("do", command); with() })
            answer.get(seconds, TimeUnit.SECONDS).takeIf { it["ok"]?.jsonPrimitive?.content == "true" }
        }.getOrNull().also { asked.remove(id) }
    }

    /** Asks for something without waiting to hear how it went. */
    fun tell(command: String, with: JsonObjectBuilder.() -> Unit = {}) {
        runCatching { write(buildJsonObject { put("do", command); with() }) }
    }

    @Synchronized
    private fun write(message: JsonObject) {
        toNative.write(message.toString())
        toNative.newLine()
        toNative.flush()
    }

    override fun close() {
        // Closing its input is the layer's sign to undo what must not outlast the app (muted
        // speakers, an announcement on the network) and stop; it is ended only if it doesn't.
        runCatching { toNative.close() }
        if (!runCatching { process.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)) process.destroy()
    }

    companion object {
        /** Starts the native layer, from where the app's launcher or the build says it is. Null if it isn't there. */
        fun start(): Native? = start(System.getProperty("opengarden.native")?.let(::File))

        /** Starts the native layer at [binary]. Null if it isn't there. */
        fun start(binary: File?): Native? {
            val found = binary?.takeIf { it.canExecute() } ?: return null
            return runCatching { Native(found) }.getOrNull()
        }
    }
}
