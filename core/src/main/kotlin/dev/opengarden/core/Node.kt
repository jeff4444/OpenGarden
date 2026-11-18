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
 * the same (see [DeviceListSync]), keeps the garden's keys the same (see [GardenKeys]), and
 * carries each feature's frames.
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
        /** The garden's keys changed: a newer key arrived, or a device that joined since linked. Save them. */
        fun keysChanged() {}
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
                daemon("garden-greet") { adopt(incoming, initiator = false, offer = garden.key) }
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
        // A device taken out may still be about, saying it is in the garden: it is not called.
        if (closed || deviceId == garden.selfId || garden.registry.removed(deviceId)) return
        synchronized(links) {
            if (deviceId in links || !connecting.add(deviceId)) return
        }
        daemon("garden-connect") {
            try { connect(hosts, port) } finally { synchronized(links) { connecting.remove(deviceId) } }
        }
    }

    /**
     * Connects to a member at the first of these addresses that answers. True once linked. Offers
     * the current key first; a member on a key this device doesn't hold is tried again with each
     * older key in turn, so two members whose keys went different ways still meet on one they share.
     */
    fun connect(hosts: List<String>, port: Int, timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean {
        for (host in hosts) {
            for (offer in garden.keys.all()) {
                if (closed) return false
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                } catch (e: IOException) {
                    runCatching { socket.close() }
                    break
                }
                when (adopt(socket, initiator = true, offer = offer)) {
                    Opened.LINKED -> return true
                    Opened.OTHER_KEY -> continue
                    Opened.FAILED -> break
                }
            }
        }
        return false
    }

    fun linked(): Set<String> = synchronized(links) { links.keys.toSet() }

    /**
     * This device's own address on its link to [member]: the local address of that link's socket,
     * on the network the link runs on. Null if it isn't linked. A live session's picture is sent
     * from this address, since the other end can surely reach it.
     */
    fun localAddress(member: String): java.net.InetAddress? = synchronized(links) { links[member] }?.localAddress

    /** Tells every linked member about records this device changed. */
    fun announce(records: List<DeviceRecord>) {
        if (records.isEmpty()) return
        val body = sync.announce(records)
        for (link in current()) link.send(DeviceListSync.CHANNEL, body)
    }

    /**
     * Sends a feature's frame to one member. False if it isn't linked. Channels from
     * [PRIVATE_FROM] up (device pages and whatever comes after) go only to a member that proved
     * who it is, never over an older app's link.
     */
    fun send(to: String, channel: Int, body: ByteArray): Boolean {
        val link = synchronized(links) { links[to] } ?: return false
        if (channel >= PRIVATE_FROM && !link.verified) return false
        return link.send(channel, body)
    }

    /** Ends the links of devices that have been taken out of the garden. */
    fun prune() {
        for (link in current()) if (garden.registry.removed(link.peerId)) retire(link)
    }

    /**
     * The garden's key changed (this device made a new one, took one it was handed, or stopped
     * using one whose maker was taken out): hand it to each linked member that is behind, tell the
     * others, and end the links of devices that aren't members.
     */
    fun rekeyed() {
        val keys = garden.keys
        val state = keys.stateMessage()
        for (link in current()) {
            when {
                !keys.eligible(link.peerId, link.identity) -> retire(link)
                link.heard?.let { keys.compare(it) == GardenKeys.Order.MINE_NEWER } == true -> link.send(SecureChannel.KEYS, keys.giftMessage())
                state != null -> link.send(SecureChannel.KEYS, state)
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { server?.close() }
        for (link in current()) link.close()
    }

    private fun current(): List<Link> = synchronized(links) { links.values.toList() }

    private enum class Opened { LINKED, OTHER_KEY, FAILED }

    /** Greets whoever is on [socket] and, if it is a member, keeps the link and reads from it. */
    private fun adopt(socket: Socket, initiator: Boolean, offer: GardenKey): Opened {
        val channel = try {
            socket.tcpNoDelay = true
            socket.soTimeout = GREETING_TIMEOUT_MS
            SecureChannel.link(socket.getInputStream(), socket.getOutputStream(), garden.keys.all(), offer, garden.identity, garden.selfId, initiator)
        } catch (e: OtherKeyException) {
            runCatching { socket.close() }
            return Opened.OTHER_KEY
        } catch (e: Exception) {
            runCatching { socket.close() }
            return Opened.FAILED
        }
        if (channel.peerId == garden.selfId) {
            runCatching { socket.close() }
            return Opened.FAILED
        }
        // A removed device, one claiming to be a device it isn't, or one unknown on an older key.
        val admission = garden.keys.admit(channel.peerId, channel.peerIdentity, channel.key)
        if (admission == GardenKeys.Admission.REFUSED) {
            runCatching { socket.close() }
            return Opened.FAILED
        }
        if (admission == GardenKeys.Admission.JOINED) events.keysChanged()
        socket.soTimeout = SILENT_FOR_MS
        val link = Link(socket, channel, initiatorId = if (initiator) garden.selfId else channel.peerId, verified = channel.peerIdentity != null)
        synchronized(links) {
            val old = links[link.peerId]
            if (old != null && old.keeps(link)) {
                link.close()
                return Opened.LINKED
            }
            old?.close()
            links[link.peerId] = link
        }
        events.linksChanged(linked())
        if (initiator) daemon("garden-link") { link.read() } else link.read()
        return Opened.LINKED
    }

    private fun drop(link: Link) {
        link.close()
        val removed = synchronized(links) {
            if (links[link.peerId] === link) links.remove(link.peerId) != null else false
        }
        if (removed && !closed) events.linksChanged(linked())
    }

    /**
     * Ends a link at once for everything above it, but lets what was already sent (the news of
     * the other device's removal, say) reach it before the connection closes.
     */
    private fun retire(link: Link) {
        if (link.retired) return
        link.retired = true
        val removed = synchronized(links) {
            if (links[link.peerId] === link) links.remove(link.peerId) != null else false
        }
        if (removed && !closed) events.linksChanged(linked())
        link.finish()
    }

    /** What came over [link] on [SecureChannel.KEYS]: which key the other end is on, or a key for this one. */
    private fun keys(link: Link, body: ByteArray) {
        val type = body.firstOrNull() ?: return
        val text = body.copyOfRange(1, body.size).toString(Charsets.UTF_8)
        val keys = garden.keys
        when (type) {
            GardenKeys.STATE -> {
                val theirs = GardenKeys.readState(text) ?: return
                link.heard = theirs
                when (keys.compare(theirs)) {
                    GardenKeys.Order.SAME -> if (keys.confirm(theirs)) {
                        events.keysChanged()
                        rekeyed()
                    }
                    // It is behind: hand it the keys, if it is a member.
                    GardenKeys.Order.MINE_NEWER -> if (keys.eligible(link.peerId, link.identity)) link.send(SecureChannel.KEYS, keys.giftMessage()) else retire(link)
                    // This device is behind: say so, and the other end hands it the keys.
                    GardenKeys.Order.THEIRS_NEWER -> keys.stateMessage()?.let { link.send(SecureChannel.KEYS, it) }
                    // Another garden's key: nothing to do with this one's.
                    GardenKeys.Order.OTHER -> Unit
                }
            }
            GardenKeys.KEY -> {
                val gift = GardenKeys.readGift(text) ?: return
                link.heard = KeyState(gift.g, gift.kid, gift.garden, gift.creator, gift.members, gift.sig)
                // The device list first, so a removal it carries counts before the keys are taken.
                merged(link, garden.registry.merge(gift.records, link.source))
                val before = keys.current.id
                if (keys.offer(gift)) {
                    events.keysChanged()
                    if (keys.current.id != before) rekeyed()
                }
                // What it handed over is older than the key in use here (a key whose maker was
                // taken out, say): hand it this one, once, so two devices that disagree about a
                // removal don't hand keys back and forth for ever.
                val now = keys.current.id
                if (link.gave != now && keys.compare(link.heard!!) == GardenKeys.Order.MINE_NEWER && keys.eligible(link.peerId, link.identity)) {
                    link.gave = now
                    link.send(SecureChannel.KEYS, keys.giftMessage())
                }
            }
        }
    }

    /** Records that changed here on [from]'s word: pass them on to the other members, and end any removed device's link. */
    private fun merged(from: Link, changed: List<DeviceRecord>) {
        if (changed.isEmpty()) return
        // Pass it on to members that aren't linked to where it came from.
        val body = sync.announce(changed)
        for (other in current()) if (other !== from) other.send(DeviceListSync.CHANNEL, body)
        events.devicesChanged(changed)
        prune()
    }

    private inner class Link(private val socket: Socket, private val channel: SecureChannel, val initiatorId: String, val verified: Boolean) {
        val peerId: String get() = channel.peerId
        /** The identity the other end proved; null for an older app. */
        val identity: String? get() = channel.peerIdentity
        /** What the device list hears over this link comes from here. */
        val source: RecordSource get() = RecordSource(peerId, identity)
        /** Which key the other end last said it is on. */
        @Volatile var heard: KeyState? = null
        /** The key this end last handed over in answer to the other end's keys. */
        @Volatile var gave: String? = null
        @Volatile var retired = false
        private val since = System.currentTimeMillis()
        val localAddress: java.net.InetAddress? get() = socket.localAddress

        /**
         * Whether to keep this link rather than [other], a second one to the same member. Both ends
         * must choose the same, whatever order the two links were made in at each end.
         */
        fun keeps(other: Link): Boolean = when {
            // Each connected to the other at once: keep the one the smaller id made.
            initiatorId != other.initiatorId -> initiatorId < other.initiatorId
            // A link made a while ago and made again: the other end has started afresh.
            other.since - since > CROSSING_MS -> false
            // Two made by one end at once (from an invite's address and from the network, say).
            else -> channel.opening > other.channel.opening
        }

        fun send(to: Int, body: ByteArray): Boolean {
            if (retired) return false
            return try {
                channel.send(to, body)
                true
            } catch (e: IOException) {
                close()
                false
            }
        }

        fun read() {
            try {
                if (verified) garden.keys.stateMessage()?.let { send(SecureChannel.KEYS, it) }
                send(DeviceListSync.CHANNEL, sync.hello())
                while (true) {
                    val frame = channel.receive()
                    if (retired) break
                    when (frame.channel) {
                        SecureChannel.CONTROL -> Unit // a ping: hearing it is the point
                        DeviceListSync.CHANNEL -> {
                            val outcome = sync.received(frame.body, source)
                            outcome.reply?.let { send(DeviceListSync.CHANNEL, it) }
                            merged(this, outcome.changed)
                        }
                        SecureChannel.KEYS -> if (verified) keys(this, frame.body)
                        else -> if (verified || frame.channel < PRIVATE_FROM) events.received(peerId, frame.channel, frame.body)
                    }
                }
            } catch (e: IOException) {
                // Closed, silent for too long, or not sealed with this garden's key.
            } finally {
                drop(this)
            }
        }

        /** Sends nothing more, and closes once what was sent has had time to arrive. */
        fun finish() {
            runCatching { socket.shutdownOutput() }
            daemon("garden-retire") {
                runCatching { Thread.sleep(RETIRE_AFTER_MS) }
                close()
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
        /** Channels from here up carry what only a proven member may see (device pages first). */
        const val PRIVATE_FROM = 16
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val GREETING_TIMEOUT_MS = 10_000
        private const val PING_EVERY_MS = 15_000L
        /** A link that has said nothing for this long is gone (three missed pings). */
        private const val SILENT_FOR_MS = 45_000
        private const val RETIRE_AFTER_MS = 1_000L
        /** Two links to the same member made closer together than this crossed on the way. */
        private const val CROSSING_MS = 5_000L
        private val PING = "ping".toByteArray(Charsets.US_ASCII)
    }
}
