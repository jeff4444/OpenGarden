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

package dev.opengarden.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Facing
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Session
import dev.opengarden.core.live.VideoWant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The Camera feature on the screens: another device's camera as a live view on its page (the
 * Camera tab), a photo taken with it, the menu bar's card while it feeds this computer's camera,
 * and this device's own Camera switch. The drawings are Mac-Phone-Camera, Mac-Menu-Camera and
 * Phone-Camera-In-Use; the wire is docs/PROTOCOL.md, "Live sessions (channel 17)", whose
 * `camera.` control messages go through [Live.control] and [LiveListener.control].
 */

/** What the Camera feature asks a device to send. */
object CameraAsk {
    /**
     * A live view inside OpenGarden's own window: [Output.PREVIEW], so only small pictures reach
     * the screens and the full one never does. No sound.
     */
    fun preview(camera: String?): Request = Request(Kind.CAMERA, camera = camera, video = VideoWant(maxSide = 1280, fps = 30), audio = null)

    /** Where a camera's live view goes here. */
    val output: Output = Output.PREVIEW
}

/** Where another device's camera stands, as its Camera tab shows it. */
sealed interface CameraOffer {
    /** It sends its camera now: these are its cameras. */
    data class Ready(val cameras: List<Camera>) : CameraOffer

    /** It has a camera, but needs something done there first, said in its own words. */
    data class Needs(val words: String) : CameraOffer

    /** It has a camera, and its Camera switch is off. */
    data object Off : CameraOffer
}

/** One chip over the live view or on the menu bar's card: a zoom on the camera in use, or another camera. */
data class LensChip(val label: String, val camera: String, val zoom: Float? = null)

/** What the Camera feature works out from what the devices offer. */
object CameraChoices {
    /**
     * Whether [device]'s page has a Camera tab, and what it shows: none unless this device shows a
     * camera and [device] has one, sent now, waiting for a permission, or switched off there.
     */
    fun tab(live: Live, device: String): CameraOffer? {
        if (Kind.CAMERA !in live.ownOffer().shows) return null
        val offer = live.offer(device) ?: return null
        val needs = offer.needs[Kind.CAMERA]
        return when {
            Kind.CAMERA in offer.sends -> CameraOffer.Ready(offer.cameras)
            needs != null -> CameraOffer.Needs(needs)
            offer.cameras.isNotEmpty() -> CameraOffer.Off
            else -> null
        }
    }

    /** The camera a live view starts with: the one last used there, else its main back camera. */
    fun first(cameras: List<Camera>, last: String?): Camera? =
        cameras.firstOrNull { it.id == last } ?: main(cameras, Facing.BACK) ?: cameras.firstOrNull()

    /** The camera that stands for one way a device faces: its wide lens, the one all its zoom goes through. */
    fun main(cameras: List<Camera>, facing: Facing): Camera? {
        val group = cameras.filter { it.facing == facing }
        return group.firstOrNull { it.lens == "wide" } ?: group.firstOrNull { it.lens == null } ?: group.firstOrNull()
    }

    /**
     * The zoom stops a camera's chips offer, as the drawing has them: its widest (under 1×), 1×,
     * and 2×, each only where its zoom reaches. None for a camera that doesn't zoom.
     */
    fun stops(camera: Camera): List<Float> {
        val range = camera.zoom ?: return emptyList()
        val low = range.getOrNull(0) ?: return emptyList()
        val high = range.getOrNull(1) ?: low
        if (high - low < 0.05f) return emptyList()
        val stops = mutableListOf<Float>()
        if (low < 0.95f) stops += (low * 10).roundToInt() / 10f
        if (1f in low..high) stops += 1f
        if (high >= 2f) stops += 2f
        return stops.takeIf { it.size > 1 } ?: emptyList()
    }

    /**
     * The chips over the live view: the zoom stops of [current], then one for each other way the
     * device faces ("Front"), which switches to that side's main camera. The other lenses on the
     * same side are reached by zoom, as in the phone's own camera.
     */
    fun chips(cameras: List<Camera>, current: Camera?): List<LensChip> {
        val chips = mutableListOf<LensChip>()
        if (current != null) for (stop in stops(current)) chips += LensChip(CameraWords.zoom(stop), current.id, stop)
        for (facing in listOf(Facing.BACK, Facing.FRONT)) {
            if (facing == current?.facing) continue
            main(cameras, facing)?.let { chips += LensChip(CameraWords.facing(facing), it.id) }
        }
        for (external in cameras.filter { it.facing == Facing.EXTERNAL && it.id != current?.id }) chips += LensChip(external.name, external.id)
        return chips
    }

    /** The menu bar card's chips: each camera, by its lens ("Ultra wide", "Wide", "Front"). */
    fun lenses(cameras: List<Camera>): List<LensChip> {
        val order = listOf("ultrawide", "wide", null, "tele")
        val back = cameras.filter { it.facing == Facing.BACK }.sortedBy { order.indexOf(it.lens).let { i -> if (i < 0) order.size else i } }
        val front = cameras.filter { it.facing == Facing.FRONT }
        val chips = mutableListOf<LensChip>()
        for (camera in back) chips += LensChip(if (back.size == 1) "Back" else CameraWords.lens(camera), camera.id)
        for (camera in front) chips += LensChip(if (front.size == 1) "Front" else "Front " + CameraWords.lens(camera).lowercase(), camera.id)
        for (camera in cameras.filter { it.facing == Facing.EXTERNAL }) chips += LensChip(camera.name, camera.id)
        return chips
    }

    /** Whether [chip] is the one in use, for a session on [camera] at [zoom]. */
    fun chosen(chip: LensChip, camera: String?, zoom: Float?): Boolean = when {
        chip.camera != camera -> false
        chip.zoom == null -> true
        else -> abs(chip.zoom - (zoom ?: 1f)) < 0.05f
    }

    /**
     * The picture's size and rate: as the source said ([heard]), as asked exactly, or worked out
     * from what [camera] streams and what was asked (the source keeps the aspect ratio and
     * shrinks to [VideoWant.maxSide]). Null where none of these says.
     */
    fun format(camera: Camera?, want: VideoWant?, heard: Format?): Format? {
        heard?.let { return it }
        want?.exact?.let { return it }
        if (want == null) return null
        val formats = camera?.formats.orEmpty()
        if (formats.isEmpty()) return null
        val best = formats.filter { it.fps >= want.fps }.maxByOrNull { it.width.toLong() * it.height } ?: formats.maxBy { it.width.toLong() * it.height }
        val scale = minOf(1.0, want.maxSide.toDouble() / maxOf(best.width, best.height))
        fun even(side: Int) = ((side * scale).roundToInt() / 2) * 2
        return Format(even(best.width), even(best.height), minOf(want.fps, best.fps))
    }
}

/** The Camera feature's words, written as the device pages write theirs: plain, naming the device. */
object CameraWords {
    fun zoom(ratio: Float): String = (if (ratio == ratio.toInt().toFloat()) ratio.toInt().toString() else ratio.toString()) + "×"

    fun facing(facing: Facing): String = when (facing) {
        Facing.BACK -> "Back"
        Facing.FRONT -> "Front"
        Facing.EXTERNAL -> "Other"
    }

    fun lens(camera: Camera): String = when (camera.lens) {
        "ultrawide" -> "Ultra wide"
        "wide" -> "Wide"
        "tele" -> "Telephoto"
        else -> camera.name
    }

    /** "Back camera", "Front camera", or a lens's own name ("Back ultra wide"). */
    fun camera(camera: Camera?): String? = when {
        camera == null -> null
        camera.facing == Facing.EXTERNAL || (camera.lens != null && camera.lens != "wide") -> camera.name
        else -> CameraWords.facing(camera.facing) + " camera"
    }

    /** "1280×720 · 30 fps". */
    fun format(format: Format): String = "${format.width}×${format.height} · ${format.fps} fps"

    /** The menu bar's shorter "720p · 30 fps". */
    fun shortFormat(format: Format): String =
        (if (format.width > format.height) "${format.height}p" else "${format.width}×${format.height}") + " · ${format.fps} fps"

    /** Under the Camera tab's title: "Back camera · 1280×720 · 30 fps · the phone’s screen can stay off". */
    fun line(camera: Camera?, format: Format?, kind: DeviceKind): String? =
        listOfNotNull(camera(camera), format?.let(::format), "the phone’s screen can stay off".takeIf { kind == DeviceKind.PHONE })
            .joinToString(" · ").takeIf { it.isNotEmpty() }

    fun live(device: String): String = "Live from $device"

    fun offTitle(device: String): String = "Camera is off on $device"

    const val OFF_LEAD = "Turn it on there, in Shared with your garden."

    fun needsLead(device: String): String = "Allow it on $device, and its camera shows here straight away."

    fun away(): String = "Its camera shows here when it’s back."

    /** After the person pressed Stop. */
    const val STOPPED = "The camera is stopped."

    /** A session that ended without saying why. */
    fun ended(device: String): String = "$device stopped sending its camera."

    /** Where a photo taken from here goes: [phone] when this device is one. */
    fun into(phone: Boolean): String = if (phone) "Photos" else "Downloads"

    /** Beside Take photo before one is taken: "Full size, into Downloads". */
    fun photoLead(phone: Boolean): String = "Full size, into ${into(phone)}"

    const val TAKING = "Taking…"

    fun saved(phone: Boolean): String = "Saved to ${into(phone)}"

    fun photoFailed(device: String): String = "The photo didn’t come from $device. Try again."

    /** "Photo, 14:31", for people who can't see the thumbnail. */
    fun shot(at: Long): String = "Photo, " + PageWords.clock(at)

    // This device's own Camera switch.

    fun switchLine(on: Boolean, self: String, users: List<String>, needs: String?): String = when {
        !on -> "Not shared: your other devices can’t use ${PageWords.whose(self)} camera"
        users.isNotEmpty() -> PageWords.things(users) + (if (users.size == 1) " is" else " are") + " using it now"
        needs != null -> needs
        else -> "Other devices can use ${PageWords.whose(self)} camera"
    }

    // This computer's camera for other apps.

    /** "Use as this Mac’s camera". */
    fun webcamTitle(here: String): String = "Use as ${PageWords.whose(here)} camera"

    fun webcamLine(on: Boolean, inUse: Boolean, user: String?, name: String): String = when {
        on && user != null -> "In use by $user"
        on && inUse -> "In use"
        // The same words on a Mac and a PC: FaceTime is only the Mac's.
        on -> "Choose $name in Meet, Zoom or Teams"
        else -> "For Meet, Zoom and other apps"
    }

    /** The Camera tab's line while the device's camera feeds this computer's: "In use as this Mac’s camera". */
    fun feeding(here: String): String = "In use as ${PageWords.whose(here)} camera"

    /** Under the webcam switch left on while the device's camera can't be used: apps would get no picture. */
    const val WEBCAM_NOTHING = "No picture until the camera is on there"

    /** Above the menu bar card's state: "Pixel 10 Pro as this Mac’s camera". */
    fun asCamera(device: String, here: String): String = "$device as ${PageWords.whose(here)} camera"
}

/** A photo taken from here: when, a small picture of it (the live view's at that moment), and what came of it. */
class Shot(
    val id: String,
    val device: String,
    val at: Long,
    /** The live view's last picture as it was taken: a small JPEG, never the photo itself. */
    val thumbnail: ByteArray?,
    val state: State,
    /** The device-pages transfer that brings the photo here. */
    val transfer: String? = null,
    /** Why it didn't come, in the device's words. */
    val error: String? = null,
) {
    enum class State { TAKING, SAVED, FAILED }

    fun copy(state: State, transfer: String?, error: String?) = Shot(id, device, at, thumbnail, state, transfer, error)
}

/** What one camera session is doing, as its screens show it. Changed only by its [CameraDesk]. */
@Stable
class CameraView internal constructor(val session: String, val device: String, camera: String?) {
    /** The camera in use: as started, then as switched. */
    var camera by mutableStateOf(camera)
        internal set

    /** Its zoom, as last heard (`camera.state`) or asked for; null until either. */
    var zoom by mutableStateOf<Float?>(null)
        internal set

    var torch by mutableStateOf(false)
        internal set

    /** The picture's size and rate, if the source said (`format`). */
    var format by mutableStateOf<Format?>(null)
        internal set

    /** How far the source says to turn its picture (`format.rotation`): it changes as the phone is turned. */
    var rotation by mutableStateOf(0)
        internal set

    /** The last photo asked for on this session, and what came of it. */
    var photo by mutableStateOf<Shot?>(null)
        internal set
}

/**
 * The camera sessions of one [Live], kept as long as it: each session's state ([CameraView]), the
 * photos taken from here of each device, and the camera last used on each. It hears the
 * sessions' control messages itself, so a photo's answer finds its place even when the screen
 * that asked has gone (the menu bar panel closes as soon as the pointer leaves it).
 */
class CameraDesk private constructor(private val live: Live) {
    private val views = ConcurrentHashMap<String, CameraView>()
    private val shots = mutableStateMapOf<String, List<Shot>>()
    private val last = ConcurrentHashMap<String, String>()
    private val latest = ConcurrentHashMap<String, ByteArray>()
    private val ends = ConcurrentHashMap<String, String>()

    /** The photos asked for and not yet answered: their session, by the photo's id. */
    private val asked = ConcurrentHashMap<String, String>()

    init {
        // Never closed: the desk lives as long as its Live.
        live.listen(object : LiveListener {
            override fun control(session: String, message: JsonObject) = heard(session, message)

            override fun ended(session: String, why: String?) {
                ends[session] = why ?: ""
                views.remove(session)
                latest.remove(session)
                // Its photos still on their way can't be answered now.
                asked.filterValues { it == session }.keys.forEach { failed(it) }
            }
        })
    }

    /** Marks a photo still being taken as failed: its session ended, or no answer came in time. */
    internal fun failed(id: String) {
        asked.remove(id) ?: return
        Snapshot.withMutableSnapshot {
            for ((device, list) in shots.toMap()) {
                val shot = list.firstOrNull { it.id == id && it.state == Shot.State.TAKING } ?: continue
                val done = shot.copy(Shot.State.FAILED, null, null)
                shots[device] = list.map { if (it.id == id) done else it }
                views.values.forEach { if (it.photo?.id == id) it.photo = done }
            }
        }
    }

    /** [session]'s state, made the first time a screen asks. */
    fun view(session: Session): CameraView = views.getOrPut(session.id) { CameraView(session.id, session.peer, session.request.camera) }

    /** Why [session] ended, if it has: its words, "" when it gave none, null while it hasn't. */
    fun ended(session: String): String? = ends[session]

    /** The camera last used on [device], for the next live view. */
    fun last(device: String): String? = last[device]

    /** Photos taken from here of [device] today, newest first. */
    fun shots(device: String, now: Long = System.currentTimeMillis()): List<Shot> =
        shots[device].orEmpty().filter { PageWords.sameDay(it.at, now) }.sortedByDescending { it.at }

    /** The live view's newest small picture of [session]: kept for a photo's thumbnail. */
    fun frame(session: String, jpeg: ByteArray) {
        latest[session] = jpeg
    }

    fun zoom(view: CameraView, ratio: Float) {
        view.zoom = ratio
        send(view, "camera.zoom") { put("ratio", ratio) }
    }

    fun torch(view: CameraView, on: Boolean) {
        view.torch = on
        send(view, "camera.torch") { put("on", on) }
    }

    /** Focuses and exposes at [x], [y]: fractions of the picture as the source sends it, top left 0, 0. */
    fun focus(view: CameraView, x: Float, y: Float) = send(view, "camera.focus") {
        put("x", x.coerceIn(0f, 1f))
        put("y", y.coerceIn(0f, 1f))
    }

    /** Restarts the picture with another camera, in the same session. */
    fun switch(view: CameraView, camera: String) {
        if (camera == view.camera) return
        view.camera = camera
        view.zoom = null
        view.torch = false
        last[view.device] = camera
        send(view, "switch") { put("camera", camera) }
    }

    /**
     * Takes a full-size photo with [view]'s camera, saved on this device: into its Downloads on a
     * computer, its photos on a phone ([phone]). Its answer, `camera.taken`, comes to [heard].
     */
    fun photo(view: CameraView, phone: Boolean): Shot {
        val shot = Shot(UUID.randomUUID().toString(), view.device, System.currentTimeMillis(), latest[view.session], Shot.State.TAKING)
        view.photo = shot
        shots[view.device] = shots[view.device].orEmpty() + shot
        asked[shot.id] = view.session
        clock.schedule({ failed(shot.id) }, PHOTO_WAIT_S, TimeUnit.SECONDS)
        send(view, "camera.photo") {
            put("id", shot.id)
            put("full", true)
            put("flash", false)
            put("format", "jpeg")
            put("to", if (phone) "gallery" else "downloads")
        }
        return shot
    }

    /** Puts [shot] among those taken from here, as if it had been: for the snapshots. */
    internal fun keep(shot: Shot) {
        shots[shot.device] = shots[shot.device].orEmpty() + shot
    }

    /** Remembers the camera a live view started with, for the next time. */
    internal fun started(device: String, camera: String?) {
        if (camera != null) last[device] = camera
    }

    private fun send(view: CameraView, type: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        live.control(view.session, buildJsonObject {
            put("t", type)
            fields()
        })
    }

    /** A control message from the source of a session: on the service's thread, so the state changes in a snapshot of its own. */
    private fun heard(session: String, message: JsonObject) {
        val type = (message["t"] as? JsonPrimitive)?.content ?: return
        fun float(key: String) = (message[key] as? JsonPrimitive)?.floatOrNull
        fun int(key: String) = (message[key] as? JsonPrimitive)?.intOrNull
        fun string(key: String) = (message[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val view = views[session] ?: live.sessions.firstOrNull { it.id == session && it.kind == Kind.CAMERA }?.let(::view) ?: return
        Snapshot.withMutableSnapshot {
            when (type) {
                "camera.state" -> {
                    float("zoom")?.let { view.zoom = it }
                    (message["torch"] as? JsonPrimitive)?.booleanOrNull?.let { view.torch = it }
                }
                "camera.taken" -> {
                    val id = string("id") ?: return@withMutableSnapshot
                    asked.remove(id)
                    val error = string("error")
                    val state = if (error != null) Shot.State.FAILED else Shot.State.SAVED
                    val list = shots[view.device].orEmpty()
                    val shot = list.firstOrNull { it.id == id } ?: return@withMutableSnapshot
                    val done = shot.copy(state, string("transfer"), error)
                    shots[view.device] = list.map { if (it.id == id) done else it }
                    if (view.photo?.id == id) view.photo = done
                }
                "format" -> {
                    val width = int("width") ?: return@withMutableSnapshot
                    val height = int("height") ?: return@withMutableSnapshot
                    view.rotation = int("rotation") ?: 0
                    val turned = view.rotation % 180 != 0
                    view.format = Format(if (turned) height else width, if (turned) width else height, int("fps") ?: view.format?.fps ?: 0)
                }
            }
        }
    }

    companion object {
        private val desks = Collections.synchronizedMap(WeakHashMap<Live, CameraDesk>())

        /** How long a photo may take to be answered (taken, and its transfer started) before it counts as failed. */
        internal const val PHOTO_WAIT_S = 30L

        /** Times the photos out: one thread for every desk. */
        private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "camera-photos").apply { isDaemon = true } }

        /** [live]'s desk, made the first time a screen asks. */
        fun of(live: Live): CameraDesk = synchronized(desks) { desks.getOrPut(live) { CameraDesk(live) } }
    }
}

/** The camera sessions this device watches with [device] (or with any, when null), into [output] if given. */
fun Live.cameraSessions(device: String? = null, output: Output? = null): List<Session> =
    sessions.filter { it.kind == Kind.CAMERA && !it.sending && (device == null || it.peer == device) && (output == null || it.output == output) }
