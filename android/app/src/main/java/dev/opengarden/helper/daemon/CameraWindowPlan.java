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

import java.util.ArrayList;
import java.util.List;

/**
 * The camera window's decisions that need nothing of Android, so the app's unit tests can check
 * them: which mode to try, which picture sizes the virtual camera offers, and the window's wire
 * (the transaction codes both ends of its Binders use; the app's CameraWindow has the same).
 */
public final class CameraWindowPlan {
    private CameraWindowPlan() {
    }

    // ---- The wire: the helper's Binder (the app calls it) and the app's (the helper calls it).

    public static final String WINDOW = "dev.opengarden.helper.CameraWindow";
    public static final String CALLBACK = "dev.opengarden.app.CameraWindowCallback";

    /** App to helper: the Surface the display draws on (or none), its size and density; answered with the display's id. */
    public static final int DISPLAY = 1;
    /** App to helper, one way: touches on the display (see [TOUCH_FIELDS]). */
    public static final int TOUCH = 2;
    /** App to helper, one way: a key for the display (only Back). */
    public static final int KEY = 3;
    /**
     * App to helper: starts a package on the display (its launcher's activity, or the activity
     * named after it, for the debug build's check) and gives it the camera; answered null, or why not.
     */
    public static final int LAUNCH = 4;
    /** App to helper, one way: the window is over. */
    public static final int CLOSE = 5;

    /** Helper to app, one way: an app opened the camera; a stream's id, size, format, then its Surface. */
    public static final int STREAM = 1;
    /** Helper to app, one way: that stream closed. */
    public static final int STREAM_CLOSED = 2;
    /** Helper to app, one way: the window ended at the helper's end, and why (or null, or [ENDED_APP_CLOSED]). */
    public static final int ENDED = 3;
    /** Why, when the app on the display closed itself: nothing went wrong. */
    public static final String ENDED_APP_CLOSED = "app-closed";

    /** The provider method the helper calls with its Binder, and the bundle's keys. */
    public static final String HANDOFF = "camera-window";
    public static final String KEY_WINDOW = "window";
    public static final String KEY_CALLBACK = "callback";
    public static final String KEY_MODE = "mode";
    public static final String KEY_WHY = "why";

    public static final String MODE_WINDOW = "window";
    public static final String MODE_SYSTEM = "system";

    /** Each touch: action, pointer id, then x, y, pressure and size as floats. */
    public static final int TOUCH_FIELDS = 6;
    /** Touches in one transaction at most (Android's virtual touchscreens take 16 pointers). */
    public static final int MAX_POINTERS = 16;

    // ---- The mode

    /**
     * Whether to try the system-wide camera (an EXTERNAL camera every app lists) before the window:
     * unless the app asked for the window itself ([asked] "window"), or Android refused it before
     * in this helper's life (a build without external_camera_default_policy refuses every time).
     */
    public static boolean trySystemWide(String asked, boolean refusedBefore) {
        if (MODE_WINDOW.equals(asked)) return false;
        return !refusedBefore;
    }

    /** The mode the app is told, from whether the system-wide camera was made. */
    public static String mode(boolean systemWide) {
        return systemWide ? MODE_SYSTEM : MODE_WINDOW;
    }

    // ---- The sizes

    /** What the virtual camera offers when the app says nothing usable: 720p and 1080p at 30. */
    public static final int[][] DEFAULT_STREAMS = {{1280, 720, 30}, {1920, 1080, 30}};

    /**
     * The stream configurations from the app's list of {width, height, fps}: each kept if it is a
     * sane picture (even sides, 160 to 3840 pixels, 1 to 60 fps), without repeats, four at most.
     * None kept is the default 720p and 1080p.
     */
    public static int[][] streams(int[][] asked) {
        List<int[]> kept = new ArrayList<>();
        if (asked != null) {
            for (int[] s : asked) {
                if (s == null || s.length < 3) continue;
                int w = s[0], h = s[1], fps = s[2];
                if (w < 160 || h < 160 || w > 3840 || h > 3840 || w % 2 != 0 || h % 2 != 0) continue;
                if (fps < 1 || fps > 60) continue;
                boolean seen = false;
                for (int[] k : kept) if (k[0] == w && k[1] == h) seen = true;
                if (seen) continue;
                kept.add(new int[] {w, h, fps});
                if (kept.size() == 4) break;
            }
        }
        if (kept.isEmpty()) return DEFAULT_STREAMS.clone();
        return kept.toArray(new int[0][]);
    }

    /** Whether a display of [width] by [height] at [dpi] is one the helper will make. */
    public static boolean saneDisplay(int width, int height, int dpi) {
        return width >= 64 && height >= 64 && width <= 8192 && height <= 8192 && dpi >= 72 && dpi <= 1000;
    }

    /** Whether a touch's action is one a virtual touchscreen takes (down, up, move, cancel). */
    public static boolean touchAction(int action) {
        return action >= 0 && action <= 3;
    }
}
