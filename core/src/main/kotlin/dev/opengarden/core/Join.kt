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

/**
 * Joining the way a device without a handy camera does it (a Mac): the new device shows a
 * [JoinRequest] and waits; a member scans it, connects, and hands over the garden.
 *
 * The conversation is an ordinary [SecureChannel], keyed by the request's one-time key instead
 * of a garden key, so only the device that showed the code and the one that scanned it can
 * take part. The member sends the garden key and the device list; the new device answers that it
 * has them. Nothing else is said, and the one-time key is never used again.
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
    ) {
        fun garden(device: DeviceRecord): Garden {
            val key = GardenKey(key.base64UrlToBytes())
            return when {
                v == null -> Garden.open(key, device, records)
                g == null -> Garden.welcomed(device, records, KeyEntry(0, key, null, null, null, confirmed = false), gardenId = null)
                else -> Garden.welcomed(device, records, KeyEntry(g, key, creator, members, sig, sealed = s == true), garden)
            }
        }
    }

    /** What the new device has after a member let it in. */
    class Joined(val garden: Garden, val memberHost: String, val memberPort: Int)

    /** The new device, listening for the member that scans [request]. */
    class Waiting internal constructor(val request: JoinRequest, private val server: ServerSocket) : Closeable {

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
                    val garden = welcome.garden(request.device)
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

    /** On the new device: makes the code to show. [device] is how it will describe itself. */
    fun wait(device: DeviceRecord, hosts: List<String>): Waiting {
        val server = ServerSocket(0)
        return Waiting(JoinRequest.create(device, hosts, server.localPort), server)
    }

    /**
     * On a member that scanned [request]: lets the device in. [nodePort] is where this member's
     * [Node] listens, so the new device can link to it straight away. Returns the new device's
     * record, already in this member's list; throws [IOException] if the device can't be reached.
     */
    fun admit(request: JoinRequest, garden: Garden, nodePort: Int, timeoutMs: Int = TIMEOUT_MS): DeviceRecord {
        var last: IOException = IOException("the code has no address in it")
        for (host in request.hosts) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, request.port), timeoutMs)
                socket.soTimeout = timeoutMs
                val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), GardenKey(request.key()), garden.selfId, initiator = true)
                val now = garden.keys.current
                val known = now.confirmed && garden.keys.knownGardenId() != null
                val welcome = Welcome(
                    now.key.export().toBase64Url(), garden.registry.snapshot(), nodePort,
                    v = 2,
                    garden = garden.keys.knownGardenId(),
                    g = now.generation.takeIf { known },
                    creator = now.creator,
                    members = now.members,
                    sig = now.signature,
                    s = now.sealed.takeIf { known },
                )
                channel.send(CHANNEL, json.encodeToString(welcome).toByteArray(Charsets.UTF_8))
                val answer = channel.receive()
                if (answer.channel != CHANNEL || !answer.body.contentEquals(OK)) throw IOException("the device didn't confirm")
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
    private val OK = "ok".toByteArray(Charsets.US_ASCII)
    private val json = Json { ignoreUnknownKeys = true }
}
