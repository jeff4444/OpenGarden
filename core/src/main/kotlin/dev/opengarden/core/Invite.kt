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

/**
 * How a device joins a garden: one scan. The code on screen is one of two things, and the
 * scanning device can tell which from its first characters.
 *
 * - An [Invite], shown by a device that is already in the garden. It carries the garden key and
 *   where to reach that device, so the device that scans it joins at once.
 * - A [JoinRequest], shown by a device that wants to join (a Mac has no convenient camera, so a
 *   new Mac shows this and a phone in the garden scans it). It carries a one-time key and where
 *   to reach the new device; the member that scans it connects and hands the garden key over,
 *   sealed with the one-time key.
 *
 * Either way the person does one thing, and the code never leaves the two screens: whoever can
 * see the code can join, so it is shown only while pairing and (for a request) works only once.
 */
@Serializable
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

    fun encode(): String = PREFIX + json.encodeToString(this).toByteArray(Charsets.UTF_8).toBase64Url()

    companion object {
        const val PREFIX = "OG1."

        fun create(garden: GardenKey, from: DeviceRecord, hosts: List<String>, port: Int) =
            Invite(garden.export().toBase64Url(), from.id, from.name, hosts, port)

        fun decode(text: String): Invite? = decodeAfter(text, PREFIX)
    }
}

@Serializable
data class JoinRequest(
    /** A key made for this one request, base64url; the garden key comes back sealed with it. */
    val oneTimeKey: String,
    /** The device asking to join, as it describes itself. */
    val device: DeviceRecord,
    val hosts: List<String> = emptyList(),
    val port: Int = 0,
) {
    fun key(): ByteArray = oneTimeKey.base64UrlToBytes()

    fun encode(): String = PREFIX + json.encodeToString(this).toByteArray(Charsets.UTF_8).toBase64Url()

    companion object {
        const val PREFIX = "OGJ1."

        fun create(device: DeviceRecord, hosts: List<String>, port: Int) =
            JoinRequest(Crypto.randomBytes(32).toBase64Url(), device, hosts, port)

        fun decode(text: String): JoinRequest? = decodeAfter(text, PREFIX)
    }
}

private val json = Json { ignoreUnknownKeys = true }

private inline fun <reified T> decodeAfter(text: String, prefix: String): T? {
    val trimmed = text.trim()
    if (!trimmed.startsWith(prefix)) return null
    return runCatching {
        json.decodeFromString<T>(trimmed.removePrefix(prefix).base64UrlToBytes().toString(Charsets.UTF_8))
    }.getOrNull()
}
