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

import android.content.ClipData;
import android.content.ClipDescription;

import java.nio.charset.StandardCharsets;

/**
 * Diagnostics, run as shell:
 *   CLASSPATH=$(pm path dev.opengarden.dev | head -1 | cut -d: -f2) app_process / dev.opengarden.helper.daemon.Tool get
 * Prints what is on the clipboard (types, sizes and hashes; never the contents).
 *   ... Tool set "some text"   puts plain text on the clipboard, as the shell.
 *   ... Tool live SECONDS START_JSON [ACTION@SECONDS ...]   debug builds only: stands in for the
 *       app and runs one live session through the running helper (see LiveTest).
 *   ... Tool gesture STEPS x0,y0,x1,y1 [x0,y0,x1,y1 ...]   a touch gesture of one finger per
 *       quadruple, each from (x0,y0) to (x1,y1) in STEPS moves, on the phone's own screen as it is
 *       turned now: for trying multi-finger gestures, which adb's own input can't make.
 */
public final class Tool {
    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "get";
        if (cmd.equals("live") || cmd.equals("live-daemon")) {
            LiveTest.run(args);
            System.exit(0);
            return;
        }
        if (cmd.equals("gesture")) {
            gesture(args);
            System.exit(0);
            return;
        }
        if (cmd.equals("encode")) {
            LiveTest.encode(args);
            System.exit(0);
            return;
        }
        ShellClipboard cb = new ShellClipboard();
        if (cmd.equals("set") && args.length > 1) {
            System.out.println(cb.set(ClipData.newPlainText("tool", args[1])) ? "ok" : "failed");
            return;
        }
        ClipData cd = cb.get();
        if (cd == null) {
            System.out.println("clipboard: empty, or phone locked");
            return;
        }
        ClipDescription d = cd.getDescription();
        StringBuilder sb = new StringBuilder("mimes=");
        for (int i = 0; i < d.getMimeTypeCount(); i++) sb.append(i > 0 ? "," : "").append(d.getMimeType(i));
        if (d.getExtras() != null) sb.append(" extras=").append(d.getExtras().keySet());
        for (int i = 0; i < cd.getItemCount(); i++) {
            ClipData.Item it = cd.getItemAt(i);
            sb.append("\nitem ").append(i).append(':');
            if (it.getText() != null) {
                byte[] b = it.getText().toString().getBytes(StandardCharsets.UTF_8);
                sb.append(" text len=").append(b.length).append(" sha256=").append(Io.sha256(b), 0, 16);
            }
            if (it.getHtmlText() != null) sb.append(" html len=").append(it.getHtmlText().length());
            if (it.getUri() != null) sb.append(" uri=").append(it.getUri());
        }
        System.out.println(sb);
    }

    private static void gesture(String[] args) throws Exception {
        int steps = Integer.parseInt(args[1]);
        int n = args.length - 2;
        float[][] f = new float[n][];
        for (int i = 0; i < n; i++) {
            String[] p = args[i + 2].split(",");
            f[i] = new float[] {Float.parseFloat(p[0]), Float.parseFloat(p[1]), Float.parseFloat(p[2]), Float.parseFloat(p[3])};
        }
        Object manager;
        java.lang.reflect.Method inject;
        try {
            Class<?> global = Class.forName("android.hardware.input.InputManagerGlobal");
            manager = global.getMethod("getInstance").invoke(null);
            inject = global.getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
        } catch (Throwable t) {
            manager = android.hardware.input.InputManager.class.getMethod("getInstance").invoke(null);
            inject = android.hardware.input.InputManager.class.getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
        }
        android.view.MotionEvent.PointerProperties[] props = new android.view.MotionEvent.PointerProperties[n];
        android.view.MotionEvent.PointerCoords[] coords = new android.view.MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            props[i] = new android.view.MotionEvent.PointerProperties();
            props[i].id = i;
            props[i].toolType = android.view.MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new android.view.MotionEvent.PointerCoords();
            coords[i].pressure = 1f;
            coords[i].size = 1f;
        }
        long down = android.os.SystemClock.uptimeMillis();
        for (int s = 0; s <= steps; s++) {
            float t = s / (float) steps;
            for (int i = 0; i < n; i++) {
                coords[i].x = f[i][0] + (f[i][2] - f[i][0]) * t;
                coords[i].y = f[i][1] + (f[i][3] - f[i][1]) * t;
            }
            if (s == 0) {
                for (int k = 1; k <= n; k++) {
                    int action = k == 1 ? android.view.MotionEvent.ACTION_DOWN
                        : android.view.MotionEvent.ACTION_POINTER_DOWN | ((k - 1) << android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                    send(manager, inject, down, action, k, props, coords);
                }
            } else {
                send(manager, inject, down, android.view.MotionEvent.ACTION_MOVE, n, props, coords);
            }
            Thread.sleep(16);
        }
        for (int k = n; k >= 1; k--) {
            int action = k == 1 ? android.view.MotionEvent.ACTION_UP
                : android.view.MotionEvent.ACTION_POINTER_UP | ((k - 1) << android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            send(manager, inject, down, action, k, props, coords);
        }
        System.out.println("gesture: " + n + " fingers, " + steps + " steps");
    }

    private static void send(Object manager, java.lang.reflect.Method inject, long down, int action, int count,
                             android.view.MotionEvent.PointerProperties[] props, android.view.MotionEvent.PointerCoords[] coords) throws Exception {
        android.view.MotionEvent e = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, count,
                java.util.Arrays.copyOf(props, count), java.util.Arrays.copyOf(coords, count), 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        inject.invoke(manager, e, 2 /* INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH */);
        e.recycle();
    }
}
