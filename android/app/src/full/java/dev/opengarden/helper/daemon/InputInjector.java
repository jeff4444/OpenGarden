/*
 * Derived from scrcpy (https://github.com/Genymobile/scrcpy), files
 * server/src/main/java/com/genymobile/scrcpy/control/{Controller,PointersState,Pointer}.java,
 * wrappers/InputManager.java and device/Device.java at commit
 * a60891aea193d92e7e5c3942700eca63f9d19a5f.
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 * Licensed under the Apache License, Version 2.0 (legal/LICENSE-Apache-2.0.txt).
 * Apache License 2.0, modified for OpenGarden, 2026: input as OpenGarden's JSON (fractions of the
 * picture, W3C key codes, typed text, a phone's own keys) in place of scrcpy's binary messages,
 * turned back to a separate display's own way up.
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

import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Input from the watcher, put into the phone as if it were touched and typed on (INJECT_EVENTS,
 * which the shell has). Messages are those of PROTOCOL.md "Input": `touch`, `mouse`, `scroll`,
 * `key`, `text`, `nav`, positions being fractions of the picture. Each goes to the session's
 * display, turned the display's way up.
 *
 * Text goes in as key events from Android's virtual keyboard map, so it reaches every app but
 * only covers what that map can type (ASCII and some accents); anything else is skipped and
 * counted, never logged.
 */
final class InputInjector {
    private static final int MAX_POINTERS = 10;
    /** The mouse's finger, apart from the watcher's touch ids. */
    private static final long MOUSE = Long.MIN_VALUE;

    private final int slot;
    private final Supplier<ScreenSession.Target> where;
    private final List<Pointer> pointers = new ArrayList<>();
    private final MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[MAX_POINTERS];
    private final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[MAX_POINTERS];
    private long downTime;
    private int skipped;

    private static final class Pointer {
        final long id;
        final int localId;
        float x;
        float y;
        float pressure;
        boolean up;

        Pointer(long id, int localId) {
            this.id = id;
            this.localId = localId;
        }
    }

    InputInjector(int slot, Supplier<ScreenSession.Target> where) {
        this.slot = slot;
        this.where = where;
        for (int i = 0; i < MAX_POINTERS; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].orientation = 0;
            coords[i].size = 0.01f;
        }
    }

    /** One input message. Called on one thread, in order. */
    synchronized void handle(JSONObject m) {
        ScreenSession.Target t = where.get();
        if (t == null) return; // the picture isn't there yet, or is being made again
        try {
            switch (m.optString("t")) {
                case "touch":
                    touch(t, m);
                    break;
                case "mouse":
                    mouse(t, m);
                    break;
                case "scroll":
                    scroll(t, m);
                    break;
                case "key":
                    key(t, m);
                    break;
                case "text":
                    text(t, m.optString("s"));
                    break;
                case "nav":
                    nav(t, m.optString("k"));
                    break;
                default:
                    break;
            }
        } catch (Throwable e) {
            Log.i("slot " + slot + ": input could not be put in: " + e.getClass().getSimpleName());
        }
    }

    /** Lifts any finger still down (the session ended mid-touch). */
    synchronized void release() {
        ScreenSession.Target t = where.get();
        if (!pointers.isEmpty() && t != null) {
            int n = fill();
            long now = SystemClock.uptimeMillis();
            inject(MotionEvent.obtain(downTime, now, MotionEvent.ACTION_CANCEL, n, props, coords, 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, 0), t.displayId);
        }
        pointers.clear();
        if (skipped > 0) Log.i("slot " + slot + ": " + skipped + " typed characters had no key and were skipped");
    }

    // ------------------------------------------------------------------ touch

    private void touch(ScreenSession.Target t, JSONObject m) {
        String a = m.optString("a");
        int action;
        switch (a) {
            case "down":
                action = MotionEvent.ACTION_DOWN;
                break;
            case "move":
                action = MotionEvent.ACTION_MOVE;
                break;
            case "up":
                action = MotionEvent.ACTION_UP;
                break;
            case "cancel":
                cancel(t);
                return;
            default:
                return;
        }
        float[] p = map(t, m.optDouble("x", 0.5), m.optDouble("y", 0.5));
        float pressure = action == MotionEvent.ACTION_UP ? 0f : (float) m.optDouble("p", 1.0);
        finger(t, action, m.optLong("id", 0), p[0], p[1], pressure);
    }

    private void cancel(ScreenSession.Target t) {
        if (pointers.isEmpty()) return;
        int n = fill();
        long now = SystemClock.uptimeMillis();
        inject(MotionEvent.obtain(downTime, now, MotionEvent.ACTION_CANCEL, n, props, coords, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0), t.displayId);
        pointers.clear();
    }

    /** A finger down, moved or up; several at once make one multi-touch gesture, as scrcpy's PointersState. */
    private void finger(ScreenSession.Target t, int action, long id, float x, float y, float pressure) {
        long now = SystemClock.uptimeMillis();
        int index = indexOf(id);
        if (index < 0) {
            if (action != MotionEvent.ACTION_DOWN) return; // a move or up for a finger we never saw go down
            if (pointers.size() >= MAX_POINTERS) return;
            pointers.add(new Pointer(id, freeLocalId()));
            index = pointers.size() - 1;
        }
        Pointer pointer = pointers.get(index);
        pointer.x = x;
        pointer.y = y;
        pointer.pressure = pressure;
        pointer.up = action == MotionEvent.ACTION_UP;
        int count = fill();
        if (count == 1) {
            if (action == MotionEvent.ACTION_DOWN) downTime = now;
        } else if (action == MotionEvent.ACTION_UP) {
            action = MotionEvent.ACTION_POINTER_UP | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        } else if (action == MotionEvent.ACTION_DOWN) {
            action = MotionEvent.ACTION_POINTER_DOWN | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        }
        MotionEvent e = MotionEvent.obtain(downTime, now, action, count, props, coords, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        pointers.removeIf(q -> q.up);
        inject(e, t.displayId);
    }

    private int indexOf(long id) {
        for (int i = 0; i < pointers.size(); i++) if (pointers.get(i).id == id) return i;
        return -1;
    }

    private int freeLocalId() {
        for (int local = 0; local < MAX_POINTERS; local++) {
            boolean used = false;
            for (Pointer p : pointers) used |= p.localId == local;
            if (!used) return local;
        }
        return 0;
    }

    private int fill() {
        int n = pointers.size();
        for (int i = 0; i < n; i++) {
            Pointer p = pointers.get(i);
            props[i].id = p.localId;
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i].x = p.x;
            coords[i].y = p.y;
            coords[i].pressure = p.pressure;
        }
        return n;
    }

    /**
     * A fraction of the picture as a point on the display. A separate display's picture comes the
     * way the display was made, and the watcher turns it [rotation] degrees clockwise to show it
     * upright; the point is turned the same way, then scaled to the display as it is turned.
     */
    static float[] map(ScreenSession.Target t, double fx, double fy) {
        double x = Math.max(0, Math.min(1, fx));
        double y = Math.max(0, Math.min(1, fy));
        for (int r = t.rotation; r >= 90; r -= 90) {
            double nx = 1 - y;
            y = x;
            x = nx;
        }
        return new float[]{(float) (x * (t.width - 1)), (float) (y * (t.height - 1))};
    }

    // ------------------------------------------------------------------ mouse and scroll

    /** On a phone the mouse is a finger: the left button touches, right is Back, middle is Home. */
    private void mouse(ScreenSession.Target t, JSONObject m) {
        String a = m.optString("a");
        String b = m.optString("b", "left");
        if (!"left".equals(b)) {
            if ("down".equals(a)) press(t, "right".equals(b) ? KeyEvent.KEYCODE_BACK : KeyEvent.KEYCODE_HOME, 0);
            return;
        }
        if (!m.has("x") || !m.has("y")) return; // a computer's relative mouse means nothing here
        float[] p = map(t, m.optDouble("x"), m.optDouble("y"));
        switch (a) {
            case "down":
                finger(t, MotionEvent.ACTION_DOWN, MOUSE, p[0], p[1], 1f);
                break;
            case "move":
                if (indexOf(MOUSE) >= 0) finger(t, MotionEvent.ACTION_MOVE, MOUSE, p[0], p[1], 1f);
                break;
            case "up":
                finger(t, MotionEvent.ACTION_UP, MOUSE, p[0], p[1], 0f);
                break;
            default:
                break;
        }
    }

    /** Lines, as a web page's wheel: positive dy scrolls down (Android's vertical axis is the other way). */
    private void scroll(ScreenSession.Target t, JSONObject m) {
        float[] p = map(t, m.optDouble("x", 0.5), m.optDouble("y", 0.5));
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0;
        pp[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = p[0];
        pc[0].y = p[1];
        pc[0].setAxisValue(MotionEvent.AXIS_HSCROLL, (float) m.optDouble("dx", 0));
        pc[0].setAxisValue(MotionEvent.AXIS_VSCROLL, (float) -m.optDouble("dy", 0));
        inject(MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, pp, pc, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0), t.displayId);
    }

    // ------------------------------------------------------------------ keys

    private void key(ScreenSession.Target t, JSONObject m) {
        Integer code = KEYS.get(m.optString("code"));
        if (code == null) return;
        int action = "up".equals(m.optString("a")) ? KeyEvent.ACTION_UP : KeyEvent.ACTION_DOWN;
        long now = SystemClock.uptimeMillis();
        inject(new KeyEvent(now, now, action, code, 0, meta(m.opt("mods")), KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD), t.displayId);
    }

    private static int meta(Object mods) {
        List<String> names = new ArrayList<>();
        if (mods instanceof JSONArray) {
            JSONArray a = (JSONArray) mods;
            for (int i = 0; i < a.length(); i++) names.add(a.optString(i));
        } else if (mods instanceof String) {
            for (String s : ((String) mods).split("[ ,+]")) names.add(s);
        }
        int meta = 0;
        for (String n : names) {
            switch (n) {
                case "shift":
                    meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
                    break;
                case "ctrl":
                    meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
                    break;
                case "alt":
                    meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
                    break;
                case "meta":
                    meta |= KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
                    break;
                default:
                    break;
            }
        }
        return meta;
    }

    private void text(ScreenSession.Target t, String s) {
        if (s == null || s.isEmpty()) return;
        KeyCharacterMap map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        char[] one = new char[1];
        for (int i = 0; i < s.length(); i++) {
            one[0] = s.charAt(i);
            KeyEvent[] events = map.getEvents(one);
            if (events == null) {
                skipped++;
                continue;
            }
            for (KeyEvent e : events) inject(KeyEvent.changeTimeRepeat(e, SystemClock.uptimeMillis(), 0), t.displayId);
        }
    }

    private void nav(ScreenSession.Target t, String k) {
        switch (k) {
            case "back":
                press(t, KeyEvent.KEYCODE_BACK, 0);
                break;
            case "home":
                press(t, KeyEvent.KEYCODE_HOME, 0);
                break;
            case "recents":
                press(t, KeyEvent.KEYCODE_APP_SWITCH, 0);
                break;
            case "notifications":
                if (!expandNotifications()) press(t, KeyEvent.KEYCODE_NOTIFICATION, 0);
                break;
            case "power":
                press(t, KeyEvent.KEYCODE_POWER, 0);
                break;
            case "volume_up":
                press(t, KeyEvent.KEYCODE_VOLUME_UP, 0);
                break;
            case "volume_down":
                press(t, KeyEvent.KEYCODE_VOLUME_DOWN, 0);
                break;
            default:
                break;
        }
    }

    private void press(ScreenSession.Target t, int code, int meta) {
        long now = SystemClock.uptimeMillis();
        inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD), t.displayId);
        inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD), t.displayId);
    }

    /** The notification shade, as the status bar's own service opens it (EXPAND_STATUS_BAR). */
    private static boolean expandNotifications() {
        try {
            Object bar = Displays.service("statusbar", "com.android.internal.statusbar.IStatusBarService");
            bar.getClass().getMethod("expandNotificationsPanel").invoke(bar);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ injection

    private static InputManager manager;
    private static Method injectInputEvent;
    private static Method setDisplayId;
    private static long lastFailLogAt;

    /** Puts [event] in on [displayId], without waiting for it to be handled. */
    static boolean inject(InputEvent event, int displayId) {
        try {
            synchronized (InputInjector.class) {
                if (injectInputEvent == null) {
                    manager = MainLooper.context().getSystemService(InputManager.class);
                    injectInputEvent = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
                    setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
                }
            }
            if (displayId != 0) setDisplayId.invoke(event, displayId);
            return (boolean) injectInputEvent.invoke(manager, event, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */);
        } catch (Throwable t) {
            long now = SystemClock.uptimeMillis();
            if (now - lastFailLogAt > 5000) {
                lastFailLogAt = now;
                Throwable c = t.getCause() != null ? t.getCause() : t;
                Log.i("input could not be put in: " + c.getClass().getSimpleName());
            }
            return false;
        }
    }

    /** W3C KeyboardEvent.code to Android's key codes. */
    private static final Map<String, Integer> KEYS = new HashMap<>();

    static {
        for (char c = 'A'; c <= 'Z'; c++) KEYS.put("Key" + c, KeyEvent.KEYCODE_A + (c - 'A'));
        for (int d = 0; d <= 9; d++) {
            KEYS.put("Digit" + d, KeyEvent.KEYCODE_0 + d);
            KEYS.put("Numpad" + d, KeyEvent.KEYCODE_NUMPAD_0 + d);
        }
        for (int f = 1; f <= 12; f++) KEYS.put("F" + f, KeyEvent.KEYCODE_F1 + f - 1);
        String[][] named = {
                {"Enter", "" + KeyEvent.KEYCODE_ENTER}, {"NumpadEnter", "" + KeyEvent.KEYCODE_NUMPAD_ENTER},
                {"Escape", "" + KeyEvent.KEYCODE_ESCAPE}, {"Backspace", "" + KeyEvent.KEYCODE_DEL},
                {"Delete", "" + KeyEvent.KEYCODE_FORWARD_DEL}, {"Tab", "" + KeyEvent.KEYCODE_TAB},
                {"Space", "" + KeyEvent.KEYCODE_SPACE}, {"Insert", "" + KeyEvent.KEYCODE_INSERT},
                {"ArrowLeft", "" + KeyEvent.KEYCODE_DPAD_LEFT}, {"ArrowRight", "" + KeyEvent.KEYCODE_DPAD_RIGHT},
                {"ArrowUp", "" + KeyEvent.KEYCODE_DPAD_UP}, {"ArrowDown", "" + KeyEvent.KEYCODE_DPAD_DOWN},
                {"Home", "" + KeyEvent.KEYCODE_MOVE_HOME}, {"End", "" + KeyEvent.KEYCODE_MOVE_END},
                {"PageUp", "" + KeyEvent.KEYCODE_PAGE_UP}, {"PageDown", "" + KeyEvent.KEYCODE_PAGE_DOWN},
                {"Minus", "" + KeyEvent.KEYCODE_MINUS}, {"Equal", "" + KeyEvent.KEYCODE_EQUALS},
                {"BracketLeft", "" + KeyEvent.KEYCODE_LEFT_BRACKET}, {"BracketRight", "" + KeyEvent.KEYCODE_RIGHT_BRACKET},
                {"Backslash", "" + KeyEvent.KEYCODE_BACKSLASH}, {"Semicolon", "" + KeyEvent.KEYCODE_SEMICOLON},
                {"Quote", "" + KeyEvent.KEYCODE_APOSTROPHE}, {"Backquote", "" + KeyEvent.KEYCODE_GRAVE},
                {"Comma", "" + KeyEvent.KEYCODE_COMMA}, {"Period", "" + KeyEvent.KEYCODE_PERIOD},
                {"Slash", "" + KeyEvent.KEYCODE_SLASH}, {"IntlBackslash", "" + KeyEvent.KEYCODE_BACKSLASH},
                {"ShiftLeft", "" + KeyEvent.KEYCODE_SHIFT_LEFT}, {"ShiftRight", "" + KeyEvent.KEYCODE_SHIFT_RIGHT},
                {"ControlLeft", "" + KeyEvent.KEYCODE_CTRL_LEFT}, {"ControlRight", "" + KeyEvent.KEYCODE_CTRL_RIGHT},
                {"AltLeft", "" + KeyEvent.KEYCODE_ALT_LEFT}, {"AltRight", "" + KeyEvent.KEYCODE_ALT_RIGHT},
                {"MetaLeft", "" + KeyEvent.KEYCODE_META_LEFT}, {"MetaRight", "" + KeyEvent.KEYCODE_META_RIGHT},
                {"CapsLock", "" + KeyEvent.KEYCODE_CAPS_LOCK}, {"ContextMenu", "" + KeyEvent.KEYCODE_MENU},
                {"NumpadAdd", "" + KeyEvent.KEYCODE_NUMPAD_ADD}, {"NumpadSubtract", "" + KeyEvent.KEYCODE_NUMPAD_SUBTRACT},
                {"NumpadMultiply", "" + KeyEvent.KEYCODE_NUMPAD_MULTIPLY}, {"NumpadDivide", "" + KeyEvent.KEYCODE_NUMPAD_DIVIDE},
                {"NumpadDecimal", "" + KeyEvent.KEYCODE_NUMPAD_DOT}, {"NumLock", "" + KeyEvent.KEYCODE_NUM_LOCK},
                {"MediaPlayPause", "" + KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE}, {"MediaTrackNext", "" + KeyEvent.KEYCODE_MEDIA_NEXT},
                {"MediaTrackPrevious", "" + KeyEvent.KEYCODE_MEDIA_PREVIOUS}, {"MediaStop", "" + KeyEvent.KEYCODE_MEDIA_STOP},
                {"AudioVolumeUp", "" + KeyEvent.KEYCODE_VOLUME_UP}, {"AudioVolumeDown", "" + KeyEvent.KEYCODE_VOLUME_DOWN},
                {"AudioVolumeMute", "" + KeyEvent.KEYCODE_VOLUME_MUTE}, {"BrowserBack", "" + KeyEvent.KEYCODE_BACK},
                {"Copy", "" + KeyEvent.KEYCODE_COPY}, {"Cut", "" + KeyEvent.KEYCODE_CUT}, {"Paste", "" + KeyEvent.KEYCODE_PASTE},
        };
        for (String[] n : named) KEYS.put(n[0], Integer.parseInt(n[1]));
    }
}
