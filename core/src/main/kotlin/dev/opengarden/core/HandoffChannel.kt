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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What members tell each other about earbuds over the garden's links, for hand-off: the same
 * four words a beacon carries ([Beacon.State]), but at once and to exactly the garden's devices.
 * Beacons remain for devices with no link between them.
 *
 * Whoever holds a pair of earbuds keeps saying so, once a second, so that a member that stops
 * hearing it (the link dropped, the app died) stops believing it. On channel [CHANNEL] each
 * message is `{"e": earbuds, "s": state}`; no state means "nothing to say about them any more".
 */
class HandoffChannel(
    private val member: Member,
    /** A member said [state] (or, with null, stopped saying anything) about [earbuds]. */
    private val heard: (member: String, kind: DeviceKind, earbuds: String, state: Beacon.State?, tag: String?) -> Unit,
) : Member.Feature {

    override val channel: Int get() = CHANNEL

    @Serializable
    /** [t]: how the earbuds name the device saying this ([HandoffEngine.ownTag]); left out by older versions. */
    private data class Word(val e: String, val s: String? = null, val t: String? = null)

    private val saying = ConcurrentHashMap<String, Beacon.State>()
    private val tags = ConcurrentHashMap<String, String>()
    private val spokenOf = ConcurrentHashMap<String, MutableSet<String>>()
    private val repeating = Executors.newSingleThreadScheduledExecutor { Thread(it, "handoff-say").apply { isDaemon = true } }

    init {
        repeating.scheduleWithFixedDelay({ runCatching { saying.forEach { (earbuds, state) -> send(null, earbuds, state) } } }, 1, 1, TimeUnit.SECONDS)
    }

    /** Says [state] about [earbuds] to every linked member, and keeps saying it; null stops. */
    fun say(earbuds: String, state: Beacon.State?, tag: String? = null) {
        if (state == null) saying.remove(earbuds) else saying[earbuds] = state
        if (tag != null) tags[earbuds] = tag
        send(null, earbuds, state)
    }

    override fun linked(member: String) {
        saying.forEach { (earbuds, state) -> send(member, earbuds, state) }
    }

    override fun unlinked(member: String) {
        spokenOf.remove(member)?.forEach { earbuds -> heard(member, kind(member), earbuds, null, null) }
    }

    override fun received(member: String, body: ByteArray) {
        val word = runCatching { json.decodeFromString<Word>(body.toString(Charsets.UTF_8)) }.getOrNull() ?: return
        val state = word.s?.let { name -> Beacon.State.entries.firstOrNull { it.name == name } }
        if (state != null) spokenOf.getOrPut(member) { ConcurrentHashMap.newKeySet() }.add(word.e)
        heard(member, kind(member), word.e, state, word.t)
    }

    fun close() {
        repeating.shutdownNow()
    }

    private fun kind(id: String): DeviceKind = member.state.devices.firstOrNull { it.id == id }?.kind ?: DeviceKind.PHONE

    private fun send(to: String?, earbuds: String, state: Beacon.State?) {
        val body = json.encodeToString(Word(earbuds, state?.name, tags[earbuds])).toByteArray(Charsets.UTF_8)
        if (to == null) member.sendAll(CHANNEL, body) else member.send(to, CHANNEL, body)
    }

    companion object {
        const val CHANNEL = 3
        private val json = Json { ignoreUnknownKeys = true }
    }
}
