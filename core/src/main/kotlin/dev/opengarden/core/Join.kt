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

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Joining the way a device without a handy camera does it (a Mac): the new device shows a
 * [JoinRequest] and waits; a member scans it, connects, and hands over the garden.
 *
 * The conversation is an ordinary [SecureChannel], keyed by the request's one-time key instead
 * of a garden key, so only the device that showed the code and the one that scanned it can
 * take part. The member sends the garden key and the device list; the new device answers that it
 * has them. Nothing else is said, and the one-time key is never used again.
 *
 * Since 1.0.0-beta.4 the new device also says which identity key it holds, and the member signs a
 * proof that it let that device in by that code ([AdmissionProof]), which the device shows every
 * member. Either end may be an older version that says neither: then there is no proof, and the
 * device is let in as before only while the garden has members that make none ([GardenKeys.strict]).
 */
object Join {
    const val CHANNEL = 4

    /**
     * What a member sends. An older member sends only the key, the list and its port; one that
     * can change keys (`v` 2) also says which key it is and the garden's name, when it knows them.
     */
    @Serializable
    private data class Welcome(
        val key: String,
        @Serializable(with = ReadableRecords::class) val records: List<DeviceRecord>,
        val port: Int,
        val v: Int? = null,
        val garden: String? = null,
        val g: Int? = null,
        val creator: String? = null,
        val members: Map<String, String>? = null,
        val sig: String? = null,
        /** Whether the key is [KeyEntry.sealed]; absent from versions before it. */
        val s: Boolean? = null,
        /** The new device's proof of admission, for a device that said its identity (1.0.0-beta.4). */
        val admission: AdmissionProof? = null,
        /** Answer with your identity ([Identified]) rather than `ok`: a member that makes proofs, letting in a device that showed a code. */
        val ask: Boolean? = null,
    ) {
        /** The garden as the new device [device], with [identity], has it: with [proof] if the member made one. */
        fun garden(device: DeviceRecord, identity: Identity, proof: AdmissionProof? = admission): Garden {
            val key = GardenKey(key.base64UrlToBytes())
            return when {
                v == null -> Garden.welcomed(device, records, KeyEntry(0, key, null, null, null), gardenId = null, identity = identity)
                g == null -> Garden.welcomed(device, records, KeyEntry(0, key, null, null, null, confirmed = false), gardenId = null, identity = identity, proof = proof)
                else -> Garden.welcomed(device, records, KeyEntry(g, key, creator, members, sig, sealed = s == true), garden, identity, proof)
            }
        }
    }

    /** What a new device answers a member that asks ([Welcome.ask]): the identity it holds. */
    @Serializable
    private data class Identified(val identity: String)

    /** Then the member's proof that it let it in. */
    @Serializable
    private data class Admitted(val admission: AdmissionProof)

    /** What the new device has after a member let it in. */
    class Joined(val garden: Garden, val memberHost: String, val memberPort: Int)

    /**
     * What a member sends a device it lets in: the key in use, the list, where its node listens,
     * what it knows of the key, and the device's proof of admission or a request for its identity.
     */
    private fun welcome(garden: Garden, nodePort: Int, admission: AdmissionProof? = null, ask: Boolean = false): Welcome {
        val now = garden.keys.current
        val known = now.confirmed && garden.keys.knownGardenId() != null
        return Welcome(
            now.key.export().toBase64Url(), garden.registry.snapshot(), nodePort,
            v = 3,
            garden = garden.keys.knownGardenId(),
            g = now.generation.takeIf { known },
            creator = now.creator,
            members = now.members,
            sig = now.signature,
            s = now.sealed.takeIf { known },
            admission = admission,
            ask = ask.takeIf { it },
        )
    }

    /**
     * What a device that scanned an invite says first: how it describes itself, and (1.0.0-beta.4)
     * its identity, or that it only wants to see the garden's devices ([peek]) before its person
     * says whether to merge their own garden into this one.
     */
    @Serializable
    private data class Hello(val device: DeviceRecord, val identity: String? = null, val peek: Boolean? = null)

    /** What a member's code leads to, before the person says whether to merge with it: the garden's name and devices. */
    class Preview(val gardenId: String?, val devices: List<DeviceRecord>)

    /**
     * A member's invite (an `OG2.` code) and the listener behind it: one device may join through
     * it, while it is kept ([keep]) and for [KEPT_MS] after, and then it is closed and its key
     * forgotten (security #14). [admitted] is told who joined, once the device has the garden,
     * with its proof of admission if it said its identity; it puts the device in the list. Only
     * the key in the code opens the channel the garden is handed over, so whoever sees the code
     * later has nothing.
     */
    class Hosting internal constructor(
        private val garden: Garden,
        private val nodePort: Int,
        val hosts: List<String>,
        private val admitted: (DeviceRecord, AdmissionProof?) -> Unit,
    ) : Closeable {
        private val key = Crypto.randomBytes(GardenKey.SIZE)
        private val invite = AdmissionProof.inviteId(key)
        private val server = ServerSocket(0)
        @Volatile private var until = System.currentTimeMillis() + KEPT_MS

        /** What to show, as a QR code. */
        val code: String = Invite.oneTime(key, checkNotNull(garden.self) { "no record of this device" }, hosts, server.localPort).encode()

        /** Whether a device may still join through it. */
        val open: Boolean get() = !server.isClosed && System.currentTimeMillis() < until

        init {
            thread(name = "garden-hosting", isDaemon = true) { serve() }
            thread(name = "garden-hosting-ends", isDaemon = true) {
                while (!server.isClosed) {
                    runCatching { Thread.sleep(1_000) }
                    if (System.currentTimeMillis() >= until) close()
                }
            }
        }

        /** The code is still shown: it stays good for [KEPT_MS] more. */
        fun keep() {
            until = System.currentTimeMillis() + KEPT_MS
        }

        private fun serve() {
            val oneTime = GardenKey(key)
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                try {
                    socket.soTimeout = TIMEOUT_MS
                    val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), oneTime, garden.selfId, initiator = false)
                    val first = channel.receive()
                    if (first.channel != CHANNEL) continue
                    val hello = json.decodeFromString<Hello>(first.body.toString(Charsets.UTF_8))
                    if (!hello.device.wellFormed() || hello.device.id == garden.selfId || garden.registry.removed(hello.device.id)) continue
                    // Only a look at the garden's devices, for the person to say whether to merge: no key, and the code stays good.
                    if (hello.peek == true) {
                        // Names and kinds: not the earbuds' keys or anything else a record's details hold.
                        val shown = garden.registry.devices().map { it.copy(details = emptyMap(), features = emptySet(), sig = null) }
                        val preview = welcome(garden, nodePort).copy(key = "", records = shown, members = null, sig = null)
                        channel.send(CHANNEL, json.encodeToString(preview).toByteArray(Charsets.UTF_8))
                        continue
                    }
                    // A version that makes no proof, joining a garden where every member shows one: it couldn't link.
                    if (hello.identity == null && garden.keys.strict()) continue
                    val proof = hello.identity?.let { garden.keys.letIn(hello.device.id, it, invite) }
                    channel.send(CHANNEL, json.encodeToString(welcome(garden, nodePort, proof)).toByteArray(Charsets.UTF_8))
                    val answer = channel.receive()
                    if (answer.channel != CHANNEL || !answer.body.contentEquals(OK)) continue
                    // Used: nobody else joins with this code.
                    close()
                    admitted(hello.device.copy(details = emptyMap(), features = emptySet()), proof)
                } catch (e: Exception) {
                    // Not a device holding the code; wait for one that does.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            key.fill(0)
        }
    }

    /** On a member: an invite another device can join through (see [Hosting]). */
    fun host(garden: Garden, nodePort: Int, hosts: List<String>, admitted: (DeviceRecord, AdmissionProof?) -> Unit): Hosting =
        Hosting(garden, nodePort, hosts, admitted)

    /**
     * On the device that scanned [invite] (an `OG2.` code): connects to the member that shows it,
     * says how it describes itself ([device]) and the [identity] it holds, and is handed the garden.
     * Throws [IOException] if the member can't be reached or the code isn't good any more.
     */
    fun accept(invite: Invite, device: DeviceRecord, identity: Identity = Identity.create(), timeoutMs: Int = TIMEOUT_MS): Joined {
        require(invite.oneTime) { "an invite with the garden key in it is joined as before" }
        var last = IOException("the code has no address in it")
        val oneTime = GardenKey(invite.key.base64UrlToBytes())
        for (host in invite.hosts) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, invite.port), timeoutMs)
                socket.soTimeout = timeoutMs
                val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), oneTime, device.id, initiator = true)
                channel.send(CHANNEL, json.encodeToString(Hello(device, identity.publicKey)).toByteArray(Charsets.UTF_8))
                val frame = channel.receive()
                if (frame.channel != CHANNEL) throw IOException("the member didn't welcome this device")
                val welcome = json.decodeFromString<Welcome>(frame.body.toString(Charsets.UTF_8))
                // A proof of another code, or for another device, is no proof.
                val proof = welcome.admission?.takeIf { it.invite == AdmissionProof.inviteId(oneTime.export()) }
                val garden = welcome.garden(device, identity, proof)
                channel.send(CHANNEL, OK)
                return Joined(garden, host, welcome.port)
            } catch (e: IOException) {
                last = e
            } catch (e: Exception) {
                last = IOException("the member's answer couldn't be read", e)
            } finally {
                runCatching { socket.close() }
            }
        }
        throw last
    }

    /**
     * On a device already in a garden that scanned [invite]: the garden the code is for, and its
     * devices, without joining it, so its person can say whether to merge the two. The code stays
     * good. A member on a version before merges hands its whole welcome over: only the list is read
     * of it, and the device doesn't say it has it, so it isn't let in.
     */
    fun peek(invite: Invite, device: DeviceRecord, timeoutMs: Int = TIMEOUT_MS): Preview {
        require(invite.oneTime) { "only a one-time code can be looked at" }
        var last = IOException("the code has no address in it")
        val oneTime = GardenKey(invite.key.base64UrlToBytes())
        for (host in invite.hosts) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, invite.port), timeoutMs)
                socket.soTimeout = timeoutMs
                val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), oneTime, device.id, initiator = true)
                // Only what the other garden's screen needs to name this device.
                val named = device.copy(details = emptyMap(), features = emptySet(), sig = null)
                channel.send(CHANNEL, json.encodeToString(Hello(named, peek = true)).toByteArray(Charsets.UTF_8))
                val frame = channel.receive()
                if (frame.channel != CHANNEL) throw IOException("the member didn't answer")
                val welcome = json.decodeFromString<Welcome>(frame.body.toString(Charsets.UTF_8))
                return Preview(welcome.garden, welcome.records.filter { !it.removed })
            } catch (e: IOException) {
                last = e
            } catch (e: Exception) {
                last = IOException("the member's answer couldn't be read", e)
            } finally {
                runCatching { socket.close() }
            }
        }
        throw last
    }

    /** The new device, listening for the member that scans [request]. It will hold [identity]. */
    class Waiting internal constructor(val request: JoinRequest, private val server: ServerSocket, private val identity: Identity) : Closeable {

        /** Waits for a member. Throws [IOException] if [close] is called first. */
        fun await(): Joined {
            val oneTime = GardenKey(request.key())
            while (true) {
                val socket = server.accept()
                try {
                    socket.soTimeout = TIMEOUT_MS
                    val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), oneTime, request.device.id, initiator = false)
                    val frame = channel.receive()
                    if (frame.channel != CHANNEL) continue
                    val welcome = json.decodeFromString<Welcome>(frame.body.toString(Charsets.UTF_8))
                    val garden = if (welcome.ask == true) {
                        // A member that makes proofs: say who this device is, and take its proof.
                        channel.send(CHANNEL, json.encodeToString(Identified(identity.publicKey)).toByteArray(Charsets.UTF_8))
                        val next = channel.receive()
                        if (next.channel != CHANNEL) continue
                        val proof = json.decodeFromString<Admitted>(next.body.toString(Charsets.UTF_8)).admission
                        welcome.garden(request.device, identity, proof.takeIf { it.invite == AdmissionProof.inviteId(request.key()) })
                    } else {
                        welcome.garden(request.device, identity)
                    }
                    channel.send(CHANNEL, OK)
                    close()
                    return Joined(garden, socket.inetAddress.hostAddress ?: "", welcome.port)
                } catch (e: Exception) {
                    // Not the member we're waiting for; keep listening.
                } finally {
                    runCatching { socket.close() }
                }
                if (server.isClosed) throw IOException("stopped waiting")
            }
        }

        override fun close() {
            runCatching { server.close() }
        }
    }

    /** On the new device: makes the code to show. [device] is how it will describe itself, [identity] the key it will hold. */
    fun wait(device: DeviceRecord, hosts: List<String>, identity: Identity = Identity.create()): Waiting {
        val server = ServerSocket(0)
        return Waiting(JoinRequest.create(device, hosts, server.localPort), server, identity)
    }

    /** The device that was too old to make a proof of admission, in a garden where every member must show one. */
    class TooOldException : IOException("the device runs a version that can't join this garden")

    /**
     * On a member that scanned [request]: lets the device in. [nodePort] is where this member's
     * [Node] listens, so the new device can link to it straight away. Returns the new device's
     * record, already in this member's list, with its proof of admission kept; throws
     * [IOException] if the device can't be reached ([TooOldException] if it is too old to join).
     */
    fun admit(request: JoinRequest, garden: Garden, nodePort: Int, timeoutMs: Int = TIMEOUT_MS): DeviceRecord {
        var last: IOException = IOException("the code has no address in it")
        for (host in request.hosts) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, request.port), timeoutMs)
                socket.soTimeout = timeoutMs
                val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), GardenKey(request.key()), garden.selfId, initiator = true)
                channel.send(CHANNEL, json.encodeToString(welcome(garden, nodePort, ask = true)).toByteArray(Charsets.UTF_8))
                val answer = channel.receive()
                if (answer.channel != CHANNEL) throw IOException("the device didn't confirm")
                val proof = if (answer.body.contentEquals(OK)) {
                    // An older device: it says nothing of who it is.
                    if (garden.keys.strict()) throw TooOldException()
                    null
                } else {
                    val identity = runCatching { json.decodeFromString<Identified>(answer.body.toString(Charsets.UTF_8)).identity }.getOrNull()
                        ?: throw IOException("the device didn't say who it is")
                    val proof = garden.keys.letIn(request.device.id, identity, AdmissionProof.inviteId(request.key()))
                    channel.send(CHANNEL, json.encodeToString(Admitted(proof)).toByteArray(Charsets.UTF_8))
                    val ok = channel.receive()
                    if (ok.channel != CHANNEL || !ok.body.contentEquals(OK)) throw IOException("the device didn't confirm")
                    proof
                }
                proof?.let(garden.keys::keep)
                return garden.registry.put(request.device)
            } catch (e: IOException) {
                last = e
            } finally {
                runCatching { socket.close() }
            }
        }
        throw last
    }

    private const val TIMEOUT_MS = 5_000

    /** How long an invite stays good after it was last shown (the screens ask again every few seconds). */
    const val KEPT_MS = 60_000L
    private val OK = "ok".toByteArray(Charsets.US_ASCII)
    private val json = Json { ignoreUnknownKeys = true }
}
