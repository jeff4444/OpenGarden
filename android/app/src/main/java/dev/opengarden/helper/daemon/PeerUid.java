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

package dev.opengarden.helper.daemon;

import java.io.BufferedReader;
import java.io.FileReader;
import java.net.Socket;

/**
 * Which app is at the other end of a connection to this helper, or holds a port, as the phone's
 * own table of TCP sockets says (/proc/net/tcp and tcp6, which the shell user may read). Lets the
 * helper turn away every app but its own before spending anything on it (security #16). -1 when
 * it can't tell.
 */
final class PeerUid {
    private PeerUid() {
    }

    /** The uid of the app that made [socket], a connection this helper accepted on 127.0.0.1. */
    static int of(Socket socket) {
        // The other end's socket is listed with its port as the local one and this one's as remote.
        return find(socket.getPort(), socket.getLocalPort(), false);
    }

    /** The uid of whatever listens on [port], or -1. */
    static int listening(int port) {
        return find(port, -1, true);
    }

    private static int find(int localPort, int remotePort, boolean listening) {
        for (String table : new String[]{"/proc/net/tcp6", "/proc/net/tcp"}) {
            try (BufferedReader in = new BufferedReader(new FileReader(table))) {
                in.readLine(); // the header
                String line;
                while ((line = in.readLine()) != null) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length < 8) continue;
                    if (port(f[1]) != localPort) continue;
                    if (listening ? !"0A".equals(f[3]) : port(f[2]) != remotePort) continue;
                    return Integer.parseInt(f[7]);
                }
            } catch (Throwable ignored) {
                // Not readable here, or laid out otherwise: can't tell.
            }
        }
        return -1;
    }

    /** The port of an address as the table writes it ("0100007F:BAD2"). */
    private static int port(String address) {
        int colon = address.lastIndexOf(':');
        if (colon < 0) return -1;
        try {
            return Integer.parseInt(address.substring(colon + 1), 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
