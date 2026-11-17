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

package dev.opengarden.app.camera

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import dev.opengarden.app.live.ChannelLine
import dev.opengarden.app.live.Codecs
import dev.opengarden.app.live.LiveJson
import dev.opengarden.app.live.LiveLine
import dev.opengarden.app.live.Relay
import dev.opengarden.app.live.Tracks
import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.LiveChannel
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.pages.Destination
import dev.opengarden.helper.daemon.CameraCapture
import dev.opengarden.helper.daemon.CameraInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * One camera session this phone's app sends itself, without its helper: CameraCapture into an
 * encoder's Surface, the encoder's output to the watcher's [LiveChannel], and the watcher's
 * control messages (`keyframe`, `bitrate`, `pause`, `switch`, `camera.*`, `stop`) back.
 *
 * The camera starts as soon as the session is asked for, while OpenGarden is open, so that a
 * camera in use is a refusal with words rather than a session that never shows anything. Until the
 * watcher is in, only the codec setup is kept; it then hears `format`, the setup and a key frame.
 *
 * The same rule as the helper's relay keeps the delay down on a slow network: with more than
 * about 300 ms of video waiting, pictures are skipped until the next key frame, which is asked for.
 */
internal class CameraCast(
    private val context: Context,
    val session: String,
    val watcher: String,
    private val watcherName: String,
    /** This phone's name, for the words. */
    private val phone: String,
    private val codec: Codec,
    @Volatile private var ask: Ask,
    /** The watcher's `VideoWant.bitrate`, if it gave one. */
    private val wanted: Int?,
    /** This phone's cameras, as listed. */
    private val cameras: () -> List<CameraInfo>,
    /** Sends a photo to the watcher; its transfer's id. */
    private val photos: (watcher: String, jpeg: ByteArray, to: Destination) -> String,
    /** Called once, when it has stopped: [why] in words, [here] if it ended at this end. */
    private val stopped: (CameraCast, String?, Boolean) -> Unit,
) {
    private val over = AtomicBoolean(false)
    val ended: Boolean get() = over.get()

    @Volatile private var listener: LiveChannel.Listener? = null
    @Volatile private var capture: CameraCapture? = null
    @Volatile private var plan: CameraCapture.Plan? = null
    @Volatile private var line: LiveLine? = null

    /** The encoder whose pictures go out; a switch to another size makes another. */
    @Volatile private var current: Encoder? = null

    /** The watcher's last `bitrate`, kept for an encoder made after it. */
    @Volatile private var cap: Int? = null

    // Switches, the camera's controls and photos, one at a time, off the connection's reading thread.
    private val control: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "camera-control").apply { isDaemon = true } }

    // What goes out on the video track, and `format`, in order: under [lock].
    private val lock = Any()
    private var dropping = true
    @Volatile private var paused = false
    private var lastKeyAsk = 0L
    private val sent = ArrayDeque<LongArray>()
    private var perSecond = 0L
    private var pictures = 0
    private var skipped = 0

    private val heard = object : CameraCapture.Listener {
        // On the camera's own thread, which stop() would wait for: from another.
        override fun ended(why: String) {
            thread(name = "camera-ended", isDaemon = true) { stop(why, here = true) }
        }

        // The phone settled on another way round: the watcher turns the picture anew (see turned).
        override fun turned(held: Int) {
            thread(name = "camera-turned", isDaemon = true) { turned() }
        }
    }

    /** The rotation the watcher was last told; under [lock]. */
    private var sentRotation = -1

    /**
     * Opens the camera into a new encoder and listens for the watcher. Returns the port; throws
     * [LiveError] with words if it can't, having let go of everything.
     */
    fun start(key: ByteArray): Int {
        val listening = try {
            LiveChannel.Listener(session, key)
        } catch (t: Throwable) {
            throw LiveError(LiveError.Code.FAILED, "$phone couldn’t make the connection.", t)
        }
        listener = listening
        try {
            val made = CameraCapture(context, heard)
            capture = made
            val first = planFor(made, ask)
            val encoder = Encoder(first)
            synchronized(lock) {
                current = encoder
                plan = first
            }
            encoder.begin()
            try {
                made.start(first, encoder.surface)
            } catch (f: CameraCapture.Failure) {
                throw refusal(f)
            }
            Log.i(TAG, "camera: $first as $codec, ${encoder.bps / 1000} kbit/s")
            val port = listening.port
            thread(name = "camera-accept", isDaemon = true) { accept(listening) }
            return port
        } catch (t: Throwable) {
            stop(null, here = false)
            throw t as? LiveError ?: LiveError(LiveError.Code.FAILED, "$phone couldn’t start its camera.", t)
        }
    }

    private fun planFor(capture: CameraCapture, ask: Ask): CameraCapture.Plan = try {
        capture.plan(ask.camera, ask.planWidth, ask.planHeight, ask.fps, ask.exact)
    } catch (f: CameraCapture.Failure) {
        throw refusal(f)
    }

    private fun refusal(f: CameraCapture.Failure): LiveError {
        val code = when (f.why) {
            CameraCapture.Failure.Why.NO_SUCH_CAMERA -> LiveError.Code.NOT_OFFERED
            else -> LiveError.Code.FAILED
        }
        return LiveError(code, f.message ?: "$phone couldn’t start its camera.", f)
    }

    // ---- The watcher

    private fun accept(listening: LiveChannel.Listener) {
        val joined: LiveLine = try {
            ChannelLine(listening.accept())
        } catch (t: Throwable) {
            // Ended before it came (the listener closed under it): nothing to say.
            if (over.get()) return
            Log.i(TAG, "camera: the watcher didn't connect: ${t.javaClass.simpleName}")
            stop("$watcherName didn’t connect.", here = true)
            return
        } finally {
            runCatching { listening.close() }
        }
        if (over.get()) return joined.close()
        val p = plan
        try {
            // What the watcher must hear first, in order; then a fresh picture to start from.
            synchronized(lock) {
                if (p != null) joined.sendJson(Tracks.CONTROL, format(p))
                current?.setup?.let { joined.send(Tracks.VIDEO, Tracks.CONFIG, 0, it) }
                dropping = true
                line = joined
            }
        } catch (e: IOException) {
            stop(null, here = true)
            return
        }
        // Stopped as it came in: stop() may not have seen it.
        if (over.get()) return joined.close()
        Log.i(TAG, "camera: the watcher is in")
        keyFrame(force = true)
        say(state())
        read(joined)
    }

    private fun read(from: LiveLine) {
        try {
            while (!over.get()) {
                val frame = from.receive()
                if (frame.track != Tracks.CONTROL) continue // a camera takes no input
                val message = runCatching { LiveJson.json.parseToJsonElement(String(frame.payload, Charsets.UTF_8)).jsonObject }.getOrNull() ?: continue
                controlled(message)
            }
        } catch (t: Throwable) {
            if (!over.get()) Log.i(TAG, "camera: the watcher's connection ended: ${t.javaClass.simpleName}")
            stop(null, here = true)
        }
    }

    /** A control message from the watcher. */
    private fun controlled(message: JsonObject) {
        when (val t = CameraChoices.string(message["t"])) {
            "hello" -> {}
            "keyframe" -> keyFrame(force = true)
            "bitrate" -> CameraChoices.int(message["bps"])?.let { bps ->
                cap = bps.coerceIn(250_000, 50_000_000)
                current?.bitrate()
            }
            // Pictures are skipped while paused; on the way back a key frame starts them again.
            "pause" -> {
                paused = CameraChoices.bool(message["on"]) ?: true
                if (!paused) keyFrame(force = true)
            }
            "stop" -> stop(null, here = true)
            "switch" -> later(t) { switch(message) }
            "camera.zoom" -> later(t) {
                val c = capture ?: return@later
                say(state(zoom = c.zoom(CameraChoices.float(message["ratio"]) ?: Float.NaN)))
            }
            "camera.torch" -> later(t) {
                val c = capture ?: return@later
                val on = CameraChoices.bool(message["on"]) ?: false
                c.torch(on)
                say(state(torch = on && info()?.torch == true))
            }
            "camera.focus" -> later(t) {
                val c = capture ?: return@later
                c.focus(CameraChoices.float(message["x"]) ?: 0.5f, CameraChoices.float(message["y"]) ?: 0.5f)
                say(state())
            }
            "camera.photo" -> later(t) { photo(message) }
            else -> {} // a name this end doesn't know
        }
    }

    private fun later(what: String?, work: () -> Unit) {
        try {
            control.execute {
                if (over.get()) return@execute
                try {
                    work()
                } catch (e: IOException) {
                    if (!over.get()) stop(null, here = true)
                } catch (e: LiveError) {
                    Log.i(TAG, "camera: $what: ${e.words}")
                } catch (t: Throwable) {
                    Log.i(TAG, "camera: $what failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        } catch (e: RejectedExecutionException) {
            // Stopped.
        }
    }

    private fun info(): CameraInfo? {
        val id = plan?.camera ?: return null
        return cameras().firstOrNull { it.id == id }
    }

    private fun state(zoom: Float? = null, torch: Boolean? = null): JsonObject {
        val c = capture
        return CameraChoices.state(zoom ?: c?.zoomRatio() ?: 1f, torch ?: (c?.torchOn() ?: false))
    }

    /** A control message to the watcher, if it is in. */
    private fun say(message: JsonObject) {
        val to = line ?: return
        try {
            to.sendJson(Tracks.CONTROL, message.toString())
        } catch (e: IOException) {
            stop(null, here = true)
        }
    }

    /** Under [lock]: live.format for [p], turned for the way the phone is held now (Plan.rotationFor). */
    private fun format(p: CameraCapture.Plan): String {
        val out = LiveJson.message("format")
        val picture = p.toJson()
        for (k in picture.keys()) out.put(k, picture.get(k))
        val rotation = p.rotationFor(capture?.turn() ?: 0)
        sentRotation = rotation
        out.put("rotation", rotation)
        return out.put("codec", LiveJson.name(codec)).toString()
    }

    /**
     * The phone was turned: a picture straight from the camera (not exact) stays the sensor's way
     * round, so the watcher hears a new format with the rotation for the new way round, then a
     * key frame. No new encoder, no new camera stream.
     */
    private fun turned() {
        try {
            synchronized(lock) {
                val p = plan ?: return
                val c = capture ?: return
                if (p.exact || over.get()) return
                if (p.rotationFor(c.turn()) == sentRotation) return
                val l = line ?: return
                l.sendJson(Tracks.CONTROL, format(p))
                Log.i(TAG, "camera: the phone turned to ${c.turn()} degrees, the watcher turns the picture $sentRotation")
            }
            keyFrame(force = true)
        } catch (e: IOException) {
            stop(null, here = true)
        }
    }

    // ---- Changing the picture

    /** Another camera, size or rate: the same encoder where the size stays, else a new one. */
    private fun switch(message: JsonObject) {
        val c = capture ?: return
        val was = plan ?: return
        val old = current ?: return
        val next = CameraChoices.switched(ask, message)
        val p = try {
            c.plan(next.camera, next.planWidth, next.planHeight, next.fps, next.exact)
        } catch (f: CameraCapture.Failure) {
            // Asked for a camera or size this phone hasn't: the picture stays as it is.
            Log.i(TAG, "camera: can't switch: ${f.message}")
            return
        }
        try {
            if (p.width == was.width && p.height == was.height && p.fps == was.fps) {
                synchronized(lock) {
                    plan = p
                    dropping = true
                    line?.sendJson(Tracks.CONTROL, format(p))
                }
                c.switchTo(p, null)
                old.keyFrame()
            } else {
                val made = Encoder(p)
                synchronized(lock) {
                    if (over.get()) return made.release()
                    current = made
                    plan = p
                    dropping = true
                    line?.sendJson(Tracks.CONTROL, format(p))
                }
                made.begin()
                try {
                    c.switchTo(p, made.surface)
                } finally {
                    old.release()
                }
            }
        } catch (f: CameraCapture.Failure) {
            stop(f.message, here = true)
            return
        }
        ask = next
        Log.i(TAG, "camera: switched to $p")
        say(state())
    }

    // ---- Photos

    /**
     * `camera.photo {id, full, flash, format, to}`: the live picture stops for the moment it takes
     * (the camera has one output here), then goes on as it was. Always answered, `camera.taken`.
     */
    private fun photo(message: JsonObject) {
        val id = message["id"]
        val p = plan
        val c = capture
        if (p == null || c == null) return say(CameraChoices.taken(id, null, "The camera isn’t on."))
        val zoom = c.zoomRatio()
        val torch = c.torchOn()
        val info = info()
        val transfer = try {
            c.stop()
            val jpeg = try {
                CameraStill.take(context, p.camera.substringBefore(':'), zoom, CameraChoices.bool(message["full"]) ?: false,
                    CameraChoices.bool(message["flash"]) ?: false, info?.orientation ?: 0, max(p.width, p.height))
            } finally {
                restart(p, zoom, torch)
            }
            Log.i(TAG, "camera: a photo, ${jpeg.size / 1024} KiB")
            photos(watcher, jpeg, CameraChoices.destination(CameraChoices.string(message["to"])))
        } catch (e: CameraStill.Failed) {
            Log.i(TAG, "camera: no photo: ${e.message}")
            return say(CameraChoices.taken(id, null, e.message))
        } catch (t: Throwable) {
            Log.i(TAG, "camera: no photo: ${t.javaClass.simpleName}: ${t.message}")
            return say(CameraChoices.taken(id, null, "$phone couldn’t take the photo."))
        }
        say(CameraChoices.taken(id, transfer, null))
    }

    /** The live picture again after a photo, as it was: the same plan into the same encoder, the same zoom. */
    private fun restart(p: CameraCapture.Plan, zoom: Float, torch: Boolean) {
        if (over.get()) return
        val fresh = CameraCapture(context, heard)
        synchronized(this) {
            if (over.get()) return fresh.stop()
            capture = fresh
        }
        val into = current ?: return
        try {
            fresh.start(p, into.surface)
        } catch (f: CameraCapture.Failure) {
            if (!over.get()) stop(f.message, here = true)
            return
        }
        fresh.zoom(zoom)
        if (torch) fresh.torch(true)
        synchronized(lock) { dropping = true }
        keyFrame(force = true)
    }

    // ---- Pictures out

    private fun keyFrame(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastKeyAsk < Relay.KEY_ASK_MS) return
        lastKeyAsk = now
        current?.keyFrame()
    }

    /** One of [from]'s outputs: the codec setup is kept for a watcher to come; a picture goes if it may. */
    private fun out(from: Encoder, flags: Int, pts: Long, data: ByteArray) {
        if (over.get()) return
        val setup = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val key = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        synchronized(lock) {
            if (setup) from.setup = data
            if (from !== current) return
            val to = line ?: return
            if (!setup && !pass(key, to)) return
            to.send(Tracks.VIDEO, (if (setup) Tracks.CONFIG else 0) or (if (key) Tracks.KEY else 0), pts, data)
            if (!setup) remember(data.size)
        }
    }

    /** Under [lock]: whether this picture goes. */
    private fun pass(key: Boolean, to: LiveLine): Boolean {
        if (paused) return false
        if (key) {
            dropping = false
            pictures++
            return true
        }
        if (dropping) {
            skipped++
            return false
        }
        if (to.queued > max(perSecond * Relay.LATE_MS / 1000, Relay.MIN_LATE_BYTES)) {
            dropping = true
            skipped++
            keyFrame(force = false)
            if (skipped % 30 == 1) Log.i(TAG, "camera: the network is behind; skipping to a key frame ($skipped skipped of ${skipped + pictures})")
            return false
        }
        pictures++
        return true
    }

    private fun remember(bytes: Int) {
        val now = SystemClock.elapsedRealtime()
        sent.addLast(longArrayOf(now, bytes.toLong()))
        perSecond += bytes
        while (sent.isNotEmpty() && now - sent.first()[0] > 1000) perSecond -= sent.removeFirst()[1]
    }

    /** A hardware encoder exactly the plan's size, its input a Surface for the camera. */
    private inner class Encoder(val plan: CameraCapture.Plan) {
        val codec: MediaCodec
        val surface: Surface
        @Volatile var setup: ByteArray? = null
        @Volatile var bps: Int = CameraChoices.bitrate(this@CameraCast.codec, plan.width, plan.height, wanted, cap)
            private set
        @Volatile private var running = true

        init {
            val mime = Codecs.mime(this@CameraCast.codec)!!
            val info = Codecs.encoder(mime) ?: throw LiveError(LiveError.Code.FAILED, "$phone has no ${LiveJson.name(this@CameraCast.codec).uppercase()} encoder.")
            val format = MediaFormat.createVideoFormat(mime, plan.width, plan.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bps)
                setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
                // Key frames when asked for (a watcher in, a loss), and every 10 s: they are big.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            val made = MediaCodec.createByCodecName(info.name)
            try {
                made.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = made.createInputSurface()
                made.start()
            } catch (t: Throwable) {
                runCatching { made.release() }
                throw LiveError(LiveError.Code.FAILED, "$phone’s video encoder can’t take the camera’s picture (${plan.width}×${plan.height}).", t)
            }
            codec = made
        }

        fun begin() {
            thread(name = "camera-encoder", isDaemon = true) { drain() }
        }

        private fun drain() {
            val info = MediaCodec.BufferInfo()
            try {
                while (running && !over.get()) {
                    val index = codec.dequeueOutputBuffer(info, 100_000)
                    if (index < 0) continue
                    try {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            val data = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.get(data)
                            out(this, info.flags, info.presentationTimeUs, data)
                        }
                    } finally {
                        runCatching { codec.releaseOutputBuffer(index, false) }
                    }
                }
            } catch (e: IOException) {
                if (!over.get()) stop(null, here = true)
            } catch (e: IllegalStateException) {
                // Released under it (a switch, the end); otherwise the encoder itself failed.
                if (running && !over.get() && current === this) stop("$phone’s video encoder stopped.", here = true)
            }
        }

        fun keyFrame() {
            runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        }

        fun bitrate() {
            val b = CameraChoices.bitrate(this@CameraCast.codec, plan.width, plan.height, wanted, cap)
            if (runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, b) }) }.isSuccess) bps = b
        }

        fun release() {
            running = false
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { surface.release() }
        }
    }

    // ---- The end

    /**
     * Ends the session: the camera first, then the encoder, then the connection (the watcher
     * hears `ended`). Quick, and safe to call twice; [here] says it ended at this end, so the
     * garden is to be told.
     */
    fun stop(why: String?, here: Boolean) {
        synchronized(this) {
            if (!over.compareAndSet(false, true)) return
        }
        control.shutdown()
        runCatching { capture?.stop() }
        runCatching { current?.release() }
        line?.let { to ->
            runCatching { to.sendJson(Tracks.CONTROL, LiveJson.message("ended").apply { if (why != null) put("why", why) }.toString()) }
            to.close()
        }
        runCatching { listener?.close() }
        Log.i(TAG, "camera: ended ($skipped pictures skipped of ${skipped + pictures})")
        stopped(this, why, here)
    }

    private companion object {
        const val TAG = "OpenGarden"
    }
}
