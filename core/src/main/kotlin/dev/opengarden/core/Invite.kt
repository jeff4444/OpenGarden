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

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * How a device joins a garden: one scan. The code on screen is one of two things, and the
 * scanning device can tell which from its first characters.
 *
 * - An [Invite], shown by a device that is already in the garden. It carries the garden key and
 *   where to reach that device, so the device that scans it joins at once.
 * - A [JoinRequest], shown by a device that wants to join (a Mac has no convenient camera, so a
 *   new Mac shows this and a phone in the garden scans it). It carries a one-time key and where
 *   to reach the new device; the member that scans it connects and hands the garden key over,
 *   sealed with the one-time key (see [Join]).
 *
 * Either way the person does one thing, and the code never leaves the two screens: whoever can
 * see the code can join, so it is shown only while pairing and (for a request) works only once.
 *
 * Both are packed as tightly as they go (see docs/PROTOCOL.md), because a code with fewer squares
 * is read sooner and from further away.
 */
data class Invite(
    /** The garden key, base64url. */
    val key: String,
    /** The device showing the code. */
    val fromId: String,
    val fromName: String,
    /** Where to reach it on the local network: names and addresses to try in order, and the port. */
    val hosts: List<String> = emptyList(),
    val port: Int = 0,
) {
    fun gardenKey() = GardenKey(key.base64UrlToBytes())

    fun encode(): String = PREFIX + Packer().apply {
        bytes(key.base64UrlToBytes(), GardenKey.SIZE)
        bytes(fromId.hexToBytes(), ID)
        port(port)
        hosts(hosts)
        text(fromName)
    }.done().toBase64Url()

    companion object {
        const val PREFIX = "OG1."

        fun create(garden: GardenKey, from: DeviceRecord, hosts: List<String>, port: Int) =
            Invite(garden.export().toBase64Url(), from.id, from.name, hosts, port)

        fun decode(text: String): Invite? = unpack(text, PREFIX) {
            Invite(key = bytes(GardenKey.SIZE).toBase64Url(), fromId = bytes(ID).toHex(), port = port(), hosts = hosts(), fromName = text())
        }
    }
}

data class JoinRequest(
    /** A key made for this one request, base64url; the garden key comes back sealed with it. */
    val oneTimeKey: String,
    /** The device asking to join, as it describes itself: its id, kind, name, model and system. */
    val device: DeviceRecord,
    val hosts: List<String> = emptyList(),
    val port: Int = 0,
) {
    fun key(): ByteArray = oneTimeKey.base64UrlToBytes()

    fun encode(): String = PREFIX + Packer().apply {
        bytes(key(), GardenKey.SIZE)
        bytes(device.id.hexToBytes(), ID)
        byte(device.kind.ordinal)
        port(port)
        hosts(hosts)
        text(device.name)
        text(device.model)
        text(device.system)
    }.done().toBase64Url()

    companion object {
        const val PREFIX = "OGJ1."

        fun create(device: DeviceRecord, hosts: List<String>, port: Int) =
            JoinRequest(Crypto.randomBytes(GardenKey.SIZE).toBase64Url(), device, hosts, port)

        fun decode(text: String): JoinRequest? = unpack(text, PREFIX) {
            val key = bytes(GardenKey.SIZE).toBase64Url()
            val id = bytes(ID).toHex()
            val kind = DeviceKind.entries[byte()]
            val port = port()
            val hosts = hosts()
            JoinRequest(key, DeviceRecord(id = id, kind = kind, name = text(), model = text(), system = text()), hosts, port)
        }
    }
}

private const val ID = 16
/** Bumped if the layout of either code changes. */
private const val LAYOUT = 1
private const val PACKED_IPV4 = 0x80 or 4

private class Packer {
    private val out = ByteArrayOutputStream().apply { write(LAYOUT) }

    fun byte(value: Int) = out.write(value)

    fun bytes(value: ByteArray, size: Int) {
        require(value.size == size) { "expected $size bytes, got ${value.size}" }
        out.write(value)
    }

    fun port(value: Int) {
        require(value in 0..0xFFFF) { "port out of range" }
        out.write(value shr 8)
        out.write(value and 0xFF)
    }

    /** At most 127 bytes of text; a name longer than that is cut at a character. */
    fun text(value: String) {
        var cut = value
        while (cut.toByteArray(Charsets.UTF_8).size > 127) cut = cut.dropLast(1)
        val encoded = cut.toByteArray(Charsets.UTF_8)
        out.write(encoded.size)
        out.write(encoded)
    }

    /** Addresses like 192.168.1.20 take four bytes; names are written out. */
    fun hosts(values: List<String>) {
        require(values.size <= 255) { "too many addresses" }
        out.write(values.size)
        for (host in values) {
            val quad = host.split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 && it == n.toString() } }
            if (quad != null && quad.all { it != null }) {
                out.write(PACKED_IPV4)
                quad.forEach { out.write(it!!) }
            } else {
                text(host)
            }
        }
    }

    fun done(): ByteArray = out.toByteArray()
}

private class Unpacker(bytes: ByteArray) {
    private val input = ByteBuffer.wrap(bytes)

    fun byte(): Int = input.get().toInt() and 0xFF
    fun bytes(size: Int): ByteArray = ByteArray(size).also { input.get(it) }
    fun port(): Int = (byte() shl 8) or byte()
    fun text(): String = text(byte())
    fun hosts(): List<String> = List(byte()) {
        val length = byte()
        if (length == PACKED_IPV4) bytes(4).joinToString(".") { (it.toInt() and 0xFF).toString() } else text(length)
    }
    fun finished(): Boolean = !input.hasRemaining()

    private fun text(length: Int): String {
        require(length <= 127) { "bad length" }
        return bytes(length).toString(Charsets.UTF_8)
    }
}

/** Reads a code of the given kind, or null for anything else: another kind, a web address, damage. */
private fun <T> unpack(text: String, prefix: String, read: Unpacker.() -> T): T? {
    val trimmed = text.trim()
    if (!trimmed.startsWith(prefix)) return null
    return runCatching {
        val unpacker = Unpacker(trimmed.removePrefix(prefix).base64UrlToBytes())
        require(unpacker.byte() == LAYOUT) { "a layout this version doesn't know" }
        unpacker.read().also { require(unpacker.finished()) { "more than a code" } }
    }.getOrNull()
}
