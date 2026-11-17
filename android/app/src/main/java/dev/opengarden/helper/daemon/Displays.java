/*
 * Derived from scrcpy (https://github.com/Genymobile/scrcpy), files
 * server/src/main/java/com/genymobile/scrcpy/wrappers/{DisplayManager,SurfaceControl,DisplayControl,
 * PowerManager,WindowManager}.java and device/Device.java at commit
 * a60891aea193d92e7e5c3942700eca63f9d19a5f.
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 * Licensed under the Apache License, Version 2.0 (legal/LICENSE-Apache-2.0.txt).
 * Apache License 2.0, modified for OpenGarden, 2026: gathered into one class for the helper,
 * every hidden call failing on its own; the new display's flags chosen for Android 17; display
 * changes read by asking rather than by a listener.
 * This modified version is part of OpenGarden and is distributed under the GPL, version 3 or later.
 */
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
import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.Surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * The hidden display calls the live sessions use: what a display is like, a picture of the main
 * display made into the encoder's surface, a separate display of the phone's own, the panel's
 * power, and the keep-awake nudge. All of them are found by reflection and any of them can be
 * missing on some Android version, so each fails on its own, never the helper.
 */
final class Displays {
    private Displays() {
    }

    // android.view.SurfaceControl's power modes.
    static final int POWER_MODE_OFF = 0;
    static final int POWER_MODE_NORMAL = 2;

    // DisplayManager.VIRTUAL_DISPLAY_FLAG_*, several of them hidden.
    static final int PUBLIC = 1;
    static final int PRESENTATION = 1 << 1;
    static final int OWN_CONTENT_ONLY = 1 << 3;
    static final int SUPPORTS_TOUCH = 1 << 6;
    static final int ROTATES_WITH_CONTENT = 1 << 7;
    static final int SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
    static final int TRUSTED = 1 << 10;
    static final int OWN_DISPLAY_GROUP = 1 << 11;
    static final int ALWAYS_UNLOCKED = 1 << 12;
    static final int TOUCH_FEEDBACK_DISABLED = 1 << 13;
    static final int OWN_FOCUS = 1 << 14;

    // WindowManager's IME policies for a display.
    static final int IME_LOCAL = 0;
    static final int IME_FALLBACK = 1;
    static final int IME_HIDE = 2;

    /** What a display is like now. Width and height are as it is turned (its logical size). */
    static final class Info {
        final int id;
        final int width;
        final int height;
        /** Surface.ROTATION_0 to ROTATION_270. */
        final int rotation;
        final int layerStack;
        final int flags;
        final int dpi;
        final String uniqueId;

        Info(int id, int width, int height, int rotation, int layerStack, int flags, int dpi, String uniqueId) {
            this.id = id;
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.layerStack = layerStack;
            this.flags = flags;
            this.dpi = dpi;
            this.uniqueId = uniqueId;
        }

        boolean sameShape(Info o) {
            return o != null && width == o.width && height == o.height && rotation == o.rotation;
        }

        /** Its size the way up it is made (at rotation 0). */
        int naturalWidth() {
            return rotation % 2 == 0 ? width : height;
        }

        int naturalHeight() {
            return rotation % 2 == 0 ? height : width;
        }

        @Override
        public String toString() {
            return "display " + id + " " + width + "x" + height + " rotation " + rotation + " " + dpi + "dpi";
        }
    }

    private static Object global;
    private static Method getDisplayInfo;

    private static synchronized Object global() throws Exception {
        if (global == null) {
            Class<?> c = Class.forName("android.hardware.display.DisplayManagerGlobal");
            global = c.getDeclaredMethod("getInstance").invoke(null);
            getDisplayInfo = c.getMethod("getDisplayInfo", int.class);
        }
        return global;
    }

    /** The display's info, or null if there is no such display (or it can't be read). */
    static Info info(int displayId) {
        try {
            Object dmg = global();
            Object di = getDisplayInfo.invoke(dmg, displayId);
            if (di == null) return null;
            Class<?> c = di.getClass();
            int w = c.getDeclaredField("logicalWidth").getInt(di);
            int h = c.getDeclaredField("logicalHeight").getInt(di);
            int rotation = c.getDeclaredField("rotation").getInt(di);
            int layerStack = c.getDeclaredField("layerStack").getInt(di);
            int flags = c.getDeclaredField("flags").getInt(di);
            int dpi = c.getDeclaredField("logicalDensityDpi").getInt(di);
            String unique = null;
            try {
                unique = (String) c.getDeclaredField("uniqueId").get(di);
            } catch (NoSuchFieldException ignored) {
                // Some builds don't have it (scrcpy #6461).
            }
            return new Info(displayId, w, h, rotation, layerStack, flags, dpi, unique);
        } catch (Throwable t) {
            Log.i("display " + displayId + " could not be read: " + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * A display that shows what [displayIdToMirror] shows, scaled to fit, drawn into [surface]
     * (the hidden static DisplayManager.createVirtualDisplay; needs CAPTURE_VIDEO_OUTPUT, which the
     * shell has). Android 14 and later; the way scrcpy uses since Android 15 dropped the other.
     */
    static VirtualDisplay mirror(String name, int width, int height, int displayIdToMirror, Surface surface) throws Exception {
        Method m = android.hardware.display.DisplayManager.class
                .getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
        return MainLooper.call(() -> (VirtualDisplay) m.invoke(null, name, width, height, displayIdToMirror, surface), 5000);
    }

    /**
     * The older way to mirror (SurfaceControl's display, which Android 15 removed): kept for
     * phones where the first way is missing. Returns the display's token.
     */
    static IBinder mirrorBySurfaceControl(String name, Info of, int width, int height, Surface surface) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        // The shell may not make secure displays since Android 12.
        IBinder display = (IBinder) sc.getMethod("createDisplay", String.class, boolean.class).invoke(null, name, false);
        sc.getMethod("openTransaction").invoke(null);
        try {
            sc.getMethod("setDisplaySurface", IBinder.class, Surface.class).invoke(null, display, surface);
            sc.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class)
                    .invoke(null, display, 0, new Rect(0, 0, of.width, of.height), new Rect(0, 0, width, height));
            sc.getMethod("setDisplayLayerStack", IBinder.class, int.class).invoke(null, display, of.layerStack);
        } finally {
            sc.getMethod("closeTransaction").invoke(null);
        }
        return display;
    }

    static void destroy(IBinder display) {
        try {
            Class.forName("android.view.SurfaceControl").getMethod("destroyDisplay", IBinder.class).invoke(null, display);
        } catch (Throwable t) {
            Log.i("a mirror display could not be removed: " + t.getClass().getSimpleName());
        }
    }

    /**
     * A display of the phone's own that only the encoder sees (DisplayManager's constructor is
     * private; the public createVirtualDisplay then checks the shell's permissions for [flags]).
     */
    static VirtualDisplay create(String name, int width, int height, int dpi, Surface surface, int flags) throws Exception {
        return MainLooper.call(() -> {
            Constructor<android.hardware.display.DisplayManager> make =
                    android.hardware.display.DisplayManager.class.getDeclaredConstructor(Context.class);
            make.setAccessible(true);
            android.hardware.display.DisplayManager dm = make.newInstance(ShellContext.get());
            return dm.createVirtualDisplay(name, width, height, dpi, surface, flags);
        }, 5000);
    }

    /**
     * Android 17's flag that lets a separate display switch itself into a desktop-like mode, read
     * by name (it isn't in older SDKs); 0 where there is none. scrcpy's open PR #7055 uses it in
     * place of OWN_CONTENT_ONLY, for launches that otherwise go nowhere (scrcpy #7048).
     */
    static int allowsContentModeSwitch() {
        try {
            return android.hardware.display.DisplayManager.class.getField("VIRTUAL_DISPLAY_FLAG_ALLOWS_CONTENT_MODE_SWITCH").getInt(null);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Where the phone shows the keyboard for a display's text fields. */
    static void setImePolicy(int displayId, int policy) {
        try {
            Object wm = service("window", "android.view.IWindowManager");
            wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, displayId, policy);
        } catch (Throwable t) {
            Log.i("the keyboard's place on display " + displayId + " could not be set: " + t.getClass().getSimpleName());
        }
    }

    // ---- the panel

    private static Class<?> displayControl;
    private static boolean displayControlTried;

    /**
     * Android 14 moved the physical display calls into services.jar (DisplayControl), which this
     * process doesn't load: load it, and its native library, the way scrcpy does. (This is the
     * helper, run by the shell with app_process, not the app, so the app's limits on private
     * interfaces, which lint checks for, don't apply.)
     */
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private static synchronized Class<?> displayControl() {
        if (displayControlTried) return displayControl;
        displayControlTried = true;
        try {
            Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method make = factory.getDeclaredMethod("createClassLoader", String.class, String.class, String.class,
                    ClassLoader.class, int.class, boolean.class, String.class);
            String path = android.system.Os.getenv("SYSTEMSERVERCLASSPATH");
            ClassLoader loader = (ClassLoader) make.invoke(null, path, null, null, ClassLoader.getSystemClassLoader(), 0, true, null);
            Class<?> c = loader.loadClass("com.android.server.display.DisplayControl");
            Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
            load.setAccessible(true);
            load.invoke(Runtime.getRuntime(), c, "android_servers");
            displayControl = c;
        } catch (Throwable t) {
            Log.i("DisplayControl is not available: " + t.getClass().getSimpleName());
        }
        return displayControl;
    }

    /**
     * Turns the phone's own panels off or on while Android goes on thinking the screen is on, so a
     * mirror keeps coming (scrcpy's --turn-screen-off). The power button lights it again.
     */
    static boolean setPanelPower(boolean on) {
        int mode = on ? POWER_MODE_NORMAL : POWER_MODE_OFF;
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Method setMode = sc.getMethod("setDisplayPowerMode", IBinder.class, int.class);
            long[] ids;
            Method token;
            try {
                ids = (long[]) sc.getMethod("getPhysicalDisplayIds").invoke(null);
                token = sc.getMethod("getPhysicalDisplayToken", long.class);
            } catch (NoSuchMethodException e) {
                Class<?> dc = displayControl();
                if (dc == null) return false;
                ids = (long[]) dc.getMethod("getPhysicalDisplayIds").invoke(null);
                token = dc.getMethod("getPhysicalDisplayToken", long.class);
            }
            if (ids == null) return false;
            boolean ok = true;
            for (long id : ids) {
                IBinder t = (IBinder) token.invoke(null, id);
                if (t == null) {
                    ok = false;
                    continue;
                }
                setMode.invoke(null, t, mode);
            }
            return ok;
        } catch (Throwable t) {
            Log.i("the panel's power could not be set: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private static Object power;
    private static Method userActivity;

    /** Tells Android someone is using the phone, so it doesn't sleep (scrcpy's --keep-active). */
    static void keepAwake(int displayId) {
        try {
            synchronized (Displays.class) {
                if (userActivity == null) {
                    power = service("power", "android.os.IPowerManager");
                    // userActivity(int displayId, long time, int event, int flags) since Android 12.
                    userActivity = power.getClass().getMethod("userActivity", int.class, long.class, int.class, int.class);
                }
            }
            userActivity.invoke(power, displayId, SystemClock.uptimeMillis(), 0 /* USER_ACTIVITY_EVENT_OTHER */, 0);
        } catch (Throwable t) {
            Log.i("could not keep the phone awake: " + t.getClass().getSimpleName());
        }
    }

    /** A system service's binder interface, as its hidden AIDL class. */
    static Object service(String name, String type) throws Exception {
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (b == null) throw new IllegalStateException(name + " is not running");
        return Class.forName(type + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
    }
}
