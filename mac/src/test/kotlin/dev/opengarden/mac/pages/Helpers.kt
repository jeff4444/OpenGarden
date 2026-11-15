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

import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.Overview
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The real native layer the build made (mac/build/native), shared by every test in a run. */
object RealNative {
    val layer: Layer by lazy {
        val binary = File(System.getProperty("opengarden.native") ?: error("the build sets opengarden.native"))
        NativeLayer(Native(binary))
    }
}

/**
 * A native layer for tests: answers what a test gives it, and passes the rest to [real]. What
 * would touch this Mac's own photos, contacts or Messages app, or open System Settings, is never
 * passed on: it is answered as if nothing had been allowed.
 */
class TestLayer(private val real: Layer? = RealNative.layer) : Layer {
    val answers = mutableMapOf<String, (JsonObject) -> JsonObject?>()
    val asked = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    private val listeners = mutableMapOf<String, (JsonObject) -> Unit>()

    fun count(command: String) = asked.count { it.first == command }

    fun answer(command: String, reply: (JsonObject) -> JsonObject?) {
        answers[command] = reply
    }

    override fun ask(command: String, seconds: Long, with: JsonObjectBuilder.() -> Unit): JsonObject? {
        val request = buildJsonObject(with)
        asked += command to request
        answers[command]?.let { return it(request) }
        return when {
            command == "photos.status" -> json { put("read", "unasked"); put("add", "unasked") }
            command == "contacts.status" -> json { put("status", "unasked") }
            command.startsWith("photos.") || command.startsWith("contacts.") -> json { put("error", "denied") }
            command == "messages.send" || command == "settings.open" -> json { put("error", "failed") }
            else -> real?.ask(command, seconds, with)
        }
    }

    override fun on(event: String, heard: (JsonObject) -> Unit) {
        listeners[event] = heard
        real?.on(event, heard)
    }

    /** Says [event] as if the native layer had. */
    fun say(event: String, more: JsonObject = JsonObject(emptyMap())) {
        listeners[event]?.invoke(more)
    }
}

fun json(with: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(with)

/** What the sources said changed. */
class Heard : Changes {
    val catalogue = AtomicInteger()
    val overviews = CopyOnWriteArrayList<Overview>()
    val messages = CopyOnWriteArrayList<Message>()
    val conversations = CopyOnWriteArrayList<Conversation>()
    val photos = AtomicInteger()
    val folders = CopyOnWriteArrayList<String>()

    override fun catalogueChanged() { catalogue.incrementAndGet() }
    override fun overviewChanged(overview: Overview) { overviews += overview }
    override fun messageChanged(message: Message) { messages += message }
    override fun conversationChanged(conversation: Conversation) { conversations += conversation }
    override fun photosChanged() { photos.incrementAndGet() }
    override fun folderChanged(path: String) { folders += path }
}

/** A made-up home folder and app folder, removed after the test. */
class Scratch : AutoCloseable {
    val root: File = kotlin.io.path.createTempDirectory("opengarden-mac-test").toFile().canonicalFile
    val home = File(root, "home").also { it.mkdirs() }
    val folder = File(root, "app").also { it.mkdirs() }

    override fun close() {
        root.walkBottomUp().forEach { it.setReadable(true); it.setWritable(true) }
        root.deleteRecursively()
    }
}

/** Waits up to [seconds] for [done]. */
fun eventually(seconds: Int = 5, done: () -> Boolean): Boolean {
    val until = System.currentTimeMillis() + seconds * 1000L
    while (System.currentTimeMillis() < until) {
        if (done()) return true
        Thread.sleep(50)
    }
    return done()
}
