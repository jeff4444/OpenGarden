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

package dev.opengarden.core

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * This device's place in the garden's network: it listens for other members, connects to the
 * ones it is told about, and keeps one link to each. Over every link it keeps the device list
 * the same (see [DeviceListSync]) and carries each feature's frames.
 *
 * It uses plain sockets, which the phone and the Mac both have, so this is the same code on
 * both. Finding other members (Bonjour/mDNS) is the platform's job: it calls [found].
 *
 * Two members that find each other at the same moment each connect to the other. Both then keep
 * the link made by the member with the smaller id and close the other, so there is one per pair.
 */
class Node(private val garden: Garden, private val events: Events = object : Events {}) : Closeable {

    /** Called on the node's own threads; don't block in them. */
    interface Events {
        /** The members this device is linked to right now. */
        fun linksChanged(linked: Set<String>) {}
        /** Another member changed these records. */
        fun devicesChanged(changed: List<DeviceRecord>) {}
        /** A frame for a feature (channels other than the link's own and the device list's). */
        fun received(from: String, channel: Int, body: ByteArray) {}
    }

    private val sync = DeviceListSync(garden.registry)
    private val links = HashMap<String, Link>()
    private val connecting = HashSet<String>()
    private var server: ServerSocket? = null
    @Volatile private var closed = false

    /** The port other members connect to; 0 before [start]. */
    val port: Int get() = server?.localPort ?: 0

    /** Starts listening. Asks for [preferredPort] and takes any free one if it is taken. */
    fun start(preferredPort: Int = 0) {
        val socket = runCatching { ServerSocket(preferredPort) }.getOrElse { ServerSocket(0) }
        server = socket
        daemon("garden-accept") {
            while (!closed) {
                val incoming = try { socket.accept() } catch (e: IOException) { break }
                daemon("garden-greet") { adopt(incoming, initiator = false) }
            }
        }
        daemon("garden-ping") {
            while (!closed) {
                try { Thread.sleep(PING_EVERY_MS) } catch (e: InterruptedException) { break }
                for (link in current()) link.send(SecureChannel.CONTROL, PING)
            }
        }
    }

    /** The platform found a member at these addresses. Links to it unless already linked. */
    fun found(deviceId: String, hosts: List<String>, port: Int) {
        if (closed || deviceId == garden.selfId) return
        synchronized(links) {
            if (deviceId in links || !connecting.add(deviceId)) return
        }
        daemon("garden-connect") {
            try { connect(hosts, port) } finally { synchronized(links) { connecting.remove(deviceId) } }
        }
    }

    /** Connects to a member at the first of these addresses that answers. True once linked. */
    fun connect(hosts: List<String>, port: Int, timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean {
        for (host in hosts) {
            if (closed) return false
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (e: IOException) {
                runCatching { socket.close() }
                continue
            }
            if (adopt(socket, initiator = true)) return true
        }
        return false
    }

    fun linked(): Set<String> = synchronized(links) { links.keys.toSet() }

    /** Tells every linked member about records this device changed. */
    fun announce(records: List<DeviceRecord>) {
        if (records.isEmpty()) return
        val body = sync.announce(records)
        for (link in current()) link.send(DeviceListSync.CHANNEL, body)
    }

    /** Sends a feature's frame to one member. False if it isn't linked. */
    fun send(to: String, channel: Int, body: ByteArray): Boolean =
        synchronized(links) { links[to] }?.send(channel, body) ?: false

    override fun close() {
        closed = true
        runCatching { server?.close() }
        for (link in current()) link.close()
    }

    private fun current(): List<Link> = synchronized(links) { links.values.toList() }

    /** Greets whoever is on [socket] and, if it is a member, keeps the link and reads from it. */
    private fun adopt(socket: Socket, initiator: Boolean): Boolean {
        val channel = try {
            socket.tcpNoDelay = true
            socket.soTimeout = GREETING_TIMEOUT_MS
            SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), garden.key, garden.selfId, initiator)
        } catch (e: Exception) {
            runCatching { socket.close() }
            return false
        }
        if (channel.peerId == garden.selfId) {
            runCatching { socket.close() }
            return false
        }
        socket.soTimeout = SILENT_FOR_MS
        val link = Link(socket, channel, initiatorId = if (initiator) garden.selfId else channel.peerId)
        synchronized(links) {
            val old = links[link.peerId]
            if (old != null && old.initiatorId != link.initiatorId && old.initiatorId < link.initiatorId) {
                // Each connected to the other at once: keep the one the smaller id made.
                link.close()
                return true
            }
            old?.close()
            links[link.peerId] = link
        }
        events.linksChanged(linked())
        if (initiator) daemon("garden-link") { link.read() } else link.read()
        return true
    }

    private fun drop(link: Link) {
        link.close()
        val removed = synchronized(links) {
            if (links[link.peerId] === link) links.remove(link.peerId) != null else false
        }
        if (removed && !closed) events.linksChanged(linked())
    }

    private inner class Link(private val socket: Socket, private val channel: SecureChannel, val initiatorId: String) {
        val peerId: String get() = channel.peerId

        fun send(to: Int, body: ByteArray): Boolean = try {
            channel.send(to, body)
            true
        } catch (e: IOException) {
            close()
            false
        }

        fun read() {
            try {
                channel.send(DeviceListSync.CHANNEL, sync.hello())
                while (true) {
                    val frame = channel.receive()
                    when (frame.channel) {
                        SecureChannel.CONTROL -> Unit // a ping: hearing it is the point
                        DeviceListSync.CHANNEL -> {
                            val outcome = sync.received(frame.body)
                            outcome.reply?.let { channel.send(DeviceListSync.CHANNEL, it) }
                            if (outcome.changed.isNotEmpty()) {
                                // Pass it on to members that aren't linked to where it came from.
                                val body = sync.announce(outcome.changed)
                                for (other in current()) if (other !== this) other.send(DeviceListSync.CHANNEL, body)
                                events.devicesChanged(outcome.changed)
                            }
                        }
                        else -> events.received(peerId, frame.channel, frame.body)
                    }
                }
            } catch (e: IOException) {
                // Closed, silent for too long, or not sealed with this garden's key.
            } finally {
                drop(this)
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    private fun daemon(name: String, block: () -> Unit) = thread(name = name, isDaemon = true, block = block)

    companion object {
        /**
         * The port a node asks for first, so it is usually where it was last time. Not 47823 or
         * 47824: ClipBridge and its helper on the phone listen there.
         */
        const val DEFAULT_PORT = 47830
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val GREETING_TIMEOUT_MS = 10_000
        private const val PING_EVERY_MS = 15_000L
        /** A link that has said nothing for this long is gone (three missed pings). */
        private const val SILENT_FOR_MS = 45_000
        private val PING = "ping".toByteArray(Charsets.US_ASCII)
    }
}
