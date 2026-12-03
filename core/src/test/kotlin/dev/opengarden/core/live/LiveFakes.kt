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

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
import dev.opengarden.core.base64UrlToBytes
import dev.opengarden.core.pages.TestDevice
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A platform's part made up for the tests, with real [LiveChannel]s: as a source it listens and
 * keeps the connection once the watcher is in; as a watcher it connects. Both ends record every
 * frame that arrives.
 */
class FakeHost(@Volatile var now: Offer) : LiveHost {
    lateinit var service: LiveService
    val sending = ConcurrentHashMap<String, LiveChannel>()
    val watching = ConcurrentHashMap<String, LiveChannel>()
    val grants = ConcurrentHashMap<String, Grant>()
    val outputs = ConcurrentHashMap<String, Output>()
    val controls = CopyOnWriteArrayList<Pair<String, kotlinx.serialization.json.JsonObject>>()
    val requests = ConcurrentHashMap<String, Request>()
    /** What each session this host watches was handed as, granted control and all. */
    val watched = ConcurrentHashMap<String, Request>()
    val heard = ConcurrentHashMap<String, CopyOnWriteArrayList<LiveChannel.Frame>>()
    val ends = CopyOnWriteArrayList<Pair<String, String?>>()
    val opened = CopyOnWriteArrayList<Triple<String, Double?, String>>()
    /** What the person here was asked to allow, in turn. */
    val allowAsked = CopyOnWriteArrayList<Kind>()
    private val listeners = ConcurrentHashMap<String, LiveChannel.Listener>()

    /** Thrown by [send] in place of sending. */
    @Volatile var refusal: Exception? = null

    /** What [refuses] says, before anyone is asked. */
    @Volatile var refusedFirst: LiveError? = null

    override fun refuses(request: Request): LiveError? = refusedFirst

    /** How long it waits for its watcher. */
    @Volatile var acceptMs = LiveChannel.ACCEPT_MS

    /** Takes a grant and never connects (a media app that didn't start, say). */
    @Volatile var idle = false

    override fun offer() = now

    override fun allow(kind: Kind): Boolean {
        allowAsked += kind
        return false
    }

    override fun attach(service: LiveService) {
        this.service = service
    }

    override fun send(session: String, key: ByteArray, request: Request, watcher: String): Sending {
        refusal?.let { throw it }
        requests[session] = request
        val listener = LiveChannel.Listener(session, key)
        listeners[session] = listener
        thread(isDaemon = true, name = "fake-accept") {
            val channel = try {
                listener.accept(acceptMs)
            } catch (e: IOException) {
                // Nobody came, or someone without the key: the session is over.
                if (listeners.remove(session) != null) service.ended(session, "Nobody came to watch.")
                return@thread
            }
            sending[session] = channel
            read(session, channel)
        }
        return Sending(listener.port, Codec.H264, Codec.OPUS)
    }

    override fun watch(session: String, grant: Grant, source: String, request: Request, output: Output) {
        grants[session] = grant
        watched[session] = request
        outputs[session] = output
        if (idle) return
        val channel = LiveChannel.connect(grant.hosts, grant.port, grant.session, grant.key.base64UrlToBytes())
        watching[session] = channel
        thread(isDaemon = true, name = "fake-watch") { read(session, channel) }
    }

    private fun read(session: String, channel: LiveChannel) {
        val frames = heard.getOrPut(session) { CopyOnWriteArrayList() }
        try {
            while (true) frames += channel.receive()
        } catch (e: IOException) {
            // Ended.
        }
    }

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable {
        frames(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        return Closeable {}
    }

    override fun end(session: String, why: String?) {
        ends += session to why
        listeners.remove(session)?.close()
        sending.remove(session)?.close()
        watching.remove(session)?.close()
    }

    override fun control(session: String, message: kotlinx.serialization.json.JsonObject) {
        controls += session to message
    }

    override fun open(url: String, at: Double?, from: String) {
        opened += Triple(url, at, from)
    }
}

/** A garden member on loopback (see [TestDevice]) with live sessions, as the apps add them. */
class LiveDevice(name: String, kind: DeviceKind, val host: FakeHost?) : Closeable {
    val device = TestDevice(name, kind)
    lateinit var live: LiveService
    val name: String get() = device.name
    val id: String get() = device.id
    val member: Member get() = device.member

    fun open(): LiveDevice {
        device.open()
        live = LiveService(device.member, host, File(device.home, "live"))
        device.member.add(live)
        return this
    }

    override fun close() {
        runCatching { live.close() }
        device.close()
    }
}

/** Everything a listener heard, in order. */
class Heard : LiveListener {
    val offers = CopyOnWriteArrayList<Pair<String, Offer?>>()
    val sessions = CopyOnWriteArrayList<List<Session>>()
    val ended = CopyOnWriteArrayList<Pair<String, String?>>()
    val opened = CopyOnWriteArrayList<Pair<String, String>>()
    val controls = CopyOnWriteArrayList<Pair<String, kotlinx.serialization.json.JsonObject>>()

    override fun control(session: String, message: kotlinx.serialization.json.JsonObject) {
        controls += session to message
    }

    override fun offerChanged(device: String, offer: Offer?) {
        offers += device to offer
    }

    override fun sessionsChanged(sessions: List<Session>) {
        this.sessions += sessions
    }

    override fun ended(session: String, why: String?) {
        ended += session to why
    }

    override fun opened(from: String, url: String) {
        opened += from to url
    }
}
