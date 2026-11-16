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

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import dev.opengarden.core.live.Codec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A screen's pictures decoded straight to a Surface, for as little delay as Android allows (the
 * research note's "B5"): a hardware decoder, one with a low-latency mode first, in that mode;
 * each picture shown the moment it is decoded; and when several are ready at once, only the
 * newest. If pictures arrive faster than they decode, those waiting are skipped up to the newest
 * key frame (or a key frame is asked for), so delay never piles up here either.
 */
class VideoDecoder(
    /** Asks the source for a key frame (after skipping). */
    private val askKeyFrame: () -> Unit,
    /** The decoded picture's size, when it is known or changes. */
    private val onSize: (Int, Int) -> Unit = { _, _ -> },
) {
    private sealed interface Item
    private class Setup(val codec: Codec, val width: Int, val height: Int, val fps: Int) : Item
    private class Picture(val flags: Int, val pts: Long, val bytes: ByteArray, val arrived: Long) : Item {
        val key get() = flags and Tracks.KEY != 0
        val config get() = flags and Tracks.CONFIG != 0
    }
    private class Target(val surface: Surface?) : Item

    private val items = LinkedBlockingDeque<Item>()
    @Volatile private var running = true

    // The decoding thread's own.
    private var codec: MediaCodec? = null
    private var name: String? = null
    private val failed = mutableSetOf<String>()

    private var surface: Surface? = null
    private var setup: Setup? = null
    private var config: ByteArray? = null
    private var waitingForKey = true
    private var inFlight = 0
    private val info = MediaCodec.BufferInfo()
    private val arrivals = ConcurrentHashMap<Long, Long>()

    // What the log says every few seconds: how long decoding takes, and what was skipped.
    private var shown = 0
    private var skipped = 0
    private var decodeMs = 0L
    private var lastSaid = SystemClock.elapsedRealtime()

    /** Whether the decoder took its low-latency mode, for the log and the debug probe. */
    @Volatile var lowLatency: String = "not started"
        private set

    @Volatile private var wanted: Surface? = null

    fun surface(surface: Surface?) {
        wanted = surface
        items.offerFirst(Target(surface))
    }

    fun format(codec: Codec, width: Int, height: Int, fps: Int) = items.offer(Setup(codec, width, height, fps))

    fun frame(flags: Int, pts: Long, payload: ByteArray) {
        items.offer(Picture(flags, pts, payload, SystemClock.elapsedRealtime()))
    }

    fun stop() {
        running = false
        worker.interrupt()
    }

    private fun run() {
        var failures = 0
        var reopen = false
        try {
            while (running) {
                val item = items.poll(if (inFlight > 0) 2 else 50, TimeUnit.MILLISECONDS)
                try {
                    if (reopen) {
                        reopen = false
                        open()
                    }
                    when (item) {
                        is Target -> {
                            // The newest surface, whatever order the changes came in: a turn of
                            // the phone destroys one and makes another in quick succession.
                            // (The same Surface object comes back with a new surface behind it.)
                            items.removeIf { it is Target }
                            surface = wanted
                            release()
                            if (surface != null) open()
                        }
                        is Setup -> {
                            val was = setup
                            setup = item
                            if (was == null || was.codec != item.codec || was.width != item.width || was.height != item.height) {
                                release()
                                config = null
                                open()
                            }
                        }
                        is Picture -> picture(item)
                        null -> {}
                    }
                    drain()
                } catch (e: IllegalStateException) {
                    // The decoder broke (a CodecException is one): a new one, from the next key frame.
                    Log.w(TAG, "live: the decoder failed (${e.javaClass.simpleName}: ${e.message}); starting it again")
                    // Twice is a decoder that doesn't work here: the next one is tried.
                    name?.let { if (!failed.add(it)) broken += it }
                    release()
                    if (++failures > MAX_FAILURES) throw e
                    reopen = true
                }
                say()
            }
        } catch (e: InterruptedException) {
            // stopped
        } catch (t: Throwable) {
            Log.w(TAG, "live: decoding stopped: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            release()
        }
    }

    private fun picture(item: Picture) {
        if (item.config) {
            config = item.bytes
            codec?.let { queue(it, item.bytes, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
            return
        }
        var now = item
        // More than a few waiting: jump to the newest key frame among them, or ask for one.
        if (items.size > BACKLOG) {
            val waiting = ArrayList<Item>()
            items.drainTo(waiting)
            val lastKey = waiting.indexOfLast { it is Picture && it.key && !it.config }
            val kept = ArrayList<Item>()
            waiting.forEachIndexed { i, w ->
                val drop = w is Picture && !w.config && (if (lastKey >= 0) i < lastKey else true)
                if (drop) skipped++ else kept += w
            }
            if (lastKey < 0) {
                waitingForKey = true
                wantKey()
            }
            skipped++
            for (w in kept.asReversed()) items.offerFirst(w)
            now = items.pollFirst() as? Picture ?: return
            if (now.config) return picture(now)
        }
        if (waitingForKey && !now.key) {
            skipped++
            return
        }
        val codec = codec ?: return
        waitingForKey = false
        if (!queue(codec, now.bytes, now.pts, if (now.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)) {
            // The decoder took nothing in time: start again from a key frame.
            waitingForKey = true
            wantKey()
            skipped++
            return
        }
        arrivals[now.pts] = now.arrived
        inFlight++
    }

    private fun queue(codec: MediaCodec, bytes: ByteArray, pts: Long, flags: Int): Boolean {
        repeat(5) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index) ?: return false
                buffer.clear()
                if (bytes.size > buffer.capacity()) {
                    codec.queueInputBuffer(index, 0, 0, pts, 0)
                    return false
                }
                buffer.put(bytes)
                codec.queueInputBuffer(index, 0, bytes.size, pts, flags)
                return true
            }
            drain()
        }
        return false
    }

    /** Shows the newest decoded picture and lets older ones go unshown. */
    private fun drain() {
        val codec = codec ?: return
        var newest = -1
        var newestPts = 0L
        while (true) {
            val index = try {
                codec.dequeueOutputBuffer(info, 0)
            } catch (e: IllegalStateException) {
                return
            }
            when {
                index >= 0 -> {
                    if (newest >= 0) {
                        codec.releaseOutputBuffer(newest, false)
                        skipped++
                    }
                    newest = index
                    newestPts = info.presentationTimeUs
                    inFlight = maxOf(0, inFlight - 1)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    val w = if (f.containsKey("crop-right")) f.getInteger("crop-right") - f.getInteger("crop-left") + 1 else f.getInteger(MediaFormat.KEY_WIDTH)
                    val h = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 else f.getInteger(MediaFormat.KEY_HEIGHT)
                    runCatching { onSize(w, h) }
                }
                else -> break
            }
        }
        if (newest >= 0) {
            codec.releaseOutputBuffer(newest, true)
            shown++
            arrivals.remove(newestPts)?.let { decodeMs += SystemClock.elapsedRealtime() - it }
            if (arrivals.size > 64) arrivals.clear()
        }
    }

    private fun open() {
        val setup = setup ?: return
        val surface = surface ?: return
        val mime = Codecs.mime(setup.codec) ?: return
        val info = Codecs.decoders(mime).firstOrNull { it.name !in broken }
        if (info == null) {
            Log.w(TAG, "live: no decoder for $mime that works")
            return
        }
        val vendor = vendorKey(info.name)
        val lowSupported = runCatching { info.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) }.getOrDefault(false)
        // Moonlight's ladder: the most a decoder might take first, then less, should configure() refuse.
        val tries = listOfNotNull(
            if (vendor != null) Triple(true, vendor, "low-latency and $vendor") else null,
            Triple(true, null, if (lowSupported) "low-latency" else "low-latency (not listed)"),
            Triple(false, null, "plain"),
        )
        for ((low, key, said) in tries) {
            val made = MediaCodec.createByCodecName(info.name)
            try {
                val format = MediaFormat.createVideoFormat(mime, setup.width, setup.height)
                if (low) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (key != null) format.setInteger(key, 1)
                made.configure(format, surface, null, 0)
                made.start()
            } catch (e: Exception) {
                Log.i(TAG, "live: ${info.name} refused $said: ${e.javaClass.simpleName}: ${e.message}")
                runCatching { made.release() }
                continue
            }
            codec = made
            name = info.name
            lowLatency = said
            waitingForKey = true
            inFlight = 0
            Log.i(TAG, "live: decoding ${setup.codec} ${setup.width}x${setup.height} on ${info.name} (hardware ${info.isHardwareAccelerated}, $said)")
            config?.let { queue(made, it, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
            wantKey(force = true)
            return
        }
    }

    private var lastKeyAsk = 0L

    /** Asks for a key frame, at most twice a second unless [force]d: one is enough to start again from. */
    private fun wantKey(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastKeyAsk < KEY_ASK_MS) return
        lastKeyAsk = now
        askKeyFrame()
    }

    private fun vendorKey(name: String): String? = when {
        name.startsWith("c2.exynos") || name.startsWith("OMX.Exynos") -> "vendor.rtc-ext-dec-low-latency.enable"
        name.startsWith("c2.qti") || name.startsWith("OMX.qcom") -> "vendor.qti-ext-dec-low-latency.enable"
        name.startsWith("c2.amlogic") || name.startsWith("OMX.amlogic") -> "vendor.low-latency.enable"
        name.startsWith("c2.mtk") || name.startsWith("OMX.MTK") -> "vdec-lowlatency"
        else -> null
    }

    private fun release() {
        val was = codec ?: return
        codec = null
        runCatching { was.stop() }
        runCatching { was.release() }
    }

    private fun say() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSaid < 5000) return
        if (shown > 0 || skipped > 0) {
            Log.i(TAG, "live: shown $shown, skipped $skipped, decode ${if (shown > 0) decodeMs / shown else 0} ms on average ($name, $lowLatency)")
        }
        stats = Stats(shown, skipped, if (shown > 0) decodeMs.toDouble() / shown else 0.0, name, lowLatency)
        shown = 0
        skipped = 0
        decodeMs = 0
        lastSaid = now
    }

    /** The last five seconds, for the debug probe. */
    data class Stats(val shown: Int, val skipped: Int, val decodeMs: Double, val decoder: String?, val lowLatency: String)

    @Volatile var stats: Stats? = null
        private set

    // Last, so everything above is set before the thread starts.
    private val worker = thread(name = "live-video", isDaemon = true) { run() }

    companion object {
        private const val TAG = "OpenGarden"

        /** Pictures that may wait to be decoded before the rest are skipped. */
        private const val BACKLOG = 3

        /** A decoder that keeps failing is given up on after this many new starts. */
        private const val MAX_FAILURES = 5

        private const val KEY_ASK_MS = 500L

        /** Decoders that failed twice in this run of the app: not tried again until it restarts. */
        private val broken = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    }
}

/**
 * The sound of a session, played as it comes: PCM straight to an AudioTrack, Opus and AAC
 * through Android's decoders first. The track holds about 100 ms; what doesn't fit is let go
 * rather than played late.
 */
class SoundPlayer {
    private sealed interface Item
    private class Setup(val codec: Codec, val rate: Int, val channels: Int) : Item
    private class Packet(val flags: Int, val pts: Long, val bytes: ByteArray) : Item

    private val items = LinkedBlockingDeque<Item>()
    @Volatile private var running = true

    /** Silent here (the Sound button), without stopping the session. */
    @Volatile var muted = false
        set(value) {
            field = value
            runCatching { track?.setVolume(if (value) 0f else 1f) }
        }

    @Volatile private var track: AudioTrack? = null
    private var decoder: MediaCodec? = null
    private var setup: Setup? = null
    private var header: ByteArray? = null
    private val info = MediaCodec.BufferInfo()

    fun format(codec: Codec, rate: Int, channels: Int) = items.offer(Setup(codec, rate, channels))

    fun frame(flags: Int, pts: Long, payload: ByteArray) {
        // Far behind: the newest sound is what matters.
        if (items.size > 50) items.clear()
        items.offer(Packet(flags, pts, payload))
    }

    fun stop() {
        running = false
        worker.interrupt()
    }

    private fun run() {
        try {
            while (running) {
                when (val item = items.poll(100, TimeUnit.MILLISECONDS)) {
                    is Setup -> {
                        setup = item
                        close()
                        header = null
                    }
                    is Packet -> packet(item)
                    null -> {}
                }
            }
        } catch (e: InterruptedException) {
            // stopped
        } catch (t: Throwable) {
            Log.w(TAG, "live: sound stopped: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            close()
        }
    }

    private fun packet(packet: Packet) {
        val setup = setup ?: Setup(Codec.PCM, 48_000, 2)
        if (packet.flags and Tracks.CONFIG != 0) {
            header = packet.bytes
            closeDecoder()
            return
        }
        val track = track ?: open(setup) ?: return
        if (setup.codec == Codec.PCM) {
            track.write(packet.bytes, 0, packet.bytes.size, AudioTrack.WRITE_NON_BLOCKING)
            return
        }
        val decoder = decoder ?: openDecoder(setup) ?: return
        val index = decoder.dequeueInputBuffer(5_000)
        if (index >= 0) {
            val buffer = decoder.getInputBuffer(index) ?: return
            buffer.clear()
            if (packet.bytes.size <= buffer.capacity()) {
                buffer.put(packet.bytes)
                decoder.queueInputBuffer(index, 0, packet.bytes.size, packet.pts, 0)
            } else {
                decoder.queueInputBuffer(index, 0, 0, packet.pts, 0)
            }
        }
        while (true) {
            val out = decoder.dequeueOutputBuffer(info, 0)
            if (out < 0) break
            val buffer = decoder.getOutputBuffer(out)
            if (buffer != null && info.size > 0) {
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                track.write(buffer, info.size, AudioTrack.WRITE_NON_BLOCKING)
            }
            decoder.releaseOutputBuffer(out, false)
        }
    }

    private fun open(setup: Setup): AudioTrack? = runCatching {
        val mask = if (setup.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(setup.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val made = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(setup.rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(maxOf(min, setup.rate * setup.channels * 2 / 10))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        made.setVolume(if (muted) 0f else 1f)
        made.play()
        track = made
        made
    }.onFailure { Log.w(TAG, "live: no sound: ${it.javaClass.simpleName}") }.getOrNull()

    private fun openDecoder(setup: Setup): MediaCodec? = runCatching {
        val mime = Codecs.mime(setup.codec) ?: return null
        val format = MediaFormat.createAudioFormat(mime, setup.rate, setup.channels)
        when (setup.codec) {
            Codec.OPUS -> {
                val head = header ?: opusHead(setup.channels, setup.rate)
                val preSkip = if (head.size >= 12) (head[10].toInt() and 0xff) or ((head[11].toInt() and 0xff) shl 8) else 0
                format.setByteBuffer("csd-0", ByteBuffer.wrap(head))
                format.setByteBuffer("csd-1", nanos(preSkip * 1_000_000_000L / 48_000))
                format.setByteBuffer("csd-2", nanos(80_000_000L))
            }
            Codec.AAC -> format.setByteBuffer("csd-0", ByteBuffer.wrap(header ?: aacConfig(setup.rate, setup.channels)))
            else -> {}
        }
        val made = MediaCodec.createDecoderByType(mime)
        made.configure(format, null, null, 0)
        made.start()
        decoder = made
        made
    }.onFailure { Log.w(TAG, "live: no ${setup.codec} decoder: ${it.javaClass.simpleName}") }.getOrNull()

    private fun nanos(value: Long): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).apply { flip() }

    /** An Opus header for a source that sent none (RFC 7845, 5.1). */
    private fun opusHead(channels: Int, rate: Int): ByteArray = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        .put("OpusHead".toByteArray()).put(1).put(channels.toByte()).putShort(0).putInt(rate).putShort(0).put(0).array()

    /** AAC-LC's AudioSpecificConfig for a source that sent none. */
    private fun aacConfig(rate: Int, channels: Int): ByteArray {
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val index = rates.indexOf(rate).takeIf { it >= 0 } ?: 3
        val bits = (2 shl 11) or (index shl 7) or (channels shl 3)
        return byteArrayOf((bits shr 8).toByte(), bits.toByte())
    }

    private fun closeDecoder() {
        val was = decoder ?: return
        decoder = null
        runCatching { was.stop() }
        runCatching { was.release() }
    }

    // Last, so everything above is set before the thread starts.
    private val worker = thread(name = "live-sound", isDaemon = true) { run() }

    private fun close() {
        closeDecoder()
        val was = track ?: return
        track = null
        runCatching { was.stop() }
        runCatching { was.release() }
    }

    companion object {
        private const val TAG = "OpenGarden"
    }
}
