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

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.Native as Jna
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
import kotlinx.serialization.json.JsonArray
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
import kotlinx.serialization.json.add
import java.io.Closeable
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * This PC's part in live sessions: its screen to a phone, sent by OpenGarden Media for Windows
 * (windows/native/media, opengarden-media.exe beside the native layer). Media is started when the
 * garden's live service is (so the graphics card's encoder, slow to start the first time, is
 * ready before anyone asks) and again if it stops; the sessions it had end, and the other ends
 * hear so. The picture and sound go over each session's own connection, which Media opens: never
 * through here. As MacLive on a Mac.
 *
 * Windows asks no permission to capture the screen (it draws a yellow border round what is
 * captured instead), and a phone may use the PC through SendInput, except a program running as
 * administrator, which Windows keeps input from.
 */
class WindowsLive(
    /** OpenGarden Media's program; when it isn't there this PC sends and shows nothing. */
    private val media: File?,
    /** Where Media's own notes go (never what a session carried). */
    private val troubles: File? = null,
    /** "Jeffs-Zephyrus", for the words people see. */
    private val thisPC: () -> String = { "this PC" },
) : LiveHost, CameraMedia {
    /** What another device is called, for words. Set by whoever has the garden's devices. */
    @Volatile var names: (String) -> String? = { null }

    @Volatile private var service: LiveService? = null

    /** A line in [troubles] beside Media's own, for what went wrong here (never what a session carried). */
    private fun note(what: String) {
        runCatching { troubles?.appendText("opengarden: $what\n") }
    }

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }
    private val layer = MediaLayer()

    /** Sessions Media has, by id: what to end if it stops. */
    private val sessions = ConcurrentHashMap<String, Kind>()

    /** Who wants a session's small pictures (the Camera tab, the tray panel's thumbnail), by session. */
    private val previews = ConcurrentHashMap<String, (ByteArray) -> Unit>()

    /** Who hears how many apps read OpenGarden Camera. */
    private val cameraReaders = java.util.concurrent.CopyOnWriteArrayList<(JsonObject) -> Unit>()

    /**
     * "Show this PC on a phone" waiting for the phone to ask back, by phone: what the person chose
     * in the picker (Media keeps it under this name) and who waits for the session.
     */
    private class Invitation(val choice: String, val result: CompletableFuture<String>, val at: Long = System.currentTimeMillis())
    private val invitations = ConcurrentHashMap<String, Invitation>()

    private val watcher = Executors.newSingleThreadScheduledExecutor { Thread(it, "live-windows").apply { isDaemon = true } }

    /** What Media last said it can do: whether this Windows can capture, its displays, what it decodes. */
    @Volatile private var capture = false
    @Volatile private var mediaDisplays: List<Display> = emptyList()
    @Volatile private var mediaDecodes: Set<Codec> = emptySet()

    val available: Boolean get() = media?.canExecute() == true

    override fun attach(service: LiveService) {
        this.service = service
        // Started now: its encoder warms while nobody waits, and its offer is known.
        thread(name = "live-windows-start", isDaemon = true) {
            if (layer.status()) runCatching { service.offerChanged() }
        }
        watcher.scheduleWithFixedDelay({ layer.checkStopped() }, 3, 3, TimeUnit.SECONDS)
    }

    override fun offer(): Offer {
        if (!available) return Offer()
        // A phone's screen, one of its apps or its camera here (in a window, the Camera tab, or as
        // OpenGarden Camera), in what this PC really decodes: H.264 always; H.265 with Windows'
        // HEVC Video Extensions.
        val shows = if (mediaDecodes.any { it == Codec.H264 || it == Codec.H265 }) setOf(Kind.SCREEN, Kind.APP, Kind.CAMERA) else emptySet()
        return Offer(
            sends = if (capture) setOf(Kind.COMPUTER) else emptySet(),
            shows = shows,
            displays = if (capture) mediaDisplays else emptyList(),
            encodes = if (capture) setOf(Codec.H264, Codec.PCM) else emptySet(),
            decodes = mediaDecodes,
            control = capture,
            separate = false,
        )
    }

    override fun send(session: String, key: ByteArray, request: Request, watcher: String): Sending {
        if (!available) throw LiveError(LiveError.Code.NOT_OFFERED, "OpenGarden Media is missing from this copy of OpenGarden")
        if (request.kind != Kind.COMPUTER) throw LiveError(LiveError.Code.NOT_OFFERED, "${thisPC()} sends only its own screen")
        // The phone asking back after "Show this PC on a phone": what the person chose is sent.
        val invitation = if (request.display == null) invitations.remove(watcher)?.takeIf { System.currentTimeMillis() - it.at < INVITED_MS } else null
        // The session's port is listened on here and handed to Media, so that Windows Firewall
        // takes the watcher's connection as OpenGarden's, already allowed, and asks nothing more.
        val handed = layer.pid()?.let { runCatching { Winsock.listenFor(it) }.getOrNull() }
        try {
            val answer = layer.ask("send", 15) {
                put("session", session)
                put("key", key.base64url())
                put("request", json.encodeToJsonElement(request))
                put("watcher", names(watcher) ?: watcher)
                invitation?.let { put("choice", it.choice) }
                handed?.let { put("socket", it.info) }
            } ?: throw LiveError(LiveError.Code.FAILED, "OpenGarden Media didn't answer")
            when (answer.text("error")) {
                null -> {}
                "not-offered", "codec" -> throw LiveError(LiveError.Code.NOT_OFFERED, "${thisPC()} can't send a picture that device can show")
                else -> throw LiveError(LiveError.Code.FAILED, "${thisPC()} couldn't start sending its screen")
            }
            sessions[session] = request.kind
            invitation?.result?.complete(session)
            return Sending(answer.int("port") ?: 0, codec(answer.text("video")), codec(answer.text("audio")))
        } catch (error: LiveError) {
            invitation?.result?.completeExceptionally(error)
            throw error
        } finally {
            // Media has its own copy by now, or listens itself.
            handed?.close()
        }
    }

    /**
     * A phone's screen (or one of its apps) shown here: Media connects to it, decodes its picture
     * into a window of its own, plays its sound and sends the person's clicks and keys back. Media
     * answers at once; the window says "Connecting…" until the first picture, and when the session
     * ends, [heard] hears why.
     */
    override fun watch(session: String, grant: Grant, source: String, request: Request, output: Output) {
        val name = names(source) ?: "Live"
        if (!available) {
            ended(session, "OpenGarden Media is missing from this copy of OpenGarden")
            return
        }
        sessions[session] = request.kind
        // The window is asked for here, so this app lets Media come to the front.
        if (output == Output.WINDOW) layer.pid()?.let { runCatching { User32.INSTANCE.AllowSetForegroundWindow(it) } }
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
            answer.text("error") == "missing" -> ended(session, "${thisPC()} can't show it that way yet")
            answer.text("error") != null -> ended(session, "$name couldn't be shown here")
        }
    }

    /** A session that ended here before Media had it: the service hears so, on a thread of its own. */
    private fun ended(session: String, why: String?) {
        sessions.remove(session)
        val service = service ?: return
        thread(name = "live-windows-ended", isDaemon = true) { runCatching { service.ended(session, why) } }
    }

    override fun end(session: String, why: String?) {
        previews.remove(session)
        if (sessions.remove(session) == null) return
        layer.tell("end") {
            put("session", session)
            why?.let { put("why", it) }
        }
    }

    /**
     * "Open on PC": a web link in the default browser (at [at] seconds, for a YouTube video that
     * says where), or a file [from] sent to Downloads, `opengarden://downloads/<name>`: opened if it
     * is a document, a picture or a film, only shown in Explorer if it could run, since it came
     * from another device and nobody at this PC chose to run it. No other `opengarden:` link is opened.
     */
    override fun open(url: String, at: Double?, from: String) {
        val download = "opengarden://downloads/"
        if (url.startsWith(download)) {
            val name = runCatching { java.net.URLDecoder.decode(url.removePrefix(download), Charsets.UTF_8) }.getOrNull()?.let { File(it).name } ?: return
            if (name.isBlank() || name == "." || name == "..") return
            val downloads = File(System.getProperty("user.home"), "Downloads")
            val stem = name.substringBeforeLast('.')
            val ext = name.substringAfterLast('.', "")
            val file = downloads.listFiles().orEmpty()
                .filter { it.name == name || (it.extension == ext && it.nameWithoutExtension.startsWith("$stem (") && it.nameWithoutExtension.length <= stem.length + 5) }
                .maxByOrNull { it.lastModified() } ?: return
            if (file.extension.lowercase() in OPENS) runCatching { java.awt.Desktop.getDesktop().open(file) }
            else runCatching { ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start() }
            return
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return
        val host = uri.host?.lowercase().orEmpty()
        val withTime = if (at != null && at > 0 && (host.endsWith("youtube.com") || host == "youtu.be")) {
            val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() && !it.startsWith("t=") } + "t=${at.toInt()}s"
            URI(uri.scheme, uri.rawAuthority, uri.rawPath, null, null).toString() + "?" + query.joinToString("&")
        } else url
        runCatching { java.awt.Desktop.getDesktop().browse(URI(withTime)) }
    }

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable {
        previews[session] = frames
        return Closeable { previews.remove(session, frames) }
    }

    // ---- OpenGarden Camera ---------------------------------------------------------------------

    /** Whether this copy of OpenGarden carries OpenGarden Camera (opengarden-camera.dll, beside Media). */
    val carriesCamera: Boolean get() = cameraDll()?.isFile == true

    private fun cameraDll(): File? = media?.parentFile?.let { File(it, "opengarden-camera.dll") }

    override fun onReaders(heard: (JsonObject) -> Unit) {
        cameraReaders += heard
    }

    override fun watchCamera(): JsonObject? = layer.ask("camera.watch", 10)

    /**
     * Installs OpenGarden Camera, which Windows loads into a service of its own: so it needs an
     * administrator, once (Windows asks the person), to put it in Program Files and register it.
     * Then Media makes the camera. True when it is there.
     */
    override fun installCamera(): Boolean {
        val dll = cameraDll()?.takeIf { it.isFile } ?: return false
        // Its own small setup, never Media: it is what runs as an administrator, from a folder the
        // person's programs may write to, so it loads nothing from there and copies only the camera
        // it was built with (windows/native/setup).
        val program = media?.parentFile?.let { File(it, "opengarden-camera-setup.exe") }?.takeIf { it.isFile } ?: return false
        val done = Elevated.run(program, "--install \"${dll.absolutePath}\"")
        if (done != 0) return false
        return layer.ask("camera.start", 15)?.bool("on") == true
    }

    /**
     * "Show this PC on a phone", from the notification area's panel: Windows' capture picker opens
     * on this PC, the person chooses the screen or a window, and then [phone] is invited to watch it
     * ([LiveService.invite]). The phone asks back with an ordinary request, which [send] serves with
     * what was chosen. Completes with the session's id once the phone has asked; fails with
     * [LiveError] when nothing was chosen, the phone is away or doesn't show a computer's screen, or
     * it didn't ask within a minute. Call it from any thread; it doesn't block.
     */
    fun showThisPC(phone: String): CompletableFuture<String> {
        val result = CompletableFuture<String>()
        val service = service
        if (!available || service == null) {
            note("show this PC: " + if (!available) "OpenGarden Media is missing" else "live sessions haven't started")
            result.completeExceptionally(LiveError(LiveError.Code.NOT_OFFERED, "OpenGarden Media is missing from this copy of OpenGarden"))
            return result
        }
        thread(name = "live-show-pc", isDaemon = true) {
            // The picker is the person's to answer, so Media may bring it to the front.
            layer.pid()?.let { runCatching { User32.INSTANCE.AllowSetForegroundWindow(it) } }
            val picked = layer.ask("pick", 600)
            val choice = picked?.text("choice")
            if (choice == null) {
                val why = when {
                    picked == null -> "OpenGarden Media didn't answer"
                    picked.text("error") == "cancelled" -> "Nothing was chosen to show"
                    else -> "Windows didn't open its capture picker"
                }
                note("show this PC: $why")
                result.completeExceptionally(LiveError(LiveError.Code.FAILED, why))
                return@thread
            }
            val invitation = Invitation(choice, result)
            result.whenComplete { _, error -> if (error != null) note("show this PC: ${error.message}") }
            invitations[phone] = invitation
            val request = Request(kind = Kind.COMPUTER, display = null, video = VideoWant(), audio = AudioWant(divert = false), control = true)
            service.invite(phone, request).whenComplete { _, error ->
                if (error != null) {
                    invitations.remove(phone, invitation)
                    val cause = (error as? java.util.concurrent.CompletionException)?.cause ?: error
                    result.completeExceptionally(cause as? LiveError ?: LiveError(LiveError.Code.FAILED, "${names(phone) ?: "The phone"} didn't answer", cause))
                }
            }
            result.orTimeout(INVITED_MS, TimeUnit.MILLISECONDS).whenComplete { _, _ -> invitations.remove(phone, invitation) }
        }
        return result
    }

    /** Of [devices], those that can show this PC's screen (their offer shows a computer's): for choosing a phone. */
    fun phonesForShowing(devices: Collection<String>): List<String> =
        devices.filter { device -> runCatching { service?.offer(device)?.shows?.contains(Kind.COMPUTER) }.getOrNull() == true }

    /** A control message from the screens, sent as it is on [session]'s control track by Media. */
    override fun control(session: String, message: JsonObject) {
        if (!sessions.containsKey(session)) return
        layer.tell("session.control") {
            put("session", session)
            put("message", message)
        }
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
            "camera.readers" -> cameraReaders.forEach { runCatching { it(message) } }
            "control" -> {
                val inside = message["message"] as? JsonObject ?: return
                if (session != null && sessions.containsKey(session)) runCatching { service?.controlled(session, inside) }
            }
            // Heard on Media's reading thread, which must not wait for an answer of its own.
            "status" -> watcher.execute { if (layer.status()) runCatching { service?.offerChanged() } }
        }
    }

    /**
     * OpenGarden Media, started when first asked for and again if it stops (at most every few
     * seconds). When it stops, the sessions it had end.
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
                for (event in listOf("ended", "control", "status", "sending", "preview", "camera.readers")) fresh.on(event) { heard(event, it) }
                pid = fresh.ask("hello", 5)?.int("pid")
                native?.close()
                native = fresh
                return fresh
            }
        }

        /** Reads what Media can do now; true when it said. */
        fun status(): Boolean {
            val status = ask("status", 10) ?: return false
            capture = status.bool("capture") ?: false
            mediaDisplays = (status["displays"] as? JsonArray).orEmpty().mapNotNull { element ->
                runCatching { json.decodeFromJsonElement<Display>(element) }.getOrNull()
            }
            mediaDecodes = (status["decodes"] as? JsonArray).orEmpty().mapNotNull { codec((it as? JsonPrimitive)?.contentOrNull) }.toSet()
            return true
        }

        fun ask(command: String, seconds: Long = 10, with: JsonObjectBuilder.() -> Unit = {}): JsonObject? = current(true)?.ask(command, seconds, with)

        /** Only to a Media that is running: nothing is started to be told something. */
        fun tell(command: String, with: JsonObjectBuilder.() -> Unit = {}) {
            current(false)?.tell(command, with)
        }

        fun pid(): Int? = current(true)?.let { pid }

        /** Media stopped (it crashed, or was ended): the sessions it had are over, and it starts again. */
        fun checkStopped() {
            val native = native ?: return
            if (!native.stopped) return
            for (session in sessions.keys.toList()) {
                sessions.remove(session)
                runCatching { service?.ended(session, "OpenGarden Media stopped") }
            }
            if (current(true) != null && status()) runCatching { service?.offerChanged() }
        }
    }

    /**
     * A socket listening on every address, on a port Windows chooses, made in this process (the
     * one Windows Firewall knows as OpenGarden) and duplicated for Media's, which accepts on it.
     */
    private object Winsock {
        private interface Ws2 : Library {
            fun WSAStartup(version: Short, data: Pointer): Int
            fun WSASocketW(family: Int, type: Int, protocol: Int, info: Pointer?, group: Int, flags: Int): Long
            fun setsockopt(socket: Long, level: Int, name: Int, value: Pointer, length: Int): Int
            fun bind(socket: Long, address: Pointer, length: Int): Int
            fun listen(socket: Long, backlog: Int): Int
            fun WSADuplicateSocketW(socket: Long, processId: Int, info: Pointer): Int
            fun closesocket(socket: Long): Int
        }

        private val ws2: Ws2 by lazy { Jna.load("ws2_32", Ws2::class.java).also { it.WSAStartup(0x0202, Memory(1024)) } }

        private const val AF_INET6 = 23
        private const val SOCK_STREAM = 1
        private const val IPPROTO_TCP = 6
        private const val IPPROTO_IPV6 = 41
        private const val IPV6_V6ONLY = 27
        private const val WSA_FLAG_OVERLAPPED = 0x01
        private const val WSA_FLAG_NO_HANDLE_INHERIT = 0x80
        private const val INVALID_SOCKET = -1L

        /** sizeof(WSAPROTOCOL_INFOW). */
        private const val PROTOCOL_INFO = 628

        class Handed(private val socket: Long, val info: String) : Closeable {
            override fun close() {
                ws2.closesocket(socket)
            }
        }

        /** Null when it can't (no IPv6 here, say): Media then listens itself. */
        fun listenFor(processId: Int): Handed? {
            val socket = ws2.WSASocketW(AF_INET6, SOCK_STREAM, IPPROTO_TCP, null, 0, WSA_FLAG_OVERLAPPED or WSA_FLAG_NO_HANDLE_INHERIT)
            if (socket == INVALID_SOCKET) return null
            val made = runCatching {
                // IPv4 too, on the same socket.
                val both = Memory(4).apply { setInt(0, 0) }
                ws2.setsockopt(socket, IPPROTO_IPV6, IPV6_V6ONLY, both, 4)
                val any = Memory(28).apply { clear(); setShort(0, AF_INET6.toShort()) }
                check(ws2.bind(socket, any, 28) == 0)
                check(ws2.listen(socket, 4) == 0)
                val info = Memory(PROTOCOL_INFO.toLong()).apply { clear() }
                check(ws2.WSADuplicateSocketW(socket, processId, info) == 0)
                Handed(socket, info.getByteArray(0, PROTOCOL_INFO).base64url())
            }.getOrNull()
            if (made == null) ws2.closesocket(socket)
            return made
        }
    }

    /** For bringing Media's picker to the front. */
    private interface User32 : Library {
        fun AllowSetForegroundWindow(processId: Int): Boolean

        companion object {
            val INSTANCE: User32 = Jna.load("user32", User32::class.java)
        }
    }

    private fun codec(name: String?): Codec? = name?.let { runCatching { json.decodeFromJsonElement<Codec>(JsonPrimitive(it)) }.getOrNull() }

    /** A kind's or a codec's name on the wire ("screen", "h264"). */
    private fun serial(value: Any): String = when (value) {
        is Kind -> (json.encodeToJsonElement(value) as JsonPrimitive).content
        is Codec -> (json.encodeToJsonElement(value) as JsonPrimitive).content
        else -> value.toString()
    }

    companion object {
        private const val RESTART_AFTER_MS = 5_000L

        /** How long an invited phone has to ask back. */
        private const val INVITED_MS = 60_000L

        /** What "Open on PC" opens rather than only shows: documents, pictures, films, sound. */
        private val OPENS = setOf(
            "jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "tif", "tiff", "mp4", "mov", "mkv", "avi", "webm", "m4v",
            "mp3", "m4a", "wav", "flac", "aac", "ogg", "opus", "pdf", "txt", "md", "rtf", "csv", "doc", "docx", "xls", "xlsx",
            "ppt", "pptx", "odt", "ods", "odp", "epub",
        )

        /**
         * Where OpenGarden Media is: -Dopengarden.media, or beside the native layer: among the
         * app's resources when installed, in windows/build/native from the source.
         */
        fun mediaBinary(): File? {
            System.getProperty("opengarden.media")?.let { return File(it) }
            System.getProperty("opengarden.native")?.let { return File(File(it).parentFile, "opengarden-media.exe") }
            System.getProperty("compose.application.resources.dir")?.let { return File(it, "opengarden-media.exe") }
            return null
        }
    }
}

private fun ByteArray.base64url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
