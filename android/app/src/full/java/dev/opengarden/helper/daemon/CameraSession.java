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

import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import dev.opengarden.app.camera.CameraStill;

/**
 * A live session of kind `camera`: the Camera feature's CameraCapture drawing into the shared
 * VideoEncoder's Surface. The plan the capture makes decides the encoder's size and rate exactly;
 * its rotation and mirroring travel in `live.format`, as the screen's turn does.
 *
 *   live.start {slot, kind: camera, camera?, video: {exact?, maxSide?, fps?, codecs, bitrate?}}
 *   live.switch {slot, camera?, exact?, maxSide?, fps?}   the same Surface where the size allows
 *   live.camera.zoom {slot, ratio}, live.camera.torch {slot, on}, live.camera.focus {slot, x, y}
 *       each answered with live.camera.state {slot, zoom, torch}
 *   live.camera.photo {slot, id, full?, flash?}   answered with live.photo {slot, id, size}, the
 *       JPEG on channel 8, or live.photo {slot, id, error}. The live picture stands still for the
 *       moment it takes (the capture has one output, the encoder's): it lets go of the camera,
 *       CameraStill takes the photo, and the capture starts again into the same encoder.
 */
final class CameraSession implements LiveHub.Source {
    /** Makes camera sessions for the hub, and lists the cameras for live.offer. */
    static final class Maker implements LiveHub.Maker {
        private JSONArray cameras;

        @Override
        public LiveHub.Source start(int slot, JSONObject start, LiveHub.Sink sink) throws Exception {
            CameraSession s = new CameraSession(slot, sink);
            s.begin(start);
            return s;
        }

        @Override
        public synchronized JSONArray cameras() {
            if (cameras != null) return cameras;
            try {
                cameras = CameraInfo.toJson(CameraCapture.cameras(MainLooper.context()));
            } catch (Throwable t) {
                Log.i("the cameras could not be listed: " + t.getClass().getSimpleName());
                return new JSONArray(); // and asked again next time
            }
            return cameras;
        }
    }

    /** The camera sessions running in this helper: one started takes the camera from those before. */
    private static final Set<CameraSession> running = Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** Why a session ends when one started after it takes the camera: not another app's doing. */
    static final String OVERTAKEN = "Another OpenGarden session is using the camera now.";

    private final int slot;
    private final LiveHub.Sink sink;
    private volatile CameraCapture capture;
    private CameraCapture.Listener heard;
    /** The encoder's Surface the capture draws into, for starting it again after a photo. */
    private volatile Surface input;
    /** When a newer session started (elapsedRealtime), so this one's end is put in those words; 0 if none. */
    private volatile long overtakenAt;
    /** One photo at a time. */
    private final Object photoLock = new Object();
    private CapturePlan current;
    private volatile VideoEncoder encoder;
    private String codec;
    private VideoEncoder.Want want;
    /** The rotation the watcher was last told (see followTurn). */
    private int sentRotation = -1;
    /** A switch (change) is under way: it sends its own format, then follows the turn itself. */
    private volatile boolean switching;
    private volatile boolean stopped;

    /** What is being captured, and how it was asked for (a switch changes some of it). */
    private static final class CapturePlan {
        final CameraCapture.Plan plan;
        final String camera;
        final int maxSide;
        final int fps;
        final int exactWidth;
        final int exactHeight;

        CapturePlan(CameraCapture.Plan plan, String camera, int maxSide, int fps, int exactWidth, int exactHeight) {
            this.plan = plan;
            this.camera = camera;
            this.maxSide = maxSide;
            this.fps = fps;
            this.exactWidth = exactWidth;
            this.exactHeight = exactHeight;
        }
    }

    private CameraSession(int slot, LiveHub.Sink sink) {
        this.slot = slot;
        this.sink = sink;
    }

    private void begin(JSONObject m) throws Exception {
        JSONObject video = m.optJSONObject("video");
        if (video == null) throw new LiveHub.Refused("A camera sends pictures: none were asked for.");
        want = VideoEncoder.Want.from(video);
        codec = VideoEncoder.choose(want.codecs);
        if (codec == null) throw new LiveHub.Refused("This phone can't make any of the video formats asked for.");
        String camera = m.isNull("camera") ? null : m.optString("camera", null);
        if (camera == null || camera.isEmpty()) camera = firstCamera();
        heard = new CameraCapture.Listener() {
            @Override
            public void ended(String why) {
                boolean overtaken = android.os.SystemClock.elapsedRealtime() - overtakenAt < 10_000;
                sink.ended(overtaken ? OVERTAKEN : why);
            }

            @Override
            public void turned(int held) {
                followTurn();
            }
        };
        capture = new CameraCapture(MainLooper.context(), heard);
        // Those already running lose the camera to this one, most likely: their end says so.
        long now = android.os.SystemClock.elapsedRealtime();
        for (CameraSession other : running) other.overtakenAt = now;
        running.add(this);
        try {
            CapturePlan p = plan(camera, want.maxSide, want.fps, want.exactWidth, want.exactHeight);
            VideoEncoder e = newEncoder(p);
            encoder = e; // so stop() lets go of it whatever happens next
            Surface in = configure(e, p);
            input = in;
            sendFormat(p);
            e.begin();
            capture.start(p.plan, in);
            current = p;
            Log.i("slot " + slot + ": camera " + p.plan);
            followTurn(); // turned while it started
        } catch (CameraCapture.Failure f) {
            stop();
            throw new LiveHub.Refused(f.getMessage());
        } catch (Exception e) {
            stop();
            throw e;
        }
    }

    /** For the debug harness. */
    CameraCapture capture() {
        return capture;
    }

    @Override
    public JSONObject chosen() {
        try {
            return new JSONObject().put("video", codec);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public void message(JSONObject m) {
        try {
            switch (m.optString("t")) {
                case "live.switch":
                    change(m);
                    break;
                case "live.camera.zoom": {
                    float z = capture.zoom((float) m.optDouble("ratio", Double.NaN));
                    state(z, capture.torchOn());
                    break;
                }
                case "live.camera.torch": {
                    boolean on = m.optBoolean("on", false);
                    capture.torch(on);
                    CapturePlan p = current;
                    state(capture.zoomRatio(), on && p != null && p.plan.info.torch);
                    break;
                }
                case "live.camera.focus":
                    capture.focus((float) m.optDouble("x", 0.5), (float) m.optDouble("y", 0.5));
                    state(capture.zoomRatio(), capture.torchOn());
                    break;
                case "live.camera.photo": {
                    Object id = m.opt("id");
                    boolean full = m.optBoolean("full", false);
                    boolean flash = m.optBoolean("flash", false);
                    Thread t = new Thread(() -> photo(id, full, flash), "camera-photo-" + slot);
                    t.setDaemon(true);
                    t.start();
                    break;
                }
                case "live.pause": {
                    // Not stopping the camera (it is slow to open again): its pictures aren't encoded.
                    VideoEncoder e = encoder;
                    if (e != null) e.pause(m.optBoolean("on", true));
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable t) {
            Log.i("slot " + slot + ": " + m.optString("t") + " failed: " + t.getClass().getSimpleName());
        }
    }

    @Override
    public void keyFrame() {
        VideoEncoder e = encoder;
        if (e != null) e.requestKeyFrame();
    }

    @Override
    public void bitrate(int bps) {
        VideoEncoder e = encoder;
        if (e != null) e.setBitrate(bps);
    }

    @Override
    public void stop() {
        stopped = true;
        running.remove(this);
        CameraCapture c = capture;
        if (c != null) c.stop(); // before the encoder's Surface goes
        VideoEncoder e = encoder;
        encoder = null;
        if (e != null) e.release();
    }

    // ------------------------------------------------------------------

    /** Another camera, size or rate: the same Surface when the size stays, else a new encoder. */
    private void change(JSONObject m) throws Exception {
        CapturePlan was = current;
        if (was == null) return;
        String camera = m.has("camera") && !m.isNull("camera") ? m.optString("camera") : was.camera;
        int maxSide = m.has("maxSide") ? VideoEncoder.clamp(m.optInt("maxSide"), 160, 4096) : was.maxSide;
        int fps = m.has("fps") ? VideoEncoder.clamp(m.optInt("fps"), 1, 120) : was.fps;
        int ew = was.exactWidth, eh = was.exactHeight;
        if (m.has("exact")) {
            JSONObject exact = m.optJSONObject("exact");
            ew = exact == null ? 0 : exact.optInt("width", 0);
            eh = exact == null ? 0 : exact.optInt("height", 0);
        }
        switching = true;
        try {
            switchTo(was, camera, maxSide, fps, ew, eh);
        } finally {
            switching = false;
        }
        followTurn(); // turned while it switched
    }

    private void switchTo(CapturePlan was, String camera, int maxSide, int fps, int ew, int eh) throws Exception {
        CapturePlan next;
        try {
            next = plan(camera, maxSide, fps, ew, eh);
        } catch (CameraCapture.Failure f) {
            Log.i("slot " + slot + ": the camera can't switch: " + f.getMessage());
            return;
        }
        VideoEncoder old = encoder;
        boolean sameSize = next.plan.width == was.plan.width && next.plan.height == was.plan.height && next.plan.fps == was.plan.fps;
        if (sameSize && old != null) {
            sendFormat(next);
            capture.switchTo(next.plan, null);
            old.requestKeyFrame();
            current = next;
        } else {
            // A new encoder at the new size; the old one's late pictures are dropped (see newEncoder).
            VideoEncoder e = newEncoder(next);
            Surface in = configure(e, next);
            sendFormat(next);
            e.begin();
            encoder = e;
            input = in;
            try {
                capture.switchTo(next.plan, in);
            } finally {
                if (old != null) old.release();
            }
            current = next;
        }
        Log.i("slot " + slot + ": camera switched to " + next.plan);
    }

    /**
     * live.camera.photo, on a thread of its own: lets go of the camera, takes the photo with
     * CameraStill at the same zoom, starts the live picture again as it was, and sends the JPEG
     * to the app (or why there is none). Always answered.
     */
    private void photo(Object id, boolean full, boolean flash) {
        synchronized (photoLock) {
            CapturePlan p = current;
            CameraCapture c = capture;
            if (stopped || p == null || c == null) {
                sink.photo(id, null, "The camera isn't on.");
                return;
            }
            float zoom = c.zoomRatio();
            boolean torch = c.torchOn();
            byte[] jpeg = null;
            String error = null;
            try {
                c.stop();
                try {
                    jpeg = CameraStill.INSTANCE.take(MainLooper.context(), p.plan.device, zoom, full, flash,
                            p.plan.info.orientation, Math.max(p.plan.width, p.plan.height));
                } finally {
                    restart(p, zoom, torch);
                }
                Log.i("slot " + slot + ": a photo, " + jpeg.length / 1024 + " KiB");
            } catch (CameraStill.Failed f) {
                error = f.getMessage();
                Log.i("slot " + slot + ": no photo: " + error);
            } catch (Throwable t) {
                error = "The phone couldn't take the photo.";
                Log.i("slot " + slot + ": no photo: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            sink.photo(id, jpeg, error);
        }
    }

    /** The live picture again after a photo: the same plan into the same encoder, the same zoom and torch. */
    private void restart(CapturePlan p, float zoom, boolean torch) {
        if (stopped) return;
        CameraCapture fresh;
        try {
            fresh = new CameraCapture(MainLooper.context(), heard);
        } catch (Exception e) {
            if (!stopped) sink.ended("The camera stopped working.");
            return;
        }
        capture = fresh;
        if (stopped) {
            fresh.stop();
            return;
        }
        try {
            fresh.start(p.plan, input);
        } catch (CameraCapture.Failure f) {
            if (!stopped) sink.ended(f.getMessage());
            return;
        }
        fresh.zoom(zoom);
        if (torch) fresh.torch(true);
        VideoEncoder e = encoder;
        if (e != null) e.requestKeyFrame();
    }

    private CapturePlan plan(String camera, int maxSide, int fps, int exactWidth, int exactHeight) throws CameraCapture.Failure {
        boolean exact = exactWidth > 0 && exactHeight > 0;
        int w = exact ? exactWidth : maxSide;
        int h = exact ? exactHeight : maxSide * 9 / 16;
        CameraCapture.Plan p = capture.plan(camera, w, h, fps, exact);
        return new CapturePlan(p, camera, maxSide, fps, exactWidth, exactHeight);
    }

    /** An encoder for exactly the plan's size and rate, whose pictures go out only while it is current. */
    private VideoEncoder newEncoder(CapturePlan p) throws Exception {
        VideoEncoder.Want w = new VideoEncoder.Want(want.codecs, Math.max(p.plan.width, p.plan.height), p.plan.fps, want.bitrate, 0, 0);
        VideoEncoder[] self = new VideoEncoder[1];
        VideoEncoder made = new VideoEncoder(codec, w, new VideoEncoder.Output() {
            @Override
            public void packet(int flags, long ptsUs, ByteBuffer data) {
                if (encoder == self[0]) sink.video(flags, ptsUs, data);
            }

            @Override
            public void failed(String why) {
                if (encoder == self[0]) sink.ended("The phone's video encoder stopped.");
            }
        });
        VideoEncoder old = encoder;
        if (old != null) made.limitNext(old.limit());
        // The log's delay from the light, not from the exposure's start the pictures are stamped with.
        CameraCapture c = capture;
        made.stampedAhead(c::exposureUs);
        self[0] = made;
        return made;
    }

    private static Surface configure(VideoEncoder e, CapturePlan p) throws Exception {
        Surface in = e.configure(p.plan.width, p.plan.height);
        if (e.width() != p.plan.width || e.height() != p.plan.height) {
            e.release();
            throw new LiveHub.Refused("The phone's encoder can't take the camera's picture size.");
        }
        return in;
    }

    /**
     * live.format for [p], its rotation for the way the phone is held now: a picture straight
     * from the camera (not exact) stays the sensor's way round, and the watcher turns it.
     */
    private synchronized void sendFormat(CapturePlan p) {
        int rotation = p.plan.rotationFor(capture.turn());
        sentRotation = rotation;
        sink.format(p.plan.width, p.plan.height, rotation, p.plan.mirrored, codec, p.plan.fps);
    }

    /**
     * The phone was turned (CameraCapture.Listener.turned, on the camera's thread): a picture the
     * watcher turns gets a new live.format with the rotation for the new way round, and a key
     * frame, so a watcher that sets its decoder up anew on a format has one at once. The pictures
     * themselves don't change: no new encoder, no new camera stream.
     */
    private void followTurn() {
        if (switching || stopped) return;
        CapturePlan p = current;
        if (p == null || p.plan.exact) return;
        synchronized (this) {
            if (switching || stopped || p != current) return;
            int rotation = p.plan.rotationFor(capture.turn());
            if (rotation == sentRotation) return;
            sendFormat(p);
            Log.i("slot " + slot + ": the phone turned to " + capture.turn() + " degrees, the watcher turns the picture " + rotation);
        }
        VideoEncoder e = encoder;
        if (e != null) e.requestKeyFrame();
    }

    private void state(float zoom, boolean torch) {
        try {
            sink.json(new JSONObject().put("t", "live.camera.state").put("zoom", Math.round(zoom * 100) / 100.0).put("torch", torch));
        } catch (Exception ignored) {
        }
    }

    private static String firstCamera() throws Exception {
        List<CameraInfo> all = CameraCapture.cameras(MainLooper.context());
        if (all.isEmpty()) throw new LiveHub.Refused("The phone has no camera it will share.");
        for (CameraInfo c : all) if ("back".equals(c.facing)) return c.id;
        return all.get(0).id;
    }
}
