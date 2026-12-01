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

package dev.opengarden.helper.adb;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;

import java.security.PrivateKey;
import java.security.cert.Certificate;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

/**
 * OpenGarden's view of the on-device ADB daemon. The key pair is persistent, so once the person has
 * paired (a one-time six-digit code), reconnecting after a reboot needs no further interaction.
 * (From ClipBridge.)
 */
public final class ClipAdbManager extends AbsAdbConnectionManager {
    private static ClipAdbManager instance;

    private final AdbKeyStore keyStore;

    public static synchronized ClipAdbManager getInstance(@NonNull Context context) throws Exception {
        if (instance == null) {
            instance = new ClipAdbManager(context.getApplicationContext());
        }
        return instance;
    }

    private ClipAdbManager(@NonNull Context context) throws Exception {
        setApi(Build.VERSION.SDK_INT);
        keyStore = new AdbKeyStore(context);
    }

    @NonNull
    @Override
    protected PrivateKey getPrivateKey() {
        return keyStore.getPrivateKey();
    }

    @NonNull
    @Override
    protected Certificate getCertificate() {
        return keyStore.getCertificate();
    }

    /** The name the phone shows for this pairing under Wireless debugging › Paired devices. */
    @NonNull
    @Override
    protected String getDeviceName() {
        return "OpenGarden";
    }
}
