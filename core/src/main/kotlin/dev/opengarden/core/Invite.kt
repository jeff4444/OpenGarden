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
 * - An [Invite], shown by a device that is already in the garden. It carries a key made for this
 *   one invite and where to reach that device: the device that scans it connects, and is handed
 *   the garden over a channel sealed with that key ([Join.accept]). The garden key itself is never
 *   in it (since 1.0.0-beta.3, `OG2.`; before, `OG1.` codes carried the garden key, so a photo of
 *   one was membership for as long as the garden kept that key: they are still read, never made).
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
    /** With [oneTime], the key made for this invite alone; else (an `OG1.` code) the garden key. Base64url. */
    val key: String,
    /** The device showing the code. */
    val fromId: String,
    val fromName: String,
    /**
     * Where to reach it on the local network: names and addresses to try in order, and the port:
     * with [oneTime], where it hands over the garden ([Join.host]); else its garden node.
     */
    val hosts: List<String> = emptyList(),
    val port: Int = 0,
    /** The code holds a one-time key (`OG2.`), not the garden key (`OG1.`). */
    val oneTime: Boolean = false,
) {
    /** The garden key of an `OG1.` code. */
    fun gardenKey() = GardenKey(key.base64UrlToBytes())

    fun encode(): String = (if (oneTime) PREFIX else OLD_PREFIX) + Packer().apply {
        bytes(key.base64UrlToBytes(), GardenKey.SIZE)
        bytes(fromId.hexToBytes(), ID)
        port(port)
        hosts(hosts)
        text(fromName)
    }.done().toBase64Url()

    companion object {
        /** The code made since 1.0.0-beta.3: a one-time key. */
        const val PREFIX = "OG2."
        /** The code made before: the garden key itself. Still read, so an older device's code can be scanned. */
        const val OLD_PREFIX = "OG1."

        /** An `OG1.` code, with the garden key in it: never shown any more, kept for tests and older devices' codes. */
        fun create(garden: GardenKey, from: DeviceRecord, hosts: List<String>, port: Int) =
            Invite(garden.export().toBase64Url(), from.id, from.name, hosts, port)

        /** An `OG2.` code: [key] made for it alone, [port] where [Join.host] listens. */
        internal fun oneTime(key: ByteArray, from: DeviceRecord, hosts: List<String>, port: Int) =
            Invite(key.toBase64Url(), from.id, from.name, hosts, port, oneTime = true)

        fun decode(text: String): Invite? =
            unpack(text, PREFIX) { read(oneTime = true) } ?: unpack(text, OLD_PREFIX) { read(oneTime = false) }

        private fun Unpacker.read(oneTime: Boolean) =
            Invite(key = bytes(GardenKey.SIZE).toBase64Url(), fromId = bytes(ID).toHex(), port = port(), hosts = hosts(), fromName = text(), oneTime = oneTime)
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
