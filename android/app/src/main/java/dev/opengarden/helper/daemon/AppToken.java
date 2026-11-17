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

import android.os.Bundle;
import android.os.SystemClock;

import java.util.Arrays;

import dev.opengarden.core.GardenKey;

/**
 * The token the app and this helper prove to each other, as the app holds it now: 32 random bytes.
 *
 * It is asked of the app's own provider (ClipProvider), which answers only the shell user, and
 * whose package Android vouches for (see {@link CameraWindowHandoff#call}). So it is never in the
 * command that starts the helper, nor in its config: an app that posed as the phone's debugging
 * service, and so was handed that command, would learn nothing from it.
 *
 * The app makes a new token each time it starts the helper. This asks again before each
 * connection (at most twice a second), so a helper that is still running always has the token the
 * app has now, and an old one is good for nothing.
 */
final class AppToken {
    /** The provider's method; the app's side is ClipProvider.call. */
    static final String METHOD = "helper-token";
    private static final long ASK_AGAIN_MS = 500;

    private final String pkg;
    private final String authority;
    private byte[] token;
    private long askedAt = -ASK_AGAIN_MS;
    /** The app's uid, as Android said when its provider answered; -1 before it has. */
    private volatile int uid = -1;

    AppToken(String pkg, String authority) {
        this.pkg = pkg;
        this.authority = authority;
    }

    /** The key for the next connection: the app's token now, or the last one known if the app can't be asked. */
    synchronized GardenKey key() throws Exception {
        long now = SystemClock.uptimeMillis();
        if (token == null || now - askedAt >= ASK_AGAIN_MS) {
            askedAt = now;
            try {
                byte[] fresh = ask();
                if (token != null) Arrays.fill(token, (byte) 0);
                token = fresh;
            } catch (Exception e) {
                if (token == null) throw e;
            }
        }
        return new GardenKey(token.clone());
    }

    /** The app's uid, once known (from the first answer); -1 before. */
    int uid() {
        return uid;
    }

    private byte[] ask() throws Exception {
        CameraWindowHandoff.Answer answer = CameraWindowHandoff.call(pkg, authority, METHOD, null, null, app -> { }, "opengarden-helper");
        uid = answer.uid;
        Bundle reply = answer.reply;
        byte[] bytes = reply != null ? reply.getByteArray("token") : null;
        if (bytes == null || bytes.length != 32) throw new IllegalStateException("the app gave no token");
        return bytes;
    }
}
