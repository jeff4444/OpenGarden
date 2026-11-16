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

import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveChannel
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException

/**
 * One live session's connection as the phone's code uses it: the session's [LiveChannel], or a
 * stand-in (the debug build's test picture). Everything here that sends or shows a session talks
 * to this, so the viewer and the relay can be tried before there is a Mac at the other end.
 */
interface LiveLine : Closeable {
    @Throws(IOException::class)
    fun send(track: Int, flags: Int, pts: Long, payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset)

    @Throws(IOException::class)
    fun sendJson(track: Int, json: String)

    /** The next frame; throws when the connection ends. */
    @Throws(IOException::class)
    fun receive(): LiveChannel.Frame

    /** Bytes written but not yet sent, as far as can be told. */
    val queued: Int
}

/** The real thing. */
class ChannelLine(private val channel: LiveChannel) : LiveLine {
    override fun send(track: Int, flags: Int, pts: Long, payload: ByteArray, offset: Int, length: Int) =
        channel.send(track, flags, pts, payload, offset, length)

    override fun sendJson(track: Int, json: String) = channel.sendJson(track, json)

    override fun receive(): LiveChannel.Frame = channel.receive()

    // Before core-live lands this is a stub that throws: nothing queued is the safe answer.
    override val queued: Int get() = try { channel.queued } catch (t: Throwable) { 0 }

    override fun close() {
        runCatching { channel.close() }
    }
}

/** The tracks and flags, by shorter names. */
internal object Tracks {
    const val CONTROL = 0
    const val VIDEO = 1
    const val AUDIO = 2
    const val INPUT = 3
    const val KEY = 1
    const val CONFIG = 2
}

/** The contract's types as the helper and the session's control messages write them. */
internal object LiveJson {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** A message on the control or input track: its name in `t` (see requests.md, 2). */
    fun message(name: String): JSONObject = JSONObject().put("t", name)

    fun name(kind: Kind): String = when (kind) {
        Kind.SCREEN -> "screen"
        Kind.APP -> "app"
        Kind.COMPUTER -> "computer"
        Kind.CAMERA -> "camera"
    }

    fun codec(name: String?): Codec? = when (name?.lowercase()) {
        "h264" -> Codec.H264
        "h265", "hevc" -> Codec.H265
        "av1" -> Codec.AV1
        "opus" -> Codec.OPUS
        "aac" -> Codec.AAC
        "pcm" -> Codec.PCM
        else -> null
    }

    fun name(codec: Codec): String = when (codec) {
        Codec.H264 -> "h264"
        Codec.H265 -> "h265"
        Codec.AV1 -> "av1"
        Codec.OPUS -> "opus"
        Codec.AAC -> "aac"
        Codec.PCM -> "pcm"
    }

    fun request(request: Request): String = json.encodeToString(Request.serializer(), request)

    fun request(text: String): Request = json.decodeFromString(Request.serializer(), text)

    fun output(name: String?): Output = when (name) {
        "none" -> Output.NONE
        "preview" -> Output.PREVIEW
        "webcam" -> Output.WEBCAM
        else -> Output.WINDOW
    }

    fun name(output: Output): String = output.name.lowercase()
}
