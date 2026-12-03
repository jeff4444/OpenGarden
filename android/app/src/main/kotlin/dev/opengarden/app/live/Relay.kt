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

package dev.opengarden.app.live

import android.os.SystemClock
import android.util.Log
import dev.opengarden.core.live.Request
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** What a relay needs of the helper: its messages, and input for a slot. HelperLink, or a stand-in. */
interface HelperPort {
    fun send(message: JSONObject): Boolean

    fun input(slot: Int, json: ByteArray, offset: Int, length: Int): Boolean
}

/**
 * One session the helper sends, relayed by the app: the helper's frames for [slot] go to the
 * session's connection as they come, and what the watcher says comes back as `live.*` messages
 * and as input on the helper's channel 7 (docs/PROTOCOL.md, "Live sessions through the helper").
 *
 * The helper keeps encoding whatever happens on the network, so a slow Wi-Fi shows up here: when
 * more than about 300 ms of video is waiting to go, pictures are dropped until the next key frame
 * and the helper is asked for one at once. A picture that can't be decoded on its own (one that
 * leans on a dropped one) is never sent, so the watcher sees a skip, never a smear.
 */
class Relay(
    val session: String,
    val slot: Int,
    val request: Request,
    val watcher: String,
    /** The watcher's name, for the words when it never connects. */
    private val watcherName: String,
    private val helper: HelperPort,
    /** Called once, when the relay has stopped: [why] in words, [here] if it ended at this end. */
    private val stopped: (Relay, String?, Boolean) -> Unit,
) {
    /** The helper's `live.started` for this slot. */
    val started = CompletableFuture<JSONObject>()

    /** The watcher's connection, once it is in. */
    @Volatile var line: LiveLine? = null
        private set

    /** Sound plays on the watcher only (true), or on both. */
    @Volatile var diverted: Boolean = request.audio?.divert ?: false
        private set

    /** Called when [diverted] changes, for the notification's words. */
    @Volatile var onDivert: (Boolean) -> Unit = {}

    /**
     * Where a photo the helper took goes, for the watcher's `camera.photo` [asked]: sent to the
     * watcher (the Camera feature's delivery); the transfer's id. Null where there is none.
     */
    @Volatile var onPhoto: ((asked: JSONObject?, jpeg: ByteArray) -> String)? = null

    /** The watcher's `camera.photo` messages not yet answered, by their id as text. */
    private val photosAsked = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

    /** A photo coming from the helper, its bytes so far. Only the helper's reading thread touches it. */
    private class Coming(val id: Any?, val bytes: ByteArray) {
        var have = 0
    }

    private var coming: Coming? = null

    private class Out(val track: Int, val flags: Int, val pts: Long, val body: ByteArray, val offset: Int, val length: Int, val json: String? = null) {
        val video get() = track == Tracks.VIDEO
        val key get() = flags and Tracks.KEY != 0
        val setup get() = flags and Tracks.CONFIG != 0
    }

    private val queue = LinkedBlockingDeque<Out>()
    private val waitingVideo = AtomicLong()
    private val over = AtomicBoolean(false)

    // What a watcher needs before any picture or sound. Kept, so one that comes in after the
    // helper has started (it always does) still gets them first.
    @Volatile private var format: String? = null
    @Volatile private var sound: String? = null
    @Volatile private var videoSetup: Out? = null
    @Volatile private var soundSetup: Out? = null

    // Only the writer's thread touches these.
    private var dropping = true // until the first key frame
    private var paused = false
    private var lastKeyAsk = 0L
    private val sent = ArrayDeque<LongArray>() // (time ms, bytes) of the last second's video
    private var sentBytes = 0L

    /** Dropped and sent pictures, for the log. */
    private var dropped = 0
    private var pictures = 0

    // ---- From the helper (its reading thread: hand on, never wait)

    fun fromHelper(channel: Int, flags: Int, pts: Long, body: ByteArray, offset: Int) {
        if (over.get()) return
        if (channel == PHOTO_CHANNEL) return photoPiece(body, offset)
        val out = Out(if (channel == 5) Tracks.VIDEO else Tracks.AUDIO, flags, pts, body, offset, body.size - offset)
        if (out.setup) {
            if (out.video) videoSetup = out else soundSetup = out
        }
        // Until the watcher is in, only the setup is worth keeping: it asks for a key frame then.
        if (line == null) return
        if (out.video) waitingVideo.addAndGet(out.length.toLong())
        queue.offer(out)
    }

    fun helperSaid(message: JSONObject) {
        if (over.get()) return
        when (val t = message.optString("t")) {
            "live.format" -> {
                val control = LiveJson.message("format")
                for (k in FORMAT_KEYS) if (message.has(k)) control.put(k, message.get(k))
                format = control.toString()
                if (line != null) queue.offer(Out(Tracks.CONTROL, 0, 0, NOTHING, 0, 0, format))
            }
            "live.audio" -> {
                val control = LiveJson.message("audio")
                for (k in AUDIO_KEYS) if (message.has(k)) control.put(k, message.get(k))
                sound = control.toString()
                if (line != null) queue.offer(Out(Tracks.CONTROL, 0, 0, NOTHING, 0, 0, sound))
            }
            "live.ended" -> stop(message.optString("why").takeIf { it.isNotBlank() }, here = true, helperGone = true)
            "live.photo" -> photoComing(message)
            else -> if (t.startsWith("live.camera.")) {
                // The Camera feature's, both ways (requests.md, 5): handed on as they are.
                val control = JSONObject(message.toString()).put("t", t.removePrefix("live."))
                control.remove("slot")
                if (line != null) queue.offer(Out(Tracks.CONTROL, 0, 0, NOTHING, 0, 0, control.toString()))
            }
        }
    }

    // ---- Photos the helper takes (camera.photo): its JPEG comes in pieces, then goes as a transfer

    /** `live.photo {slot, id, size}`, the bytes to follow on channel 8; or `{slot, id, error}`. */
    private fun photoComing(message: JSONObject) {
        val id = message.opt("id").takeIf { it != JSONObject.NULL }
        val size = message.optInt("size", 0)
        val error = message.optString("error").takeIf { it.isNotBlank() }
        coming = null
        if (error != null || size <= 0 || size > MAX_PHOTO) {
            photosAsked.remove("$id")
            return taken(id, null, error ?: "The phone couldn’t take the photo.")
        }
        coming = Coming(id, ByteArray(size))
    }

    private fun photoPiece(body: ByteArray, offset: Int) {
        val photo = coming ?: return
        val length = body.size - offset
        if (photo.have + length > photo.bytes.size) {
            coming = null
            photosAsked.remove("${photo.id}")
            return taken(photo.id, null, "The photo came from the phone broken. Try again.")
        }
        System.arraycopy(body, offset, photo.bytes, photo.have, length)
        photo.have += length
        if (photo.have < photo.bytes.size) return
        coming = null
        val asked = photosAsked.remove("${photo.id}")
        val deliver = onPhoto
        // Writing it and starting its transfer: off the helper's reading thread.
        thread(name = "live-photo-$slot", isDaemon = true) {
            val transfer = try {
                deliver?.invoke(asked, photo.bytes)
            } catch (t: Throwable) {
                Log.i(TAG, "relay $slot: the photo couldn't be sent: ${t.javaClass.simpleName}")
                null
            }
            Log.i(TAG, "relay $slot: a photo, ${photo.bytes.size / 1024} KiB" + if (transfer == null) ", not sent" else "")
            taken(photo.id, transfer, if (transfer == null) "The photo couldn’t be sent from the phone." else null)
        }
    }

    /** `camera.taken {id, transfer}` or `{id, error}` to the watcher, as the app's own camera says it. */
    private fun taken(id: Any?, transfer: String?, error: String?) {
        val message = JSONObject().put("t", "camera.taken").put("id", id ?: JSONObject.NULL)
        if (transfer != null) message.put("transfer", transfer)
        if (error != null) message.put("error", error)
        toWatcher(message.toString())
    }

    /** A control message from this phone's own screens, to the watcher (Live.control). */
    fun toWatcher(json: String) {
        if (!over.get() && line != null) queue.offer(Out(Tracks.CONTROL, 0, 0, NOTHING, 0, 0, json))
    }

    // ---- The watcher's end

    /**
     * Waits for the watcher on a thread of its own, then relays both ways until the session ends.
     * [accept] waits for the connection and throws if none comes.
     */
    fun begin(accept: () -> LiveLine) {
        thread(name = "live-relay-$slot", isDaemon = true) {
            val joined = try {
                accept()
            } catch (t: Throwable) {
                Log.i(TAG, "relay $slot: the watcher didn't connect: ${t.javaClass.simpleName}")
                // The core can't see the watcher arrive, so it is told here (requests.md, live-core).
                if (!over.get()) stop("$watcherName didn’t connect.", here = true)
                return@thread
            }
            if (over.get()) {
                joined.close()
                return@thread
            }
            // What the watcher must hear first, in order, queued before anything else can be;
            // then a fresh picture to start from.
            format?.let { queue.offer(Out(Tracks.CONTROL, 0, 0, NOTHING, 0, 0, it)) }
            sound?.let { queue.offer(Out(Tracks.CONTROL, 0, 0, NOTHING, 0, 0, it)) }
            videoSetup?.let {
                waitingVideo.addAndGet(it.length.toLong())
                queue.offer(it)
            }
            soundSetup?.let { queue.offer(it) }
            line = joined
            Log.i(TAG, "relay $slot: the watcher is in")
            askKeyFrame(force = true)
            thread(name = "live-relay-$slot-out", isDaemon = true) { write(joined) }
            read(joined)
        }
    }

    private fun write(to: LiveLine) {
        try {
            while (!over.get()) {
                val out = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (out.track == PAUSE) {
                    paused = out.flags == 1
                    if (!paused) dropping = true
                    continue
                }
                if (out.json != null) {
                    to.sendJson(Tracks.CONTROL, out.json)
                    continue
                }
                if (out.video) {
                    waitingVideo.addAndGet(-out.length.toLong())
                    if (!pass(out, to)) continue
                    remember(out.length)
                }
                to.send(out.track, out.flags, out.pts, out.body, out.offset, out.length)
            }
        } catch (t: Throwable) {
            if (!over.get()) Log.i(TAG, "relay $slot: sending stopped: ${t.javaClass.simpleName}")
            stop(null, here = true)
        }
    }

    /** Whether this picture goes: the rule that keeps delay from piling up. */
    private fun pass(out: Out, to: LiveLine): Boolean {
        if (out.setup) return true
        if (paused) return false
        if (out.key) {
            dropping = false
            pictures++
            return true
        }
        if (dropping) {
            dropped++
            return false
        }
        if (late(to)) {
            dropping = true
            dropped++
            askKeyFrame(force = false)
            if (dropped % 30 == 1) Log.i(TAG, "relay $slot: the network is behind; skipping to a key frame ($dropped skipped of ${dropped + pictures})")
            return false
        }
        pictures++
        return true
    }

    /** More than about 300 ms of video waits: in this queue, and in the connection's buffers. */
    private fun late(to: LiveLine): Boolean {
        val waiting = to.queued.toLong() + waitingVideo.get()
        val perSecond = sentBytes
        return waiting > maxOf(perSecond * LATE_MS / 1000, MIN_LATE_BYTES)
    }

    private fun remember(bytes: Int) {
        val now = SystemClock.elapsedRealtime()
        sent.addLast(longArrayOf(now, bytes.toLong()))
        sentBytes += bytes
        while (sent.isNotEmpty() && now - sent.first()[0] > 1000) sentBytes -= sent.removeFirst()[1]
    }

    private fun askKeyFrame(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastKeyAsk < KEY_ASK_MS) return
        lastKeyAsk = now
        helper.send(JSONObject().put("t", "live.keyframe").put("slot", slot))
    }

    private fun read(from: LiveLine) {
        try {
            while (!over.get()) {
                val frame = from.receive()
                when (frame.track) {
                    Tracks.INPUT -> helper.input(slot, frame.payload, 0, frame.payload.size)
                    Tracks.CONTROL -> control(JSONObject(String(frame.payload, Charsets.UTF_8)))
                }
            }
        } catch (t: Throwable) {
            if (!over.get()) Log.i(TAG, "relay $slot: the watcher's connection ended: ${t.javaClass.simpleName}")
            stop(null, here = true)
        }
    }

    /** A control message from the watcher, as the helper's `live.*`. */
    private fun control(message: JSONObject) {
        val t = message.optString("t")
        val toHelper = JSONObject().put("slot", slot)
        when (t) {
            "hello" -> return
            "keyframe" -> askKeyFrame(force = true)
            "bitrate" -> helper.send(toHelper.put("t", "live.bitrate").put("bps", message.optLong("bps")))
            "switch" -> {
                toHelper.put("t", "live.switch")
                for (k in SWITCH_KEYS) if (message.has(k)) toHelper.put(k, message.get(k))
                helper.send(toHelper)
            }
            "divert" -> {
                val on = message.optBoolean("on", true)
                diverted = on
                helper.send(toHelper.put("t", "live.divert").put("on", on))
                runCatching { onDivert(on) }
            }
            // The writer drops pictures while paused; on the way back it waits for a key frame.
            "pause" -> {
                val on = message.optBoolean("on", true)
                queue.offerFirst(Out(PAUSE, if (on) 1 else 0, 0, NOTHING, 0, 0))
                if (!on) askKeyFrame(force = true)
            }
            "stop" -> stop(null, here = true)
            else -> if (t.startsWith("camera.")) {
                // A photo's answer comes back to this relay (photoComing): what it asked for is kept for it.
                if (t == "camera.photo") photosAsked["${message.opt("id")}"] = message
                val forward = JSONObject(message.toString()).put("t", "live.$t").put("slot", slot)
                helper.send(forward)
            }
        }
    }

    /**
     * Ends the session: tells the helper (unless it was the one that ended it) and the watcher,
     * and closes the connection. Safe to call twice; [here] says it ended at this end, so the
     * live service is to be told.
     */
    fun stop(why: String?, here: Boolean, helperGone: Boolean = false) {
        if (!over.compareAndSet(false, true)) return
        if (!helperGone) helper.send(JSONObject().put("t", "live.stop").put("slot", slot))
        line?.let { to ->
            runCatching { to.sendJson(Tracks.CONTROL, LiveJson.message("ended").apply { if (why != null) put("why", why) }.toString()) }
            to.close()
        }
        queue.clear()
        started.complete(JSONObject().put("ok", false).put("error", why ?: "stopped"))
        Log.i(TAG, "relay $slot: ended (${dropped} pictures skipped of ${dropped + pictures})")
        stopped(this, why, here)
    }

    val ended: Boolean get() = over.get()

    companion object {
        private const val TAG = "OpenGarden"

        /** Not a track: a pause marker, which travels through the queue so only the writer changes `paused`. */
        private const val PAUSE = -1
        private val NOTHING = ByteArray(0)
        private val FORMAT_KEYS = listOf("width", "height", "rotation", "mirrored", "codec", "fps")
        private val AUDIO_KEYS = listOf("codec", "rate", "channels")
        private val SWITCH_KEYS = listOf("display", "camera", "exact", "maxSide", "fps")

        /** The helper's channel for a photo's bytes (HelperLink.CH_LIVE_PHOTO). */
        private const val PHOTO_CHANNEL = 8

        /** No photo is larger: a 200-megapixel JPEG is about 60 MB. */
        private const val MAX_PHOTO = 96 * 1024 * 1024

        /** How much video may wait before pictures are skipped. */
        const val LATE_MS = 300L

        /** Never less than this, so a still screen (a few bytes a second) doesn't count as late. */
        const val MIN_LATE_BYTES = 48L * 1024

        /** At most one key frame asked for in this long, while skipping. */
        const val KEY_ASK_MS = 500L
    }
}
