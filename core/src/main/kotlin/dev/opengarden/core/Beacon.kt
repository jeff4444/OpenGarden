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

import java.nio.ByteBuffer
import java.util.UUID

/**
 * Beacons: what a device says to the rest of the garden over Bluetooth LE without connecting to
 * anyone, for things that can't wait for a connection. Today that is what it is doing with a
 * pair of earbuds, so another device knows at once whether it may take them (see [Handoff]).
 *
 * A beacon is one 128-bit service UUID and nothing else, because that is all macOS lets an app
 * broadcast. The UUID is made from a key derived from the garden key, the device that speaks,
 * the earbuds it speaks about, what it says, and the five minutes it is said in ([window]).
 * Members can work out every UUID they might hear; to anyone else they are random numbers that
 * say nothing about who or what, and change every five minutes, so nobody can follow a device by
 * its beacon, nor record one and play it back later than that (security #13). A listener takes
 * the window before its own and the one after too, for clocks that differ by a little.
 */
object Beacon {
    enum class State {
        /** Playing through the earbuds, or on a call. */
        BUSY,
        /** Has the earbuds, isn't playing, and is being used. */
        IDLE,
        /** Has the earbuds, isn't playing and nobody is using it: they are free to go where they're wanted. */
        AWAY,
        /** Doesn't have the earbuds yet and is taking them from a device that is playing. */
        TAKING,
    }

    /** How long one beacon lasts before the next one says the same. */
    const val WINDOW_MS = 5 * 60 * 1000L

    /** Which five minutes [atMs] is in. */
    fun window(atMs: Long = System.currentTimeMillis()): Long = Math.floorDiv(atMs, WINDOW_MS)

    /** The UUID with which device [deviceId] says [state] about the earbuds [earbudsId], in [window]. */
    fun uuid(garden: GardenKey, deviceId: String, earbudsId: String, state: State, window: Long = window()): UUID {
        val key = garden.derive("beacon")
        val mac = Crypto.hmac(key, "v2/$window/$deviceId/$earbudsId/${state.name}".toByteArray(Charsets.UTF_8))
        val bytes = ByteBuffer.wrap(mac, 0, 16)
        return UUID(bytes.long, bytes.long)
    }

    /**
     * Every UUID that could be heard about [earbudsId] from the given devices around [atMs] (the
     * windows before, at and after it), with its meaning.
     */
    fun table(garden: GardenKey, deviceIds: Collection<String>, earbudsId: String, atMs: Long = System.currentTimeMillis()): Map<UUID, Pair<String, State>> {
        val now = window(atMs)
        return (now - 1..now + 1).flatMap { window ->
            deviceIds.flatMap { device -> State.entries.map { uuid(garden, device, earbudsId, it, window) to (device to it) } }
        }.toMap()
    }
}
