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
 *
 * A device no key here lists and no proof here vouches for is on probation: its link is kept for
 * [PROBATION_MS] while each end shows the other its proofs of who is a member ([GardenKeys.learn]),
 * and nothing else is said over it. If what it shows lets this device know it, the link is kept;
 * if it shows a forged proof, or nothing that lets it in, the link is closed, saying why
 * ([GardenKeys.NO]), and [Events.forged] is told of a forgery.
 */
class Node(
    private val garden: Garden,
    private val events: Events = object : Events {},
    /** How long a device no one here knows has to show it was let in. */
    private val probationMs: () -> Long = { PROBATION_MS },
    /** Where members were last heard to be: kept up to date from what members say on links. */
    val whereabouts: Whereabouts = Whereabouts(),
    /** This device's addresses on its networks, the best first, for telling members where it is. */
    private val addresses: () -> List<String> = { emptyList() },
) : Closeable {

    /** Called on the node's own threads; don't block in them. */
    interface Events {
        /** The members this device is linked to right now. */
        fun linksChanged(linked: Set<String>) {}
        /** Another member changed these records. */
        fun devicesChanged(changed: List<DeviceRecord>) {}
        /** A frame for a feature (channels other than the link's own and the device list's). */
        fun received(from: String, channel: Int, body: ByteArray) {}
        /** The garden's keys changed: a newer key arrived, a device that joined since linked, or proofs of who is a member. Save them. */
        fun keysChanged() {}
        /** Devices this one didn't know before, each with the proof that let it in. */
        fun joined(proofs: List<AdmissionProof>) {}
        /** Proofs that say who really let in a device known so far only as one that joined since. */
        fun better(proofs: List<AdmissionProof>) {}
        /** Proofs that were forged: the devices they speak of are to be taken out, unless known otherwise. */
        fun forged(proofs: List<AdmissionProof>) {}
        /**
         * A link with [peer] was refused, by this end ([byThem] false) or by the other ([byThem]
         * true), for [why] (one of [Refusal]'s words, or another end's own).
         */
        fun refused(peer: String, why: String, byThem: Boolean) {}
        /** How a link with a member stands changed in a way [health] says ([LinkHealth]). */
        fun healthChanged() {}
        /** Members said where they or others are ([whereabouts]): worth keeping. */
        fun whereaboutsChanged() {}
        /**
         * This device followed its garden into another, merged by [consent] on [byName]; [others]
         * are the names of the new garden's devices that weren't in this one.
         */
        fun followed(consent: MergeConsent, byName: String?, others: List<String>) {}
    }

    /** When a member last showed this device its proofs of who is a member, by this device's clock; 0 if none has. */
    @Volatile var heardProofs = 0L
        private set

    private val sync = DeviceListSync(garden.registry)
    private val links = HashMap<String, Link>()
    private val connecting = HashSet<String>()
    private var server: ServerSocket? = null
    @Volatile private var closed = false

    /** The port other members connect to; 0 before [start]. */
    val port: Int get() = server?.localPort ?: 0

    /** Starts listening. Asks for [preferredPort] and takes any free one if it is taken. */
    fun start(preferredPort: Int = 0) {
        val socket = runCatching { Listening.on(preferredPort) }.getOrElse { Listening.on(0) }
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

    /** The platform found a member at these addresses (or a member said it is there). Links to it unless already linked. */
    fun found(deviceId: String, hosts: List<String>, port: Int) {
        // A device taken out may still be about, saying it is in the garden: it is not called.
        if (closed || deviceId == garden.selfId || garden.registry.removed(deviceId)) return
        synchronized(links) {
            if (deviceId in links || !connecting.add(deviceId)) return
        }
        daemon("garden-connect") {
            try {
                when (reach(hosts, port, CONNECT_TIMEOUT_MS)) {
                    Reached.LINKED -> Unit
                    Reached.NO_ANSWER -> trouble(deviceId, LinkHealth.State.UNREACHABLE)
                    Reached.NO_KEY -> trouble(deviceId, LinkHealth.State.NO_KEY_IN_COMMON)
                    // Turned away (that was noted as it happened), or the link broke as it was made.
                    Reached.FAILED -> if (troubles[deviceId]?.state.let { it != LinkHealth.State.REFUSED_HERE && it != LinkHealth.State.REFUSED_THERE }) {
                        trouble(deviceId, LinkHealth.State.UNREACHABLE)
                    }
                }
            } finally {
                synchronized(links) { connecting.remove(deviceId) }
            }
        }
    }

    /**
     * Connects to a member at the first of these addresses that answers. True once linked. Offers
     * the current key first; a member on a key this device doesn't hold is tried again with each
     * older key in turn, so two members whose keys went different ways still meet on one they share.
     */
    fun connect(hosts: List<String>, port: Int, timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean = reach(hosts, port, timeoutMs) == Reached.LINKED

    private enum class Reached {
        LINKED,
        /** Nothing answered at any of the addresses. */
        NO_ANSWER,
        /** Something answered, on garden keys this device holds none of. */
        NO_KEY,
        /** Something answered, and the link was refused or broke. */
        FAILED,
    }

    private fun reach(hosts: List<String>, port: Int, timeoutMs: Int): Reached {
        var answered = false
        var otherKeys = true
        for (host in hosts) {
            for (offer in garden.keys.all()) {
                if (closed) return Reached.FAILED
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                } catch (e: IOException) {
                    runCatching { socket.close() }
                    break
                }
                answered = true
                when (adopt(socket, initiator = true, offer = offer)) {
                    Opened.LINKED -> return Reached.LINKED
                    Opened.OTHER_KEY -> continue
                    Opened.FAILED -> {
                        otherKeys = false
                        break
                    }
                }
            }
        }
        return when {
            !answered -> Reached.NO_ANSWER
            otherKeys -> Reached.NO_KEY
            else -> Reached.FAILED
        }
    }

    /** Why each member this device isn't linked to isn't, as far as it knows. */
    private val troubles = java.util.concurrent.ConcurrentHashMap<String, LinkHealth>()

    private fun trouble(peer: String, state: LinkHealth.State, why: String? = null) {
        val old = troubles[peer]
        if (old?.state == state && old.why == why) return
        troubles[peer] = LinkHealth(state, why, System.currentTimeMillis())
        events.healthChanged()
    }

    /**
     * How this device's link with [member] stands: linked (on the same key or not), or why not:
     * turned away by one end or the other, called where it was last without an answer, no key in
     * common, or nowhere known to call it.
     */
    fun health(member: String): LinkHealth {
        val link = synchronized(links) { links[member] }?.takeIf { it.admitted }
        if (link != null) {
            val heard = link.heard
            val other = heard != null && heard.garden == garden.keys.gardenId && heard.kid != garden.keys.current.id
            return LinkHealth(if (other) LinkHealth.State.OTHER_KEY else LinkHealth.State.LINKED)
        }
        return troubles[member] ?: LinkHealth(LinkHealth.State.NOT_FOUND)
    }

    /** The members this device is linked to: not those on probation. */
    fun linked(): Set<String> = synchronized(links) { links.filterValues { it.admitted }.keys.toSet() }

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
        for (link in current()) if (link.admitted) link.send(DeviceListSync.CHANNEL, body)
    }

    /**
     * Every so often: each linked member hears again which key this device is on, its device
     * list's digest and who it knows is a member, so whatever was lost on the way is made up.
     */
    fun reconcile() {
        val state = garden.keys.stateMessage()
        val proofs = GardenKeys.proofsMessage(garden.keys.proofs())
        val hello = sync.hello()
        val here = hereMessage()
        for (link in current()) {
            if (!link.admitted) continue
            link.send(SecureChannel.KEYS, proofs)
            state?.let { link.send(SecureChannel.KEYS, it) }
            link.send(DeviceListSync.CHANNEL, hello)
            link.send(SecureChannel.KEYS, here)
        }
    }

    /** Where this device is, and where the members it is linked to are ([Here]). */
    private fun hereMessage(): ByteArray {
        val linked = current().filter { it.admitted }.mapNotNull { link -> whereabouts.get(link.peerId)?.let { link.peerId to it } }.toMap()
        return GardenKeys.hereMessage(Here(runCatching(addresses).getOrDefault(emptyList()), port, linked))
    }

    /**
     * What [link]'s member said of where it and the members it is linked to are: kept, for members
     * only. Where it is, as it says, with the address its link came from first: that one surely works.
     */
    private fun here(link: Link, text: String) {
        val here = GardenKeys.readHere(text) ?: return
        val members = garden.keys.members()
        var changed = false
        val from = link.remoteAddress?.hostAddress?.substringBefore('%')
        if (here.port != 0) changed = whereabouts.put(link.peerId, listOfNotNull(from) + here.hosts, here.port) or changed
        for ((id, place) in here.linked) {
            if (id == garden.selfId || id !in members || garden.registry.removed(id)) continue
            changed = whereabouts.put(id, place.hosts, place.port, minOf(place.at, System.currentTimeMillis())) or changed
        }
        if (changed) {
            events.whereaboutsChanged()
            // Members linked to this one may not know it yet.
            tellWhere(except = link.peerId)
        }
    }

    /** Tells every linked member (but [except]) where this device and the members it is linked to are. */
    private fun tellWhere(except: String? = null) {
        val here = hereMessage()
        for (other in current()) if (other.admitted && other.peerId != except) other.send(SecureChannel.KEYS, here)
    }

    /** Shows every linked member this device's proofs of who is a member, which have changed. */
    fun announceProofs(except: String? = null) {
        val body = GardenKeys.proofsMessage(garden.keys.proofs())
        for (link in current()) if (link.admitted && link.peerId != except) link.send(SecureChannel.KEYS, body)
    }

    /**
     * Sends a feature's frame to one member. False if it isn't linked. Channels from
     * [PRIVATE_FROM] up (device pages and whatever comes after) go only to a member that proved
     * who it is, never over an older app's link.
     */
    fun send(to: String, channel: Int, body: ByteArray): Boolean {
        val link = synchronized(links) { links[to] } ?: return false
        if (!link.admitted || (channel >= PRIVATE_FROM && !link.verified)) return false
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
                // On probation: not a member here yet, so nothing to say of keys.
                !link.admitted -> Unit
                !keys.eligible(link.peerId, link.identity) -> retire(link)
                // Still in a garden merged into this one: hand it the way.
                link.heard?.garden?.let { it in keys.retired() } == true -> if (!link.toldMerged) {
                    keys.mergedFor(link.heard!!.garden)?.let {
                        link.toldMerged = true
                        link.send(SecureChannel.KEYS, GardenKeys.mergedMessage(it))
                    }
                }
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
        // A removed device, one claiming to be a device it isn't, or an app too old to say who it is.
        val wasOut = garden.registry.removed(channel.peerId)
        val admission = garden.keys.admit(channel.peerId, channel.peerIdentity, channel.key)
        // Taken out only for want of proof, wrongly: it is back, and the change is worth keeping.
        if (wasOut && admission != GardenKeys.Admission.REFUSED) events.keysChanged()
        if (admission == GardenKeys.Admission.REFUSED) {
            val why = when {
                channel.peerIdentity == null -> Refusal.TOO_OLD
                garden.registry.removed(channel.peerId) -> Refusal.REMOVED
                else -> Refusal.NOT_ITSELF
            }
            say(channel, socket, why)
            trouble(channel.peerId, LinkHealth.State.REFUSED_HERE, why)
            events.refused(channel.peerId, why, byThem = false)
            return Opened.FAILED
        }
        socket.soTimeout = SILENT_FOR_MS
        val link = Link(socket, channel, initiatorId = if (initiator) garden.selfId else channel.peerId, verified = channel.peerIdentity != null)
        link.admitted = admission != GardenKeys.Admission.PENDING
        // Who this end knows is a member, and how, before anything else goes over the link (and
        // before any other thread can find it): either end may need it to know the other, and the
        // other end takes a link whose first word isn't this for an app from before proofs.
        if (link.verified) link.send(SecureChannel.KEYS, GardenKeys.proofsMessage(garden.keys.proofs()))
        val replaced = synchronized(links) {
            val old = links[link.peerId]
            if (old != null && old.keeps(link)) {
                link.close()
                return Opened.LINKED
            }
            old?.close()
            links[link.peerId] = link
            old?.admitted == true
        }
        // A link that takes the place of one the features already greeted over (two made at once,
        // or the other end started afresh): they hear it went and came back, and greet again.
        if (replaced) events.linksChanged(linked() - link.peerId)
        if (link.admitted) {
            troubles.remove(link.peerId)
            events.linksChanged(linked())
            tellWhere(except = link.peerId)
        } else {
            daemon("garden-probation") { probation(link) }
        }
        if (initiator) daemon("garden-link") { link.read() } else link.read()
        return Opened.LINKED
    }

    /** Says [why] this end won't keep a link it has only just opened, and closes it once that has had time to arrive. */
    private fun say(channel: SecureChannel, socket: Socket, why: String) {
        daemon("garden-refuse") {
            runCatching { channel.send(SecureChannel.KEYS, GardenKeys.refusalMessage(why)) }
            runCatching { socket.shutdownOutput() }
            runCatching { Thread.sleep(RETIRE_AFTER_MS) }
            runCatching { socket.close() }
        }
    }

    /** [link]'s device has [PROBATION_MS] to show it was let in. */
    private fun probation(link: Link) {
        runCatching { Thread.sleep(probationMs()) }
        if (link.admitted || link.retired || closed) return
        refuse(link, Refusal.UNPROVEN)
    }

    /** Ends a link this end won't keep, saying [why]. */
    private fun refuse(link: Link, why: String) {
        if (link.retired) return
        link.send(SecureChannel.KEYS, GardenKeys.refusalMessage(why))
        trouble(link.peerId, LinkHealth.State.REFUSED_HERE, why)
        events.refused(link.peerId, why, byThem = false)
        retire(link)
    }

    /** A device on probation has shown what lets this device know it: from here on it is a member's link. */
    private fun promote(link: Link) {
        if (link.admitted || link.retired) return
        link.admitted = true
        troubles.remove(link.peerId)
        events.linksChanged(linked())
        tellWhere(except = link.peerId)
        link.begin()
    }

    /** What came over [link] on [SecureChannel.KEYS] as [GardenKeys.PROOFS]: who the other end shows is a member. */
    private fun proofs(link: Link, text: String) {
        val shown = GardenKeys.readProofs(text) ?: return
        val keys = garden.keys
        val learnt = keys.learn(shown.entries, shown.admissions)
        if (link.admitted) heardProofs = System.currentTimeMillis()
        if (learnt.changed) {
            events.keysChanged()
            // Pass on what this device learnt to the members that may not have it.
            announceProofs(except = link.peerId)
        }
        if (learnt.joined.isNotEmpty()) events.joined(learnt.joined)
        if (learnt.better.isNotEmpty()) events.better(learnt.better)
        // A device on probation is taken at its word only about itself: it can't get members
        // turned away by showing forgeries about them.
        val forged = if (link.admitted) learnt.forged else learnt.forged.filter { it.device == link.peerId }
        if (forged.isNotEmpty()) events.forged(forged)
        if (!link.admitted) {
            when {
                learnt.forged.any { it.device == link.peerId } -> refuse(link, Refusal.FORGED)
                keys.admit(link.peerId, link.identity, link.key) == GardenKeys.Admission.MEMBER -> promote(link)
                keys.admit(link.peerId, link.identity, link.key) == GardenKeys.Admission.REFUSED -> refuse(link, Refusal.NOT_ITSELF)
                // What it showed doesn't let this device know it: maybe the older rule does.
                else -> joinedSince(link)
            }
        }
    }

    /**
     * [link]'s device, on probation, showed nothing that lets this device know it, or is an older
     * app that shows nothing: if it holds the newest key while some member makes no proofs, it is
     * taken as one that joined since ([GardenKeys.joinedSince]), vouched for, and its link kept.
     */
    private fun joinedSince(link: Link): Boolean {
        val keys = garden.keys
        if (!keys.joinedSince(link.peerId, link.identity, link.key)) return false
        keys.vouch(link.peerId, link.identity!!)?.let { announceProofs(except = link.peerId) }
        events.keysChanged()
        promote(link)
        return true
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

    /** What came over [link] on [SecureChannel.KEYS]: which key the other end is on, a key for this one, proofs, or why it closes. */
    private fun keys(link: Link, body: ByteArray) {
        val type = body.firstOrNull() ?: return
        val text = body.copyOfRange(1, body.size).toString(Charsets.UTF_8)
        val keys = garden.keys
        when (type) {
            GardenKeys.PROOFS -> proofs(link, text)
            GardenKeys.NO -> GardenKeys.readRefusal(text)?.let {
                trouble(link.peerId, LinkHealth.State.REFUSED_THERE, it.why.take(64))
                events.refused(link.peerId, it.why.take(64), byThem = true)
            }
            GardenKeys.HERE -> if (link.admitted) here(link, text)
            GardenKeys.MERGED -> {
                val merged = GardenKeys.readMerged(text) ?: return
                // Named as this device knows them now: the one that merged, and the new garden's own devices.
                val byName = garden.registry.find(merged.consent.by)?.name
                val others = merged.gift.records.filter {
                    !it.removed && it.kind != DeviceKind.EARBUDS && it.id !in merged.consent.members && it.id != merged.consent.by && it.id != garden.selfId
                }.map { DeviceText.clean(it.name, DeviceText.NAME) }.sortedBy { it.lowercase() }
                if (garden.follow(merged)) {
                    // In the new garden now: say so on every link, and end those of devices that aren't members of it.
                    events.keysChanged()
                    events.devicesChanged(emptyList())
                    events.followed(merged.consent, byName, others)
                    rekeyed()
                    reconcile()
                }
            }
            GardenKeys.STATE -> {
                val theirs = GardenKeys.readState(text) ?: return
                val before = link.heard
                link.heard = theirs
                // A member of a garden merged into this one, that hasn't followed: hand it the way.
                if (theirs.garden in keys.retired()) {
                    val merged = keys.mergedFor(theirs.garden)
                    if (merged != null && !link.toldMerged && keys.eligible(link.peerId, link.identity)) {
                        link.toldMerged = true
                        link.send(SecureChannel.KEYS, GardenKeys.mergedMessage(merged))
                    }
                    return
                }
                // One that just followed: what it needs to know as a member of this garden.
                if (before != null && before.garden in keys.retired() && theirs.garden == keys.gardenId) {
                    link.send(SecureChannel.KEYS, GardenKeys.proofsMessage(keys.proofs()))
                    link.send(DeviceListSync.CHANNEL, sync.hello())
                    link.send(SecureChannel.KEYS, hereMessage())
                }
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
        /** The garden key the link was made with. */
        val key: GardenKey get() = channel.key
        /** Whether the other end is a member here: false while it is on probation. */
        @Volatile var admitted = false
        /** What the device list hears over this link comes from here. */
        val source: RecordSource get() = RecordSource(peerId, identity)
        /** Which key the other end last said it is on. */
        @Volatile var heard: KeyState? = null
        /** The key this end last handed over in answer to the other end's keys. */
        @Volatile var gave: String? = null
        /** Whether this end has handed the other the garden its own was merged into. */
        @Volatile var toldMerged = false
        @Volatile var retired = false
        private val since = System.currentTimeMillis()
        val localAddress: java.net.InetAddress? get() = socket.localAddress
        val remoteAddress: java.net.InetAddress? get() = socket.inetAddress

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

        /** What a member's link starts with: which key this end is on, its device list's digest, and where it and the members it is linked to are. */
        fun begin() {
            if (verified) garden.keys.stateMessage()?.let { send(SecureChannel.KEYS, it) }
            send(DeviceListSync.CHANNEL, sync.hello())
            if (verified) send(SecureChannel.KEYS, hereMessage())
        }

        fun read() {
            try {
                if (admitted) begin()
                while (true) {
                    val frame = channel.receive()
                    if (retired) break
                    // On probation: only proofs (and why it closes) are heard. Anything else first
                    // (its key or its device list) is an app from before proofs, which shows none:
                    // taken by the older rule if it may be, its frame then heard as a member's;
                    // turned away at once if not.
                    if (!admitted) {
                        val type = frame.body.firstOrNull()
                        when {
                            frame.channel == SecureChannel.KEYS && (type == GardenKeys.PROOFS || type == GardenKeys.NO) -> {
                                keys(this, frame.body)
                                continue
                            }
                            frame.channel != SecureChannel.KEYS && frame.channel != DeviceListSync.CHANNEL -> continue
                            !joinedSince(this) -> {
                                refuse(this, Refusal.UNPROVEN)
                                continue
                            }
                        }
                    }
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
        /** How long a device no one here knows has to show it was let in. */
        const val PROBATION_MS = 10_000L
        /** Two links to the same member made closer together than this crossed on the way. */
        private const val CROSSING_MS = 5_000L
        private val PING = "ping".toByteArray(Charsets.US_ASCII)
    }
}
