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
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.live.AudioWant
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveChannel
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * Debug builds only: tries the phone's live pieces with no Mac and no helper, from adb. Logs
 * under the tag LiveProbe.
 *
 *     # an H.264 or H.265 file (Annex-B), into the app's own folder:
 *     adb push test.h264 /data/local/tmp/live-test.h264
 *     adb shell "cat /data/local/tmp/live-test.h264 | run-as dev.opengarden.dev sh -c 'cat > files/live-test.h264'"
 *
 *     adb shell am start -n dev.opengarden.dev/dev.opengarden.app.live.LiveProbe --es what viewer
 *         the file as a computer's screen in the viewer, at 60 fps (--ei fps 30, --es codec h265,
 *         --ez tone true for a 440 Hz tone on the sound track, --es file <name in files/>)
 *     ... --es what relay [--ei kbps 3000]
 *         the same, but through a Relay from a stand-in helper, over a stand-in connection that
 *         carries at most that many kilobits a second: the relay should skip to key frames
 *     ... --ez real true      (with viewer or relay) over core's own LiveChannel on 127.0.0.1,
 *         encrypted, instead of the stand-in connection
 *     ... --es what codecs     the decoders and encoders, and which have a low-latency mode
 *     ... --es what offer      what this phone offers now
 *     ... --es what control --es json '{"t":"switch","display":"DISPLAY1"}'
 *         sends that control message on the session this phone is watching, as the viewer would
 *     ... --es what input --es json '{"t":"touch","a":"down","id":0,"x":0.5,"y":0.5}'
 *         one input message, as a watcher sends it, done through the accessibility service
 *         (PhoneControl) on a picture the size of the screen; fingers stay down between commands
 *     ... --es what show --es to "Jeff's MacBook Pro"
 *         "Show this phone on" that computer: Android's screen sharing without the helper
 *
 * (two dashes before es, ei and ez). The viewer's input comes back here and is counted by kind.
 */
class LiveProbe : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Once per adb command: not again if Android makes this screen anew (the viewer turning the phone).
        if (savedInstanceState != null) return finish()
        val live = PhoneLive.of(this)
        val what = intent.getStringExtra("what") ?: "viewer"
        val fps = intent.getIntExtra("fps", 60)
        val codec = intent.getStringExtra("codec") ?: "h264"
        val tone = intent.getBooleanExtra("tone", false)
        val file = File(filesDir, intent.getStringExtra("file") ?: "live-test.${if (codec == "h265") "h265" else "h264"}")
        when (what) {
            "codecs" -> codecs()
            "decode" -> if (file.exists()) decode(TestStream(file, codec, fps, false), intent.getIntExtra("seconds", 12)) else say("no ${file.name} in files/")
            "offer" -> say("offer: ${live.offer()}")
            "viewer", "relay" -> {
                if (!file.exists()) {
                    say("no ${file.name} in files/: see LiveProbe for how to put one there")
                } else {
                    val stream = TestStream(file, codec, fps, tone)
                    say("${file.name}: ${stream.frames.size} pictures, ${stream.frames.count { it.key }} key, ${stream.width}x${stream.height} by its setup")
                    val real = intent.getBooleanExtra("real", false)
                    // A session id as core makes them: 16 random bytes, base64url.
                    val session = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) })
                    val request = Request(kind = Kind.COMPUTER, audio = if (tone) AudioWant(divert = true) else null, control = true)
                    val connect: () -> LiveLine = when {
                        what == "relay" -> relay(stream, session, intent.getIntExtra("kbps", 0), real)
                        real -> channel(session) { line -> FileSource(stream, line).run() }
                        else -> ({ FileLine(stream) })
                    }
                    live.show(Watch(session, "probe", "Test picture", DeviceKind.MAC, request, Output.WINDOW, connect), this)
                }
            }
            // A real session with a garden device: this phone invites it to watch.
            //   ... --es what invite --es to "Jeff's MacBook Pro" [--es kind screen|app|newdisplay] [--ez picture true]
            //   ... --es what sessions      the sessions running, by kind and peer
            //   ... --es what stop          ends them all
            // This phone asks a computer for its screen, as the computer's page's "Show its screen" does.
            //   ... --es what watch --es from "Desktop"
            "watch" -> {
                val garden = (application as me.kavishdevar.librepods.LibrePodsApplication).garden
                val state = garden.member.state
                val name = intent.getStringExtra("from").orEmpty()
                val device = state.devices.firstOrNull { it.name.equals(name, ignoreCase = true) || it.id.startsWith(name) }
                if (device == null) {
                    say("no device called '$name'; linked: " + state.devices.filter { it.id in state.linked }.joinToString { it.name })
                } else {
                    val offer = garden.live.offer(device.id)
                    say("offer of ${device.name}: " + (offer?.let { "sends=${it.sends} encodes=${it.encodes} control=${it.control} displays=${it.displays.size} needs=${it.needs}" } ?: "null"))
                    // What happens to the sessions for the next 20 s, and why any ends.
                    val listening = garden.live.listen(object : dev.opengarden.core.live.LiveListener {
                        override fun sessionsChanged(sessions: List<dev.opengarden.core.live.Session>) = say("sessions now: " + sessions.joinToString { "${it.id.take(6)} ${it.kind} sending=${it.sending} ${it.output}" })
                        override fun ended(session: String, why: String?) = say("ended ${session.take(6)}: ${why ?: "(no words)"}")
                    })
                    android.os.Handler(mainLooper).postDelayed({ listening.close() }, 20_000)
                    // The computer's first display, as the page's button asks: no display means what someone picks at the computer.
                    val request = Request(Kind.COMPUTER, display = offer?.displays?.firstOrNull()?.id, video = dev.opengarden.core.live.VideoWant(), audio = AudioWant(divert = false), control = offer?.control == true)
                    val started = SystemClock.elapsedRealtime()
                    garden.live.start(device.id, request, Output.WINDOW).whenComplete { id, error ->
                        say(if (error == null) "watching ${device.name} (session ${id.take(6)}) in ${SystemClock.elapsedRealtime() - started} ms" else "refused: ${(error.cause ?: error).message}")
                    }
                }
            }
            "input" -> {
                val json = intent.getStringExtra("json") ?: "{}"
                if (!PhoneControl.ready) say("input: the accessibility service is off; it is dropped")
                val session = probeControl ?: PhoneControl.session(this) { null }.also { probeControl = it }
                session.input(json.toByteArray())
                say("input: ${json.length} bytes handed on")
            }
            "show" -> {
                val garden = (application as me.kavishdevar.librepods.LibrePodsApplication).garden
                val state = garden.member.state
                val name = intent.getStringExtra("to").orEmpty()
                val device = state.devices.firstOrNull { it.name.equals(name, ignoreCase = true) || it.id.startsWith(name) }
                if (device == null) say("no device called '$name'; linked: " + state.devices.filter { it.id in state.linked }.joinToString { it.name })
                else startActivity(ShowPhoneActivity.intent(this, device.id))
            }
            "control" -> {
                val garden = (application as me.kavishdevar.librepods.LibrePodsApplication).garden
                val message = kotlinx.serialization.json.Json.parseToJsonElement(intent.getStringExtra("json") ?: "{}") as kotlinx.serialization.json.JsonObject
                val watching = garden.live.sessions.filter { !it.sending }
                if (watching.isEmpty()) say("control: not watching anything")
                for (session in watching) {
                    garden.live.control(session.id, message)
                    say("control: sent ${message} on ${session.id.take(6)}")
                }
            }
            "invite", "sessions", "stop" -> {
                val garden = (application as me.kavishdevar.librepods.LibrePodsApplication).garden
                val state = garden.member.state
                when (what) {
                    "sessions" -> say("sessions: " + garden.live.sessions.joinToString { "${it.kind} ${if (it.sending) "to" else "from"} ${state.devices.firstOrNull { d -> d.id == it.peer }?.name} ${it.output}" })
                    "stop" -> garden.live.sessions.forEach { garden.live.stop(it.id) }.also { say("stopping ${garden.live.sessions.size}") }
                    else -> {
                        val name = intent.getStringExtra("to").orEmpty()
                        val device = state.devices.firstOrNull { it.name.equals(name, ignoreCase = true) || it.id.startsWith(name) }
                        if (device == null) {
                            say("no device called '$name'; linked: " + state.devices.filter { it.id in state.linked }.joinToString { it.name })
                        } else {
                            val request = when (intent.getStringExtra("kind") ?: "screen") {
                                "app" -> Request(Kind.APP, video = if (intent.getBooleanExtra("picture", false)) dev.opengarden.core.live.VideoWant() else null, audio = AudioWant(divert = true), control = intent.getBooleanExtra("picture", false))
                                "newdisplay" -> Request(Kind.SCREEN, display = Request.NEW_DISPLAY, control = true)
                                else -> Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)
                            }
                            val started = SystemClock.elapsedRealtime()
                            garden.live.invite(device.id, request).whenComplete { _, error ->
                                say(if (error == null) "invited ${device.name} in ${SystemClock.elapsedRealtime() - started} ms: ${request.kind}" else "invite refused: ${(error.cause ?: error).message}")
                            }
                        }
                    }
                }
            }
            else -> say("what: viewer, relay, codecs, offer, invite, show, input, sessions or stop")
        }
        finish()
    }

    private fun codecs() {
        for (info in android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos) {
            val types = info.supportedTypes.filter { it.startsWith("video/") }
            if (types.isEmpty()) continue
            for (type in types) {
                val low = runCatching {
                    info.getCapabilitiesForType(type).isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                }.getOrDefault(false)
                say("${if (info.isEncoder) "encoder" else "decoder"} ${info.name} $type hardware=${info.isHardwareAccelerated} alias=${info.isAlias} lowLatency=$low")
            }
        }
        say("decodes ${Codecs.decodes}, encodes ${Codecs.encodes}")
    }

    /**
     * The viewer's decoder, with nothing on screen: the file decoded into an off-screen surface for
     * [seconds], for timing the phone's hardware decoder where no window can show (a locked phone).
     * The decoder logs what it took and how long pictures took every five seconds.
     */
    private fun decode(stream: TestStream, seconds: Int) {
        val handler = android.os.Handler(android.os.HandlerThread("probe-frames").apply { start() }.looper)
        val reader = android.media.ImageReader.newInstance(stream.width, stream.height, android.graphics.ImageFormat.PRIVATE, 4,
            android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
        lateinit var player: Player
        val decoder = VideoDecoder(askKeyFrame = { player.keyFrame() })
        decoder.surface(reader.surface)
        player = Player(stream, { f -> if (f.track == Tracks.VIDEO) decoder.frame(f.flags, f.pts, f.payload) }) { json ->
            val m = JSONObject(json)
            if (m.optString("t") == "format") LiveJson.codec(m.optString("codec"))?.let { decoder.format(it, m.optInt("width"), m.optInt("height"), m.optInt("fps")) }
        }
        player.start()
        say("decoding ${stream.width}x${stream.height} at ${stream.fps} fps off screen for $seconds s")
        handler.postDelayed({
            player.stop()
            say("decode: ${decoder.stats}")
            decoder.stop()
            reader.close()
        }, seconds * 1000L)
    }

    /** The file through a Relay, from a stand-in helper, to the viewer over a stand-in connection (or core's). */
    private fun relay(stream: TestStream, session: String, kbps: Int, real: Boolean): () -> LiveLine {
        val helper = FakeHelper(stream)
        val relay = Relay(session, 1, Request(kind = Kind.SCREEN), "probe", "The test viewer", helper) { _, why, here -> say("relay stopped (${why ?: "no reason"}, here=$here)") }
        helper.relay = relay
        relay.started.complete(JSONObject().put("ok", true))
        helper.start()
        if (real) {
            val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val listener = LiveChannel.Listener(session, key)
            relay.begin { ChannelLine(listener.accept()).also { listener.close() } }
            return { ChannelLine(LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key)) }
        }
        val (relaySide, viewerSide) = PipeLine.pair(kbps)
        relay.begin { relaySide }
        return { viewerSide }
    }

    /**
     * Core's own connection on this phone: a listener whose one watcher is the viewer, and
     * [source] run on the source's end once it is in.
     */
    private fun channel(session: String, source: (LiveLine) -> Unit): () -> LiveLine {
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val listener = LiveChannel.Listener(session, key)
        thread(name = "probe-source", isDaemon = true) {
            try {
                val line = ChannelLine(listener.accept())
                listener.close()
                say("the viewer is in, over LiveChannel")
                source(line)
            } catch (t: Throwable) {
                say("source: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        return { ChannelLine(LiveChannel.connect(listOf("127.0.0.1"), listener.port, session, key)) }
    }

    companion object {
        const val TAG = "LiveProbe"

        /** The input probe's one session, so a finger put down by one command is still down for the next. */
        private var probeControl: ControlSession? = null

        fun say(line: String) {
            Log.i(TAG, line)
        }
    }
}

/** One access unit of a test file. */
class TestFrame(val bytes: ByteArray, val key: Boolean)

/**
 * An Annex-B file cut into pictures: the setup (VPS/SPS/PPS) once, then one access unit each.
 * Files made with `ffmpeg … -bf 0 -x264-params aud=1` (or without B-frames by any means) work.
 */
class TestStream(file: File, val codec: String, val fps: Int, val tone: Boolean) {
    val setup: ByteArray
    val frames: List<TestFrame>
    var width = 0
    var height = 0

    init {
        val data = file.readBytes()
        val nals = split(data)
        val hevc = codec == "h265"
        val setupOut = java.io.ByteArrayOutputStream()
        val out = mutableListOf<TestFrame>()
        var au = java.io.ByteArrayOutputStream()
        var auKey = false
        var auHasSlice = false
        val start = byteArrayOf(0, 0, 0, 1)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val type = if (hevc) (nal[0].toInt() shr 1) and 0x3f else nal[0].toInt() and 0x1f
            val isSetup = if (hevc) type in 32..34 else type == 7 || type == 8
            val isSlice = if (hevc) type in 0..31 else type == 1 || type == 5
            val isAud = if (hevc) type == 35 else type == 9
            if (isSetup) {
                if (out.isEmpty() && !auHasSlice) {
                    setupOut.write(start); setupOut.write(nal)
                    if (!hevc && type == 7) readSize(nal)
                }
                continue
            }
            if (isAud) continue
            if (isSlice) {
                val first = if (hevc) (nal[2].toInt() and 0x80) != 0 else (nal[1].toInt() and 0x80) != 0
                if (first && auHasSlice) {
                    out += TestFrame(au.toByteArray(), auKey)
                    au = java.io.ByteArrayOutputStream()
                    auKey = false
                    auHasSlice = false
                }
                auHasSlice = true
                if (if (hevc) type in 16..21 else type == 5) auKey = true
            }
            au.write(start); au.write(nal)
        }
        if (auHasSlice) out += TestFrame(au.toByteArray(), auKey)
        setup = setupOut.toByteArray()
        frames = out
        if (width == 0) { width = 1920; height = 1080 }
    }

    private fun split(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Pair<Int, Int>>() // (start code at, payload at)
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                starts += i to i + 3
                i += 3
            } else i++
        }
        return starts.mapIndexed { n, (_, at) ->
            var end = if (n + 1 < starts.size) starts[n + 1].first else data.size
            while (end > at && data[end - 1].toInt() == 0) end-- // the 4-byte start code's leading zero
            data.copyOfRange(at, end)
        }
    }

    /** Reads an H.264 SPS's picture size (for the format message), as far as the common profiles go. */
    private fun readSize(sps: ByteArray) = runCatching {
        val bits = Bits(unescape(sps), 1)
        val profile = bits.u(8); bits.u(16); bits.ue()
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            val chroma = bits.ue(); if (chroma == 3) bits.u(1)
            bits.ue(); bits.ue(); bits.u(1)
            if (bits.u(1) == 1) repeat(if (chroma != 3) 8 else 12) { if (bits.u(1) == 1) skipScaling(bits, if (it < 6) 16 else 64) }
        }
        bits.ue()
        val poc = bits.ue()
        if (poc == 0) bits.ue() else if (poc == 1) { bits.u(1); bits.se(); bits.se(); repeat(bits.ue()) { bits.se() } }
        bits.ue(); bits.u(1)
        val mbW = bits.ue() + 1
        val mbH = bits.ue() + 1
        val frameMbs = bits.u(1)
        if (frameMbs == 0) bits.u(1)
        bits.u(1)
        var cl = 0; var cr = 0; var ct = 0; var cb = 0
        if (bits.u(1) == 1) { cl = bits.ue(); cr = bits.ue(); ct = bits.ue(); cb = bits.ue() }
        width = mbW * 16 - 2 * (cl + cr)
        height = (2 - frameMbs) * mbH * 16 - 2 * (2 - frameMbs) * (ct + cb)
    }

    private fun skipScaling(bits: Bits, size: Int) {
        var last = 8; var next = 8
        repeat(size) { if (next != 0) next = (last + bits.se() + 256) % 256; last = if (next == 0) last else next }
    }

    private fun unescape(nal: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var zeros = 0
        for (b in nal) {
            if (zeros >= 2 && b.toInt() == 3) { zeros = 0; continue }
            out.write(b.toInt())
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class Bits(val data: ByteArray, startByte: Int) {
        var at = startByte * 8
        fun u(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or ((data[at / 8].toInt() shr (7 - at % 8)) and 1); at++ }; return v }
        fun ue(): Int { var z = 0; while (u(1) == 0) z++; return (1 shl z) - 1 + if (z > 0) u(z) else 0 }
        fun se(): Int { val k = ue(); return if (k % 2 == 1) (k + 1) / 2 else -(k / 2) }
    }

    fun formatJson(): String = LiveJson.message("format").put("width", width).put("height", height).put("rotation", 0)
        .put("mirrored", false).put("codec", codec).put("fps", fps).toString()
}

/**
 * Plays a [TestStream] as a source would: the format, the setup, then a picture every 1/fps
 * seconds round and round, jumping to the next key frame when asked for one; and a 440 Hz tone
 * as PCM if wanted. [emit] gets each frame.
 */
class Player(private val stream: TestStream, private val emit: (LiveChannel.Frame) -> Unit, private val json: (String) -> Unit) {
    private val over = AtomicBoolean(false)
    private val jump = AtomicBoolean(false)

    fun keyFrame() = jump.set(true)

    fun start() = thread(name = "probe-player", isDaemon = true) {
        json(stream.formatJson())
        if (stream.tone) json(LiveJson.message("audio").put("codec", "pcm").put("rate", 48_000).put("channels", 2).toString())
        emit(LiveChannel.Frame(Tracks.VIDEO, Tracks.CONFIG, 0, stream.setup))
        val begun = SystemClock.elapsedRealtimeNanos()
        val step = 1_000_000_000L / stream.fps
        var n = 0L
        var i = 0
        var phase = 0.0
        var nextSound = begun
        while (!over.get()) {
            if (jump.getAndSet(false)) {
                val next = (1..stream.frames.size).map { (i + it) % stream.frames.size }.firstOrNull { stream.frames[it].key }
                if (next != null) i = next
            }
            val frame = stream.frames[i]
            emit(LiveChannel.Frame(Tracks.VIDEO, if (frame.key) Tracks.KEY else 0, n * step / 1000, frame.bytes))
            i = (i + 1) % stream.frames.size
            n++
            val due = begun + n * step
            while (stream.tone && nextSound < due) {
                // 20 ms of a quiet 440 Hz tone, stereo, 16-bit.
                val pcm = java.nio.ByteBuffer.allocate(960 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                repeat(960) {
                    val v = (sin(phase) * 3000).toInt().toShort()
                    pcm.putShort(v).putShort(v)
                    phase += 2 * PI * 440 / 48_000
                }
                emit(LiveChannel.Frame(Tracks.AUDIO, 0, (nextSound - begun) / 1000, pcm.array()))
                nextSound += 20_000_000
            }
            val wait = due - SystemClock.elapsedRealtimeNanos()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
        }
    }

    fun stop() = over.set(true)
}

/** Counts input by kind and logs it every two seconds: what the viewer sent, without the source. */
class InputCount {
    private val counts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private var said = SystemClock.elapsedRealtime()

    fun add(json: String) {
        val m = JSONObject(json)
        val kind = m.optString("t") + (m.optString("a").takeIf { it.isNotEmpty() }?.let { ".$it" } ?: "") +
            (m.optString("b").takeIf { it.isNotEmpty() }?.let { "($it)" } ?: "") + (m.optString("code").takeIf { it.isNotEmpty() }?.let { "[$it]" } ?: "")
        counts.getOrPut(kind) { AtomicInteger() }.incrementAndGet()
        val now = SystemClock.elapsedRealtime()
        if (now - said > 2000) {
            said = now
            LiveProbe.say("input: " + counts.entries.joinToString { "${it.key}×${it.value}" })
            counts.clear()
        }
    }
}

/** A test source on core's own connection: plays the file, and hears what the viewer sends. */
class FileSource(private val stream: TestStream, private val line: LiveLine) {
    fun run() {
        val inputs = InputCount()
        val player = Player(stream, { f -> runCatching { line.send(f.track, f.flags, f.pts, f.payload) } }) { json -> runCatching { line.sendJson(Tracks.CONTROL, json) } }
        player.start()
        try {
            while (true) {
                val frame = line.receive()
                val json = String(frame.payload, Charsets.UTF_8)
                if (frame.track == Tracks.INPUT) inputs.add(json) else {
                    LiveProbe.say("control from the viewer: $json")
                    if (JSONObject(json).optString("t") == "keyframe") player.keyFrame()
                }
            }
        } catch (t: Throwable) {
            LiveProbe.say("the viewer's connection ended: ${t.javaClass.simpleName}")
        } finally {
            player.stop()
            line.close()
        }
    }
}

/** The viewer's end of a test source: a stand-in for LiveChannel.connect. */
class FileLine(stream: TestStream) : LiveLine {
    private val frames = LinkedBlockingDeque<LiveChannel.Frame>()
    private val closed = AtomicBoolean(false)
    private val inputs = InputCount()
    private val player = Player(stream, { if (frames.size < 600) frames.offer(it) }) { frames.offer(LiveChannel.Frame(Tracks.CONTROL, 0, 0, it.toByteArray())) }

    init {
        player.start()
    }

    override fun send(track: Int, flags: Int, pts: Long, payload: ByteArray, offset: Int, length: Int) {}

    override fun sendJson(track: Int, json: String) {
        if (closed.get()) throw IOException("closed")
        if (track == Tracks.INPUT) return inputs.add(json)
        val t = JSONObject(json).optString("t")
        LiveProbe.say("control from the viewer: $json")
        if (t == "keyframe") player.keyFrame()
    }

    override fun receive(): LiveChannel.Frame {
        while (true) {
            if (closed.get()) throw IOException("closed")
            frames.poll(200, TimeUnit.MILLISECONDS)?.let { return it }
        }
    }

    override val queued: Int get() = 0

    override fun close() {
        closed.set(true)
        player.stop()
    }
}

/**
 * Two ends of a stand-in connection, carrying at most [kbps] kilobits a second one way (0: as
 * fast as it goes), so a slow network can be tried: `queued` is what waits to go.
 */
class PipeLine private constructor(private val kbps: Int) : LiveLine {
    private lateinit var other: PipeLine
    private val inbox = LinkedBlockingDeque<LiveChannel.Frame>()
    private val outbox = LinkedBlockingDeque<LiveChannel.Frame>()
    private val waiting = AtomicLong()
    private val closed = AtomicBoolean(false)

    private fun carry() = thread(name = "probe-pipe", isDaemon = true) {
        while (!closed.get()) {
            val frame = outbox.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (kbps > 0) Thread.sleep(frame.payload.size * 8L / kbps)
            waiting.addAndGet(-frame.payload.size.toLong())
            other.inbox.offer(frame)
        }
    }

    override fun send(track: Int, flags: Int, pts: Long, payload: ByteArray, offset: Int, length: Int) {
        if (closed.get()) throw IOException("closed")
        waiting.addAndGet(length.toLong())
        outbox.offer(LiveChannel.Frame(track, flags, pts, payload.copyOfRange(offset, offset + length)))
    }

    override fun sendJson(track: Int, json: String) = send(track, 0, 0, json.toByteArray())

    override fun receive(): LiveChannel.Frame {
        while (true) {
            if (closed.get()) throw IOException("closed")
            inbox.poll(200, TimeUnit.MILLISECONDS)?.let { return it }
        }
    }

    override val queued: Int get() = waiting.get().toInt()

    override fun close() {
        closed.set(true)
        other.closed.set(true)
    }

    companion object {
        /** (the relay's end, slowed to [kbps]; the viewer's end). */
        fun pair(kbps: Int): Pair<PipeLine, PipeLine> {
            val a = PipeLine(kbps)
            val b = PipeLine(0)
            a.other = b
            b.other = a
            a.carry()
            b.carry()
            return a to b
        }
    }
}

/** Stands in for the helper: plays the file into the relay's slot 1 and counts the input it gets. */
class FakeHelper(private val stream: TestStream) : HelperPort {
    lateinit var relay: Relay
    private val inputs = InputCount()
    private val player = Player(stream, { frame ->
        val body = ByteArray(10 + frame.payload.size)
        System.arraycopy(frame.payload, 0, body, 10, frame.payload.size)
        relay.fromHelper(if (frame.track == Tracks.VIDEO) 5 else 6, frame.flags, frame.pts, body, 10)
    }) { json ->
        val m = JSONObject(json)
        relay.helperSaid(JSONObject(json).put("t", "live." + m.optString("t")).put("slot", 1))
    }

    fun start() = player.start()

    override fun send(message: JSONObject): Boolean {
        when (message.optString("t")) {
            "live.keyframe" -> player.keyFrame()
            "live.stop" -> player.stop()
        }
        LiveProbe.say("to the helper: $message")
        return true
    }

    override fun input(slot: Int, json: ByteArray, offset: Int, length: Int): Boolean {
        inputs.add(String(json, offset, length, Charsets.UTF_8))
        return true
    }
}
