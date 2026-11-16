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
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Debug builds only: can the shell give the phone's apps a camera of ours? A virtual device
 * (VirtualDeviceManager) with a virtual camera that draws a made-up test picture, and the
 * camera service's injection, as the shell.
 *
 *   CLASSPATH=$(pm path dev.opengarden.dev | head -1 | cut -d: -f2) app_process / dev.opengarden.helper.daemon.VirtualCameraTest flags
 *     the platform flags and support the virtual camera depends on
 *   ... VirtualCameraTest run <external|front> [width height fps]
 *     makes a self-managed CDM association for com.android.shell if it has none (app streaming
 *     profile, through `cmd companiondevice`), a virtual device (default camera policy for an
 *     external camera, custom for a front one), the camera and a display of the device's own;
 *     draws the test picture into whatever Surface the camera asks for; lists the cameras the
 *     default device and the virtual device see. Then runs until stopped, doing what
 *     /data/local/tmp/vcam.cmd says (one line, read and deleted every quarter second):
 *       list                                  the cameras again
 *       inject <internal-id> <external-id> [package]   CameraService.injectCamera (default package dev.opengarden.dev)
 *       uninject                              stops the injection
 *       grant [package]                       CAMERA for the package on the virtual device (default dev.opengarden.dev)
 *       revoke                                takes it back (stop does too)
 *       stop                                  closes everything it made, the association too, and exits
 *     An app started on the display (am start --display <id>) is on the virtual device.
 *
 * The test picture: the top left quarter magenta (255, 0, 255), the top right blue (0, 0, 255),
 * the bottom half eight bars: white, yellow, cyan, green, magenta, red, blue, black.
 * It never opens or reads the phone's own cameras.
 *
 * What it found on a Pixel 6a, Android 17 (CP4A.261105.040.A1), with VirtualCameraProbe:
 *   run front: the camera is "1" (front) to an app on the virtual device's display, and that
 *     app's frames are the test picture exactly, once the app has CAMERA on that device (grant).
 *     Apps on the phone's own screen don't see it, and can't open its id ("v3_1001": "Invalid
 *     camera id for device id 0").
 *   run external: refused, "Cannot create virtual camera with DEVICE_POLICY_DEFAULT for
 *     POLICY_TYPE_CAMERA." (external_camera_default_policy is off in this build).
 *   inject 1 v3_1001: "Cannot inject a virtual camera to replace an internal camera".
 *   inject 1 0 (a camera of the phone's own as the "external" one): the HAL can't open an
 *     injection session, onInjectionError(ERROR_INJECTION_SESSION).
 */
public final class VirtualCameraTest {

    private static final String SHELL = "com.android.shell";
    private static final String CONTROL = "/data/local/tmp/vcam.cmd";
    private static final String APP_STREAMING = "android.app.role.COMPANION_DEVICE_APP_STREAMING";
    /** A made-up, locally administered address: the association is self-managed, no device has it. */
    private static final String FAKE_MAC = "02:00:00:00:0a:6a";
    private static final String INJECTION_CALLBACK = "android.hardware.camera2.ICameraInjectionCallback";

    private static Context context;
    private static Object device; // VirtualDeviceManager.VirtualDevice
    private static Object camera; // VirtualCamera
    private static String cameraId;
    private static Integer associationMade; // the CDM association this run made, to remove at the end
    private static Object injection; // ICameraInjectionSession
    private static final Executor callbacks = Executors.newSingleThreadExecutor();
    private static volatile Painter painter;

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        context = ShellContext.get();
        String what = args.length > 0 ? args[0] : "flags";
        switch (what) {
            case "flags":
                flags();
                break;
            case "run": {
                boolean external = args.length < 2 || !args[1].equals("front");
                int w = args.length > 3 ? Integer.parseInt(args[2]) : 1280;
                int h = args.length > 3 ? Integer.parseInt(args[3]) : 720;
                int fps = args.length > 4 ? Integer.parseInt(args[4]) : 30;
                try {
                    run(external, w, h, fps);
                } catch (Throwable t) {
                    say("run failed: " + describe(t));
                    t.printStackTrace(System.out);
                    cleanUp();
                }
                break;
            }
            default:
                System.out.println("flags | run <external|front> [width height fps]");
        }
        System.out.flush();
        System.exit(0);
    }

    // ---------------------------------------------------------------------------------- flags

    /**
     * What the camera parts of the virtual device code run on here. The flag classes aren't on
     * app_process's class path; device_config shows the virtual device flags the build lets the
     * server set (external_camera_default_policy, which lets an external virtual camera be every
     * app's, isn't among them where it is built in off).
     */
    private static void flags() {
        for (String line : exec("device_config", "list", "virtual_devices").split("\\n")) {
            if (line.contains("camera")) say("device_config " + line.trim());
        }
        try {
            Class<?> vc = Class.forName("android.companion.virtual.camera.VirtualCamera");
            say("VirtualCamera.isSupported() = " + vc.getMethod("isSupported").invoke(null));
        } catch (Throwable t) {
            say("VirtualCamera.isSupported(): " + describe(t));
        }
    }

    // ------------------------------------------------------------------------------------ run

    private static void run(boolean external, int w, int h, int fps) throws Throwable {
        flags();
        int association = association();
        say("association id " + association + (associationMade != null ? " (made by this run)" : " (already there)"));

        Class<?> paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams");
        int policyTypeCamera = paramsClass.getField("POLICY_TYPE_CAMERA").getInt(null);
        int policy = paramsClass.getField(external ? "DEVICE_POLICY_DEFAULT" : "DEVICE_POLICY_CUSTOM").getInt(null);
        Class<?> builderClass = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
        Object builder = builderClass.getConstructor().newInstance();
        builderClass.getMethod("setName", String.class).invoke(builder, "OpenGarden camera test");
        builderClass.getMethod("setDevicePolicy", int.class, int.class).invoke(builder, policyTypeCamera, policy);
        Object params = builderClass.getMethod("build").invoke(builder);

        Class<?> iVdm = Class.forName("android.companion.virtual.IVirtualDeviceManager");
        Object service = Class.forName("android.companion.virtual.IVirtualDeviceManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, service("virtualdevice"));
        Class<?> vdmClass = Class.forName("android.companion.virtual.VirtualDeviceManager");
        Object vdm = vdmClass.getConstructor(iVdm, Context.class).newInstance(service, context);
        try {
            device = vdmClass.getMethod("createVirtualDevice", int.class, paramsClass).invoke(vdm, association, params);
        } catch (Throwable t) {
            say("createVirtualDevice failed: " + describe(t));
            throw t;
        }
        int deviceId = (int) device.getClass().getMethod("getDeviceId").invoke(device);
        say("virtual device " + deviceId + " made, camera policy " + (external ? "DEFAULT" : "CUSTOM"));

        Class<?> cbIface = Class.forName("android.companion.virtual.camera.VirtualCameraCallback");
        Object callback = Proxy.newProxyInstance(cbIface.getClassLoader(), new Class<?>[] {cbIface}, (proxy, method, a) -> {
            switch (method.getName()) {
                case "onOpenCamera":
                    say("camera: opened by a client");
                    break;
                case "onConfigureSession":
                    say("camera: session configured");
                    break;
                case "onStreamConfigured": {
                    int stream = (int) a[0];
                    Surface surface = (Surface) a[1];
                    say("camera: stream " + stream + " configured, " + a[2] + "x" + a[3] + " format " + a[4] + "; drawing the test picture");
                    Painter old = painter;
                    if (old != null) old.finish();
                    painter = new Painter(stream, surface, (int) a[2], (int) a[3], fps);
                    painter.start();
                    break;
                }
                case "onProcessCaptureRequest":
                    requests++;
                    if (requests == 1 || requests % 150 == 0) say("camera: capture request " + requests + " (stream " + a[0] + ", frame " + a[1] + ")");
                    break;
                case "onStreamClosed": {
                    say("camera: stream " + a[0] + " closed after " + requests + " capture requests");
                    Painter p = painter;
                    if (p != null && p.stream == (int) a[0]) {
                        p.finish();
                        painter = null;
                    }
                    requests = 0;
                    break;
                }
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == a[0];
                case "toString":
                    return "OpenGardenTestCameraCallback";
                default:
                    say("camera: " + method.getName());
            }
            return null;
        });

        Class<?> configBuilderClass = Class.forName("android.companion.virtual.camera.VirtualCameraConfig$Builder");
        Object cb = configBuilderClass.getConstructor(String.class).newInstance("OpenGarden test camera");
        configBuilderClass.getMethod("addStreamConfig", int.class, int.class, int.class, int.class)
                .invoke(cb, w, h, android.graphics.ImageFormat.YUV_420_888, fps);
        int facing = external ? CameraCharacteristics.LENS_FACING_EXTERNAL : CameraCharacteristics.LENS_FACING_FRONT;
        configBuilderClass.getMethod("setLensFacing", int.class).invoke(cb, facing);
        configBuilderClass.getMethod("setVirtualCameraCallback", Executor.class, cbIface).invoke(cb, callbacks, callback);
        Object config = configBuilderClass.getMethod("build").invoke(cb);
        Class<?> configClass = Class.forName("android.companion.virtual.camera.VirtualCameraConfig");
        try {
            camera = device.getClass().getMethod("createVirtualCamera", configClass).invoke(device, config);
        } catch (Throwable t) {
            say("createVirtualCamera failed: " + describe(t));
            throw t;
        }
        cameraId = (String) camera.getClass().getMethod("getId").invoke(camera);
        say("virtual camera made: id " + cameraId + ", " + (external ? "external" : "front") + ", " + w + "x" + h + " at " + fps + " fps");

        list(deviceId);
        new File(CONTROL).delete();
        display(deviceId);
        say("running; commands go in " + CONTROL);
        while (true) {
            String line = control();
            if (line == null) {
                Thread.sleep(250);
                continue;
            }
            say("command: " + line);
            String[] c = line.trim().split("\\s+");
            try {
                switch (c[0]) {
                    case "list":
                        list(deviceId);
                        break;
                    case "inject":
                        inject(c[1], c[2], c.length > 3 ? c[3] : "dev.opengarden.dev");
                        break;
                    case "uninject":
                        uninject();
                        break;
                    case "display":
                        display(deviceId);
                        break;
                    case "grant":
                        grant(c.length > 1 ? c[1] : "dev.opengarden.dev");
                        break;
                    case "revoke":
                        revoke();
                        break;
                    case "stop":
                        cleanUp();
                        return;
                    default:
                        say("commands: list | inject <internal> <external> [package] | uninject | display | grant [package] | revoke | stop");
                }
            } catch (Throwable t) {
                say(c[0] + " failed: " + describe(t));
            }
        }
    }

    private static volatile int requests;

    private static String control() {
        File f = new File(CONTROL);
        if (!f.exists()) return null;
        try {
            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
            f.delete();
            return s.isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    // ----------------------------------------------------------------------------------- list

    private static void list(int deviceId) {
        say("cameras the default device's apps see (from the shell's own context, device " + context.getDeviceId() + "):");
        listFrom(context);
        try {
            say("cameras apps on the virtual device " + deviceId + " see:");
            listFrom(context.createDeviceContext(deviceId));
        } catch (Throwable t) {
            say("  device context: " + describe(t));
        }
    }

    private static void listFrom(Context ctx) {
        try {
            java.lang.reflect.Constructor<CameraManager> make = CameraManager.class.getDeclaredConstructor(Context.class);
            make.setAccessible(true);
            CameraManager cm = make.newInstance(ctx);
            String[] ids;
            try {
                ids = (String[]) CameraManager.class.getMethod("getCameraIdListNoLazy").invoke(cm);
            } catch (ReflectiveOperationException e) {
                ids = cm.getCameraIdList();
            }
            for (String id : ids) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer f = cc.get(CameraCharacteristics.LENS_FACING);
                Integer level = cc.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
                say("  " + id + ": facing " + facing(f) + ", hardware level " + level
                        + (id.equals(cameraId) ? "   <- ours" : ""));
            }
            if (ids.length == 0) say("  (none)");
        } catch (Throwable t) {
            say("  list failed: " + describe(t));
        }
    }

    private static String facing(Integer f) {
        if (f == null) return "?";
        switch (f) {
            case CameraCharacteristics.LENS_FACING_FRONT: return "front";
            case CameraCharacteristics.LENS_FACING_BACK: return "back";
            case CameraCharacteristics.LENS_FACING_EXTERNAL: return "external";
            default: return String.valueOf(f);
        }
    }

    // --------------------------------------------------------------------------------- inject

    /**
     * ICameraService.injectCamera, as CameraManager.injectCamera calls it (its callback type is
     * an abstract class, so this goes to the service itself with a Binder of its own for the
     * callback). The service calls back only on an error.
     */
    private static void inject(String internal, String external, String pkg) throws Throwable {
        uninject();
        say("active camera clients before injecting: " + activeClients());
        Object service = Class.forName("android.hardware.ICameraService$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, service("media.camera"));
        Binder raw = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                try {
                    data.enforceInterface(INJECTION_CALLBACK);
                } catch (Throwable ignored) {
                }
                int error = data.dataAvail() >= 4 ? data.readInt() : -1;
                String[] names = {"ERROR_INJECTION_SESSION", "ERROR_INJECTION_SERVICE", "ERROR_INJECTION_UNSUPPORTED", "ERROR_INJECTION_INVALID_ERROR"};
                say("injection callback: transaction " + code + ", onInjectionError(" + error
                        + (error >= 0 && error < names.length ? " " + names[error] : "") + ")");
                return true;
            }
        };
        Class<?> cbIface = Class.forName(INJECTION_CALLBACK);
        Object cb = Class.forName(INJECTION_CALLBACK + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, raw);
        Method m = service.getClass().getMethod("injectCamera", String.class, String.class, String.class, cbIface);
        say("injectCamera(" + pkg + ", internal " + internal + ", external " + external + ")");
        try {
            injection = m.invoke(service, pkg, internal, external, cb);
            say("injectCamera returned a session: " + injection);
        } catch (Throwable t) {
            say("injectCamera threw: " + describe(t));
            return;
        }
        for (int i = 0; i < 6; i++) {
            Thread.sleep(500);
        }
        say("active camera clients 3 s after injecting: " + activeClients());
    }

    private static void uninject() {
        if (injection == null) return;
        try {
            injection.getClass().getMethod("stopInjection").invoke(injection);
            say("injection stopped (ICameraInjectionSession.stopInjection)");
        } catch (Throwable t) {
            say("closing the injection session: " + describe(t));
        }
        injection = null;
    }

    /** "Active Camera Clients" from dumpsys media.camera: which camera, which package. */
    private static String activeClients() {
        String dump = exec("dumpsys", "media.camera");
        int at = dump.indexOf("Active Camera Clients:");
        if (at < 0) return "?";
        int end = dump.indexOf("Allowed user IDs", at);
        String part = dump.substring(at + "Active Camera Clients:".length(), end > at ? end : Math.min(dump.length(), at + 2000));
        StringBuilder out = new StringBuilder();
        Matcher id = Pattern.compile("Camera ID: ([^\\s,]+)").matcher(part);
        Matcher pkg = Pattern.compile("Client Package Name: ([^\\s,]+)").matcher(part);
        while (id.find()) out.append(id.group(1)).append(pkg.find() ? "=" + pkg.group(1) : "").append(' ');
        String s = out.toString().trim();
        return s.isEmpty() ? part.trim().replace('\n', ' ') : s;
    }

    // ---------------------------------------------------------------------------- permission

    /**
     * The virtual device's own CAMERA permission for [pkg] (camera permission is per device: an
     * app on the virtual device needs it granted for the device's persistent id, which pm grant
     * can't say). PermissionManager.grantRuntimePermission(package, permission, persistentDeviceId).
     */
    private static void grant(String pkg) throws Throwable {
        String persistent = (String) device.getClass().getMethod("getPersistentDeviceId").invoke(device);
        Object pm = context.getSystemService("permission") /* PermissionManager, a system API */;
        pm.getClass().getMethod("grantRuntimePermission", String.class, String.class, String.class)
                .invoke(pm, pkg, android.Manifest.permission.CAMERA, persistent);
        granted = pkg;
        grantedOn = persistent;
        say("CAMERA granted to " + pkg + " on device " + persistent);
    }

    private static void revoke() {
        if (granted == null) return;
        try {
            Object pm = context.getSystemService("permission") /* PermissionManager, a system API */;
            pm.getClass().getMethod("revokeRuntimePermission", String.class, String.class, String.class, String.class)
                    .invoke(pm, granted, android.Manifest.permission.CAMERA, grantedOn, "OpenGarden camera test over");
            say("CAMERA revoked from " + granted + " on device " + grantedOn);
        } catch (Throwable t) {
            say("revoking: " + describe(t));
        }
        granted = null;
    }

    private static String granted, grantedOn;

    // -------------------------------------------------------------------------------- display

    /**
     * A display of the virtual device's own (trusted, its content only), drawn into an
     * ImageReader nobody looks at: apps started on it are on the virtual device, and see its
     * cameras. Its id is said, for `am start --display`.
     */
    private static void display(int deviceId) {
        if (displayReader != null) {
            say("virtual display already there: " + displayId);
            return;
        }
        displayReader = android.media.ImageReader.newInstance(1280, 720, android.graphics.PixelFormat.RGBA_8888, 2);
        android.os.HandlerThread t = new android.os.HandlerThread("vcam-display");
        t.start();
        displayReader.setOnImageAvailableListener(r -> {
            android.media.Image image = r.acquireLatestImage();
            if (image != null) image.close(); // dropped unseen
        }, new android.os.Handler(t.getLooper()));
        int flags = android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | (1 << 10); // VIRTUAL_DISPLAY_FLAG_TRUSTED
        android.hardware.display.VirtualDisplayConfig config = new android.hardware.display.VirtualDisplayConfig.Builder(
                "OpenGarden camera test display", 1280, 720, 320)
                .setFlags(flags).setSurface(displayReader.getSurface()).build();
        try {
            Object vd = device.getClass().getMethod("createVirtualDisplay", android.hardware.display.VirtualDisplayConfig.class,
                    Executor.class, android.hardware.display.VirtualDisplay.Callback.class).invoke(device, config, callbacks, null);
            displayId = ((android.hardware.display.VirtualDisplay) vd).getDisplay().getDisplayId();
            virtualDisplay = vd;
            say("virtual display " + displayId + " made on virtual device " + deviceId);
        } catch (Throwable e) {
            say("createVirtualDisplay failed: " + describe(e));
            displayReader.close();
            displayReader = null;
        }
    }

    private static android.media.ImageReader displayReader;
    private static Object virtualDisplay;
    private static int displayId = -1;

    // ---------------------------------------------------------------------------- association

    /** The shell's own CDM association, made (self-managed, app streaming) if it has none. */
    private static int association() throws Exception {
        Integer have = shellAssociation();
        if (have != null) return have;
        say("no CDM association for the shell; making one: self-managed, profile " + APP_STREAMING);
        // `associate USER PACKAGE MAC PROFILE SELF_MANAGED`; newer builds take --options instead.
        String out = exec("cmd", "companiondevice", "associate", "0", SHELL, FAKE_MAC, APP_STREAMING, "true");
        say("  cmd companiondevice associate 0 " + SHELL + " " + FAKE_MAC + " " + APP_STREAMING + " true: [" + out.trim() + "]");
        Integer made = waitForAssociation();
        if (made == null) {
            out = exec("cmd", "companiondevice", "associate", "0", SHELL, "--profile", APP_STREAMING, "--self-managed", "true");
            say("  cmd companiondevice associate (options): " + out.trim());
            made = waitForAssociation();
        }
        if (made == null) throw new IllegalStateException("couldn't make a CDM association for the shell");
        associationMade = made;
        say("  roles: app streaming holders now " + exec("cmd", "role", "get-role-holders", APP_STREAMING).trim());
        return made;
    }

    private static Integer waitForAssociation() throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            Integer id = shellAssociation();
            if (id != null) return id;
            Thread.sleep(250);
        }
        return null;
    }

    private static Integer shellAssociation() {
        String list = exec("cmd", "companiondevice", "list", "0");
        Matcher m = Pattern.compile("mId=(\\d+), mUserId=0, mPackageName='" + Pattern.quote(SHELL) + "'").matcher(list);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    // -------------------------------------------------------------------------------- cleanup

    private static void cleanUp() {
        uninject();
        revoke();
        Painter p = painter;
        if (p != null) p.finish();
        if (camera != null) {
            try {
                camera.getClass().getMethod("close").invoke(camera);
                say("virtual camera closed");
            } catch (Throwable t) {
                say("closing the camera: " + describe(t));
            }
            camera = null;
        }
        if (virtualDisplay != null) {
            ((android.hardware.display.VirtualDisplay) virtualDisplay).release();
            virtualDisplay = null;
            say("virtual display released");
        }
        if (displayReader != null) {
            displayReader.close();
            displayReader = null;
        }
        if (device != null) {
            try {
                device.getClass().getMethod("close").invoke(device);
                say("virtual device closed");
            } catch (Throwable t) {
                say("closing the device: " + describe(t));
            }
            device = null;
        }
        if (associationMade != null) {
            String out = exec("cmd", "companiondevice", "disassociate", "0", SHELL, FAKE_MAC);
            say("cmd companiondevice disassociate 0 " + SHELL + " " + FAKE_MAC + ": [" + out.trim() + "]");
            if (shellAssociation() != null) {
                out = exec("cmd", "companiondevice", "disassociate", "0", SHELL, "--id", String.valueOf(associationMade));
                say("  disassociate --id: " + out.trim());
            }
            say("shell association left: " + shellAssociation());
            say("roles: app streaming holders now [" + exec("cmd", "role", "get-role-holders", APP_STREAMING).trim() + "]");
            associationMade = null;
        }
        say("cleaned up");
    }

    // -------------------------------------------------------------------------------- drawing

    /** Draws the test picture into the camera's Surface at the camera's rate until stopped. */
    private static final class Painter extends Thread {
        final int stream;
        private final Surface surface;
        private final int w, h, fps;
        private volatile boolean stopped;

        Painter(int stream, Surface surface, int w, int h, int fps) {
            super("vcam-painter-" + stream);
            this.stream = stream;
            this.surface = surface;
            this.w = w;
            this.h = h;
            this.fps = Math.max(1, fps);
        }

        void finish() {
            stopped = true;
            interrupt();
        }

        @Override public void run() {
            Paint paint = new Paint();
            int[] bars = {Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.RED, Color.BLUE, Color.BLACK};
            long frames = 0, t0 = System.currentTimeMillis();
            boolean hardware = false;
            while (!stopped && surface.isValid()) {
                Canvas canvas;
                try {
                    canvas = hardware ? surface.lockHardwareCanvas() : surface.lockCanvas(null);
                } catch (Throwable t) {
                    if (!hardware) {
                        say("painter: lockCanvas failed (" + describe(t) + "); trying lockHardwareCanvas");
                        hardware = true;
                        continue;
                    }
                    say("painter: lockHardwareCanvas failed: " + describe(t));
                    break;
                }
                int cw = canvas.getWidth(), ch = canvas.getHeight();
                paint.setColor(Color.rgb(255, 0, 255));
                canvas.drawRect(0, 0, cw / 2f, ch / 2f, paint);
                paint.setColor(Color.rgb(0, 0, 255));
                canvas.drawRect(cw / 2f, 0, cw, ch / 2f, paint);
                for (int i = 0; i < bars.length; i++) {
                    paint.setColor(bars[i]);
                    canvas.drawRect(cw * i / (float) bars.length, ch / 2f, cw * (i + 1) / (float) bars.length, ch, paint);
                }
                try {
                    surface.unlockCanvasAndPost(canvas);
                } catch (Throwable t) {
                    say("painter: post failed: " + describe(t));
                    break;
                }
                if (frames++ == 0) say("painter: first frame drawn, canvas " + cw + "x" + ch + (hardware ? " (hardware)" : " (software)"));
                long due = t0 + frames * 1000 / fps;
                long wait = due - System.currentTimeMillis();
                if (wait > 0) {
                    try {
                        Thread.sleep(wait);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
            say("painter: stream " + stream + " stopped after " + frames + " frames");
        }
    }

    // --------------------------------------------------------------------------------- helpers

    private static IBinder service(String name) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        return (IBinder) sm.getMethod("getService", String.class).invoke(null, name);
    }

    private static String exec(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            p.waitFor();
            return out.toString();
        } catch (Exception e) {
            return "exec failed: " + e;
        }
    }

    private static String describe(Throwable t) {
        while (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) t = t.getCause();
        StringBuilder s = new StringBuilder(t.getClass().getName() + ": " + t.getMessage());
        Throwable c = t.getCause();
        if (c != null && c != t) s.append(" / caused by ").append(c.getClass().getName()).append(": ").append(c.getMessage());
        return s.toString();
    }

    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);

    static synchronized void say(String line) {
        System.out.println(TIME.format(new Date()) + " " + line);
        System.out.flush();
    }
}
