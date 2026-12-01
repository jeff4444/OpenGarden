/*
 * Derived from scrcpy (https://github.com/Genymobile/scrcpy), files
 * server/src/main/java/com/genymobile/scrcpy/video/{ScreenCapture,NewDisplayCapture}.java,
 * display/DisplayMonitor.java and device/Device.java (startApp) at commit
 * a60891aea193d92e7e5c3942700eca63f9d19a5f.
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 * Licensed under the Apache License, Version 2.0 (legal/LICENSE-Apache-2.0.txt).
 * Apache License 2.0, modified for OpenGarden, 2026: one session per slot in the helper; no
 * OpenGL (a separate display's turn is sent beside the picture, not drawn into it); display changes
 * found by asking every quarter second; the phone's panel dark while it stays awake; an app
 * started or moved onto the separate display with the platform's `am`.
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

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.view.KeyEvent;
import android.view.Surface;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * A phone's screen as pictures: the main display mirrored, or a separate display of its own that
 * only the watcher sees ("Apps on the Mac", or one app's picture moved there). Runs on a thread
 * of its own; every change (a turn, a fold, a switch from the watcher) is made there, in order.
 *
 * Mirroring the main display, the picture is the display as it is turned, upright, and it is made
 * again at the new size when the display turns or folds. On a separate display the picture stays
 * the way the display was made, and its turn travels beside it in `format.rotation`; touches are
 * turned back the same way ([map]).
 */
final class ScreenSession {
    /** What it tells the slot. Called on the session's thread, or the encoder's for [video]. */
    interface Listener {
        void format(int width, int height, int rotation, String codec, int fps);

        void video(int flags, long pts, ByteBuffer data);

        /** It can't go on; [why] in words for the person. */
        void ended(String why);
    }

    static final String MAIN = "main";
    static final String NEW = "new";
    /** How often the display is asked whether it turned or folded. */
    private static final long WATCH_MS = 250;
    /** How often Android is told the phone is in use while it's mirrored. */
    private static final long AWAKE_MS = 4000;
    private static final int RETRIES = 3;
    /** How long a key frame may take before the display is nudged to draw. */
    private static final long NUDGE_MS = 120;

    private final int slot;
    private final Listener listener;
    private final HandlerThread thread;
    private final Handler on;

    // Only touched on the session's thread, except where volatile.
    private VideoEncoder encoder;
    private VideoEncoder.Want want;
    private String display; // MAIN, NEW, or a display id
    private String app;
    private boolean dark;
    private String flagsChoice;
    private VirtualDisplay virtual;
    private Surface surface; // the encoder's, which the display draws into
    private IBinder scDisplay;
    private Displays.Info shown; // the display last pictured
    private int failures;
    private boolean panelOff;
    private boolean stopped;

    /** Where touches go, for [map]; written on the session's thread, read on the input thread. */
    private volatile Target target;

    /** Where input for this picture goes: a display, its size as turned, and the picture's turn. */
    static final class Target {
        final int displayId;
        final int width;
        final int height;
        /** Degrees the watcher turns the picture clockwise to show it upright. */
        final int rotation;

        Target(int displayId, int width, int height, int rotation) {
            this.displayId = displayId;
            this.width = width;
            this.height = height;
            this.rotation = rotation;
        }
    }

    ScreenSession(int slot, Listener listener) {
        this.slot = slot;
        this.listener = listener;
        thread = new HandlerThread("screen-" + slot, android.os.Process.THREAD_PRIORITY_DISPLAY);
        thread.start();
        on = new Handler(thread.getLooper());
    }

    /**
     * Starts the picture: [display] MAIN, NEW, or a display id; [app] to start on a new display;
     * [dark] to turn the phone's own panel off while mirroring. Returns the codec chosen. Throws
     * with words for the person if it can't.
     */
    String start(VideoEncoder.Want want, String display, String app, boolean dark, String flagsChoice) throws Exception {
        return call(() -> {
            String codec = VideoEncoder.choose(want.codecs);
            if (codec == null) throw new LiveHub.Refused("This phone can't make any of the video formats asked for.");
            this.want = want;
            this.display = display == null || display.isEmpty() ? MAIN : display;
            this.app = app;
            this.dark = dark;
            this.flagsChoice = flagsChoice;
            encoder = new VideoEncoder(codec, want, encoderOutput());
            try {
                open();
            } catch (Exception e) {
                close();
                encoder.release();
                encoder = null;
                throw e;
            }
            on.postDelayed(this::watch, WATCH_MS);
            on.postDelayed(this::keepAwake, AWAKE_MS);
            return codec;
        });
    }

    private VideoEncoder.Output encoderOutput() {
        return new VideoEncoder.Output() {
            @Override
            public void packet(int flags, long ptsUs, ByteBuffer data) {
                listener.video(flags, ptsUs, data);
            }

            @Override
            public void failed(String why) {
                on.post(() -> restart("the encoder stopped"));
            }
        };
    }

    /** Where touches go now; null before the picture starts. */
    Target target() {
        return target;
    }

    /** Restarts the picture with what a `switch` says (display, maxSide, fps, dark). */
    void change(JSONObject m) {
        on.post(() -> {
            if (stopped || encoder == null) return;
            String d = m.has("display") && !m.isNull("display") ? m.optString("display") : display;
            if (m.has("app") && !m.isNull("app")) app = m.optString("app");
            if (m.has("dark")) dark = m.optBoolean("dark");
            VideoEncoder.Want next = want.with(m);
            boolean same = d.equals(display) && next.maxSide == want.maxSide && next.fps == want.fps
                    && next.exactWidth == want.exactWidth && next.exactHeight == want.exactHeight;
            if (same) {
                applyPanel();
                encoder.requestKeyFrame();
                return;
            }
            boolean newEncoder = next.fps != want.fps; // max-fps-to-encoder is set at configure, from the want
            want = next;
            boolean keepDisplay = d.equals(display) && NEW.equals(d) && !newEncoder;
            display = d;
            try {
                if (newEncoder) {
                    close();
                    encoder.release();
                    int limit = encoder.limit();
                    encoder = new VideoEncoder(encoder.codec(), want, encoderOutput());
                    encoder.limitNext(limit);
                    open();
                } else if (keepDisplay) {
                    reopenSameDisplay();
                } else {
                    close();
                    open();
                }
                Log.i("slot " + slot + ": picture switched");
            } catch (Exception e) {
                end(words(e, "The picture couldn't be switched."));
            }
        });
    }

    /**
     * A key frame now. The encoder makes one from the next picture drawn, but a still screen draws
     * none (the encoder repeats its last picture only a few times), so if none has come shortly
     * the display is handed its Surface again, which has it draw one.
     */
    void keyFrame() {
        on.post(() -> {
            VideoEncoder e = encoder;
            if (e == null || stopped) return;
            long before = e.keyFramesOut();
            e.requestKeyFrame();
            on.postDelayed(() -> {
                if (encoder != e || stopped || e.keyFramesOut() != before) return;
                if (virtual != null && surface != null) {
                    virtual.setSurface(null);
                    virtual.setSurface(surface);
                }
            }, NUDGE_MS);
        });
    }

    void bitrate(int bps) {
        on.post(() -> {
            if (encoder != null) encoder.setBitrate(bps);
        });
    }

    void pause(boolean pause) {
        on.post(() -> {
            if (encoder != null) encoder.pause(pause);
        });
    }

    /** Ends the picture and lets go of everything; the phone's panel lights again. Waits for it. */
    void stop() {
        try {
            call(() -> {
                stopped = true;
                on.removeCallbacksAndMessages(null);
                close();
                if (encoder != null) {
                    encoder.release();
                    encoder = null;
                }
                return null;
            });
        } catch (Exception e) {
            Log.i("slot " + slot + ": the picture didn't stop cleanly: " + e.getClass().getSimpleName());
        }
        thread.quitSafely();
    }

    // ------------------------------------------------------------------ on the session's thread

    private void open() throws Exception {
        if (NEW.equals(display)) {
            openNew();
        } else {
            openMirror(MAIN.equals(display) ? 0 : parseDisplay(display));
        }
        applyPanel();
    }

    private static int parseDisplay(String d) throws LiveHub.Refused {
        try {
            return Integer.parseInt(d);
        } catch (NumberFormatException e) {
            throw new LiveHub.Refused("There is no such screen on the phone.");
        }
    }

    /** The main display (or another), mirrored at the size it is now, upright. */
    private void openMirror(int id) throws Exception {
        Displays.Info info = Displays.info(id);
        if (info == null) throw new LiveHub.Refused("There is no such screen on the phone.");
        if (id == 0 && !LiveHub.interactive()) wake();
        int[] size = encoder.fit(info.width, info.height, want.maxSide);
        surface = encoder.configure(size[0], size[1]);
        int w = encoder.width(), h = encoder.height();
        shown = info;
        target = new Target(id, info.width, info.height, 0);
        listener.format(w, h, 0, encoder.codec(), encoder.fps());
        try {
            virtual = Displays.mirror("OpenGarden", w, h, id, surface);
            Log.i("slot " + slot + ": mirroring " + info + " at " + w + "x" + h);
        } catch (Exception first) {
            try {
                scDisplay = Displays.mirrorBySurfaceControl("OpenGarden", info, w, h, surface);
                Log.i("slot " + slot + ": mirroring " + info + " at " + w + "x" + h + " (the older way)");
            } catch (Exception second) {
                Log.i("slot " + slot + ": the screen could not be mirrored: " + cause(first) + "; " + cause(second));
                throw new LiveHub.Refused("The phone wouldn't share its screen.");
            }
        }
        encoder.begin();
    }

    /**
     * A display of its own, the phone's shape at the wanted size, which the phone's lock screen
     * doesn't cover; [app] is started on it, or the phone's home screen shows there.
     */
    private void openNew() throws Exception {
        if (!LiveHub.canMakeDisplays()) throw new LiveHub.Refused("This phone doesn't let OpenGarden make a separate screen.");
        Displays.Info main = Displays.info(0);
        int nw = main != null ? main.naturalWidth() : 1080;
        int nh = main != null ? main.naturalHeight() : 2400;
        int ndpi = main != null ? main.dpi : 420;
        int[] size = want.exactWidth > 0 && want.exactHeight > 0
                ? encoder.fit(want.exactWidth, want.exactHeight, want.maxSide)
                : encoder.fit(nw, nh, want.maxSide);
        surface = encoder.configure(size[0], size[1]);
        int w = encoder.width(), h = encoder.height();
        int dpi = Math.max(120, ndpi * Math.max(w, h) / Math.max(nw, nh));
        int flags = newDisplayFlags(app != null && !app.isEmpty());
        try {
            virtual = Displays.create("OpenGarden", w, h, dpi, surface, flags);
        } catch (Exception e) {
            Log.i("slot " + slot + ": a separate screen could not be made: " + cause(e));
            throw new LiveHub.Refused("The phone wouldn't make a separate screen.");
        }
        int id = virtual.getDisplay().getDisplayId();
        Displays.setImePolicy(id, Displays.IME_HIDE);
        Displays.Info info = Displays.info(id);
        shown = info;
        int rotation = info == null ? 0 : turn(info.rotation);
        target = new Target(id, info == null ? w : info.width, info == null ? h : info.height, rotation);
        listener.format(w, h, rotation, encoder.codec(), encoder.fps());
        Log.i("slot " + slot + ": a separate screen, display " + id + ", " + w + "x" + h + " at " + dpi + " dpi, flags 0x" + Integer.toHexString(flags));
        encoder.begin();
        if (app != null && !app.isEmpty()) startApp(app, id);
    }

    /**
     * The separate display's flags. By default as the research note and scrcpy have them; on
     * Android 17, `flagsChoice` "switch" tries scrcpy's open PR #7055 instead (content mode
     * switching, no OWN_CONTENT_ONLY, no system decorations).
     */
    private int newDisplayFlags(boolean appGiven) {
        int flags = Displays.PUBLIC | Displays.PRESENTATION | Displays.SUPPORTS_TOUCH | Displays.ROTATES_WITH_CONTENT
                | Displays.TRUSTED | Displays.OWN_DISPLAY_GROUP | Displays.ALWAYS_UNLOCKED
                | Displays.TOUCH_FEEDBACK_DISABLED | Displays.OWN_FOCUS;
        int modeSwitch = Displays.allowsContentModeSwitch();
        if ("switch".equals(flagsChoice) && modeSwitch != 0) return flags | modeSwitch;
        flags |= Displays.OWN_CONTENT_ONLY;
        // With no app given, the phone's home screen is what there is to start from.
        if (!appGiven || "decorations".equals(flagsChoice)) flags |= Displays.SHOULD_SHOW_SYSTEM_DECORATIONS;
        return flags;
    }

    /** The same separate display at a new size (a switch of maxSide): its apps stay on it. */
    private void reopenSameDisplay() throws Exception {
        if (virtual == null) {
            close();
            open();
            return;
        }
        Displays.Info main = Displays.info(0);
        int nw = main != null ? main.naturalWidth() : 1080;
        int nh = main != null ? main.naturalHeight() : 2400;
        int ndpi = main != null ? main.dpi : 420;
        virtual.setSurface(null);
        encoder.stop();
        int[] size = encoder.fit(nw, nh, want.maxSide);
        surface = encoder.configure(size[0], size[1]);
        int w = encoder.width(), h = encoder.height();
        int dpi = Math.max(120, ndpi * Math.max(w, h) / Math.max(nw, nh));
        virtual.resize(w, h, dpi);
        Displays.Info info = Displays.info(virtual.getDisplay().getDisplayId());
        shown = info;
        int rotation = info == null ? 0 : turn(info.rotation);
        target = new Target(virtual.getDisplay().getDisplayId(), info == null ? w : info.width, info == null ? h : info.height, rotation);
        listener.format(w, h, rotation, encoder.codec(), encoder.fps());
        virtual.setSurface(surface);
        encoder.begin();
    }

    /** Lets go of the display and stops the encoder (which stays, for [open] again). */
    private void close() {
        if (virtual != null) {
            try {
                virtual.release(); // apps on a separate display go back to the phone's own screen
            } catch (Throwable ignored) {
            }
            virtual = null;
        }
        if (scDisplay != null) {
            Displays.destroy(scDisplay);
            scDisplay = null;
        }
        if (encoder != null) encoder.stop(); // which lets go of the Surface
        surface = null;
        target = null;
        if (panelOff) {
            Displays.setPanelPower(true);
            panelOff = false;
            Log.i("slot " + slot + ": the phone's panel is lit again");
        }
    }

    private void applyPanel() {
        boolean want = dark && !NEW.equals(display);
        if (want == panelOff) return;
        if (Displays.setPanelPower(!want)) {
            panelOff = want;
            Log.i("slot " + slot + (want ? ": the phone's panel is dark; the phone stays awake" : ": the phone's panel is lit"));
        }
    }

    /** Asks the display whether it turned or folded since the picture was made. */
    private void watch() {
        if (stopped) return;
        on.postDelayed(this::watch, WATCH_MS);
        if (encoder == null) return;
        Displays.Info was = shown;
        if (was == null) return;
        Displays.Info now = Displays.info(was.id);
        if (now == null) {
            if (NEW.equals(display)) return; // a moment between a release and a remake
            end("The phone's screen went away.");
            return;
        }
        if (now.sameShape(was)) return;
        shown = now;
        if (NEW.equals(display)) {
            // The picture keeps the display's made shape; only its turn changes.
            int rotation = turn(now.rotation);
            target = new Target(now.id, now.width, now.height, rotation);
            listener.format(encoder.width(), encoder.height(), rotation, encoder.codec(), encoder.fps());
            encoder.requestKeyFrame();
            Log.i("slot " + slot + ": the separate screen changed; its picture turns " + rotation + " degrees");
            return;
        }
        Log.i("slot " + slot + ": the screen changed to " + now + "; the picture is made again");
        try {
            close();
            open();
        } catch (Exception e) {
            end(words(e, "The picture stopped when the screen changed."));
        }
    }

    private void keepAwake() {
        if (stopped) return;
        on.postDelayed(this::keepAwake, AWAKE_MS);
        // A mirror goes black once the phone sleeps (scrcpy #6491); a separate display doesn't mind.
        if (!NEW.equals(display) && virtual != null || scDisplay != null) Displays.keepAwake(0);
    }

    private void restart(String why) {
        if (stopped || encoder == null) return;
        if (++failures > RETRIES) {
            end("The phone's video encoder stopped.");
            return;
        }
        Log.i("slot " + slot + ": " + why + "; starting the picture again");
        try {
            close();
            open();
        } catch (Exception e) {
            end(words(e, "The phone's video encoder stopped."));
        }
    }

    private void end(String why) {
        if (stopped) return;
        stopped = true;
        on.removeCallbacksAndMessages(null);
        close();
        listener.ended(why);
    }

    /** Surface.ROTATION_* of a separate display, as the degrees the watcher turns the picture clockwise. */
    static int turn(int surfaceRotation) {
        return (360 - 90 * (surfaceRotation & 3)) % 360;
    }

    /** Wakes the phone (not the power key: that would put an awake phone to sleep). */
    private void wake() {
        long now = android.os.SystemClock.uptimeMillis();
        InputInjector.inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_WAKEUP, 0), 0);
        InputInjector.inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_WAKEUP, 0), 0);
        Log.i("slot " + slot + ": woke the phone to mirror it");
    }

    /**
     * Starts [pkg]'s launcher activity on display [id], or moves it there if it is already
     * running (Android moves an existing task to the display a launch asks for).
     */
    private void startApp(String pkg, int id) {
        try {
            Context c = MainLooper.context();
            Intent launch = c.getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch == null) {
                Log.i("slot " + slot + ": that app has nothing to open");
                return;
            }
            ComponentName comp = launch.getComponent();
            if (comp == null) return;
            // `am` checks the shell's right to start activities on a display, as scrcpy's own
            // startActivityAsUser does, and survives Android's reshuffles of IActivityManager.
            int code = Shell.run("am", "start", "--display", String.valueOf(id), "-W",
                    "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER,
                    "-f", String.valueOf(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
                    "-n", comp.flattenToShortString());
            Log.i("slot " + slot + ": started an app on display " + id + (code == 0 ? "" : " (am said " + code + ")"));
        } catch (Throwable t) {
            Log.i("slot " + slot + ": the app could not be started: " + t.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ helpers

    private interface Work<T> {
        T run() throws Exception;
    }

    /** Runs [work] on the session's thread and waits for it. */
    private <T> T call(Work<T> work) throws Exception {
        if (android.os.Looper.myLooper() == thread.getLooper()) return work.run();
        final Object[] result = new Object[1];
        final Exception[] failed = new Exception[1];
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        if (!on.post(() -> {
            try {
                result[0] = work.run();
            } catch (Exception e) {
                failed[0] = e;
            } catch (Throwable t) {
                failed[0] = new IOException(t);
            }
            done.countDown();
        })) throw new IOException("the screen's thread has ended");
        if (!done.await(15, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("the screen took too long");
        if (failed[0] != null) throw failed[0];
        @SuppressWarnings("unchecked") T t = (T) result[0];
        return t;
    }

    private static String cause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c instanceof java.lang.reflect.InvocationTargetException) c = c.getCause();
        if (c.getCause() != null) c = c.getCause();
        return c.getClass().getSimpleName();
    }

    private static String words(Exception e, String otherwise) {
        return e instanceof LiveHub.Refused ? e.getMessage() : otherwise;
    }
}
