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

import dev.opengarden.core.live.AudioWant
import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.Display
import dev.opengarden.core.live.Grant
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.LiveHost
import dev.opengarden.core.live.LiveService
import dev.opengarden.core.live.Offer
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Sending
import dev.opengarden.core.live.VideoWant
import dev.opengarden.desktop.Native
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.Closeable
import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * This Mac's part in live sessions: everything goes to OpenGarden Media (mac/media), the small app
 * inside OpenGarden.app that shows a phone's screen in a window of its own, plays its sound, and
 * sends this Mac's screen to a phone. Media is started the first time it is needed and again if
 * it stops; the sessions it had end, and the other ends hear so. The picture and sound go over
 * each session's own connection, which Media opens: never through here.
 *
 * What it can do comes from macOS: Screen Recording (to send the whole screen when a phone asks)
 * and Accessibility (for the phone to use the Mac), read without asking. The sharing picker,
 * when someone at the Mac starts it ([showThisMac]), needs neither.
 */
class MacLive(
    /** OpenGarden Media's program; when it isn't there this Mac sends and shows nothing. */
    private val media: File?,
    /** Where Media's own notes go (never what a session carried). */
    private val troubles: File? = null,
    /** "Jeff's MacBook Pro", for the words people see. */
    private val thisMac: () -> String = { "this Mac" },
) : LiveHost {
    /** What another device is called, for a mirror window's title. Set by whoever has the garden's devices. */
    @Volatile var names: (String) -> String? = { null }

    @Volatile private var service: LiveService? = null
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }
    private val layer = MediaLayer()

    /** Sessions Media has, by id: what to end if it stops. */
    private val sessions = ConcurrentHashMap<String, Kind>()
    private val previews = ConcurrentHashMap<String, (ByteArray) -> Unit>()
    private val controls = java.util.concurrent.CopyOnWriteArrayList<(String, JsonObject) -> Unit>()

    /** "Show this Mac on a phone" waiting for the phone's request, which arrives as a [send]. */
    @Volatile private var showing: CompletableFuture<String>? = null

    /** Watches for Screen Recording or Accessibility being switched on or off, to say so in the offer. */
    private val watcher = Executors.newSingleThreadScheduledExecutor { Thread(it, "live-mac").apply { isDaemon = true } }
    @Volatile private var given = AppKit.screenRecording() to AppKit.accessibility()

    val available: Boolean get() = media?.canExecute() == true

    override fun attach(service: LiveService) {
        this.service = service
        watcher.scheduleWithFixedDelay({
            val now = AppKit.screenRecording() to AppKit.accessibility()
            if (now != given) {
                given = now
                runCatching { service.offerChanged() }
            }
            layer.checkStopped()
        }, 3, 3, TimeUnit.SECONDS)
    }

    override fun offer(): Offer {
        if (!available) return Offer()
        val (screen, access) = AppKit.screenRecording() to AppKit.accessibility()
        val needs = listOfNotNull(
            if (!screen) "Screen Recording is off on ${thisMac()}: to show it from a phone, switch on OpenGarden in System Settings, Privacy & Security, Screen & System Audio Recording." else null,
            if (!access) "Accessibility is off on ${thisMac()}, so a phone can watch it but not use it." else null,
        )
        return Offer(
            // The sharing picker needs no permission, so this Mac can always be sent when someone is at it.
            sends = setOf(Kind.COMPUTER),
            shows = setOf(Kind.SCREEN, Kind.APP, Kind.CAMERA),
            displays = displays(),
            encodes = setOf(Codec.H264, Codec.OPUS, Codec.PCM),
            decodes = setOf(Codec.H264, Codec.H265, Codec.OPUS, Codec.AAC, Codec.PCM),
            control = access,
            separate = false,
            needs = if (needs.isEmpty()) emptyMap() else mapOf(Kind.COMPUTER to needs.joinToString(" ")),
        )
    }

    private fun displays(): List<Display> {
        var others = 1
        return AppKit.displays().map { (id, inside, size) ->
            Display(id.toUInt().toString(), if (inside) "Built-in display" else "Display ${++others}", size.first, size.second)
        }
    }

    override fun send(session: String, key: ByteArray, request: Request, watcher: String): Sending {
        if (!available) throw LiveError(LiveError.Code.NOT_OFFERED, "OpenGarden Media is missing from this copy of OpenGarden")
        if (request.kind != Kind.COMPUTER) throw LiveError(LiveError.Code.NOT_OFFERED, "${thisMac()} sends only its own screen")
        if (request.display != null && !AppKit.screenRecording()) throw LiveError(LiveError.Code.NEEDS_PERMISSION, screenWords())
        val answer = layer.ask("send", 10) {
            put("session", session)
            put("key", key.base64url())
            put("request", json.encodeToJsonElement(request))
            put("watcher", names(watcher) ?: watcher)
        } ?: throw LiveError(LiveError.Code.FAILED, "OpenGarden Media didn't answer")
        when (answer.text("error")) {
            null -> {}
            "screen-recording" -> throw LiveError(LiveError.Code.NEEDS_PERMISSION, screenWords())
            "not-offered", "codec" -> throw LiveError(LiveError.Code.NOT_OFFERED, "${thisMac()} can't send a picture that device can show")
            else -> throw LiveError(LiveError.Code.FAILED, "${thisMac()} couldn't start sending its screen")
        }
        sessions[session] = request.kind
        if (request.display == null) showing?.takeIf { !it.isDone }?.complete(session)
        return Sending(answer.int("port") ?: 0, codec(answer.text("video")), codec(answer.text("audio")))
    }

    private fun screenWords() = "Screen Recording is off on ${thisMac()}. Switch on OpenGarden in System Settings, Privacy & Security, Screen & System Audio Recording, on ${thisMac()}."

    override fun watch(session: String, grant: Grant, source: String, request: Request, output: Output) {
        val name = names(source) ?: "Live"
        if (!available) {
            ended(session, "OpenGarden Media is missing from this copy of OpenGarden")
            return
        }
        sessions[session] = request.kind
        // The window is asked for here, so this app lets Media come to the front.
        if (output == Output.WINDOW) layer.pid()?.let(AppKit::yieldTo)
        val answer = layer.ask("watch", 10) {
            put("session", session)
            putJsonArray("hosts") { grant.hosts.forEach { add(JsonPrimitive(it)) } }
            put("port", grant.port)
            put("key", grant.key)
            put("kind", serial(request.kind))
            put("output", output.name.lowercase())
            grant.video?.let { put("video", serial(it)) }
            grant.audio?.let { put("audio", serial(it)) }
            put("divert", request.audio?.divert ?: true)
            put("control", request.control)
            put("separate", runCatching { service?.offer(source)?.separate }.getOrNull() ?: false)
            put("title", name)
            put("request", json.encodeToJsonElement(request))
        }
        when {
            answer == null -> ended(session, "OpenGarden Media didn't answer")
            answer.text("error") == "missing" -> ended(session, "The webcam isn't part of this copy of OpenGarden")
            answer.text("error") != null -> ended(session, "$name couldn't be shown here")
        }
    }

    /** A session ended here (Media couldn't start it): the service tells the other end. */
    private fun ended(session: String, why: String?) {
        sessions.remove(session)
        val service = service ?: return
        thread(name = "live-mac-ended", isDaemon = true) { runCatching { service.ended(session, why) } }
    }

    override fun end(session: String, why: String?) {
        if (sessions.remove(session) == null) return
        previews.remove(session)
        layer.tell("end") {
            put("session", session)
            why?.let { put("why", it) }
        }
    }

    override fun open(url: String, at: Double?, from: String) {
        layer.ask("open", 5) {
            put("url", url)
            at?.let { put("at", it) }
        }
    }

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable {
        previews[session] = frames
        return Closeable { previews.remove(session, frames) }
    }

    /**
     * "Show this Mac on a phone", from the menu bar panel: macOS's sharing picker opens on this
     * Mac, the person chooses the whole screen or a window, and [phone] is asked to watch it.
     * Completes with the session's id once the phone is watching, or fails with [LiveError]
     * (nothing chosen, the phone away or without the newer app).
     */
    fun showThisMac(phone: String): CompletableFuture<String> {
        val result = CompletableFuture<String>()
        if (!available) {
            result.completeExceptionally(LiveError(LiveError.Code.NOT_OFFERED, "OpenGarden Media is missing from this copy of OpenGarden"))
            return result
        }
        thread(name = "live-show-mac", isDaemon = true) {
            layer.pid()?.let(AppKit::yieldTo)
            val picked = layer.ask("pick", 600)
            val why = when {
                picked == null -> "OpenGarden Media didn't answer"
                picked.text("error") == "cancelled" -> "Nothing was chosen to show"
                picked.text("error") != null -> "macOS didn't open its sharing picker"
                else -> null
            }
            if (why != null) {
                result.completeExceptionally(LiveError(LiveError.Code.FAILED, why))
                return@thread
            }
            showing = result
            val request = Request(
                kind = Kind.COMPUTER,
                display = null,
                video = VideoWant(maxSide = 1920, fps = 60, codecs = listOf(Codec.H264)),
                audio = AudioWant(codecs = listOf(Codec.OPUS, Codec.PCM), divert = false),
                control = AppKit.accessibility(),
            )
            invite(phone, request).whenComplete { id, error ->
                when {
                    error != null -> result.completeExceptionally(error.cause as? LiveError ?: error as? LiveError ?: LiveError(LiveError.Code.FAILED, "${names(phone) ?: "The phone"} didn't answer", error))
                    id is String -> result.complete(id)
                }
            }
            // The phone's request is a send() that completes it; given up on after a minute.
            result.orTimeout(60, TimeUnit.SECONDS)
        }
        return result
    }

    /**
     * Asks [phone] to watch this Mac: the phone's service answers with an ordinary request for
     * [request], which comes back as [send]. CONTRACT REQUEST (screens-build/requests.md): core's
     * LiveService has no way yet for a source to ask; until it has `invite(device, request)`, this
     * finds it by name if a newer core has it, and otherwise says it isn't in this build.
     */
    private fun invite(phone: String, request: Request): CompletableFuture<*> {
        val service = service ?: return CompletableFuture.failedFuture<Any>(LiveError(LiveError.Code.FAILED, "Live sessions haven't started"))
        val method = service.javaClass.methods.firstOrNull { it.name == "invite" && it.parameterCount == 2 && it.parameterTypes[1] == Request::class.java }
            ?: return CompletableFuture.failedFuture<Any>(LiveError(LiveError.Code.NOT_OFFERED, "Showing this Mac on a phone isn't in this build of OpenGarden yet"))
        return runCatching { method.invoke(service, phone, request) as CompletableFuture<*> }
            .getOrElse { CompletableFuture.failedFuture<Any>(LiveError(LiveError.Code.FAILED, "${names(phone) ?: "The phone"} couldn't be asked", it)) }
    }

    /** Asks macOS for Screen Recording or Accessibility: only when the person pressed a button for it. */
    fun askScreenRecording(): Boolean = layer.ask("permission.ask") { put("what", "screen") }?.bool("given") ?: false

    fun askAccessibility(): Boolean = layer.ask("permission.ask") { put("what", "accessibility") }?.bool("given") ?: false

    /** Opens System Settings at Screen Recording ("screen") or Accessibility ("accessibility"). */
    fun openSettings(what: String): Boolean = layer.ask("settings.open") { put("what", what) }?.bool("opened") ?: false

    /** A control message to a watched session's source (the Camera feature's `camera.zoom` and the rest). */
    fun control(session: String, name: String, fields: JsonObject = JsonObject(emptyMap())) {
        layer.tell("session.control") {
            put("session", session)
            put("name", name)
            put("fields", fields)
        }
    }

    /** Hears control messages from watched sessions' sources that Media doesn't handle itself (`camera.state`, `camera.taken`). */
    fun onControl(heard: (session: String, message: JsonObject) -> Unit): Closeable {
        controls += heard
        return Closeable { controls -= heard }
    }

    private fun heard(event: String, message: JsonObject) {
        val session = message.text("session")
        when (event) {
            "ended" -> if (session != null && sessions.remove(session) != null) {
                previews.remove(session)
                runCatching { service?.ended(session, message.text("why")) }
            }
            "preview" -> {
                val frames = session?.let { previews[it] } ?: return
                val jpeg = message.text("jpeg")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() } ?: return
                runCatching { frames(jpeg) }
            }
            "control" -> {
                val inside = message["message"] as? JsonObject ?: return
                controls.forEach { runCatching { it(session ?: return@forEach, inside) } }
            }
            "status" -> runCatching { service?.offerChanged() }
        }
    }

    /**
     * OpenGarden Media, started when first asked for and again if it stops (at most every few
     * seconds), as the pages' native layer is. When it stops, the sessions it had end.
     */
    private inner class MediaLayer {
        @Volatile private var native: Native? = null
        @Volatile private var pid: Int? = null
        @Volatile private var startedAt = 0L

        private fun current(start: Boolean): Native? {
            native?.takeIf { !it.stopped }?.let { return it }
            if (!start) return null
            synchronized(this) {
                native?.takeIf { !it.stopped }?.let { return it }
                val now = System.currentTimeMillis()
                if (now - startedAt < RESTART_AFTER_MS) return null
                startedAt = now
                val binary = media?.takeIf { it.canExecute() } ?: return null
                val fresh = Native.start(binary, troubles) ?: return null
                for (event in listOf("ended", "preview", "control", "status", "watching", "sending")) fresh.on(event) { heard(event, it) }
                pid = fresh.ask("hello", 5)?.int("pid")
                native?.close()
                native = fresh
                return fresh
            }
        }

        fun ask(command: String, seconds: Long = 10, with: JsonObjectBuilder.() -> Unit = {}): JsonObject? = current(true)?.ask(command, seconds, with)

        /** Only to a Media that is running: nothing is started to be told something. */
        fun tell(command: String, with: JsonObjectBuilder.() -> Unit = {}) {
            current(false)?.tell(command, with)
        }

        fun pid(): Int? = current(true)?.let { pid }

        /** Media stopped (it crashed, macOS ended it): the sessions it had are over. */
        fun checkStopped() {
            val native = native ?: return
            if (!native.stopped || sessions.isEmpty()) return
            for (session in sessions.keys.toList()) {
                sessions.remove(session)
                previews.remove(session)
                runCatching { service?.ended(session, "OpenGarden Media stopped") }
            }
        }
    }

    private fun serial(value: Any): String = when (value) {
        is Kind -> (json.encodeToJsonElement(value) as JsonPrimitive).content
        is Codec -> (json.encodeToJsonElement(value) as JsonPrimitive).content
        else -> value.toString()
    }

    private fun codec(name: String?): Codec? = name?.let { runCatching { json.decodeFromJsonElement<Codec>(JsonPrimitive(it)) }.getOrNull() }

    companion object {
        private const val RESTART_AFTER_MS = 5_000L

        /**
         * Where OpenGarden Media is: -Dopengarden.media, or inside the app beside the native layer
         * (OpenGarden.app/Contents/Helpers/OpenGarden Media.app).
         */
        fun mediaBinary(): File? {
            System.getProperty("opengarden.media")?.let { return File(it) }
            val contents = System.getProperty("opengarden.native")?.let(::File)?.parentFile?.parentFile ?: return null
            return File(contents, "Helpers/OpenGarden Media.app/Contents/MacOS/OpenGarden Media")
        }
    }
}

private fun ByteArray.base64url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
