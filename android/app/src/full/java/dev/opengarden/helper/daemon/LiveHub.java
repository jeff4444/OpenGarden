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

import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Live sessions through the helper (docs/PROTOCOL.md, "Live sessions through the helper"): the
 * phone's screen, one app's sound and picture, and input, for the app to relay to a watcher. Each
 * session has a slot (1 to 255) the app picks, so several run at once; all of them stop when the
 * app's connection does, as the head tracker and the microphone do.
 *
 *   from the app  live.start {slot, kind, display?, app?, camera?, video?, audio?, control, dark?}
 *                 live.keyframe {slot}  live.bitrate {slot, bps}  live.pause {slot, on}
 *                 live.switch {slot, display?, camera?, exact?, maxSide?, fps?, dark?}
 *                 live.divert {slot, on}  live.stop {slot}  live.offer
 *                 input on channel 7: slot | one input JSON object
 *   to the app    live.started {slot, ok, error?, video?, audio?}
 *                 live.format {slot, width, height, rotation, mirrored, codec, fps}
 *                 live.audio {slot, codec, rate, channels}  live.ended {slot, why}
 *                 live.offer {displays, encodes, separate, control, cameras}
 *                 pictures on channel 5, sound on channel 6: slot | flags | pts (µs) | payload
 *
 * Starting and stopping run on a thread of their own, in order, so the app's connection (and the
 * clipboard on it) never waits for an encoder; input is put in on the reading thread, at once.
 *
 * Kinds: `screen` (the main display mirrored, or a separate one with `display: "new"`), `app`
 * (one app's sound; with `video`, its picture on a separate display), and `camera`, which is the
 * Camera feature's: it plugs in through [cameras].
 */
final class LiveHub {
    /** A refusal with words for the person. */
    static final class Refused extends Exception {
        Refused(String words) {
            super(words);
        }
    }

    /**
     * A kind of session this hub doesn't make itself (the Camera feature's camera). Its source
     * gets the slot's [Sink] and must keep to it: format before pictures, ended when it ends.
     */
    interface Maker {
        Source start(int slot, JSONObject start, Sink sink) throws Exception;

        /** For `live.offer`: what it can send (the cameras), or null. */
        default JSONArray cameras() {
            return null;
        }
    }

    /** One running session of a [Maker]'s. */
    interface Source {
        /** The codecs chosen, as `live.started` says them: {video?, audio?}. */
        JSONObject chosen();

        /** Any other `live.*` message for its slot (live.switch, live.camera.*, ...). */
        void message(JSONObject m);

        void keyFrame();

        void bitrate(int bps);

        void stop();
    }

    /** Where a session's output goes. */
    interface Sink {
        void format(int width, int height, int rotation, boolean mirrored, String codec, int fps);

        void video(int flags, long pts, ByteBuffer data);

        void audioFormat(String codec, int rate, int channels);

        void sound(int flags, long pts, byte[] data, int offset, int length);

        void json(JSONObject message);

        void ended(String why);

        /** A photo the source took for live.camera.photo [id]: the JPEG, or null and why not. */
        default void photo(Object id, byte[] jpeg, String error) {
        }
    }

    /** Other features' kinds, by name ("camera"). Set before the app connects. */
    static final Map<String, Maker> makers = new HashMap<>();

    static {
        makers.put("camera", new CameraSession.Maker());
    }

    private final class Slot implements Sink {
        final int id;
        final String kind;
        final LiveOut out;
        ScreenSession screen;
        AudioMirror sound;
        InputInjector input;
        Source other;
        volatile boolean ended;

        Slot(int id, String kind, LiveOut out) {
            this.id = id;
            this.kind = kind;
            this.out = out;
        }

        @Override
        public void format(int width, int height, int rotation, boolean mirrored, String codec, int fps) {
            try {
                out.json(message("live.format").put("width", width).put("height", height).put("rotation", rotation)
                        .put("mirrored", mirrored).put("codec", codec).put("fps", fps));
            } catch (Exception ignored) {
            }
        }

        @Override
        public void video(int flags, long pts, ByteBuffer data) {
            if (!ended) out.video(id, flags, pts, data);
        }

        @Override
        public void audioFormat(String codec, int rate, int channels) {
            try {
                out.json(message("live.audio").put("codec", codec).put("rate", rate).put("channels", channels));
            } catch (Exception ignored) {
            }
        }

        @Override
        public void sound(int flags, long pts, byte[] data, int offset, int length) {
            if (!ended) out.sound(id, flags, pts, data, offset, length);
        }

        @Override
        public void json(JSONObject m) {
            try {
                m.put("slot", id);
            } catch (Exception ignored) {
            }
            out.json(m);
        }

        @Override
        public void ended(String why) {
            work.execute(() -> end(this, why));
        }

        @Override
        public void photo(Object id, byte[] jpeg, String error) {
            if (!ended) out.photo(this.id, id, jpeg, error);
        }

        JSONObject message(String t) {
            try {
                return new JSONObject().put("t", t).put("slot", id);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final Object lock = new Object();
    private final Map<Integer, Slot> slots = new HashMap<>();
    private final ExecutorService work = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "live");
        t.setDaemon(true);
        return t;
    });
    private Main.Session session; // guarded by lock
    private LiveOut out;          // guarded by lock

    /** A new connection from the app: the old one's sessions end, and output goes to this one. */
    void attach(Main.Session s) {
        stopAll("the app connected again");
        synchronized (lock) {
            if (out != null) out.close();
            session = s;
            out = new LiveOut(s, this::keyFrame);
        }
    }

    /** The app's connection ended: every session stops. */
    void detach(Main.Session s) {
        synchronized (lock) {
            if (session != s) return;
        }
        stopAll("the app's connection ended");
        synchronized (lock) {
            if (session != s) return;
            session = null;
            if (out != null) out.close();
            out = null;
        }
    }

    /** Whether [from] is the app's connection now (a replaced one's messages and input are dropped). */
    private boolean current(Main.Session from) {
        synchronized (lock) {
            return session == from && from != null;
        }
    }

    /** A `live.*` message from the app's connection [from]. Returns at once. */
    void handle(Main.Session from, JSONObject m) {
        if (!current(from)) return;
        String t = m.optString("t");
        if (t.equals("live.offer")) {
            work.execute(this::sendOffer);
            return;
        }
        int id = m.optInt("slot", -1);
        if (id < 1 || id > 255) return;
        switch (t) {
            case "live.start":
                work.execute(() -> start(id, m, from));
                break;
            case "live.stop":
                work.execute(() -> {
                    Slot s = slot(id);
                    if (s != null) end(s, null);
                });
                break;
            case "live.keyframe":
                keyFrame(id);
                break;
            case "live.bitrate": {
                Slot s = slot(id);
                if (s == null) break;
                int bps = m.optInt("bps", 0);
                if (bps <= 0) break;
                if (s.screen != null) s.screen.bitrate(bps);
                if (s.other != null) s.other.bitrate(bps);
                break;
            }
            case "live.pause": {
                Slot s = slot(id);
                if (s != null && s.screen != null) s.screen.pause(m.optBoolean("on", true));
                if (s != null && s.other != null) s.other.message(m);
                break;
            }
            case "live.divert": {
                Slot s = slot(id);
                if (s != null && s.sound != null) s.sound.divert(m.optBoolean("on", true));
                if (s != null && s.other != null) s.other.message(m);
                break;
            }
            case "live.switch":
                work.execute(() -> {
                    Slot s = slot(id);
                    if (s == null) return;
                    if (s.screen != null) s.screen.change(m);
                    if (s.other != null) s.other.message(m);
                });
                break;
            default: {
                // live.camera.* and anything newer: the slot's own source may know it.
                Slot s = slot(id);
                if (s != null && s.other != null) work.execute(() -> s.other.message(m));
                break;
            }
        }
    }

    /** Channel 7: slot, then one input JSON object. On the reading thread. */
    void input(Main.Session from, byte[] body) {
        if (body.length < 3 || !current(from)) return;
        Slot s = slot(body[0] & 0xFF);
        if (s == null || s.input == null || s.ended) return;
        try {
            s.input.handle(new JSONObject(new String(body, 1, body.length - 1, StandardCharsets.UTF_8)));
        } catch (Exception ignored) {
            // Not JSON: dropped, and its contents never logged.
        }
    }

    /** Ends every session, and waits for them to have let go (displays, policies, the panel). */
    void stopAll(String why) {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        // On the live thread, after any start already under way, so that one is ended too.
        work.execute(() -> {
            List<Slot> all;
            synchronized (lock) {
                all = new ArrayList<>(slots.values());
            }
            if (!all.isEmpty()) Log.i("live: " + why + "; ending " + all.size() + " session(s)");
            for (Slot s : all) end(s, why);
            done.countDown();
        });
        try {
            done.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    // ------------------------------------------------------------------ on the live thread

    private Slot slot(int id) {
        synchronized (lock) {
            return slots.get(id);
        }
    }

    private void keyFrame(int id) {
        Slot s = slot(id);
        if (s == null) return;
        if (s.screen != null) s.screen.keyFrame();
        if (s.other != null) s.other.keyFrame();
    }

    private void start(int id, JSONObject m, Main.Session from) {
        LiveOut o;
        Slot old;
        synchronized (lock) {
            if (session != from) return; // asked on a connection that has since been replaced
            o = out;
            old = slots.get(id);
        }
        if (o == null) return;
        // The app reused a slot without stopping it: the old one goes first.
        if (old != null) end(old, null);
        String kind = m.optString("kind");
        Slot s = new Slot(id, kind, o);
        synchronized (lock) {
            slots.put(id, s);
        }
        JSONObject answer = s.message("live.started");
        try {
            switch (kind) {
                case "screen":
                    startScreen(s, m, answer);
                    break;
                case "app":
                    startApp(s, m, answer);
                    break;
                default: {
                    Maker maker = makers.get(kind);
                    if (maker == null) throw new Refused("The phone's helper doesn't send that.");
                    s.other = maker.start(id, m, s);
                    JSONObject chosen = s.other.chosen();
                    if (chosen != null) {
                        if (chosen.has("video")) answer.put("video", chosen.get("video"));
                        if (chosen.has("audio")) answer.put("audio", chosen.get("audio"));
                    }
                }
            }
            answer.put("ok", true);
            o.json(answer);
            Log.i("live: slot " + id + " started (" + kind + (answer.has("video") ? ", " + answer.optString("video") : "")
                    + (answer.has("audio") ? ", " + answer.optString("audio") : "") + (s.input != null ? ", with input" : "") + ")");
        } catch (Throwable t) {
            String words = t instanceof Refused ? t.getMessage() : "The phone couldn't start that.";
            if (!(t instanceof Refused)) Log.e("live: slot " + id + " failed to start", t);
            else Log.i("live: slot " + id + " refused: " + words);
            release(s);
            synchronized (lock) {
                if (slots.get(id) == s) slots.remove(id);
            }
            o.forget(id);
            try {
                answer.put("ok", false).put("error", words);
            } catch (Exception ignored) {
            }
            o.json(answer);
        }
    }

    private void startScreen(Slot s, JSONObject m, JSONObject answer) throws Exception {
        JSONObject video = want(m, "video");
        JSONObject audio = want(m, "audio");
        if (video == null && audio == null) throw new Refused("Nothing was asked for: no picture and no sound.");
        if (video != null) {
            s.screen = new ScreenSession(s.id, screenListener(s));
            String display = m.isNull("display") ? ScreenSession.MAIN : m.optString("display", ScreenSession.MAIN);
            String app = m.isNull("app") ? null : m.optString("app", null);
            String codec = s.screen.start(VideoEncoder.Want.from(video), display, app, m.optBoolean("dark", false),
                    m.optString("newDisplayFlags", null));
            answer.put("video", codec);
        }
        if (audio != null) {
            try {
                s.sound = AudioMirror.start(s.id, "screen", -1, codecs(audio), audio.optBoolean("divert", true), soundListener(s));
                answer.put("audio", s.sound.codec());
            } catch (Refused r) {
                if (video == null) throw r;
                // The picture still goes; the watcher sees no `audio` in live.started.
                Log.i("live: slot " + s.id + ": no sound: " + r.getMessage());
            }
        }
        if (m.optBoolean("control", false) && s.screen != null) s.input = new InputInjector(s.id, s.screen::target);
    }

    /** One app's sound, moved to the watcher; with `video`, its picture too, on a separate display. */
    private void startApp(Slot s, JSONObject m, JSONObject answer) throws Exception {
        JSONObject video = want(m, "video");
        JSONObject audio = want(m, "audio");
        if (video == null && audio == null) throw new Refused("Nothing was asked for: no picture and no sound.");
        String pkg = m.isNull("app") ? null : m.optString("app", null);
        if (pkg == null || pkg.isEmpty()) {
            pkg = AudioMirror.playingNow();
            if (pkg == null) throw new Refused("Nothing is playing on the phone.");
        }
        int uid = AudioMirror.uidOf(pkg);
        if (uid < 0) throw new Refused("That app isn't on the phone.");
        if (audio != null) {
            s.sound = AudioMirror.start(s.id, "app", uid, codecs(audio), audio.optBoolean("divert", true), soundListener(s));
            answer.put("audio", s.sound.codec());
        }
        if (video != null) {
            s.screen = new ScreenSession(s.id, screenListener(s));
            String codec = s.screen.start(VideoEncoder.Want.from(video), ScreenSession.NEW, pkg, false, m.optString("newDisplayFlags", null));
            answer.put("video", codec);
            if (m.optBoolean("control", false)) s.input = new InputInjector(s.id, s.screen::target);
        }
        Log.i("live: slot " + s.id + ": app uid " + uid);
    }

    private ScreenSession.Listener screenListener(Slot s) {
        return new ScreenSession.Listener() {
            @Override
            public void format(int width, int height, int rotation, String codec, int fps) {
                s.format(width, height, rotation, false, codec, fps);
            }

            @Override
            public void video(int flags, long pts, ByteBuffer data) {
                s.video(flags, pts, data);
            }

            @Override
            public void ended(String why) {
                s.ended(why);
            }
        };
    }

    private AudioMirror.Listener soundListener(Slot s) {
        return new AudioMirror.Listener() {
            @Override
            public void format(String codec, int rate, int channels) {
                s.audioFormat(codec, rate, channels);
            }

            @Override
            public void sound(int flags, long pts, byte[] data, int offset, int length) {
                s.sound(flags, pts, data, offset, length);
            }

            @Override
            public void ended(String why) {
                // An app's sound is the session; a screen's picture goes on without it.
                if ("app".equals(s.kind) && s.screen == null) s.ended(why);
                else Log.i("live: slot " + s.id + ": the sound stopped; the picture goes on");
            }
        };
    }

    /** Ends a slot once: lets go of everything, then tells the app (unless it asked, with [why] null). */
    private void end(Slot s, String why) {
        synchronized (lock) {
            if (s.ended) return;
            s.ended = true;
            if (slots.get(s.id) == s) slots.remove(s.id);
        }
        release(s);
        s.out.forget(s.id);
        try {
            JSONObject ended = s.message("live.ended");
            if (why != null) ended.put("why", why);
            s.out.json(ended);
        } catch (Exception ignored) {
        }
        Log.i("live: slot " + s.id + " ended" + (why != null ? " (" + why + ")" : ""));
    }

    private static void release(Slot s) {
        if (s.input != null) s.input.release();
        if (s.screen != null) s.screen.stop();
        if (s.sound != null) s.sound.stop();
        if (s.other != null) {
            try {
                s.other.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ what it can do

    private void sendOffer() {
        LiveOut o;
        synchronized (lock) {
            o = out;
        }
        if (o == null) return;
        try {
            o.json(offer());
        } catch (Exception e) {
            Log.i("live: the offer could not be made: " + e.getClass().getSimpleName());
        }
    }

    static JSONObject offer() throws Exception {
        JSONObject o = new JSONObject().put("t", "live.offer");
        JSONArray displays = new JSONArray();
        Displays.Info main = Displays.info(0);
        if (main != null) {
            displays.put(new JSONObject().put("id", ScreenSession.MAIN).put("name", Build.MODEL)
                    .put("width", main.naturalWidth()).put("height", main.naturalHeight()));
        }
        o.put("displays", displays);
        JSONArray encodes = new JSONArray();
        for (String c : VideoEncoder.encodable()) encodes.put(c);
        for (String c : AudioMirror.encodable()) encodes.put(c);
        o.put("encodes", encodes);
        o.put("separate", canMakeDisplays());
        o.put("control", true);
        JSONArray cameras = new JSONArray();
        for (Maker m : makers.values()) {
            JSONArray c = m.cameras();
            if (c != null) for (int i = 0; i < c.length(); i++) cameras.put(c.get(i));
        }
        o.put("cameras", cameras);
        return o;
    }

    private static Boolean canMake;

    /**
     * Whether the shell may make a separate display with the flags it needs: the shipping Pixel
     * builds grant these, AOSP's own shell manifest doesn't list them (research note, §0).
     */
    static synchronized boolean canMakeDisplays() {
        if (canMake != null) return canMake;
        boolean ok;
        try {
            PackageManager pm = MainLooper.context().getPackageManager();
            ok = true;
            for (String p : Arrays.asList("android.permission.ADD_TRUSTED_DISPLAY", "android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY",
                    "android.permission.CAPTURE_VIDEO_OUTPUT")) {
                if (pm.checkPermission(p, "com.android.shell") != PackageManager.PERMISSION_GRANTED) {
                    Log.i("live: the shell lacks " + p.substring(p.lastIndexOf('.') + 1) + "; no separate screens");
                    ok = false;
                }
            }
        } catch (Throwable t) {
            ok = false;
        }
        canMake = ok;
        return ok;
    }

    /** Whether the phone's screen is on (the helper's own Power reading). */
    static boolean interactive() {
        return power.interactive();
    }

    private static final Power power = new Power();

    // ------------------------------------------------------------------ helpers

    /** The `video` or `audio` want, or null when it is absent or null (none wanted). */
    private static JSONObject want(JSONObject m, String key) {
        if (!m.has(key) || m.isNull(key)) return null;
        JSONObject o = m.optJSONObject(key);
        return o != null ? o : new JSONObject();
    }

    private static List<String> codecs(JSONObject audio) {
        List<String> list = new ArrayList<>();
        JSONArray a = audio.optJSONArray("codecs");
        if (a != null) for (int i = 0; i < a.length(); i++) list.add(a.optString(i).toLowerCase());
        if (list.isEmpty()) list.addAll(Arrays.asList("opus", "pcm"));
        return list;
    }
}
