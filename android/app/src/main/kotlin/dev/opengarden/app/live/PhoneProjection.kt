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

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import dev.opengarden.app.GardenSurface
import dev.opengarden.app.pages.phoneName
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.Display
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveChannel
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Sending
import dev.opengarden.core.live.VideoWant
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Showing this phone without its helper: Android's own screen sharing (the design's "Without the
 * helper"). The phone asks every time, it stops when the phone locks, and the phone keeps its
 * sound. It starts here, from the phone ("Show this phone on Jeff's MacBook Pro"), never from the
 * Mac: once the person says yes, that Mac is asked to watch, and its request is the one
 * [PhoneLive.send] gives to [claim]. It is used as well as watched only where OpenGarden's
 * accessibility service is on ([PhoneControl]); the input of a session that may only be watched
 * is let go.
 */
class PhoneProjection(private val context: Context, private val live: PhoneLive) {

    internal class Allowed(val device: String, val code: Int, val data: Intent, val at: Long)

    @Volatile private var allowed: Allowed? = null
    private val casts = ConcurrentHashMap<String, Cast>()

    /** The person has said yes, and the Mac hasn't asked yet. */
    val waiting: Boolean get() = allowed?.let { SystemClock.elapsedRealtime() - it.at < WAIT_MS } == true

    /** Whether the screen is being shared with a watcher now. */
    val sharing: Boolean get() = casts.isNotEmpty()

    /** This phone's screen as the offer lists it. */
    fun display(): Display {
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return Display(Request.MAIN_DISPLAY, phoneName(context), bounds.width(), bounds.height())
    }

    /**
     * The person said yes for [device]: it is asked to watch this phone's screen, and to use it
     * where the accessibility service can, as with the helper (the person chose to show it there).
     */
    fun allowedFor(device: String, code: Int, data: Intent) {
        allowed = Allowed(device, code, data, SystemClock.elapsedRealtime())
        live.offerChanged()
        val request = Request(kind = Kind.SCREEN, display = Request.MAIN_DISPLAY, video = VideoWant(), audio = null, control = PhoneControl.ready)
        live.invite(device, request).whenComplete { _, error ->
            if (error != null) {
                allowed = null
                live.offerChanged()
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context, (error.cause ?: error).message ?: "Couldn’t show this phone on ${live.deviceName(device)}.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** The yes the person gave for this watcher's screen request, used up; null if there is none. */
    fun claim(watcher: String, request: Request): Claimed? {
        val yes = allowed ?: return null
        if (yes.device != watcher || request.kind != Kind.SCREEN || !waiting) return null
        allowed = null
        live.offerChanged()
        return Claimed(yes)
    }

    inner class Claimed internal constructor(private val yes: Allowed) {
        fun start(session: String, key: ByteArray, request: Request, watcher: String): Sending {
            val listener = try {
                LiveChannel.Listener(session, key)
            } catch (t: Throwable) {
                throw LiveError(LiveError.Code.FAILED, "${phoneName(context)} couldn’t make the connection.", t)
            }
            val codec = request.video?.codecs?.firstOrNull { it in Codecs.encodes && (it == Codec.H264 || it == Codec.H265) } ?: Codec.H264
            val cast = Cast(session, watcher, request, codec)
            casts[session] = cast
            // Android wants the notification's service in the foreground, as screen sharing,
            // before it hands over the screen.
            foreground = CountDownLatch(1)
            live.update()
            foreground.await(3, TimeUnit.SECONDS)
            val projection = try {
                context.getSystemService(MediaProjectionManager::class.java).getMediaProjection(yes.code, yes.data)
                    ?: throw IllegalStateException("no projection")
            } catch (t: Throwable) {
                casts.remove(session)
                live.update()
                runCatching { listener.close() }
                throw LiveError(LiveError.Code.NEEDS_PERMISSION, "${phoneName(context)} didn’t allow its screen to be shared. Try again from the phone.", t)
            }
            val port = try {
                listener.port
            } catch (t: Throwable) {
                casts.remove(session)
                projection.stop()
                live.update()
                throw LiveError(LiveError.Code.FAILED, "${phoneName(context)} couldn’t make the connection.", t)
            }
            cast.begin(projection) {
                try {
                    ChannelLine(listener.accept())
                } finally {
                    runCatching { listener.close() }
                }
            }
            return Sending(port, codec, null)
        }
    }

    @Volatile private var foreground = CountDownLatch(0)

    /** The notification's service is in the foreground (called by [LiveNotice]). */
    internal fun inForeground() = foreground.countDown()

    /** The screens shared now: session, watcher, and whether it may be used. */
    fun sessions(): List<Triple<String, String, Boolean>> = casts.map { Triple(it.key, it.value.watcher, it.value.request.control) }

    fun end(session: String, why: String?) {
        casts[session]?.stop(why, here = false)
    }

    /** One screen being shared: Android's picture of it, encoded, to one watcher. */
    private inner class Cast(val session: String, val watcher: String, val request: Request, val codec: Codec) {
        private val over = AtomicBoolean(false)
        @Volatile private var line: LiveLine? = null
        @Volatile private var encoder: MediaCodec? = null
        @Volatile private var display: VirtualDisplay? = null
        @Volatile private var projection: MediaProjection? = null
        @Volatile private var paused = false
        private var dropping = true
        private var lastKeyAsk = 0L

        /** The picture's size as the watcher was told it, for where its pointer is on the screen. */
        @Volatile private var picture: Pair<Int, Int>? = null

        /** Its input, where the person allowed it to be used (core granted control); else none is taken. */
        private val control: ControlSession? = if (request.control) PhoneControl.session(context) { picture } else null

        fun begin(projection: MediaProjection, accept: () -> LiveLine) {
            this.projection = projection
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = stop("Screen sharing stopped on ${phoneName(context)}.", here = true)
            }, Handler(Looper.getMainLooper()))
            thread(name = "live-cast", isDaemon = true) {
                try {
                    val joined = accept()
                    line = joined
                    if (over.get()) return@thread joined.close()
                    thread(name = "live-cast-in", isDaemon = true) { read(joined) }
                    encode(joined)
                } catch (t: Throwable) {
                    if (!over.get()) Log.i(TAG, "live: screen sharing ended: ${t.javaClass.simpleName}: ${t.message}")
                    stop(if (line == null) "${live.deviceName(watcher)} didn’t connect." else null, here = true)
                }
            }
        }

        private fun encode(to: LiveLine) {
            val mime = Codecs.mime(codec)!!
            val info = Codecs.encoder(mime) ?: throw IllegalStateException("no $mime encoder")
            val want = request.video ?: VideoWant()
            val screen = display()
            val (width, height) = size(screen.width, screen.height, want.maxSide, info, mime)
            val fps = want.fps.coerceIn(15, 60)
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, want.bitrate ?: (width * height * fps / 8).coerceIn(2_000_000, 12_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                // Key frames only when asked for (a new watcher, a loss): they are big.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                // A still screen still sends a picture now and then, so the watcher isn't left waiting.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            val made = MediaCodec.createByCodecName(info.name)
            made.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = made.createInputSurface()
            made.start()
            encoder = made
            picture = width to height
            to.sendJson(Tracks.CONTROL, LiveJson.message("format").put("width", width).put("height", height).put("rotation", 0)
                .put("mirrored", false).put("codec", LiveJson.name(codec)).put("fps", fps).toString())
            display = projection!!.createVirtualDisplay(
                "OpenGarden", width, height, context.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            )
            Log.i(TAG, "live: sharing the screen as $codec ${width}x$height on ${info.name}")
            // TODO(live-phone): turning the phone leaves the picture upright in a sideways frame;
            // scrcpy starts the encoder again at the new size, which would do here too.
            val out = MediaCodec.BufferInfo()
            val bytes = ArrayDeque<LongArray>()
            var perSecond = 0L
            while (!over.get()) {
                val index = made.dequeueOutputBuffer(out, 100_000)
                if (index < 0) continue
                val buffer = made.getOutputBuffer(index)
                val config = out.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val key = out.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (buffer != null && out.size > 0) {
                    val data = ByteArray(out.size)
                    buffer.position(out.offset)
                    buffer.get(data)
                    val now = SystemClock.elapsedRealtime()
                    val go = when {
                        config -> true
                        paused -> false
                        key -> true.also { dropping = false }
                        dropping -> false
                        // The same rule as the helper's relay: more than about 300 ms waiting, skip to a key frame.
                        to.queued > maxOf(perSecond * Relay.LATE_MS / 1000, Relay.MIN_LATE_BYTES) -> false.also {
                            dropping = true
                            keyFrame()
                        }
                        else -> true
                    }
                    if (go) {
                        to.send(Tracks.VIDEO, (if (config) Tracks.CONFIG else 0) or (if (key) Tracks.KEY else 0), out.presentationTimeUs, data)
                        if (!config) {
                            bytes.addLast(longArrayOf(now, data.size.toLong()))
                            perSecond += data.size
                            while (bytes.isNotEmpty() && now - bytes.first()[0] > 1000) perSecond -= bytes.removeFirst()[1]
                        }
                    }
                }
                made.releaseOutputBuffer(index, false)
            }
        }

        private fun keyFrame() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastKeyAsk < Relay.KEY_ASK_MS) return
            lastKeyAsk = now
            runCatching { encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        }

        private fun read(from: LiveLine) {
            try {
                while (!over.get()) {
                    val frame = from.receive()
                    if (frame.track == Tracks.INPUT) {
                        // Only a session that may be used has a [control]: the rest only watch.
                        control?.input(frame.payload)
                        continue
                    }
                    if (frame.track != Tracks.CONTROL) continue
                    val message = JSONObject(String(frame.payload, Charsets.UTF_8))
                    when (message.optString("t")) {
                        "keyframe" -> {
                            lastKeyAsk = 0
                            keyFrame()
                        }
                        "bitrate" -> runCatching {
                            encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, message.optLong("bps").coerceIn(250_000, 50_000_000).toInt()) })
                        }
                        "pause" -> {
                            paused = message.optBoolean("on", true)
                            if (!paused) keyFrame()
                        }
                        "stop" -> stop(null, here = true)
                    }
                }
            } catch (t: Throwable) {
                if (!over.get()) stop(null, here = true)
            }
        }

        fun stop(why: String?, here: Boolean) {
            if (!over.compareAndSet(false, true)) return
            Log.i(TAG, "live: screen sharing to ${live.deviceName(watcher)} stops: ${why ?: "ended"}")
            line?.let { to ->
                runCatching { to.sendJson(Tracks.CONTROL, LiveJson.message("ended").apply { if (why != null) put("why", why) }.toString()) }
                to.close()
            }
            runCatching { control?.close() }
            runCatching { display?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { projection?.stop() }
            casts.remove(session)
            if (here) live.tellEnded(session, why)
            live.update()
            // No longer shared: the screen leaves the offer, as it came into it.
            live.offerChanged()
        }
    }

    /** The screen's size, shrunk to [maxSide] on its long side and to what the encoder takes, kept even. */
    private fun size(width: Int, height: Int, maxSide: Int, info: MediaCodecInfo, mime: String): Pair<Int, Int> {
        val caps = info.getCapabilitiesForType(mime).videoCapabilities
        var scale = minOf(1f, maxSide.toFloat() / maxOf(width, height))
        repeat(8) {
            val w = ((width * scale).toInt() / 16) * 16
            val h = ((height * scale).toInt() / 16) * 16
            if (caps == null || caps.isSizeSupported(w, h)) return w to h
            scale *= 0.85f
        }
        return 1280 to 720
    }

    private companion object {
        const val TAG = "OpenGarden"

        /** How long a yes waits for the Mac to ask. */
        const val WAIT_MS = 60_000L
    }
}

/**
 * "Show this phone on Jeff's MacBook Pro": with the helper, the Mac is asked to watch at once;
 * without it, Android asks the person first, every time. Opened with a device (`device`), or with
 * none to choose one.
 */
class ShowPhoneActivity : ComponentActivity() {

    private var device: String? = null

    private val ask = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val to = device
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && to != null) {
            PhoneLive.of(this).projection.allowedFor(to, result.resultCode, data)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val live = PhoneLive.of(this)
        val given = intent.getStringExtra(DEVICE)
        if (given != null) {
            show(live, given)
            return
        }
        setContent {
            GardenSurface {
                Chooser(
                    title = "Show this phone on",
                    what = phoneName(this),
                    devices = { live.computers(Kind.SCREEN).ifEmpty { live.computers() } },
                    none = "No Mac or PC is nearby. Open OpenGarden on it, on the same Wi-Fi as this phone.",
                    onClose = ::finish,
                ) { record: DeviceRecord -> show(live, record.id) }
            }
        }
    }

    private fun show(live: PhoneLive, to: String) {
        device = to
        live.remember(to)
        val helper = live.offer()
        // The helper shows the screen with no question, and the Mac can use it too.
        if (Kind.SCREEN in helper.sends && !live.projection.waiting) {
            val request = Request(kind = Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)
            live.invite(to, request).whenComplete { _, error ->
                if (error != null) runOnUiThread { Toast.makeText(this, (error.cause ?: error).message, Toast.LENGTH_LONG).show() }
            }
            finish()
            return
        }
        val projections = getSystemService(MediaProjectionManager::class.java)
        // The whole screen, not one app: it is a mirror of the phone.
        val asking = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projections.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            projections.createScreenCaptureIntent()
        }
        ask.launch(asking)
    }

    companion object {
        const val DEVICE = "device"

        fun intent(context: Context, device: String? = null): Intent =
            Intent(context, ShowPhoneActivity::class.java).apply { if (device != null) putExtra(DEVICE, device) }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
