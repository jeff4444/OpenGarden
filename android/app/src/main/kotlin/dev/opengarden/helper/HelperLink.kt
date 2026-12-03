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

package dev.opengarden.helper

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import dev.opengarden.core.Clipboard
import dev.opengarden.core.GardenKey
import dev.opengarden.core.NotInGardenException
import dev.opengarden.core.SecureChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.LibrePodsApplication
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** Where the phone's helper stands, for a screen to show. */
sealed interface HelperState {
    /** The one-time setup has never been done on this phone. */
    data object NotSetUp : HelperState

    /** Set up, but the helper can't be reached. [reason] says why, in the person's terms, when that is known. */
    data class Stopped(val reason: String? = null) : HelperState

    /** Being started, or started and not yet answering. */
    data object Starting : HelperState

    /** Connected to the helper; [version] is the helper's own. */
    data class Running(val version: String) : HelperState

    /** Setup: the notification is up and waiting for the six digits. */
    data object WaitingForCode : HelperState

    /** Setup: the code was typed; pairing and starting the helper. */
    data object Pairing : HelperState

    /** Setup didn't work. [message] says what happened and what to do. */
    data class Failed(val message: String) : HelperState
}

/**
 * The app's connection to its helper, the small program that runs as the phone's shell user and
 * can do what an app can't: read the clipboard in the background and write to it (see
 * dev.opengarden.helper.daemon.Main for what is said on the connection).
 *
 * Once the phone is set up this keeps one connection open to 127.0.0.1, trying again every two
 * seconds while there is none. It is the only thing in the app that connects to the helper: the
 * helper serves one connection, and a second would cut off the first.
 */
class HelperLink(context: Context) {
    private val context = context.applicationContext

    /** What a watchdog needs to know before it decides to start the helper. */
    enum class Probe {
        /** Connected, to a helper started from the app as it is installed now. */
        CURRENT,
        /** A helper answered, but it was started from an older copy of the app. */
        STALE,
        /** Something is listening that doesn't hold this app's token: another copy of OpenGarden's helper, most likely. */
        FOREIGN,
        /** Nothing is listening. */
        DOWN,
    }

    /** A folder of this object's own for copies on their way to the garden; what it hands to [onCopied] is in here. */
    val clips: File = File(this.context.cacheDir, "clipboard")

    // A phone that moved to the Play build from the full one still has its helper's key: no helper here all the same.
    private val _state = MutableStateFlow<HelperState>(if (isSetUp()) HelperState.Starting else HelperState.NotSetUp)
    val state: StateFlow<HelperState> = _state.asStateFlow()

    /**
     * The person copied something on this phone. Called once all of it has arrived, with each
     * item's bytes in a file under [clips]; the files are the receiver's to delete.
     */
    @Volatile var onCopied: (List<Clipboard.Item>, List<File>, Boolean) -> Unit = { _, files, _ -> files.forEach { it.delete() } }

    /** The screen turned on (true) or off. */
    @Volatile var onAwake: (Boolean) -> Unit = {}

    /**
     * The helper became reachable (true) or stopped being (false). Called in turn with [onCopied]
     * and [onAwake], on the same thread: true comes before anything the helper has to say (a copy
     * that was waiting in the helper follows it), false after everything it said.
     */
    @Volatile var onRunning: (Boolean) -> Unit = {}

    /** Whether the helper is connected right now. */
    @Volatile var running: Boolean = false
        private set

    private class Session(val channel: SecureChannel)

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()      // the loop: try now
    private val settled = lock.newCondition()   // an attempt ended, or a connection began
    private var session: Session? = null
    private var attempts = 0L
    private var lastProbe = Probe.DOWN
    private var kicked = false
    private var started = false
    private var slowUntilKicked = false

    // What the screens are told is made of these three: where the connection stands, where setup
    // stands (if it is under way), and how many attempts to start the helper are in flight.
    private var link: HelperState = _state.value
    private var pairing: HelperState? = null
    private var launching = 0
    private var reason: String? = null

    private val reconnecting = AtomicBoolean(false)
    private val writing = ReentrantLock()
    private val answers = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    // One thread, so what the helper says reaches the callbacks in the order it was said, and a
    // slow receiver never stops the connection being read.
    private val events = Executors.newSingleThreadExecutor { Thread(it, "helper-events").apply { isDaemon = true } }

    fun isSetUp(): Boolean = HelperLaunch.AVAILABLE && HelperStore.isSetUp(context)

    /**
     * Begins keeping the connection. Safe to call again. While the phone isn't set up this only
     * makes the token (so a developer's script can read it) and waits.
     */
    fun start() {
        // The Play build has no helper to keep a connection to.
        if (!HelperLaunch.AVAILABLE) return
        lock.withLock {
            if (started) return
            started = true
        }
        thread(name = "helper-link", isDaemon = true) { run() }
    }

    /**
     * Puts a copy from another device on this phone's clipboard: [files] hold the items' bytes in
     * the order of [clip]'s items. Waits for the helper's answer, 15 s at most. False if there is
     * no helper to ask or it couldn't.
     */
    fun write(clip: Clipboard.Clip, files: List<File>): Boolean {
        if (clip.items.isEmpty() || clip.items.size != files.size) return false
        writing.withLock {
            val to = lock.withLock { session } ?: return false
            val id = "%016x".format(clip.stamp.id)
            val answer = CompletableFuture<Boolean>()
            answers[id] = answer
            try {
                val sizes = files.map { it.length() }
                val items = JSONArray()
                clip.items.forEachIndexed { i, item ->
                    items.put(JSONObject().put("kind", item.kind.name).put("mime", item.mime).put("name", item.name).put("size", sizes[i]))
                }
                to.channel.send(CH_JSON, JSONObject().put("t", "write").put("id", id).put("sensitive", clip.sensitive).put("items", items).bytes())
                val chunk = ByteArray(CHUNK)
                files.forEachIndexed { i, file ->
                    var left = sizes[i]
                    file.inputStream().use { input ->
                        while (left > 0) {
                            val read = input.read(chunk, 0, minOf(chunk.size.toLong(), left).toInt())
                            if (read <= 0) throw IOException("the file got shorter while it was being sent")
                            to.channel.send(CH_DATA, if (read == chunk.size) chunk else chunk.copyOf(read))
                            left -= read
                        }
                    }
                }
                to.channel.send(CH_JSON, JSONObject().put("t", "end").put("id", id).bytes())
                return answer.get(ANSWER_WAIT_S, TimeUnit.SECONDS)
            } catch (e: Exception) {
                // The helper went away, took too long, or the files did (a newer copy replaced them).
                Log.i(TAG, "a copy from another device was not put on the clipboard: ${e.javaClass.simpleName}")
                return false
            } finally {
                answers.remove(id)
            }
        }
    }

    @Volatile private var sharing = true

    /**
     * Whether the person wants what they copy on this phone shared. While they don't, the helper
     * doesn't read what is copied at all.
     */
    fun setSharing(on: Boolean) {
        sharing = on
        // Not on the caller's thread: a switch is flipped on the main thread, where Android allows no network at all.
        events.execute {
            val to = lock.withLock { session } ?: return@execute
            runCatching { to.channel.send(CH_JSON, JSONObject().put("t", "share").put("on", sharing).bytes()) }
                .onFailure { Log.i(TAG, "couldn't tell the helper about sharing: ${it.javaClass.simpleName}") }
        }
    }

    // ---- The virtual head tracker: only the helper may make one (it is the shell, which may open /dev/uhid).

    private val headAnswer = java.util.concurrent.atomic.AtomicReference<CompletableFuture<Boolean>?>()
    @Volatile private var headTo: Session? = null

    /** The helper holds a head tracker this app asked for. */
    val headUp: Boolean get() = headTo != null

    /**
     * What Android last asked of the head tracker: -1 if it never said, else bit 0 reporting, bit 1
     * full power, bits 2 to 7 the report interval.
     */
    @Volatile var headHost: Int = -1
        private set

    /** Called when the head tracker went away with the helper's connection. */
    @Volatile var onHeadLost: () -> Unit = {}

    /** Has the helper make the head tracker for the AirPods at [mac]. Waits up to 5 s; call it off the main thread. */
    fun headStart(mac: String): Boolean {
        val to = lock.withLock { session } ?: return false
        val answer = CompletableFuture<Boolean>()
        headAnswer.set(answer)
        headHost = -1
        return try {
            to.channel.send(CH_JSON, JSONObject().put("t", "head.start").put("mac", mac).bytes())
            answer.get(5, TimeUnit.SECONDS).also { if (it) headTo = to }
        } catch (e: Exception) {
            Log.i(TAG, "the head tracker wasn't made: ${e.javaClass.simpleName}")
            false
        } finally {
            headAnswer.compareAndSet(answer, null)
        }
    }

    /** One pose for the head tracker (see UhidHeadTracker.sendPose). Called for every motion sample. */
    fun headPose(rx: Int, ry: Int, rz: Int, vx: Int, vy: Int, vz: Int, discontinuity: Int) {
        val to = headTo ?: return
        val body = java.nio.ByteBuffer.allocate(28).putInt(rx).putInt(ry).putInt(rz).putInt(vx).putInt(vy).putInt(vz).putInt(discontinuity).array()
        // If the connection has just gone, the reader notices and says so.
        runCatching { to.channel.send(CH_HEAD, body) }
    }

    /** Removes the head tracker. */
    fun headStop() {
        val to = headTo ?: return
        headTo = null
        headHost = -1
        runCatching { to.channel.send(CH_JSON, JSONObject().put("t", "head.stop").bytes()) }
    }

    // ---- The AirPods' mic as the phone's microphone: only the helper may change where other apps'
    // recordings come from (roadmap #13).

    private val micAnswer = java.util.concurrent.atomic.AtomicReference<CompletableFuture<Boolean>?>()
    @Volatile private var micTo: Session? = null

    /** The helper has the AirPods in place as the microphone, for this app. */
    val micUp: Boolean get() = micTo != null

    /** An app is recording through the AirPods now, so their sound is wanted. */
    @Volatile var micWanted: Boolean = false
        private set

    /** Called when [micWanted] changes, or the microphone went away with the helper's connection. */
    @Volatile var onMicChanged: () -> Unit = {}

    /** Has the helper put the AirPods in as the microphone, for sound at [rate] Hz. Waits up to 5 s; call it off the main thread. */
    fun micOn(rate: Int): Boolean {
        val to = lock.withLock { session } ?: return false
        val answer = CompletableFuture<Boolean>()
        micAnswer.set(answer)
        micWanted = false
        return try {
            to.channel.send(CH_JSON, JSONObject().put("t", "mic.on").put("rate", rate).bytes())
            answer.get(5, TimeUnit.SECONDS).also { if (it) micTo = to }
        } catch (e: Exception) {
            Log.i(TAG, "the microphone wasn't put in place: ${e.javaClass.simpleName}")
            false
        } finally {
            micAnswer.compareAndSet(answer, null)
        }
    }

    /** The AirPods' mic, decoded: 16-bit mono at the rate [micOn] was given. */
    fun micSound(pcm: ByteArray) {
        val to = micTo ?: return
        // If the connection has just gone, the reader notices and says so.
        runCatching { to.channel.send(CH_MIC, pcm) }
    }

    /** Gives other apps the phone's own mic back. */
    fun micOff() {
        val to = micTo ?: return
        micTo = null
        micWanted = false
        runCatching { to.channel.send(CH_JSON, JSONObject().put("t", "mic.off").bytes()) }
    }

    // ---- Live sessions through the helper (docs/PROTOCOL.md, "Live sessions through the helper"):
    // the helper captures, encodes and puts input in; the app relays each session, by its slot, to
    // the session's own connection (dev.opengarden.app.live.PhoneLive).

    private val _liveOffer = MutableStateFlow<JSONObject?>(null)

    /**
     * What the helper last said it can do for live sessions (`live.offer`: displays, encodes,
     * separate, control, cameras). Null while there is no helper, and for one too old to say.
     */
    val liveOffer: StateFlow<JSONObject?> = _liveOffer.asStateFlow()

    /**
     * A `live.*` message from the helper (live.started, live.format, live.audio, live.ended).
     * Called on the thread that reads the helper, in order with [onLiveFrame], so a picture's
     * format always comes before its frames; the receiver must only hand it on, never wait.
     */
    @Volatile var onLive: (JSONObject) -> Unit = {}

    /**
     * A frame from the helper: [channel] 5 (video), 6 (sound) or 8 (a photo's bytes), its slot, flags and pts, and the
     * payload, which is [body] from [offset] on. Called on the reading thread, like [onLive].
     */
    @Volatile var onLiveFrame: (channel: Int, slot: Int, flags: Int, pts: Long, body: ByteArray, offset: Int) -> Unit = { _, _, _, _, _, _ -> }

    /** The helper's connection ended: every live session through it has stopped. */
    @Volatile var onLiveLost: () -> Unit = {}

    /** Sends a `live.*` message to the helper. False if there is no helper to send it to. */
    fun liveSend(message: JSONObject): Boolean {
        val to = lock.withLock { session } ?: return false
        return runCatching { to.channel.send(CH_JSON, message.bytes()) }.isSuccess
    }

    /** One input message (a JSON object, UTF-8) for the session in [slot], on channel 7. */
    fun liveInput(slot: Int, json: ByteArray, offset: Int = 0, length: Int = json.size - offset): Boolean {
        val to = lock.withLock { session } ?: return false
        val body = ByteArray(1 + length)
        body[0] = slot.toByte()
        System.arraycopy(json, offset, body, 1, length)
        return runCatching { to.channel.send(CH_LIVE_INPUT, body) }.isSuccess
    }

    /**
     * Sends a `camwin.*` message to the helper (dev.opengarden.app.camera.CameraWindow): the
     * camera window's own traffic goes over Binders the helper hands to the app's provider.
     * False if there is no helper to send it to.
     */
    fun cameraWindow(message: JSONObject): Boolean {
        val to = lock.withLock { session } ?: return false
        return runCatching { to.channel.send(CH_JSON, message.bytes()) }.isSuccess
    }

    /** Begins the one-time setup: a notification that takes the six-digit pairing code. Call it with the app in front. */
    fun startPairing() {
        start()
        try {
            HelperLaunch.pair(context)
        } catch (e: Exception) {
            // Android only lets an app start this while it is on screen.
            Log.w(TAG, "setup could not start: ${e.javaClass.simpleName}")
            pairingFailed(HelperText.COULD_NOT_START_SETUP)
        }
    }

    /** Starts the helper again if it isn't running, with the key the phone already accepted. Returns at once. */
    fun reconnect() {
        start()
        if (!isSetUp() || !reconnecting.compareAndSet(false, true)) return
        lock.withLock {
            launching++
            reason = null
            if (pairing is HelperState.Failed) pairing = null
            if (link !is HelperState.Running) link = HelperState.Starting
            publish()
        }
        thread(name = "helper-reconnect", isDaemon = true) {
            try {
                HelperLaunch.ensureRunning(context) { Log.i(TAG, "reconnect: $it") }
            } catch (t: Throwable) {
                Log.w(TAG, "reconnect: ${t.javaClass.simpleName}")
            } finally {
                lock.withLock {
                    launching--
                    if (link !is HelperState.Running && launching == 0) link = HelperState.Stopped(reason)
                    publish()
                }
                reconnecting.set(false)
            }
        }
    }

    /**
     * Whether a helper is answering, and whose. Uses the connection this object already has, or
     * tries for one now and waits for that attempt (a few seconds at most). Not for the main thread.
     */
    fun probe(): Probe {
        start()
        lock.withLock {
            if (session != null) return Probe.CURRENT
            if (!isSetUp()) return Probe.DOWN
            val seen = attempts
            kick()
            var left = TimeUnit.MILLISECONDS.toNanos(PROBE_WAIT_MS)
            while (attempts == seen && session == null && left > 0) left = settled.awaitNanos(left)
            return when {
                session != null -> Probe.CURRENT
                attempts == seen -> Probe.DOWN
                else -> lastProbe
            }
        }
    }

    // ------------------------------------------------------------------ for setup and the watchdog

    /** The setup notification is up. */
    fun pairingWaiting() = lock.withLock {
        pairing = HelperState.WaitingForCode
        publish()
    }

    /** The code was typed. */
    fun pairingRunning() = lock.withLock {
        pairing = HelperState.Pairing
        publish()
    }

    fun pairingFailed(message: String) = lock.withLock {
        pairing = HelperState.Failed(message)
        publish()
    }

    /** The phone accepted the app's key and the helper was started: connect to it. */
    fun pairingSucceeded() = lock.withLock {
        pairing = null
        reason = null
        if (link !is HelperState.Running) link = HelperState.Starting
        publish()
        kick()
    }

    /** The setup notification went away. A failure stays told until the next attempt. */
    fun pairingEnded() = lock.withLock {
        if (pairing !is HelperState.Failed) pairing = null
        publish()
    }

    /** True when the last start failed because the phone no longer accepts this app's key: only pairing again helps. */
    fun keyRefused(): Boolean = lock.withLock { reason == HelperText.STOPPED_KEY_REFUSED }

    /** Starting the helper failed for [why] (in the person's terms), or null: it worked. */
    fun launchResult(why: String?) = lock.withLock {
        reason = why
        val now = link
        if (why != null && now is HelperState.Stopped && launching == 0) link = HelperState.Stopped(why)
        publish()
        if (why == null) kick()
    }

    // ------------------------------------------------------------------ the connection

    private fun run() {
        // Made here, off the main thread, and before setup: a developer's script reads it.
        runCatching { HelperStore.token(context) }
        while (true) {
            if (!isSetUp()) {
                lock.withLock {
                    link = HelperState.NotSetUp
                    publish()
                    while (!kicked) wake.await() // until setup succeeds
                    kicked = false
                }
                continue
            }
            attempt()
            lock.withLock {
                // Every two seconds; slower while what answers isn't ours, until something changes.
                if (!kicked) wake.await(if (slowUntilKicked) RETRY_FOREIGN_MS else RETRY_MS, TimeUnit.MILLISECONDS)
                if (kicked) slowUntilKicked = false
                kicked = false
            }
        }
    }

    /** Must hold [lock]. */
    private fun kick() {
        kicked = true
        wake.signalAll()
    }

    /** One try at connecting; if it works, stays in here for as long as the connection lasts. */
    private fun attempt() {
        var result = Probe.DOWN
        var mine: Session? = null
        var socket = Socket()
        try {
            // Each of the helper's ports in turn (another app may have taken the first): the first
            // where this app's helper answers the handshake.
            var opened: Pair<SecureChannel, JSONObject>? = null
            for (port in HelperStore.PORTS) {
                val trying = Socket()
                var heard: Counted? = null
                try {
                    trying.tcpNoDelay = true
                    trying.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), CONNECT_MS)
                    trying.soTimeout = HANDSHAKE_MS
                    val input = Counted(trying.getInputStream())
                    heard = input
                    val channel = SecureChannel.open(
                        BufferedInputStream(input, 64 * 1024), trying.getOutputStream(),
                        GardenKey(HelperStore.token(context)), HelperStore.APP_ID, initiator = true,
                    )
                    val first = channel.receive()
                    val hello = JSONObject(String(first.body, Charsets.UTF_8))
                    if (first.channel != CH_JSON || hello.optString("t") != "hello") throw IOException("the helper didn't say hello")
                    socket = trying
                    opened = channel to hello
                    break
                } catch (e: NotInGardenException) {
                    // Something answered the greeting and isn't this app's helper. (Nothing at all
                    // coming back is a helper that is going away.)
                    if (heard?.any == true) result = Probe.FOREIGN
                    runCatching { trying.close() }
                } catch (e: Exception) {
                    runCatching { trying.close() }
                }
            }
            val (channel, hello) = opened ?: return
            socket.soTimeout = 0
            if (hello.optString("apk") != context.packageCodePath) {
                // From before an app update. It notices by itself within seconds and starts again
                // from the new copy; the watchdog starts it if it doesn't.
                result = Probe.STALE
                return
            }
            result = Probe.CURRENT
            val now = Session(channel)
            mine = now
            lock.withLock {
                session = now
                attempts++
                lastProbe = Probe.CURRENT
                reason = null
                link = HelperState.Running(hello.optString("version"))
                publish()
                settled.signalAll()
            }
            Log.i(TAG, "connected to the helper, pid ${hello.optInt("pid")}")
            running = true
            // Before anything else: until it is told, the helper reads nothing that is copied.
            channel.send(CH_JSON, JSONObject().put("t", "share").put("on", sharing).bytes())
            // What it can do for live sessions; a helper from before them says nothing, and the
            // phone then offers no screen.
            channel.send(CH_JSON, JSONObject().put("t", "live.offer").bytes())
            // Waited for, so nothing more is read from the helper until the app knows it is there.
            runCatching { events.submit { runCatching { onRunning(true) } }.get() }
            val awake = hello.optBoolean("awake", true)
            events.execute { runCatching { onAwake(awake) } }
            serve(now)
        } catch (e: Exception) {
            // Nothing listening, or the connection ended.
        } finally {
            runCatching { socket.close() }
            if (mine != null) {
                running = false
                answers.values.forEach { it.complete(false) }
                headAnswer.get()?.complete(false)
                micAnswer.get()?.complete(false)
                if (micTo === mine) {
                    micTo = null
                    micWanted = false
                    events.execute { runCatching { onMicChanged() } }
                }
                if (headTo === mine) {
                    headTo = null
                    headHost = -1
                    events.execute { runCatching { onHeadLost() } }
                }
                _liveOffer.value = null
                runCatching { onLiveLost() }
                events.execute { runCatching { onRunning(false) } }
                Log.i(TAG, "the helper's connection ended")
            }
            lock.withLock {
                if (mine != null) session = null
                attempts++
                lastProbe = if (mine != null) Probe.DOWN else result
                if (result == Probe.FOREIGN) slowUntilKicked = true
                link = when {
                    launching > 0 -> HelperState.Starting
                    // An older helper is on its way out; unless starting the new one has already failed.
                    result == Probe.STALE && reason == null -> HelperState.Starting
                    result == Probe.FOREIGN -> HelperState.Stopped(reason ?: HelperText.STOPPED_FOREIGN)
                    else -> HelperState.Stopped(reason)
                }
                publish()
                settled.signalAll()
            }
        }
    }

    /** Notes whether the other end sent anything at all. */
    private class Counted(input: InputStream) : FilterInputStream(input) {
        @Volatile var any = false

        override fun read(): Int = super.read().also { if (it >= 0) any = true }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) any = true }
    }

    /** A copy the helper is in the middle of sending. */
    private inner class Incoming(val id: String, val items: List<Clipboard.Item>, val sensitive: Boolean) {
        val files = items.indices.map { File(clips, "copy-$id-$it") }
        private val outputs: List<OutputStream> = files.map { it.outputStream().buffered() }
        private val left = LongArray(items.size) { items[it].size }
        private var at = 0

        /** False if the helper sent more than it said it would. */
        fun append(body: ByteArray): Boolean {
            var from = 0
            while (from < body.size) {
                while (at < left.size && left[at] == 0L) at++
                if (at >= left.size) return false
                val take = minOf((body.size - from).toLong(), left[at]).toInt()
                outputs[at].write(body, from, take)
                left[at] -= take.toLong()
                from += take
            }
            return true
        }

        /** True if all of it arrived; the files are then whole. */
        fun finish(): Boolean {
            outputs.forEach { it.close() }
            return left.all { it == 0L }
        }

        fun discard() {
            outputs.forEach { runCatching { it.close() } }
            files.forEach { it.delete() }
        }
    }

    private fun serve(from: Session) {
        var incoming: Incoming? = null
        try {
            while (true) {
                val frame = from.channel.receive()
                if (frame.channel == CH_LIVE_VIDEO || frame.channel == CH_LIVE_SOUND || frame.channel == CH_LIVE_PHOTO) {
                    // slot (1) | flags (1) | pts (8, big endian) | payload
                    val body = frame.body
                    if (body.size < 10) continue
                    val pts = java.nio.ByteBuffer.wrap(body, 2, 8).long
                    runCatching { onLiveFrame(frame.channel, body[0].toInt() and 0xff, body[1].toInt() and 0xff, pts, body, 10) }
                    continue
                }
                if (frame.channel == CH_DATA) {
                    val coming = incoming ?: continue
                    if (!coming.append(frame.body)) {
                        coming.discard()
                        incoming = null
                    }
                    continue
                }
                if (frame.channel != CH_JSON) continue
                val message = JSONObject(String(frame.body, Charsets.UTF_8))
                when (message.optString("t")) {
                    "awake" -> {
                        val on = message.optBoolean("on", true)
                        events.execute { runCatching { onAwake(on) } }
                    }
                    "copied" -> {
                        incoming?.discard() // a newer copy before the last one ended
                        incoming = begin(message)
                    }
                    "cancel" -> if (incoming?.id == message.optString("id")) {
                        incoming?.discard()
                        incoming = null
                    }
                    "end" -> {
                        val done = incoming
                        if (done != null && done.id == message.optString("id")) {
                            incoming = null
                            if (done.finish()) {
                                Log.i(TAG, "copied here: ${done.items.joinToString(" ") { "${it.kind}(${it.mime},${it.size})" }}")
                                events.execute {
                                    try {
                                        onCopied(done.items, done.files, done.sensitive)
                                    } catch (t: Throwable) {
                                        done.files.forEach { it.delete() }
                                    }
                                }
                            } else {
                                done.discard()
                            }
                        }
                    }
                    "wrote" -> answers[message.optString("id")]?.complete(message.optBoolean("ok", false))
                    "head.started" -> headAnswer.get()?.complete(message.optBoolean("ok", false))
                    "head.host" -> if (headTo === from) headHost = message.optInt("state", -1)
                    "mic.ready" -> micAnswer.get()?.complete(message.optBoolean("ok", false))
                    "mic.wanted" -> if (micTo === from) {
                        micWanted = message.optBoolean("on", false)
                        events.execute { runCatching { onMicChanged() } }
                    }
                    "live.offer" -> _liveOffer.value = message
                    else -> if (message.optString("t").startsWith("live.")) runCatching { onLive(message) }
                }
            }
        } finally {
            incoming?.discard()
        }
    }

    /** The start of a copy from the helper, or null if it isn't one this app will take. */
    private fun begin(header: JSONObject): Incoming? = try {
        val id = header.getString("id")
        require(ID.matches(id)) { "bad id" }
        val list = header.getJSONArray("items")
        val items = (0 until list.length()).map { list.getJSONObject(it) }.map {
            Clipboard.Item(Clipboard.Kind.valueOf(it.getString("kind")), it.optString("mime"), it.optString("name"), it.getLong("size"))
        }
        require(items.isNotEmpty() && items.size <= Clipboard.MAX_FILES + 2) { "too many items" }
        require(items.all { it.size >= 0 } && items.sumOf { it.size } <= Clipboard.MAX_BYTES) { "too large" }
        clips.mkdirs()
        Incoming(id, items, header.optBoolean("sensitive", false))
    } catch (e: Exception) {
        Log.i(TAG, "a copy from the helper was refused: ${e.javaClass.simpleName}")
        null
    }

    /** Must hold [lock]. Setup in progress is what is shown; otherwise a working helper; otherwise why not. */
    private fun publish() {
        val setup = pairing
        val connection = link
        _state.value = when {
            setup is HelperState.WaitingForCode || setup is HelperState.Pairing -> setup
            connection is HelperState.Running -> connection
            setup != null -> setup
            else -> connection
        }
    }

    private fun JSONObject.bytes(): ByteArray = toString().toByteArray(Charsets.UTF_8)

    companion object {
        private const val TAG = "OpenGarden"
        private const val CH_JSON = 1
        private const val CH_DATA = 2
        private const val CH_HEAD = 3
        private const val CH_MIC = 4
        private const val CH_LIVE_VIDEO = 5
        private const val CH_LIVE_SOUND = 6
        private const val CH_LIVE_INPUT = 7
        /** A photo's bytes, after the helper's `live.photo` (the same header as a picture's, the offset as pts). */
        const val CH_LIVE_PHOTO = 8
        private const val CHUNK = 256 * 1024
        private const val CONNECT_MS = 500
        private const val HANDSHAKE_MS = 3000
        private const val RETRY_MS = 2000L
        private const val RETRY_FOREIGN_MS = 30_000L
        private const val PROBE_WAIT_MS = 4000L
        private const val ANSWER_WAIT_S = 15L
        private val ID = Regex("[0-9a-fA-F]{1,32}")

        /** The app's one link to its helper. */
        @JvmStatic
        fun of(context: Context): HelperLink = (context.applicationContext as LibrePodsApplication).garden.helper

        /**
         * Opens Developer options, where Wireless debugging and its "Pair device with pairing
         * code" are. A setup screen calls this a moment after [startPairing], once the
         * notification is up.
         */
        @JvmStatic
        /**
         * Opens Developer options at Wireless debugging: scrolled to that row, with the row lit up
         * for a moment. Settings does both for a page that is opened with the key of one of its rows.
         */
        fun openDeveloperOptions(context: Context) {
            val row = android.os.Bundle().apply { putString(SETTINGS_ROW, WIRELESS_DEBUGGING_ROW) }
            try {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .putExtra(SETTINGS_ROW, WIRELESS_DEBUGGING_ROW)
                        .putExtra(SETTINGS_PAGE_ARGUMENTS, row)
                        // A fresh page each time: one left open from before would come forward as it was, at its top.
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                )
            } catch (e: Exception) {
                // No such page on this phone: Settings, to find it from there.
                runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }

        // What Android's Settings calls these (they are not in the public API, but every
        // Settings since Android 8 reads them): the row to show, and the page's arguments.
        private const val SETTINGS_ROW = ":settings:fragment_args_key"
        private const val SETTINGS_PAGE_ARGUMENTS = ":settings:show_fragment_args"
        /** The Wireless debugging row's key in Developer options. */
        private const val WIRELESS_DEBUGGING_ROW = "toggle_adb_wireless"
    }
}
