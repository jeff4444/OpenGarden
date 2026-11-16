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

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.Surface;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * One camera window (the Camera feature's, on this phone): a virtual device of the shell's, whose
 * camera is another garden device's, fed by the app; and, unless Android lets that camera be every
 * app's, a display of the device's own that one app runs on, drawn straight onto the app's window
 * and touched through it. Only apps on that display see the camera, as their front camera; apps
 * opened from the home screen keep the phone's own.
 *
 * Its Binder ([binder]) is the app's way in, and only the app's uid may use it (see
 * CameraWindowHandoff for how it gets there, and CameraWindowPlan for the calls). The camera's
 * Surface goes the other way, to the app's own Binder, whenever an app opens the camera, and the
 * app decodes the other device's picture into it; it closes when that app lets the camera go.
 *
 * Everything it made goes when it closes: the app's task on its display, the camera permission
 * it gave, the input devices, the camera, the display and the device. The association the device
 * needs is the manager's (CameraWindows).
 */
final class CameraWindow {
    interface Ended {
        void ended(CameraWindow window);
    }

    private static final String NAME = "OpenGarden camera";
    // VirtualTouchEvent's tool types (MotionEvent's).
    private static final int TOOL_FINGER = 1;
    private static final int TOOL_PALM = 5;
    private static final int ACTION_CANCEL = 3;

    /** Whether the camera is every app's (an external camera, Android's default policy) and there is no display. */
    final boolean system;
    final Binder binder = new WindowBinder();

    private final Ended onEnded;
    /**
     * The window's thread: Android's calls about its camera and display, and closing. One at a
     * time, in order; never shut down (Android may still call after the window closed), the thread
     * simply ends when it has had nothing to do for a few seconds.
     */
    private final ExecutorService callbacks = new java.util.concurrent.ThreadPoolExecutor(0, 1, 5, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
                Thread t = new Thread(r, "camera-window");
                t.setDaemon(true);
                return t;
            });
    private final Context context;

    private Object device;      // VirtualDeviceManager.VirtualDevice
    private Object camera;      // VirtualCamera
    private String persistentId;

    private volatile int appUid = -1;
    private IBinder app;        // the app's Binder; null until the handoff is done
    private IBinder.DeathRecipient appDeath;

    private VirtualDisplay display;
    private volatile int displayId = -1;
    private int width, height, dpi;
    private Object touchscreen; // VirtualTouchscreen
    private int touchscreens;
    private Object dpad;        // VirtualDpad, for Back
    private String launched;
    private boolean granted;
    private volatile boolean seenTop;

    // The one stream an app has open on the camera (the camera takes one at a time).
    private int streamId = -1;
    private Surface streamSurface;
    private int streamWidth, streamHeight, streamFormat;

    private boolean closed;

    /** The package this helper serves (config.json). */
    private String ownPackage;

    /** Runs [work] on the window's thread, unless the window has closed and the thread with it. */
    private void later(Runnable work) {
        try {
            callbacks.execute(work);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Closed already: Android's last word about the display came after.
        }
    }

    private CameraWindow(Context context, boolean system, Ended onEnded) {
        this.context = context;
        this.system = system;
        this.onEnded = onEnded;
    }

    // ------------------------------------------------------------------ making it

    /**
     * Makes the device and its camera on [association]: first, if [trySystem], an external camera
     * under Android's default camera policy, which every app lists; if Android refuses that (most
     * builds: external_camera_default_policy is off), a front camera under a policy of the device's
     * own, for its display. [refused] hears why the first was refused.
     */
    static CameraWindow make(Context context, String ownPackage, int association, boolean trySystem, int[][] streams, Ended onEnded,
                             java.util.function.Consumer<String> refused) throws Exception {
        Object vdm = manager(context);
        if (trySystem) {
            CameraWindow w = new CameraWindow(context, true, onEnded);
            w.ownPackage = ownPackage;
            try {
                w.build(vdm, association, true, streams);
                return w;
            } catch (Throwable t) {
                refused.accept(describe(t));
                w.closeDevice();
            }
        }
        CameraWindow w = new CameraWindow(context, false, onEnded);
        w.ownPackage = ownPackage;
        try {
            w.build(vdm, association, false, streams);
        } catch (Throwable t) {
            w.closeDevice();
            throw t instanceof Exception ? (Exception) t : new Exception(t);
        }
        return w;
    }

    private static Object manager(Context context) throws Exception {
        Class<?> iVdm = Class.forName("android.companion.virtual.IVirtualDeviceManager");
        Object service = Class.forName("android.companion.virtual.IVirtualDeviceManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, serviceBinder("virtualdevice"));
        Class<?> vdm = Class.forName("android.companion.virtual.VirtualDeviceManager");
        // Not getSystemService: the shell's Context has no VirtualDeviceManager of its own.
        return vdm.getConstructor(iVdm, Context.class).newInstance(service, context);
    }

    private static IBinder serviceBinder(String name) throws Exception {
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (b == null) throw new IllegalStateException(name + " is not running");
        return b;
    }

    private void build(Object vdm, int association, boolean external, int[][] streams) throws Exception {
        Class<?> paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams");
        int policyType = paramsClass.getField("POLICY_TYPE_CAMERA").getInt(null);
        int policy = paramsClass.getField(external ? "DEVICE_POLICY_DEFAULT" : "DEVICE_POLICY_CUSTOM").getInt(null);
        Class<?> builderClass = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
        Object builder = builderClass.getConstructor().newInstance();
        builderClass.getMethod("setName", String.class).invoke(builder, NAME);
        builderClass.getMethod("setDevicePolicy", int.class, int.class).invoke(builder, policyType, policy);
        Object params = builderClass.getMethod("build").invoke(builder);
        Method create = vdm.getClass().getMethod("createVirtualDevice", int.class, paramsClass);
        device = MainLooper.call(() -> create.invoke(vdm, association, params), 5000);
        persistentId = (String) device.getClass().getMethod("getPersistentDeviceId").invoke(device);

        Class<?> callbackType = Class.forName("android.companion.virtual.camera.VirtualCameraCallback");
        Object callback = Proxy.newProxyInstance(callbackType.getClassLoader(), new Class<?>[] {callbackType}, (proxy, method, a) -> {
            switch (method.getName()) {
                case "onStreamConfigured":
                    streamConfigured((int) a[0], (Surface) a[1], (int) a[2], (int) a[3], (int) a[4]);
                    return null;
                case "onStreamClosed":
                    streamClosed((int) a[0]);
                    return null;
                case "onOpenCamera":
                    Log.i("camera window: an app opened the camera");
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == a[0];
                case "toString":
                    return "OpenGardenCameraWindow";
                default:
                    return null; // the rest are Android's no-ops
            }
        });
        Class<?> configBuilder = Class.forName("android.companion.virtual.camera.VirtualCameraConfig$Builder");
        Object cb = configBuilder.getConstructor(String.class).newInstance(NAME);
        Method add = configBuilder.getMethod("addStreamConfig", int.class, int.class, int.class, int.class);
        for (int[] s : streams) add.invoke(cb, s[0], s[1], android.graphics.ImageFormat.YUV_420_888, s[2]);
        configBuilder.getMethod("setLensFacing", int.class)
                .invoke(cb, external ? CameraCharacteristics.LENS_FACING_EXTERNAL : CameraCharacteristics.LENS_FACING_FRONT);
        configBuilder.getMethod("setVirtualCameraCallback", java.util.concurrent.Executor.class, callbackType).invoke(cb, callbacks, callback);
        Object config = configBuilder.getMethod("build").invoke(cb);
        Class<?> configClass = Class.forName("android.companion.virtual.camera.VirtualCameraConfig");
        camera = device.getClass().getMethod("createVirtualCamera", configClass).invoke(device, config);
        String id = (String) camera.getClass().getMethod("getId").invoke(camera);
        Log.i("camera window: a " + (external ? "system-wide external" : "front") + " camera (" + id + ") on virtual device "
                + device.getClass().getMethod("getDeviceId").invoke(device) + ", " + streams.length + " sizes");
    }

    /** Before the handoff: the uid that alone may use [binder], as Android says the app's provider has. */
    void expect(int uid) {
        appUid = uid;
    }

    /** After the handoff: the app's own Binder, for the camera's Surface. The window ends with the app. */
    void attach(IBinder callback) throws RemoteException {
        IBinder.DeathRecipient death = () -> close(null, false);
        callback.linkToDeath(death, 0);
        Surface waiting;
        int id, w, h, format;
        synchronized (this) {
            if (closed) {
                callback.unlinkToDeath(death, 0);
                return;
            }
            app = callback;
            appDeath = death;
            waiting = streamSurface;
            id = streamId;
            w = streamWidth;
            h = streamHeight;
            format = streamFormat;
        }
        // An app may have opened a system-wide camera already.
        if (waiting != null) sendStream(id, waiting, w, h, format);
    }

    // ------------------------------------------------------------------ the camera

    private void streamConfigured(int id, Surface surface, int w, int h, int format) {
        synchronized (this) {
            if (closed) return;
            streamId = id;
            streamSurface = surface;
            streamWidth = w;
            streamHeight = h;
            streamFormat = format;
        }
        Log.i("camera window: stream " + id + " is " + w + "x" + h + " (format " + format + ")");
        sendStream(id, surface, w, h, format);
    }

    private void streamClosed(int id) {
        synchronized (this) {
            if (id != streamId) return;
            streamId = -1;
            streamSurface = null;
        }
        Log.i("camera window: stream " + id + " closed");
        toApp(CameraWindowPlan.STREAM_CLOSED, p -> p.writeInt(id));
    }

    private void sendStream(int id, Surface surface, int w, int h, int format) {
        toApp(CameraWindowPlan.STREAM, p -> {
            p.writeInt(id);
            p.writeInt(w);
            p.writeInt(h);
            p.writeInt(format);
            surface.writeToParcel(p, 0);
        });
    }

    private interface Writes {
        void write(Parcel p);
    }

    /** One call to the app, one way: the helper never waits on it. */
    private void toApp(int code, Writes body) {
        IBinder to;
        synchronized (this) {
            to = app;
        }
        if (to == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(CameraWindowPlan.CALLBACK);
            body.write(p);
            to.transact(code, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            Log.i("camera window: the app couldn't be told (" + t.getClass().getSimpleName() + ")");
        } finally {
            p.recycle();
        }
    }

    // ------------------------------------------------------------------ the display

    /**
     * The app's window for the display: [surface] (null while the window isn't on screen), its
     * size and density. The display is made the first time, then follows. Returns its id.
     */
    synchronized int display(Surface surface, int w, int h, int density) throws Exception {
        if (closed || system) return -1;
        if (!CameraWindowPlan.saneDisplay(w, h, density)) return -1;
        if (display == null) {
            if (surface == null) return -1;
            int flags = Displays.PUBLIC | Displays.OWN_CONTENT_ONLY | Displays.TRUSTED;
            VirtualDisplayConfig config = new VirtualDisplayConfig.Builder(NAME, w, h, density).setFlags(flags).setSurface(surface).build();
            Method create = device.getClass().getMethod("createVirtualDisplay", VirtualDisplayConfig.class,
                    java.util.concurrent.Executor.class, VirtualDisplay.Callback.class);
            display = MainLooper.call(() -> (VirtualDisplay) create.invoke(device, config, callbacks, null), 5000);
            displayId = display.getDisplay().getDisplayId();
            width = w;
            height = h;
            dpi = density;
            // The keyboard comes up on the display itself, where the app's touches reach it.
            try {
                device.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(device, displayId, Displays.IME_LOCAL);
            } catch (Throwable t) {
                Log.i("camera window: the keyboard's place couldn't be set: " + describe(t));
            }
            listen();
            touchscreen = touchscreen(w, h);
            dpad = dpad();
            Log.i("camera window: display " + displayId + " is " + w + "x" + h + " at " + density + " dpi");
            return displayId;
        }
        if (surface == null) {
            // The window is out of sight (Home, the screen off): the app on the display stops as
            // it would with the phone's screen off, and lets the camera go. Its display group is
            // its own, which never times out, so nothing else would.
            sleep(true);
            display.setSurface(null);
            return displayId;
        }
        if (w != width || h != height || density != dpi) {
            display.resize(w, h, density);
            width = w;
            height = h;
            dpi = density;
            closeQuietly(touchscreen);
            touchscreen = touchscreen(w, h);
            Log.i("camera window: display " + displayId + " is now " + w + "x" + h + " at " + density + " dpi");
        }
        display.setSurface(surface);
        if (asleep) sleep(false);
        return displayId;
    }

    private boolean asleep;

    /** The virtual device's displays off ([off]) or on again. */
    private void sleep(boolean off) {
        if (asleep == off) return;
        try {
            device.getClass().getMethod(off ? "goToSleep" : "wakeUp").invoke(device);
            asleep = off;
            Log.i("camera window: display " + displayId + (off ? " asleep, out of sight" : " awake"));
        } catch (Throwable t) {
            Log.i("camera window: the display couldn't " + (off ? "sleep" : "wake") + ": " + describe(t));
        }
    }

    private Object touchscreen(int w, int h) {
        try {
            Class<?> builder = Class.forName("android.hardware.input.VirtualTouchscreenConfig$Builder");
            Object b = builder.getConstructor(int.class, int.class).newInstance(w, h);
            builder.getMethod("setAssociatedDisplayId", int.class).invoke(b, displayId);
            builder.getMethod("setInputDeviceName", String.class).invoke(b, NAME + " touch " + (++touchscreens));
            Object config = builder.getMethod("build").invoke(b);
            return device.getClass().getMethod("createVirtualTouchscreen", config.getClass()).invoke(device, config);
        } catch (Throwable t) {
            Log.i("camera window: no touchscreen: " + describe(t));
            return null;
        }
    }

    private Object dpad() {
        try {
            Class<?> builder = Class.forName("android.hardware.input.VirtualDpadConfig$Builder");
            Object b = builder.getConstructor().newInstance();
            builder.getMethod("setAssociatedDisplayId", int.class).invoke(b, displayId);
            builder.getMethod("setInputDeviceName", String.class).invoke(b, NAME + " keys");
            Object config = builder.getMethod("build").invoke(b);
            return device.getClass().getMethod("createVirtualDpad", config.getClass()).invoke(device, config);
        } catch (Throwable t) {
            Log.i("camera window: no keys: " + describe(t));
            return null;
        }
    }

    /** What happens on the display: the app closing itself there ends the window. */
    private void listen() {
        try {
            Class<?> type = Class.forName("android.companion.virtual.VirtualDeviceManager$ActivityListener");
            Object listener = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, a) -> {
                switch (method.getName()) {
                    case "onTopActivityChanged":
                        if ((int) a[0] == displayId) seenTop = true;
                        return null;
                    case "onDisplayEmpty":
                        if ((int) a[0] == displayId && seenTop) {
                            Log.i("camera window: the app on the display closed");
                            later(() -> close(CameraWindowPlan.ENDED_APP_CLOSED, true));
                        }
                        return null;
                    case "onActivityLaunchBlocked":
                        if ((int) a[0] == displayId) Log.i("camera window: Android kept a screen of the app off the display");
                        return null;
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == a[0];
                    case "toString":
                        return "OpenGardenCameraWindowActivities";
                    default:
                        return null;
                }
            });
            device.getClass().getMethod("addActivityListener", java.util.concurrent.Executor.class, type).invoke(device, callbacks, listener);
        } catch (Throwable t) {
            Log.i("camera window: the display's activities can't be followed: " + describe(t));
        }
    }

    // ------------------------------------------------------------------ the app on it

    /**
     * Starts [pkg] on the display, its camera allowed on this device: its launcher's activity, or
     * [activity] of it where one is named. Null once it runs, or why not.
     */
    synchronized String launch(String pkg, String activity) {
        if (closed || system || displayId < 0) return "The window isn't ready.";
        String name = "[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+";
        if (pkg == null || !pkg.matches(name)) return "That isn't an app.";
        ComponentName component;
        if (activity != null) {
            if (!activity.matches(name)) return "That isn't an app.";
            component = new ComponentName(pkg, activity);
        } else {
            try {
                Intent launch = context.getPackageManager().getLaunchIntentForPackage(pkg);
                component = launch != null ? launch.getComponent() : null;
            } catch (Throwable t) {
                component = null;
            }
        }
        if (component == null) return "That app has nothing to open.";
        grant(pkg);
        launched = pkg;
        // `am` checks the shell's right to start activities on a display, as ScreenSession does.
        int code = Shell.run("am", "start", "--display", String.valueOf(displayId), "-W",
                "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER,
                "-f", String.valueOf(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
                "-n", component.flattenToShortString());
        Log.i("camera window: started an app on display " + displayId + (code == 0 ? "" : " (am said " + code + ")"));
        return code == 0 ? null : "Android didn't start it.";
    }

    /** CAMERA for [pkg] on this device alone (camera permission is per device: `pm grant` can't say which). */
    private void grant(String pkg) {
        try {
            Object pm = context.getSystemService("permission");
            pm.getClass().getMethod("grantRuntimePermission", String.class, String.class, String.class)
                    .invoke(pm, pkg, android.Manifest.permission.CAMERA, persistentId);
            granted = true;
            Log.i("camera window: the app may use the camera on " + persistentId);
        } catch (Throwable t) {
            Log.i("camera window: the camera couldn't be allowed: " + describe(t));
        }
    }

    /**
     * Android kills an app whose runtime permission is taken back, so the app that was in the
     * window goes too: Close ends everything. OpenGarden itself is spared (only the debug build's
     * camera check runs it in the window): it would be killing the window's own app, and its grant
     * on a device that is gone is never asked for again.
     */
    private void revoke() {
        if (!granted || launched == null) return;
        if (launched.equals(ownPackage)) return;
        granted = false;
        try {
            Object pm = context.getSystemService("permission");
            pm.getClass().getMethod("revokeRuntimePermission", String.class, String.class, String.class, String.class)
                    .invoke(pm, launched, android.Manifest.permission.CAMERA, persistentId, "OpenGarden's camera window closed");
            Log.i("camera window: the camera permission it was given is taken back");
        } catch (Throwable t) {
            Log.i("camera window: the camera permission couldn't be taken back: " + describe(t));
        }
    }

    /** Whatever runs on the display goes with it, rather than moving onto the phone's own screen. */
    private void removeTasks() {
        if (displayId < 0) return;
        try {
            Class<?> type = Class.forName("android.app.IActivityTaskManager");
            Object atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            List<?> roots = (List<?>) type.getMethod("getAllRootTaskInfosOnDisplay", int.class).invoke(atm, displayId);
            Method remove = type.getMethod("removeTask", int.class);
            int removed = 0;
            for (Object root : roots) {
                int[] children = (int[]) root.getClass().getField("childTaskIds").get(root);
                if (children != null) for (int child : children) if ((Boolean) remove.invoke(atm, child)) removed++;
                if ((Boolean) remove.invoke(atm, root.getClass().getField("taskId").getInt(root))) removed++;
            }
            if (removed > 0) Log.i("camera window: " + removed + " task(s) on its display closed");
        } catch (Throwable t) {
            Log.i("camera window: the display's tasks couldn't be closed: " + describe(t));
        }
    }

    // ------------------------------------------------------------------ input

    // Found once: a touch is several reflective calls, and they come many a second.
    private Method sendTouch;
    private Method[] touchSetters;
    private Class<?> touchBuilder;

    private void touches(Parcel data) throws Exception {
        int n = data.readInt();
        if (n < 1 || n > CameraWindowPlan.MAX_POINTERS) return;
        Object to;
        synchronized (this) {
            to = touchscreen;
        }
        if (to == null) return;
        if (touchBuilder == null) {
            touchBuilder = Class.forName("android.hardware.input.VirtualTouchEvent$Builder");
            touchSetters = new Method[] {
                    touchBuilder.getMethod("setAction", int.class),
                    touchBuilder.getMethod("setPointerId", int.class),
                    touchBuilder.getMethod("setX", float.class),
                    touchBuilder.getMethod("setY", float.class),
                    touchBuilder.getMethod("setPressure", float.class),
                    touchBuilder.getMethod("setMajorAxisSize", float.class),
                    touchBuilder.getMethod("setToolType", int.class),
                    touchBuilder.getMethod("setEventTimeNanos", long.class),
                    touchBuilder.getMethod("build"),
            };
            sendTouch = to.getClass().getMethod("sendTouchEvent", Class.forName("android.hardware.input.VirtualTouchEvent"));
        }
        for (int i = 0; i < n; i++) {
            int action = data.readInt();
            int pointer = data.readInt();
            float x = data.readFloat(), y = data.readFloat(), pressure = data.readFloat(), size = data.readFloat();
            if (!CameraWindowPlan.touchAction(action) || pointer < 0 || pointer >= CameraWindowPlan.MAX_POINTERS) continue;
            Object b = touchBuilder.getConstructor().newInstance();
            touchSetters[0].invoke(b, action);
            touchSetters[1].invoke(b, pointer);
            touchSetters[2].invoke(b, Math.max(0f, Math.min(x, width - 1)));
            touchSetters[3].invoke(b, Math.max(0f, Math.min(y, height - 1)));
            touchSetters[4].invoke(b, Math.max(0f, Math.min(pressure, 1f)));
            touchSetters[5].invoke(b, Math.max(0f, size));
            // Android insists a cancelled touch is a palm.
            touchSetters[6].invoke(b, action == ACTION_CANCEL ? TOOL_PALM : TOOL_FINGER);
            touchSetters[7].invoke(b, SystemClock.uptimeMillis() * 1_000_000L);
            sendTouch.invoke(to, touchSetters[8].invoke(b));
        }
    }

    private void key(int code) throws Exception {
        if (code != KeyEvent.KEYCODE_BACK) return;
        Object to;
        synchronized (this) {
            to = dpad;
        }
        if (to == null) return;
        Class<?> builder = Class.forName("android.hardware.input.VirtualKeyEvent$Builder");
        Method send = to.getClass().getMethod("sendKeyEvent", Class.forName("android.hardware.input.VirtualKeyEvent"));
        for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            Object b = builder.getConstructor().newInstance();
            builder.getMethod("setKeyCode", int.class).invoke(b, code);
            builder.getMethod("setAction", int.class).invoke(b, action);
            builder.getMethod("setEventTimeNanos", long.class).invoke(b, SystemClock.uptimeMillis() * 1_000_000L);
            send.invoke(to, builder.getMethod("build").invoke(b));
        }
    }

    // ------------------------------------------------------------------ closing

    /** Ends the window and everything it made. [tell] tells the app why (it didn't ask). */
    void close(String why, boolean tell) {
        IBinder to;
        IBinder.DeathRecipient death;
        synchronized (this) {
            if (closed) return;
            closed = true;
            to = app;
            death = appDeath;
        }
        removeTasks();
        revoke();
        closeQuietly(touchscreen);
        closeQuietly(dpad);
        if (display != null) {
            try {
                display.release();
            } catch (Throwable ignored) {
            }
        }
        closeDevice();
        if (tell) toAppDirect(to, why);
        if (to != null && death != null) {
            try {
                to.unlinkToDeath(death, 0);
            } catch (Throwable ignored) {
            }
        }
        synchronized (this) {
            app = null;
            streamSurface = null;
        }
        Log.i("camera window: closed" + (why != null ? " (" + why + ")" : ""));
        onEnded.ended(this);
    }

    private void toAppDirect(IBinder to, String why) {
        if (to == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(CameraWindowPlan.CALLBACK);
            p.writeString(why);
            to.transact(CameraWindowPlan.ENDED, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            p.recycle();
        }
    }

    private void closeDevice() {
        closeQuietly(camera);
        camera = null;
        closeQuietly(device);
        device = null;
    }

    private static void closeQuietly(Object o) {
        if (o == null) return;
        try {
            o.getClass().getMethod("close").invoke(o);
        } catch (Throwable ignored) {
        }
    }

    static String describe(Throwable t) {
        while (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
    }

    // ------------------------------------------------------------------ the Binder

    private final class WindowBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
            // Only the app this helper serves, as Android named it at the handoff.
            if (appUid < 0 || Binder.getCallingUid() != appUid) return false;
            try {
                data.enforceInterface(CameraWindowPlan.WINDOW);
            } catch (SecurityException e) {
                return false;
            }
            try {
                switch (code) {
                    case CameraWindowPlan.DISPLAY: {
                        Surface surface = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                        int w = data.readInt(), h = data.readInt(), density = data.readInt();
                        int id;
                        String why = null;
                        try {
                            id = display(surface, w, h, density);
                        } catch (Throwable t) {
                            id = -1;
                            why = "The window's screen couldn't be made.";
                            Log.i("camera window: display failed: " + describe(t));
                        }
                        if (reply != null) {
                            reply.writeInt(id);
                            reply.writeString(why);
                        }
                        return true;
                    }
                    case CameraWindowPlan.TOUCH:
                        touches(data);
                        return true;
                    case CameraWindowPlan.KEY:
                        key(data.readInt());
                        return true;
                    case CameraWindowPlan.LAUNCH: {
                        String pkg = data.readString();
                        String activity = data.readString();
                        String why = launch(pkg, activity);
                        if (reply != null) reply.writeString(why);
                        return true;
                    }
                    case CameraWindowPlan.CLOSE:
                        later(() -> close(null, false));
                        return true;
                    default:
                        return false;
                }
            } catch (Throwable t) {
                Log.i("camera window: call " + code + " failed: " + describe(t));
                return true;
            }
        }
    }
}
