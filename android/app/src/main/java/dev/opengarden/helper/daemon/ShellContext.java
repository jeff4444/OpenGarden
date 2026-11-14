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

import android.content.Context;

/**
 * An Android Context for this process that says what it is: the shell (com.android.shell, uid
 * 2000). Audio checks who records or plays by package and uid together; the system's own context
 * says "android", which doesn't go with uid 2000, so audio refuses it.
 *
 * Made once, on a thread with a Looper (Android's own objects make Handlers as they are built).
 */
final class ShellContext {
    private static final String SHELL = "com.android.shell";
    private static Context made;

    private ShellContext() {
    }

    static synchronized Context get() throws Exception {
        if (made != null) return made;
        Class<?> at = Class.forName("android.app.ActivityThread");
        java.lang.reflect.Constructor<?> make = at.getDeclaredConstructor();
        make.setAccessible(true);
        Object thread = make.newInstance();
        java.lang.reflect.Field current = at.getDeclaredField("sCurrentActivityThread");
        current.setAccessible(true);
        current.set(null, thread);
        java.lang.reflect.Field system = at.getDeclaredField("mSystemThread");
        system.setAccessible(true);
        system.setBoolean(thread, true);
        Context base = (Context) at.getMethod("getSystemContext").invoke(thread);

        Context shell = new android.content.ContextWrapper(base) {
            @Override public String getPackageName() { return SHELL; }
            @Override public String getOpPackageName() { return SHELL; }
            @Override public android.content.AttributionSource getAttributionSource() {
                return new android.content.AttributionSource.Builder(android.os.Process.SHELL_UID).setPackageName(SHELL).build();
            }
            @Override public Context getApplicationContext() { return this; }
        };
        // The app this process stands for, so code that asks "which package is this?" hears the shell.
        android.content.pm.ApplicationInfo info = new android.content.pm.ApplicationInfo();
        info.packageName = SHELL;
        info.uid = android.os.Process.SHELL_UID;
        Class<?> bindDataClass = Class.forName("android.app.ActivityThread$AppBindData");
        java.lang.reflect.Constructor<?> makeBind = bindDataClass.getDeclaredConstructor();
        makeBind.setAccessible(true);
        Object bindData = makeBind.newInstance();
        java.lang.reflect.Field appInfo = bindDataClass.getDeclaredField("appInfo");
        appInfo.setAccessible(true);
        appInfo.set(bindData, info);
        java.lang.reflect.Field bound = at.getDeclaredField("mBoundApplication");
        bound.setAccessible(true);
        bound.set(thread, bindData);
        android.app.Application app = android.app.Instrumentation.newApplication(android.app.Application.class, shell);
        java.lang.reflect.Field initial = at.getDeclaredField("mInitialApplication");
        initial.setAccessible(true);
        initial.set(thread, app);
        made = shell;
        return shell;
    }
}
