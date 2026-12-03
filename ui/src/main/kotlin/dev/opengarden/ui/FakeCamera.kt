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

import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Facing
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.Offer
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Session
import dev.opengarden.ui.FakeDevicePages.Role
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [FakeLive] with cameras, for drawing the Camera feature's screens: the phones offer their
 * back camera (its wide lens, its ultra wide reached by zoom, a torch) and their front one, the
 * Mac its FaceTime camera, the PC none; every device but the PC shows a camera. Never a real
 * picture: a live view gets [picture], a made-up JPEG the caller draws.
 *
 * The Camera switch is off at first on this device, as everywhere ([camera] switches it on); on
 * the others it is on, except where [off] says. [needing] are those that wait for a permission
 * there. [sessions] are camera sessions already running, either way; one started here is added
 * at once. Everything else is [inner]'s.
 */
class FakeCameraLive(
    private val inner: FakeLive,
    private val roles: Map<String, Role>,
    private val self: Role,
    private val off: Set<Role> = emptySet(),
    private val needing: Set<Role> = emptySet(),
    camera: Boolean = false,
    sessions: List<Session> = emptyList(),
    private val picture: ByteArray? = null,
) : Live by inner {

    private val running = CopyOnWriteArrayList(sessions)
    private val listeners = CopyOnWriteArrayList<LiveListener>()
    private var made = 0

    init {
        if (camera) inner.share(Kind.CAMERA, true)
    }

    private fun name(role: Role) = when (role) {
        Role.PIXEL_10_PRO -> "Pixel 10 Pro"
        Role.PIXEL_6A -> "Pixel 6a"
        Role.MACBOOK -> "Jeff’s MacBook Pro"
        Role.ZEPHYRUS -> "Jeff’s Zephyrus"
    }

    /** What [role]'s cameras are, as its offer lists them. */
    private fun cameras(role: Role): List<Camera> {
        val phone = listOf(Format(3840, 2160, 30), Format(1920, 1080, 60), Format(1280, 720, 60))
        return when (role) {
            Role.PIXEL_10_PRO, Role.PIXEL_6A -> listOf(
                Camera("0", "Back camera", Facing.BACK, "wide", phone, zoom = listOf(0.6f, 20f), torch = true, focus = true),
                Camera("0:2", "Back ultra wide", Facing.BACK, "ultrawide", phone, zoom = listOf(0.6f, 20f), torch = true, focus = true),
                Camera("1", "Front camera", Facing.FRONT, "wide", listOf(Format(1920, 1080, 30), Format(1280, 720, 30)), zoom = listOf(1f, 4f), focus = true),
            )
            Role.MACBOOK -> listOf(Camera("mac", "FaceTime HD Camera", Facing.FRONT, null, listOf(Format(1920, 1080, 30))))
            Role.ZEPHYRUS -> emptyList()
        }
    }

    /** [offer] with [role]'s cameras put in, as its Camera switch and permission leave them. */
    private fun withCameras(offer: Offer, role: Role): Offer {
        val shows = if (role == Role.ZEPHYRUS) offer.shows else offer.shows + Kind.CAMERA
        val cameras = cameras(role)
        if (cameras.isEmpty()) return offer.copy(shows = shows)
        val on = if (role == self) inner.sharing(Kind.CAMERA) else role !in off
        val waiting = role in needing
        return offer.copy(
            sends = if (on && !waiting) offer.sends + Kind.CAMERA else offer.sends,
            shows = shows,
            cameras = cameras,
            needs = if (on && waiting) offer.needs + (Kind.CAMERA to "The camera needs a permission on ${name(role)}") else offer.needs,
        )
    }

    override fun offer(device: String): Offer? = inner.offer(device)?.let { offer -> roles[device]?.let { withCameras(offer, it) } ?: offer }

    override fun ownOffer(): Offer = withCameras(inner.ownOffer(), self)

    override fun start(device: String, request: Request, output: Output): CompletableFuture<String> {
        if (request.kind != Kind.CAMERA) return inner.start(device, request, output)
        val role = roles[device]
        val offer = offer(device)
        if (role == null || offer == null || Kind.CAMERA !in offer.sends) {
            val words = offer?.needs?.get(Kind.CAMERA) ?: "The camera is switched off on ${role?.let(::name) ?: "that device"}."
            return CompletableFuture.failedFuture(LiveError(if (offer?.needs?.get(Kind.CAMERA) != null) LiveError.Code.NEEDS_PERMISSION else LiveError.Code.NOT_OFFERED, words))
        }
        val session = Session("camera-${++made}", device, Kind.CAMERA, sending = false, request = request, since = System.currentTimeMillis(), output = output)
        running += session
        changed()
        return CompletableFuture.completedFuture(session.id)
    }

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable {
        val picture = picture
        if (picture != null && running.any { it.id == session }) frames(picture)
        return Closeable {}
    }

    override fun stop(session: String) {
        if (running.removeIf { it.id == session }) {
            changed()
            for (listener in listeners) listener.ended(session, null)
        } else {
            inner.stop(session)
        }
    }

    /** As if the other end had ended [session], saying [why]. */
    fun endThere(session: String, why: String?) {
        if (running.removeIf { it.id == session }) {
            changed()
            for (listener in listeners) listener.ended(session, why)
        }
    }

    override val sessions: List<Session> get() = inner.sessions + running

    override fun listen(listener: LiveListener): Closeable {
        listeners += listener
        val within = inner.listen(listener)
        return Closeable {
            listeners -= listener
            within.close()
        }
    }

    /** As if the other end of [session] had sent [message]: `camera.state`, `camera.taken`. */
    fun push(session: String, message: kotlinx.serialization.json.JsonObject) = inner.push(session, message)

    /** The control messages the screens sent, in order. */
    val controls get() = inner.controls

    private fun changed() {
        val now = sessions
        for (listener in listeners) listener.sessionsChanged(now)
    }
}
