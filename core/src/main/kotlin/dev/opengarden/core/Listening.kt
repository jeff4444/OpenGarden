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

import java.net.InetAddress
import java.net.ServerSocket

/**
 * Where the garden's listeners listen: the node, an invite, a join request, a live session. On
 * every address, so devices on the network reach them, and on [port] if it is free.
 *
 * Under test (the system property `opengarden.test.loopback`, set by core's build) on the loopback
 * address alone and on a port of the system's choosing. A listener on every address shares its port,
 * on a Mac, with one another program holds on 127.0.0.1 alone, and connections to 127.0.0.1 then
 * go to that program: OpenGarden itself running beside the tests, say. Tests reach each other only
 * on 127.0.0.1, so there they listen only there.
 */
object Listening {
    /** Set under test. */
    val loopbackOnly: Boolean = System.getProperty("opengarden.test.loopback") == "true"

    /** A listener on [port], or any free port if it is 0; under test, on the loopback on a port of its own. */
    fun on(port: Int = 0): ServerSocket =
        if (loopbackOnly) ServerSocket(0, 50, InetAddress.getLoopbackAddress()) else ServerSocket(port)
}
