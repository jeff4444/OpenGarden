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

package dev.opengarden.core.live

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.Closeable
import java.util.concurrent.CompletableFuture

/*
 * Live sessions: one device's screen, one app's sound and picture, or a camera, shown and heard
 * on another device as it happens. The design is the Claude Doc "OpenGarden screens and casting:
 * design"; the wire is in docs/PROTOCOL.md, "Live sessions (channel 17)".
 *
 * A session is asked for and granted over the garden link, on channel 17 ([LiveService]). The
 * picture and sound then go over a TCP connection of the session's own, encrypted under a key
 * made for that session alone ([LiveChannel]), so video never waits behind a file on the link.
 * Which process sends or shows it is the platform's: [LiveHost].
 *
 * Words people see (Offer.needs, LiveError.words, Ended.why) are written as the device pages
 * write theirs: plain, and naming the device ("Screen Recording is off on Jeff's MacBook Pro").
 */

/** What a session streams. */
@Serializable
enum class Kind {
    /** A phone's screen, mirrored, or a separate screen made for it ("Apps on the Mac"). */
    @SerialName("screen") SCREEN,

    /** One app's sound, and its picture if asked, moved to the watcher: "Play on the Mac". */
    @SerialName("app") APP,

    /** A Mac's or PC's screen, or one window of it. */
    @SerialName("computer") COMPUTER,

    /** A camera (the Camera feature's). */
    @SerialName("camera") CAMERA,
}

@Serializable
enum class Codec {
    @SerialName("h264") H264,
    @SerialName("h265") H265,
    @SerialName("av1") AV1,
    @SerialName("opus") OPUS,
    @SerialName("aac") AAC,

    /** 16-bit little-endian PCM, 48 kHz, stereo, interleaved. */
    @SerialName("pcm") PCM,
}

/** A picture's size and rate. */
@Serializable
data class Format(val width: Int, val height: Int, val fps: Int)

/** A screen a device can send: a phone's own ("main"), a Mac's or PC's displays. */
@Serializable
data class Display(val id: String, val name: String, val width: Int, val height: Int)

@Serializable
enum class Facing { @SerialName("front") FRONT, @SerialName("back") BACK, @SerialName("external") EXTERNAL }

/** A camera a device can send (the Camera feature fills these in). */
@Serializable
data class Camera(
    val id: String,
    val name: String,
    val facing: Facing,
    /** "wide", "ultrawide", "tele", or null. */
    val lens: String? = null,
    val formats: List<Format> = emptyList(),
)

/**
 * What a device can send and show now. Sent on every link and again whenever it changes (the
 * Screen switch, a permission given, the phone's helper set up).
 */
@Serializable
data class Offer(
    val version: Int = VERSION,
    /** What it can send now. Empty while its Screen switch is off. */
    val sends: Set<Kind> = emptySet(),
    /** What it can show or play as a watcher. */
    val shows: Set<Kind> = emptySet(),
    val displays: List<Display> = emptyList(),
    val cameras: List<Camera> = emptyList(),
    val encodes: Set<Codec> = emptySet(),
    val decodes: Set<Codec> = emptySet(),
    /** It can be used, not only watched: a phone through its helper, a Mac given Accessibility. */
    val control: Boolean = false,
    /** A separate screen may be made on it ("Apps on the Mac"): switched on, on the device itself. */
    val separate: Boolean = false,
    /** Kinds it could send but can't now, and why, in words. */
    val needs: Map<Kind, String> = emptyMap(),
) {
    companion object {
        /** This contract. A device that hears a higher version uses what it knows of it. */
        const val VERSION = 1
    }
}

/** The picture a watcher wants. */
@Serializable
data class VideoWant(
    /** The longest side, in pixels: the source keeps the aspect ratio. */
    val maxSide: Int = 1920,
    val fps: Int = 60,
    /** In order of preference; the source picks the first it can encode and the watcher decode. */
    val codecs: List<Codec> = listOf(Codec.H265, Codec.H264),
    /** Exactly this size, cropped to fill, never letterboxed (a webcam's chosen format). */
    val exact: Format? = null,
    /** At most this many bits a second; null for the source's own choice. */
    val bitrate: Int? = null,
)

/** The sound a watcher wants. */
@Serializable
data class AudioWant(
    val codecs: List<Codec> = listOf(Codec.OPUS, Codec.PCM),
    /** The source goes quiet while the watcher plays it (a phone's app, a phone's screen). */
    val divert: Boolean = true,
)

/** What a watcher asks a device to send. */
@Serializable
data class Request(
    val kind: Kind,
    /**
     * SCREEN: a [Display] id, or [NEW_DISPLAY] for a separate screen. COMPUTER: a display, or
     * null for what the person picks at the computer.
     */
    val display: String? = null,
    /** APP: the app (an Android package); null for the one playing now. SCREEN on a new display: an app to start there. */
    val app: String? = null,
    /** CAMERA: which. */
    val camera: String? = null,
    /** The picture; null for sound only. */
    val video: VideoWant? = VideoWant(),
    /** The sound; null for none. */
    val audio: AudioWant? = AudioWant(),
    /** The watcher will send input. */
    val control: Boolean = false,
) {
    companion object {
        const val NEW_DISPLAY = "new"
        const val MAIN_DISPLAY = "main"
    }
}

/** The source's answer: where the watcher connects for the picture and sound. */
@Serializable
data class Grant(
    val session: String,
    /** The source's addresses on the network its garden link to the watcher runs on. */
    val hosts: List<String>,
    val port: Int,
    /** The session's key, 32 bytes, base64url without padding: this session and this watcher alone. */
    val key: String,
    val video: Codec? = null,
    val audio: Codec? = null,
)

/** A session open on this device, either way. */
data class Session(
    val id: String,
    /** The other device. */
    val peer: String,
    val kind: Kind,
    /** This device sends it (true) or watches it (false). */
    val sending: Boolean,
    val request: Request,
    val since: Long,
)

/** Why a session couldn't start, or ended, in words for the person. */
class LiveError(val code: Code, val words: String, cause: Throwable? = null) : Exception(words, cause) {
    enum class Code {
        /** The device doesn't send that (its Screen switch is off, it has no helper, an older app). */
        NOT_OFFERED,

        /** It needs a permission there first ([Offer.needs] says which). */
        NEEDS_PERMISSION,

        /** The device is away. */
        AWAY,

        /** It is already sending as much as it can. */
        BUSY,
        FAILED,
    }
}

/** Hears live sessions change. Called on one thread, in order; don't block. */
interface LiveListener {
    fun offerChanged(device: String, offer: Offer?) {}

    fun sessionsChanged(sessions: List<Session>) {}

    fun ended(session: String, why: String?) {}

    /** [from] asked this device to open [url] ("Open on Mac"); the platform has opened it. */
    fun opened(from: String, url: String) {}
}

/**
 * Live sessions as the screens use them: what each device offers, starting and stopping, and this
 * device's own switches. [LiveService] is the real one; screens and snapshots may use a stand-in.
 */
interface Live {
    /** What [device] last said it can send and show; null if nothing was heard (an older app). */
    fun offer(device: String): Offer?

    /** This device's own offer, as it would send it now. */
    fun ownOffer(): Offer

    /**
     * Asks [device] to send what [request] says, and has this device's [LiveHost] watch it.
     * Completes with the session's id once the source has granted it; fails with [LiveError].
     */
    fun start(device: String, request: Request): CompletableFuture<String>

    /** Ends a session, either way: the other end hears it. */
    fun stop(session: String)

    val sessions: List<Session>

    fun listen(listener: LiveListener): Closeable

    /** Asks [device] to open [url] there; [at] is where a video was up to, in seconds. */
    fun open(device: String, url: String, at: Double? = null): CompletableFuture<Unit>

    /** This device's Screen switch: whether it sends anything at all. On at first. */
    var sharing: Boolean

    /** Whether other devices may make a separate screen here ("Apps on the Mac"). Off at first. */
    var separateAllowed: Boolean
}

/**
 * The platform's part: which process sends or shows a session, and how. The phone's app relays
 * its helper; a Mac hands both ends to OpenGarden Media; a PC to its native layer.
 *
 * Called on the live service's own threads, never on the link's: a call may take a moment (a
 * helper starting its encoder), but not long.
 */
interface LiveHost {
    /** What this device can send and show now, before its Screen switch is applied. Quick. */
    fun offer(): Offer

    /**
     * Starts sending what [request] asks for to [watcher]: listens on a port of its own for one
     * [LiveChannel] connection under [key] and session [session], and sends once it is in.
     * Returns the port and the codecs chosen. Throws [LiveError] to refuse.
     */
    fun send(session: String, key: ByteArray, request: Request, watcher: String): Sending

    /** Shows and plays [grant] from [source]: connects to it (on a Mac, OpenGarden Media does). */
    fun watch(session: String, grant: Grant, source: String, request: Request)

    /**
     * Ends a session this device sends or watches: the other end said stop, the link went, or
     * the person closed it. Must be quick, and safe to call twice.
     */
    fun end(session: String, why: String?)

    /** Opens [url] here, at [at] seconds where it is a video. */
    fun open(url: String, at: Double?, from: String) {}

    /** Hands the host the way to say its offer changed, or that a session ended at its end. */
    fun attach(service: LiveService) {}
}

/** What [LiveHost.send] started. */
data class Sending(val port: Int, val video: Codec?, val audio: Codec?)
