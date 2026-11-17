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
 * How two members make their device lists the same, on channel [CHANNEL] of a link.
 *
 * Each end opens by saying its list's digest. An end that hears a digest different from its own
 * sends its whole list (lists are a handful of records); the other merges it, and the later change
 * to each record wins on both sides (see [Registry]). After that, each end sends a record when it
 * changes. What a member learns from one link it passes on over its others, so a change reaches
 * devices that aren't linked to where it was made.
 */
class DeviceListSync(private val registry: Registry) {

    @Serializable
    private data class Message(val digest: String? = null, @Serializable(with = ReadableRecords::class) val records: List<DeviceRecord>? = null)

    /** What came of a message: the records that changed here, and what to send back, if anything. */
    class Outcome(val changed: List<DeviceRecord>, val reply: ByteArray?)

    /** The first thing to send on a new link. */
    fun hello(): ByteArray = encode(Message(digest = registry.digest()))

    /** Tells the other end about records that changed here. */
    fun announce(records: List<DeviceRecord>): ByteArray = encode(Message(records = records))

    /** A message from the other end of the link to [from] (see [RecordSource]). */
    fun received(body: ByteArray, from: RecordSource? = null): Outcome {
        val message = runCatching { json.decodeFromString<Message>(body.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return Outcome(emptyList(), null)
        val changed = message.records?.let { registry.merge(it, from) } ?: emptyList()
        val reply = message.digest
            ?.takeIf { it != registry.digest() }
            ?.let { announce(registry.snapshot()) }
        return Outcome(changed, reply)
    }

    private fun encode(message: Message) = json.encodeToString(message).toByteArray(Charsets.UTF_8)

    companion object {
        const val CHANNEL = 1
        private val json = Json { ignoreUnknownKeys = true }
    }
}
