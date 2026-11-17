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

import android.content.AttributionSource;
import android.content.pm.ProviderInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * How the camera window's Binders cross between the helper and the app. A Surface can't go over
 * the helper's socket, so the helper calls the app's own provider (CameraWindowProvider) with a
 * Bundle that carries its Binder, and the app answers with a Binder of its own; both then talk
 * over those.
 *
 * The app knows it is its helper by the caller's uid (the shell) and a one-time nonce it sent only
 * over the helper's authenticated channel. The helper knows it is the app because Android says
 * whose provider that is: the package this helper serves (config.json), and that package's uid,
 * which the helper's Binder then insists on for every call.
 *
 * The helper has no Context of an app's own, so it reaches the provider as `content call` does:
 * ActivityManager's getContentProviderExternal, then the provider's call().
 */
final class CameraWindowHandoff {
    private CameraWindowHandoff() {
    }

    /** The provider's answer, and the uid of the app that gave it. */
    static final class Answer {
        final Bundle reply;
        final int uid;

        Answer(Bundle reply, int uid) {
            this.reply = reply;
            this.uid = uid;
        }
    }

    /**
     * Calls [method] on [authority]'s provider, which must belong to [pkg], with [arg] and [extras].
     * [uid] hears the app's uid first, before the call: the app may use a Binder in [extras] before
     * the call returns. Throws if there is no such provider, it is another package's, or the call fails.
     */
    static Answer call(String pkg, String authority, String method, String arg, Bundle extras,
                       java.util.function.IntConsumer uid) throws Exception {
        return call(pkg, authority, method, arg, extras, uid, "opengarden-camera-window");
    }

    /** As above, with [tag] naming who asks in Android's own records. */
    static Answer call(String pkg, String authority, String method, String arg, Bundle extras,
                       java.util.function.IntConsumer uid, String tag) throws Exception {
        Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
        Class<?> iam = Class.forName("android.app.IActivityManager");
        IBinder token = new Binder();
        Object holder = iam.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(am, authority, 0, token, tag);
        if (holder == null) throw new IOException("the app's provider isn't there");
        try {
            ProviderInfo info = (ProviderInfo) holder.getClass().getField("info").get(holder);
            if (info == null || !pkg.equals(info.packageName) || info.applicationInfo == null) {
                throw new SecurityException("that provider isn't the app's");
            }
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) throw new IOException("the app's provider didn't start");
            uid.accept(info.applicationInfo.uid);
            AttributionSource source = new AttributionSource.Builder(android.os.Process.SHELL_UID).setPackageName("com.android.shell").build();
            Method call = Class.forName("android.content.IContentProvider")
                    .getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class);
            Bundle reply = (Bundle) call.invoke(provider, source, authority, method, arg, extras);
            return new Answer(reply, info.applicationInfo.uid);
        } catch (InvocationTargetException e) {
            Throwable c = e.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw e;
        } finally {
            try {
                iam.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class).invoke(am, authority, token, 0);
            } catch (Throwable ignored) {
                // The reference goes with this process anyway.
            }
        }
    }
}
