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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The camera window ([CameraWindow]), one at a time, and the companion-device association its
 * virtual device stands on: a self-managed one for the shell (app streaming), made the first
 * time a window opens and removed once none is left. Only the shell may make one without asking.
 *
 * On the app's connection:
 *   from the app  {"t":"camwin.open","nonce","streams":[[w,h,fps],...],"mode"}
 *                   "mode" "window" skips trying the system-wide camera (for tests)
 *                 {"t":"camwin.close"}
 *   the answer    the helper calls the app's provider (<package>.camerawindow), method
 *                 "camera-window", with the nonce and its window's Binder and mode, or why it couldn't
 *                 (see CameraWindowHandoff); the rest goes over the Binders.
 * A window lasts as long as the app's Binder, not the connection: a reconnect leaves it be.
 */
final class CameraWindows {
    private static final String SHELL = "com.android.shell";
    private static final String APP_STREAMING = "android.app.role.COMPANION_DEVICE_APP_STREAMING";
    /** A made-up, locally administered address: the association is self-managed, no device has it. */
    private static final String MAC = "02:00:00:0c:a3:01";

    private final String pkg;
    private final String authority;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "camera-windows");
        t.setDaemon(true);
        return t;
    });

    private CameraWindow current;              // guarded by this
    /** Android refused the system-wide camera once: it will again, until the phone is updated. */
    private volatile boolean systemRefused;

    CameraWindows(String pkg) {
        this.pkg = pkg;
        this.authority = pkg + ".camerawindow";
    }

    /** An association left by a helper that stopped with a window open goes, once nothing uses it. */
    void cleanUpLater() {
        worker.execute(this::removeAssociationIfIdle);
    }

    void open(JSONObject m) {
        String nonce = m.optString("nonce");
        if (!nonce.matches("[0-9a-f]{32}")) return;
        String asked = m.optString("mode", null);
        int[][] streams = streams(m.optJSONArray("streams"));
        worker.execute(() -> doOpen(nonce, asked, streams));
    }

    void close() {
        worker.execute(() -> {
            CameraWindow w;
            synchronized (this) {
                w = current;
            }
            if (w != null) w.close(null, false);
        });
    }

    private void doOpen(String nonce, String asked, int[][] streams) {
        CameraWindow old;
        synchronized (this) {
            old = current;
            current = null;
        }
        if (old != null) old.close("Another camera window opened.", true);

        CameraWindow window;
        try {
            int association = association();
            boolean trySystem = CameraWindowPlan.trySystemWide(asked, systemRefused);
            window = CameraWindow.make(MainLooper.context(), pkg, association, trySystem, streams, this::ended, why -> {
                systemRefused = true;
                Log.i("camera window: Android won't let the camera be every app's (" + why + "); it runs in a window");
            });
        } catch (Throwable t) {
            Log.i("camera window: couldn't be made: " + CameraWindow.describe(t));
            refuse(nonce, "Android wouldn't make the camera here.");
            removeAssociationIfIdle();
            return;
        }
        Bundle extras = new Bundle();
        extras.putBinder(CameraWindowPlan.KEY_WINDOW, window.binder);
        extras.putString(CameraWindowPlan.KEY_MODE, CameraWindowPlan.mode(window.system));
        try {
            CameraWindowHandoff.Answer answer = CameraWindowHandoff.call(pkg, authority, CameraWindowPlan.HANDOFF, nonce, extras, window::expect);
            android.os.IBinder callback = answer.reply != null ? answer.reply.getBinder(CameraWindowPlan.KEY_CALLBACK) : null;
            if (callback == null) throw new IllegalStateException("the app didn't take the window");
            synchronized (this) {
                current = window;
            }
            window.attach(callback);
            Log.i("camera window: handed to the app (" + CameraWindowPlan.mode(window.system) + ")");
        } catch (Throwable t) {
            Log.i("camera window: the app couldn't be given it: " + CameraWindow.describe(t));
            window.close(null, false);
        }
    }

    /** Tells the app its window won't come, so it doesn't wait. */
    private void refuse(String nonce, String why) {
        Bundle extras = new Bundle();
        extras.putString(CameraWindowPlan.KEY_WHY, why);
        try {
            CameraWindowHandoff.call(pkg, authority, CameraWindowPlan.HANDOFF, nonce, extras, uid -> { });
        } catch (Throwable t) {
            Log.i("camera window: the app couldn't be told: " + CameraWindow.describe(t));
        }
    }

    private void ended(CameraWindow window) {
        synchronized (this) {
            if (current == window) current = null;
        }
        worker.execute(this::removeAssociationIfIdle);
    }

    private static int[][] streams(JSONArray list) {
        if (list == null) return CameraWindowPlan.streams(null);
        int[][] asked = new int[Math.min(list.length(), 8)][];
        for (int i = 0; i < asked.length; i++) {
            JSONArray s = list.optJSONArray(i);
            asked[i] = s == null || s.length() < 3 ? null : new int[] {s.optInt(0), s.optInt(1), s.optInt(2)};
        }
        return CameraWindowPlan.streams(asked);
    }

    // ------------------------------------------------------------------ the association

    /** The shell's association for the camera's device: the one there, or a new one. */
    private int association() throws Exception {
        Integer have = findAssociation();
        if (have != null) return have;
        // `associate USER PACKAGE MAC PROFILE SELF_MANAGED`; newer builds may take options instead.
        exec("cmd", "companiondevice", "associate", "0", SHELL, MAC, APP_STREAMING, "true");
        Integer made = waitForAssociation();
        if (made == null) {
            exec("cmd", "companiondevice", "associate", "0", SHELL, MAC, "--profile", APP_STREAMING, "--self-managed");
            made = waitForAssociation();
        }
        if (made == null) throw new IllegalStateException("no association");
        Log.i("camera window: made association " + made);
        return made;
    }

    private Integer waitForAssociation() throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            Integer id = findAssociation();
            if (id != null) return id;
            Thread.sleep(150);
        }
        return null;
    }

    private void removeAssociationIfIdle() {
        synchronized (this) {
            if (current != null) return;
        }
        Integer id = findAssociation();
        if (id == null) return;
        exec("cmd", "companiondevice", "disassociate", "0", SHELL, MAC);
        if (findAssociation() != null) exec("cmd", "companiondevice", "disassociate", "0", SHELL, "--id", String.valueOf(id));
        Log.i("camera window: association " + id + (findAssociation() == null ? " removed" : " couldn't be removed"));
    }

    /** The shell's association with this window's made-up address, from `cmd companiondevice list`. */
    static Integer findAssociation() {
        return parseAssociation(exec("cmd", "companiondevice", "list", "0"));
    }

    static Integer parseAssociation(String list) {
        Pattern id = Pattern.compile("mId=(\\d+)");
        for (String line : list.split("\n")) {
            if (!line.contains("mPackageName='" + SHELL + "'")) continue;
            if (!line.toLowerCase(java.util.Locale.ROOT).contains(MAC)) continue;
            Matcher m = id.matcher(line);
            if (m.find()) return Integer.parseInt(m.group(1));
        }
        return null;
    }

    private static String exec(String... command) {
        Process p = null;
        try {
            p = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            p.waitFor(10, TimeUnit.SECONDS);
            return out.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            if (p != null) p.destroy();
        }
    }
}
