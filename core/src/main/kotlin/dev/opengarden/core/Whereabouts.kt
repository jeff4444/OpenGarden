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
 * Where each member was last heard to be: the addresses it says it listens on, the one a link
 * with it came from, and its port. Members tell each other on every link ([Here]): where they
 * are themselves, and where the members they are linked to are. A member that isn't linked to
 * another it knows calls it there ([Member]), so two members that can reach each other end up
 * linked even if the network's own finding (Bonjour) never shows them to each other: a router
 * that drops it, a PC whose firewall hides it, a device that was away when the other arrived.
 *
 * Only members are kept or called: a device the garden's keys don't know is never dialled.
 * Kept in a file of its own beside the garden, so a device that comes back after a while can
 * still call the others where they were.
 */
class Whereabouts {
    /** Where a member was, by whose clock [at] it was heard (this device's). */
    @Serializable
    data class Place(val hosts: List<String>, val port: Int, val at: Long)

    private val places = HashMap<String, Place>()

    /** Notes that [id] listens on [port] at [hosts], heard at [at]. False if that was known already, or is older than what is. */
    @Synchronized
    fun put(id: String, hosts: List<String>, port: Int, at: Long = System.currentTimeMillis()): Boolean {
        if (!DeviceText.ID.matches(id) || port !in 1..0xFFFF) return false
        val good = hosts.map { it.trim() }.filter(::sane).distinct().take(MAX_HOSTS)
        if (good.isEmpty()) return false
        val old = places[id]
        if (old != null && old.at > at) return false
        if (old != null && old.port == port && old.hosts == good) {
            places[id] = old.copy(at = at)
            return false
        }
        places[id] = Place(good, port, at)
        return true
    }

    @Synchronized
    fun get(id: String): Place? = places[id]

    @Synchronized
    fun all(): Map<String, Place> = HashMap(places)

    /** Forgets every device but [keep]. */
    @Synchronized
    fun retain(keep: Set<String>) {
        places.keys.retainAll(keep)
    }

    @Synchronized
    fun encode(): String = json.encodeToString(HashMap(places))

    @Synchronized
    fun restore(text: String) {
        val read = runCatching { json.decodeFromString<Map<String, Place>>(text) }.getOrNull() ?: return
        for ((id, place) in read) put(id, place.hosts, place.port, place.at)
    }

    companion object {
        private const val MAX_HOSTS = 8
        private val json = Json { ignoreUnknownKeys = true }

        /** An address or a host name, never a URL or anything with spaces in it. */
        private fun sane(host: String): Boolean =
            host.length in 1..253 && host.all { it.isLetterOrDigit() || it in ".:-_%" }
    }
}

/**
 * Where the sender is and where the members it is linked to are (message [GardenKeys.HERE]):
 * said on every link once both ends are members, and again every so often.
 */
@Serializable
internal data class Here(
    /** The sender's addresses on its networks, the best first. */
    val hosts: List<String> = emptyList(),
    /** The port its node listens on. */
    val port: Int = 0,
    /** The members it is linked to now, each where it was last heard to be. */
    val linked: Map<String, Whereabouts.Place> = emptyMap(),
)

/** How this device's link with another member stands, and why it isn't there when it isn't. */
data class LinkHealth(
    val state: State,
    /** For [State.REFUSED_HERE] and [State.REFUSED_THERE]: why, in one of [Refusal]'s words. */
    val why: String? = null,
    /** Since when it has been so, by this device's clock (0 if not known). */
    val since: Long = 0,
) {
    enum class State {
        /** Linked, on the same key. */
        LINKED,
        /** Linked, but on a different key: one of them is catching up. */
        OTHER_KEY,
        /** Not linked: it was called where it was last and didn't answer. */
        UNREACHABLE,
        /** Not linked: nothing says where it is on this network. */
        NOT_FOUND,
        /** Not linked: this device turned it away ([why]). */
        REFUSED_HERE,
        /** Not linked: it turned this device away ([why]). */
        REFUSED_THERE,
        /** Not linked: the two hold no garden key in common (one fell too far behind, or another garden). */
        NO_KEY_IN_COMMON,
    }
}
