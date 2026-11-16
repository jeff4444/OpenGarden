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

import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.Display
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
 * Live sessions made up from nothing, for the garden [FakeDevicePages] draws: the phones send
 * their screens and an app's sound and show a computer's screen; the Mac sends its screen and
 * shows a phone's; the PC sends its screen and shows nothing yet. Never real pictures or sound.
 * For drawing the screens' buttons and switches in every state (desktop's Snapshots).
 *
 * [roles] says which garden id plays which device, as for [FakeDevicePages], and [self] which of
 * them this is. The rest picks a state: what waits for a permission (or a phone's helper) on a
 * device ([needing]); whether the phones let a computer make a separate screen ([separate]);
 * sessions already running. Starting one adds it at once.
 */
class FakeLive(
    private val roles: Map<String, Role>,
    private val self: Role,
    private val needing: Map<Role, Set<Kind>> = emptyMap(),
    private val separate: Boolean = true,
    sessions: List<Session> = emptyList(),
    /** This device's Screen switch. */
    screen: Boolean = true,
    override var separateAllowed: Boolean = false,
) : Live {

    private val running = CopyOnWriteArrayList(sessions)
    private val listeners = CopyOnWriteArrayList<LiveListener>()
    private val shared = (if (screen) ScreenKinds else emptySet()).toMutableSet()
    private var made = 0

    private fun name(role: Role) = when (role) {
        Role.PIXEL_10_PRO -> "Pixel 10 Pro"
        Role.PIXEL_6A -> "Pixel 6a"
        Role.MACBOOK -> "Jeff’s MacBook Pro"
        Role.ZEPHYRUS -> "Jeff’s Zephyrus"
    }

    /** What [role] says it can do, before its own Screen switch takes anything out. */
    private fun offerOf(role: Role): Offer {
        val phone = role == Role.PIXEL_10_PRO || role == Role.PIXEL_6A
        val sends = if (phone) setOf(Kind.SCREEN, Kind.APP) else setOf(Kind.COMPUTER)
        val waiting = sends.filter { it in needing[role].orEmpty() }.toSet()
        val needs = waiting.associateWith { _ ->
            if (phone) "${name(role)} needs its one-time Clipboard step first, done on the phone"
            else if (role == Role.MACBOOK) "Screen Recording is off on ${name(role)}"
            else "${name(role)} needs to allow it first"
        }
        return Offer(
            sends = sends - waiting,
            shows = when (role) {
                Role.PIXEL_10_PRO, Role.PIXEL_6A -> setOf(Kind.COMPUTER)
                Role.MACBOOK -> setOf(Kind.SCREEN, Kind.APP)
                // A phone on the PC comes later.
                Role.ZEPHYRUS -> emptySet()
            },
            displays = when (role) {
                Role.PIXEL_10_PRO -> listOf(Display(Request.MAIN_DISPLAY, "Pixel 10 Pro", 1080, 2424))
                Role.PIXEL_6A -> listOf(Display(Request.MAIN_DISPLAY, "Pixel 6a", 1080, 2400))
                Role.MACBOOK -> listOf(Display("1", "Built-in Retina Display", 3024, 1964))
                Role.ZEPHYRUS -> listOf(Display("1", "Built-in display", 2560, 1600))
            },
            encodes = setOf(Codec.H264, Codec.H265, Codec.OPUS),
            decodes = setOf(Codec.H264, Codec.H265, Codec.OPUS),
            control = waiting.isEmpty(),
            separate = phone && separate,
            needs = needs,
        )
    }

    override fun offer(device: String): Offer? = roles[device]?.let(::offerOf)

    override fun ownOffer(): Offer = offerOf(self).let { offer -> offer.copy(sends = offer.sends.filter { it in shared }.toSet()) }

    override fun start(device: String, request: Request, output: Output): CompletableFuture<String> {
        val offer = offer(device) ?: return CompletableFuture.failedFuture(LiveError(LiveError.Code.NOT_OFFERED, "That device doesn’t show its screen yet."))
        if (request.kind !in offer.sends) {
            val words = offer.needs[request.kind] ?: "That device doesn’t send that."
            return CompletableFuture.failedFuture(LiveError(if (offer.needs[request.kind] != null) LiveError.Code.NEEDS_PERMISSION else LiveError.Code.NOT_OFFERED, words))
        }
        val session = Session("fake-${++made}", device, request.kind, sending = false, request = request, since = System.currentTimeMillis(), output = output)
        running += session
        changed()
        return CompletableFuture.completedFuture(session.id)
    }

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable = Closeable {}

    override fun stop(session: String) {
        if (running.removeIf { it.id == session }) {
            changed()
            for (listener in listeners) listener.ended(session, null)
        }
    }

    override val sessions: List<Session> get() = running.toList()

    override fun listen(listener: LiveListener): Closeable {
        listeners += listener
        return Closeable { listeners -= listener }
    }

    override fun open(device: String, url: String, at: Double?): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    override fun invite(device: String, request: Request): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    /** The control messages the screens sent, in order. */
    val controls = CopyOnWriteArrayList<Pair<String, kotlinx.serialization.json.JsonObject>>()

    override fun control(session: String, message: kotlinx.serialization.json.JsonObject) {
        controls += session to message
    }

    /** As if the other end of [session] had sent [message]. */
    fun push(session: String, message: kotlinx.serialization.json.JsonObject) {
        for (listener in listeners) listener.control(session, message)
    }

    override fun sharing(kind: Kind): Boolean = kind in shared

    override fun share(kind: Kind, on: Boolean) {
        if (on) shared += kind else shared -= kind
    }

    private fun changed() {
        val now = sessions
        for (listener in listeners) listener.sessionsChanged(now)
    }
}
