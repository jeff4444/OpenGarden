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

import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.VideoWant
import dev.opengarden.core.pages.Destination
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What a camera session was asked for, kept so that a `switch` changes only what it names. The
 * same choices the helper's camera session makes, so a watcher sees the same picture either way.
 */
internal data class Ask(
    /** The camera, as listed (CameraInfo's id: "0", or "0:3" for a lens reached by zoom). */
    val camera: String,
    /** The longest side, in pixels. */
    val maxSide: Int,
    val fps: Int,
    /** An exact picture's size (a webcam's), or 0 by 0 for the camera's own nearest size. */
    val exactWidth: Int = 0,
    val exactHeight: Int = 0,
) {
    val exact: Boolean get() = exactWidth > 0 && exactHeight > 0

    /** The size asked of CameraCapture.plan: exactly, or a 16:9 box the camera's own size fits in. */
    val planWidth: Int get() = if (exact) exactWidth else maxSide
    val planHeight: Int get() = if (exact) exactHeight else maxSide * 9 / 16
}

/** The camera feature's choices without the helper, kept apart from Android so they can be tried on their own. */
internal object CameraChoices {

    fun ask(camera: String, want: VideoWant): Ask {
        val exact = want.exact
        val fps = (exact?.fps?.takeIf { it > 0 } ?: want.fps).coerceIn(1, 120)
        return Ask(camera, want.maxSide.coerceIn(160, 4096), fps, exact?.width ?: 0, exact?.height ?: 0)
    }

    /** [ask] changed by a watcher's `switch {camera?, exact?, maxSide?, fps?}`; what it leaves out stays. */
    fun switched(ask: Ask, message: JsonObject): Ask {
        var next = ask
        string(message["camera"])?.takeIf { it.isNotBlank() }?.let { next = next.copy(camera = it) }
        int(message["maxSide"])?.let { next = next.copy(maxSide = it.coerceIn(160, 4096)) }
        int(message["fps"])?.let { next = next.copy(fps = it.coerceIn(1, 120)) }
        if ("exact" in message) {
            // null (or anything not a size) goes back to the camera's own picture.
            val exact = message["exact"] as? JsonObject
            val width = int(exact?.get("width")) ?: 0
            val height = int(exact?.get("height")) ?: 0
            next = if (width > 0 && height > 0) {
                next.copy(exactWidth = width, exactHeight = height, fps = int(exact?.get("fps"))?.takeIf { it > 0 }?.coerceIn(1, 120) ?: next.fps)
            } else {
                next.copy(exactWidth = 0, exactHeight = 0)
            }
        }
        return next
    }

    /** H.265 when the watcher puts it before H.264 and this phone encodes it; H.264 otherwise. */
    fun codec(wanted: List<Codec>, encodes: Set<Codec>): Codec {
        val h265 = wanted.indexOf(Codec.H265)
        val h264 = wanted.indexOf(Codec.H264)
        return if (h265 >= 0 && Codec.H265 in encodes && (h264 < 0 || h265 < h264)) Codec.H265 else Codec.H264
    }

    /**
     * The bitrate for a picture this size, as the helper's encoder chooses it (12 Mbit/s for H.264
     * at 1080p, 8 for H.265, scaled by area), under what the watcher asked for at the start
     * ([wanted]) and since (`bitrate`, [cap]). Never under 250 kbit/s.
     */
    fun bitrate(codec: Codec, width: Int, height: Int, wanted: Int?, cap: Int?): Int {
        val base = when (codec) {
            Codec.H264 -> 12_000_000.0
            Codec.AV1 -> 6_000_000.0
            else -> 8_000_000.0
        }
        val scale = (width.toDouble() * height / (1920.0 * 1080.0)).coerceIn(0.3, 1.6)
        var bps = (base * scale).toInt()
        if (wanted != null && wanted > 0) bps = min(bps, wanted)
        if (cap != null && cap > 0) bps = min(bps, cap)
        return max(250_000, bps)
    }

    /** The camera a request that names none gets: the first back camera, else the first. [cameras] are (id, facing). */
    fun firstCamera(cameras: List<Pair<String, String>>): String? =
        (cameras.firstOrNull { it.second == "back" } ?: cameras.firstOrNull())?.first

    /**
     * A photo's size, from the camera's JPEG sizes: of those the shape of its largest (the
     * sensor's own), the largest when [full], else the largest whose long side is within [longSide]
     * (at least 1920), so it matches the picture the watcher sees.
     */
    fun stillSize(sizes: List<Pair<Int, Int>>, full: Boolean, longSide: Int): Pair<Int, Int>? {
        val largest = sizes.maxByOrNull { it.first.toLong() * it.second } ?: return null
        if (full) return largest
        val shape = aspect(largest)
        val same = sizes.filter { abs(aspect(it) - shape) < 0.03 }
        val limit = max(1920, longSide)
        return same.filter { max(it.first, it.second) <= limit }.maxByOrNull { it.first.toLong() * it.second }
            ?: same.minByOrNull { it.first.toLong() * it.second }
            ?: largest
    }

    /** A small size for the frames that let the camera settle before a photo: about 640 wide, the photo's shape if it can. */
    fun settleSize(sizes: List<Pair<Int, Int>>, photo: Pair<Int, Int>): Pair<Int, Int>? {
        if (sizes.isEmpty()) return null
        val shape = aspect(photo)
        val fit = sizes.filter { max(it.first, it.second) in 320..1280 }.ifEmpty { sizes }
        return fit.minWithOrNull(compareBy({ if (abs(aspect(it) - shape) < 0.03) 0 else 1 }, { abs(max(it.first, it.second) - 640) }))
    }

    private fun aspect(size: Pair<Int, Int>): Double = ln(max(size.first, size.second).toDouble() / min(size.first, size.second).coerceAtLeast(1))

    /** Where a photo goes on the watcher: `to: gallery` its photos, else its Downloads. */
    fun destination(to: String?): Destination = if (to.equals("gallery", ignoreCase = true)) Destination.GALLERY else Destination.DOWNLOADS

    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd 'at' HH.mm.ss")

    /** "Photo 2026-11-16 at 14.05.33.jpg", and " 2" on for a second one in the same second. */
    fun photoName(at: LocalDateTime, n: Int = 1): String = "Photo ${stamp.format(at)}${if (n > 1) " $n" else ""}.jpg"

    /** `camera.state {zoom, torch}`, the zoom to two places as the helper says it. */
    fun state(zoom: Float, torch: Boolean): JsonObject = buildJsonObject {
        put("t", "camera.state")
        put("zoom", (zoom * 100).roundToInt() / 100.0)
        put("torch", torch)
    }

    /** `camera.taken {id, transfer}` or `{id, error}`. */
    fun taken(id: JsonElement?, transfer: String?, error: String?): JsonObject = buildJsonObject {
        put("t", "camera.taken")
        put("id", id ?: JsonNull)
        if (transfer != null) put("transfer", transfer)
        if (error != null) put("error", error)
    }

    // ---- Words

    fun background(phone: String) =
        "Open OpenGarden on $phone to start its camera. Without its helper, Android lets it use the camera only while it’s open."

    fun noPermission(phone: String) =
        "OpenGarden on $phone isn’t allowed to use the camera. Turn on Camera under Shared with your garden there to allow it."

    fun busy(phone: String, watcher: String) = "$phone is already showing its camera on $watcher."

    // ---- Reading a control message's fields

    fun string(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    fun int(value: JsonElement?): Int? = (value as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }

    fun float(value: JsonElement?): Float? = (value as? JsonPrimitive)?.doubleOrNull?.toFloat()

    fun bool(value: JsonElement?): Boolean? = (value as? JsonPrimitive)?.booleanOrNull
}
