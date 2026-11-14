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
 * the earbuds it speaks about and what it says. Members can work out every UUID they might hear;
 * to anyone else they are random numbers that say nothing about who or what.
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

    /** The UUID with which device [deviceId] says [state] about the earbuds [earbudsId]. */
    fun uuid(garden: GardenKey, deviceId: String, earbudsId: String, state: State): UUID {
        val key = garden.derive("beacon")
        val mac = Crypto.hmac(key, "$deviceId/$earbudsId/${state.name}".toByteArray(Charsets.UTF_8))
        val bytes = ByteBuffer.wrap(mac, 0, 16)
        return UUID(bytes.long, bytes.long)
    }

    /** Every UUID that could be heard about [earbudsId] from the given devices, with its meaning. */
    fun table(garden: GardenKey, deviceIds: Collection<String>, earbudsId: String): Map<UUID, Pair<String, State>> =
        deviceIds.flatMap { device -> State.entries.map { uuid(garden, device, earbudsId, it) to (device to it) } }.toMap()
}
