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
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.view.Surface;

import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Debug builds only: the helper's camera capture (CameraCapture), as the shell.
 *
 *   CLASSPATH=$(pm path dev.opengarden.dev | head -1 | cut -d: -f2) app_process / dev.opengarden.helper.daemon.CameraTest list
 *     the cameras, as the JSON live.offer carries
 *   ... CameraTest record <id> <width> <height> <fps> <seconds> <out-path> [exact]
 *     H.264 through an encoder's input Surface, Annex-B to out-path (under /data/local/tmp);
 *     says the frames, key frames, size, rate and the rotation reported
 *   ... CameraTest zoomtest <id> <width> <height> <fps> <seconds> <out-path> [exact]
 *     as record, zooming in a third of the way, focusing at a point half way, zooming out at
 *     two thirds, and saying what the camera made of each
 *   ... CameraTest switchtest <id> <other-id> <width> <height> <fps> <seconds> <out-path> [exact]
 *     as record, switching to the other camera half way, on the same Surface
 *   ... CameraTest session <id> <maxSide> <seconds> [orient=<s>:<degrees>,...] [exact=<w>x<h>]
 *     a whole CameraSession as the live hub runs one, into a sink that only counts: each
 *     live.format (its rotation), the video packets and key frames, with turns forced as said.
 *   ... CameraTest orient [seconds]
 *     the accelerometer and the way round it takes the phone to be held, twice a second; then,
 *     for each camera and way round, the exact plans for 1280x720 and 1920x1080: the stream,
 *     how far it turns, the part of it kept and where the output's corners come from
 *   ... CameraTest latency <id> <width> <height> <fps> <seconds> [exact] [range=15-30]
 *           [template=record|preview] [stab=off|on|preview] [nr=off|fast|hq] [base=default|sensor|mono|realtime]
 *           [codec=h264|h265] [csv=/data/local/tmp/...] [adapt=0:auto,5:60,15:auto]
 *     (base: the camera's OutputConfiguration timestamp base; CameraCapture's own is mono. adapt:
 *     from which second the sensor's rate is left to the light, or held at 60 or at the plan's;
 *     says how evenly the encoder's pictures come, and exposure x gain around each switch)
 *     where a frame's time goes from light to encoded, through the helper's own VideoEncoder as a
 *     live session has it: each frame's camera result, GL draw (exact) and encoder output matched
 *     by timestamp, then averaged. Timestamps and counts only; nothing of the pictures is kept.
 */
public final class CameraTest {

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("session")) {
            // As the helper runs it: MainLooper makes the main looper on a thread of its own.
            try {
                session(args[1], Integer.parseInt(args[2]), Integer.parseInt(args[3]), Arrays.copyOfRange(args, 4, args.length));
            } finally {
                System.exit(0);
            }
            return;
        }
        Looper.prepareMainLooper();
        Context context = ShellContext.get();
        String what = args.length > 0 ? args[0] : "list";
        try {
            switch (what) {
                case "list":
                    System.out.println(CameraInfo.toJson(CameraCapture.cameras(context)).toString(2));
                    break;
                case "record":
                case "zoomtest": {
                    String id = args[1];
                    int w = Integer.parseInt(args[2]), h = Integer.parseInt(args[3]), fps = Integer.parseInt(args[4]);
                    int seconds = Integer.parseInt(args[5]);
                    String out = args[6];
                    boolean exact = args.length > 7 && args[7].equals("exact");
                    record(context, id, null, w, h, fps, seconds, out, exact, what.equals("zoomtest"));
                    break;
                }
                case "switchtest": {
                    int w = Integer.parseInt(args[3]), h = Integer.parseInt(args[4]), fps = Integer.parseInt(args[5]);
                    boolean exact = args.length > 8 && args[8].equals("exact");
                    record(context, args[1], args[2], w, h, fps, Integer.parseInt(args[6]), args[7], exact, false);
                    break;
                }
                case "latency": {
                    int w = Integer.parseInt(args[2]), h = Integer.parseInt(args[3]), fps = Integer.parseInt(args[4]);
                    latency(context, args[1], w, h, fps, Integer.parseInt(args[5]), Arrays.copyOfRange(args, 6, args.length));
                    break;
                }
                case "orient":
                    orient(context, args.length > 1 ? Integer.parseInt(args[1]) : 5);
                    break;
                default:
                    System.out.println("list | record | zoomtest | switchtest | latency | session | orient");
            }
        } catch (CameraCapture.Failure f) {
            System.out.println("failed (" + f.why + "): " + f.getMessage());
        }
        System.exit(0);
    }

    /** A thing to do at a moment of the recording. */
    private interface Step {
        void run() throws Exception;
    }

    static void record(Context context, String id, String other, int w, int h, int fps, int seconds, String out,
                       boolean exact, boolean controls) throws Exception {
        if (!out.startsWith("/data/local/tmp/")) throw new IllegalArgumentException("write under /data/local/tmp");
        CameraCapture capture = new CameraCapture(context, new CameraCapture.Listener() {
            @Override public void ended(String why) {
                System.out.println("ended: " + why);
            }

            @Override public void focused(boolean sharp) {
                System.out.println("focus settled: " + (sharp ? "sharp" : "not sharp"));
            }
        });
        CameraCapture.Plan plan = capture.plan(id, w, h, fps, exact);
        System.out.println("plan: " + plan);
        System.out.println("format: " + plan.toJson());

        MediaCodec encoder = encoder(plan);
        Surface input = encoder.createInputSurface();
        encoder.start();
        long t0 = System.nanoTime();
        capture.start(plan, input);
        System.out.printf(Locale.ROOT, "started in %d ms%n", (System.nanoTime() - t0) / 1_000_000);

        List<long[]> at = new ArrayList<>();
        List<Step> steps = new ArrayList<>();
        long ms = seconds * 1000L;
        if (controls) {
            at.add(new long[] {ms / 3});
            steps.add(() -> {
                float r = capture.zoom(2f);
                System.out.println("zoom asked " + r);
            });
            at.add(new long[] {ms / 3 + 1000});
            steps.add(() -> System.out.println("zoom in the camera's results: " + capture.resultZoom));
            at.add(new long[] {ms / 2});
            steps.add(() -> {
                capture.focus(0.3f, 0.6f);
                // Accepted, and nothing lit: the torch is asked off.
                capture.torch(false);
                System.out.println("focus asked at 0.3, 0.6; torch asked off");
            });
            for (int k = 1; k <= 6; k++) {
                long when = ms / 2 + k * 500L;
                at.add(new long[] {when});
                steps.add(() -> System.out.println("  +" + (when - ms / 2) + " ms: af mode " + capture.afMode + " (1 auto, 3 continuous video), state " + capture.afState));
            }
            at.add(new long[] {2 * ms / 3});
            steps.add(() -> {
                System.out.println("af state " + capture.afState + " before zooming out");
                float r = capture.zoom(0.1f);
                System.out.println("zoom asked " + r + " (0.1 clamped to the lowest)");
            });
            at.add(new long[] {2 * ms / 3 + 1000});
            steps.add(() -> System.out.println("zoom in the camera's results: " + capture.resultZoom + ", af state " + capture.afState));
        }
        int[] beforeSwitch = {-1};
        if (other != null) {
            at.add(new long[] {ms / 2});
            steps.add(() -> {
                CameraCapture.Plan next = capture.plan(other, w, h, fps, exact);
                System.out.println("switching to " + next);
                if (next.width != plan.width || next.height != plan.height) {
                    System.out.println("  its size differs from the Surface's; not switching");
                    return;
                }
                beforeSwitch[0] = counts[0];
                long s0 = System.nanoTime();
                capture.switchTo(next, null);
                System.out.printf(Locale.ROOT, "switched in %d ms; format: %s%n", (System.nanoTime() - s0) / 1_000_000, next.toJson());
            });
        }

        // In time order (List.sort is stable: steps at the same moment keep theirs).
        List<Integer> order = new ArrayList<>();
        for (int k = 0; k < steps.size(); k++) order.add(k);
        order.sort((a, b) -> Long.compare(at.get(a)[0], at.get(b)[0]));

        counts[0] = counts[1] = counts[2] = 0;
        firstPts = lastPts = -1;
        long start = System.currentTimeMillis();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try (FileOutputStream file = new FileOutputStream(out)) {
            int next = 0;
            while (System.currentTimeMillis() - start < ms) {
                long now = System.currentTimeMillis() - start;
                while (next < order.size() && now >= at.get(order.get(next))[0]) steps.get(order.get(next++)).run();
                drain(encoder, info, file, 10_000);
            }
            if (exact) lastFrames = framesOf(capture);
            System.out.println("zoom in the camera's last result: " + capture.resultZoom);
            long s0 = System.nanoTime();
            capture.stop();
            long stopMs = (System.nanoTime() - s0) / 1_000_000;
            capture.stop(); // twice: nothing
            encoder.signalEndOfInputStream();
            long end = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < end && !drain(encoder, info, file, 20_000)) { }
            System.out.printf(Locale.ROOT, "stopped in %d ms%n", stopMs);
        }
        encoder.stop();
        encoder.release();
        input.release();
        double secondsOfPictures = (lastPts - firstPts) / 1e6;
        System.out.printf(Locale.ROOT, "frames %d, key frames %d, codec setup %d; %.2f s of pictures, %.1f fps; camera results %d, failed %d%n",
                counts[0], counts[1], counts[2], secondsOfPictures, counts[0] > 1 ? (counts[0] - 1) / secondsOfPictures : 0.0,
                capture.completed, capture.failed);
        if (beforeSwitch[0] >= 0) System.out.println("frames before the switch " + beforeSwitch[0] + ", after " + (counts[0] - beforeSwitch[0]));
        System.out.println("size " + plan.width + "x" + plan.height + ", rotation " + plan.rotation + ", mirrored " + plan.mirrored);
        if (exact && lastFrames != null) describe(lastFrames);
    }

    private static final int[] counts = new int[3];
    private static long firstPts, lastPts;
    private static CameraFrames lastFrames;

    /** Writes what the encoder has; true at the end of the stream. */
    private static boolean drain(MediaCodec encoder, MediaCodec.BufferInfo info, FileOutputStream file, long timeoutUs) throws Exception {
        int i = encoder.dequeueOutputBuffer(info, timeoutUs);
        if (i < 0) return false;
        ByteBuffer b = encoder.getOutputBuffer(i);
        if (b != null && info.size > 0) {
            byte[] bytes = new byte[info.size];
            b.position(info.offset);
            b.get(bytes);
            file.write(bytes);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                counts[2]++;
            } else {
                counts[0]++;
                if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) counts[1]++;
                if (firstPts < 0) firstPts = info.presentationTimeUs;
                lastPts = info.presentationTimeUs;
            }
        }
        encoder.releaseOutputBuffer(i, false);
        return (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
    }

    private static MediaCodec encoder(CameraCapture.Plan plan) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, plan.width, plan.height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(1_000_000, plan.width * plan.height * 3));
        format.setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return codec;
    }

    /** The capture's GL pass, read for its numbers (not its pictures). */
    private static CameraFrames framesOf(CameraCapture capture) {
        try {
            java.lang.reflect.Field f = CameraCapture.class.getDeclaredField("frames");
            f.setAccessible(true);
            return (CameraFrames) f.get(capture);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /**
     * What the camera marked its pictures with, from SurfaceTexture's matrix: texture x and y from
     * the picture's x (across) and y (up), rounded.
     */
    private static void describe(CameraFrames f) {
        System.out.println("gl frames drawn " + f.drawn);
        if (f.firstMatrix == null) return;
        describe("first", f.firstMatrix);
        describe("last", f.lastMatrix);
    }

    private static void describe(String which, float[] m) {
        System.out.printf(Locale.ROOT, "%s texture transform: tx = %+.0f x %+.0f y %+.0f, ty = %+.0f x %+.0f y %+.0f; mirrored by the camera %s (undone)%n",
                which, m[0], m[4], m[12], m[1], m[5], m[13], CameraFrames.mirrored(m));
    }

    // ---- session

    /** A CameraSession, as the hub starts one, into a counting sink; turns forced at the times given. */
    static void session(String id, int maxSide, int seconds, String[] opts) throws Exception {
        String orient = null;
        int ew = 0, eh = 0;
        for (String o : opts) {
            String v = o.substring(o.indexOf('=') + 1);
            if (o.startsWith("orient=")) orient = v;
            else if (o.startsWith("exact=")) {
                ew = Integer.parseInt(v.split("x")[0]);
                eh = Integer.parseInt(v.split("x")[1]);
            } else throw new IllegalArgumentException("unknown option " + o);
        }
        long t0 = System.nanoTime();
        int[] packets = new int[1], keys = new int[1], sinceFormat = new int[1];
        int[] formats = new int[1];
        long[] lastKeyAt = new long[1];
        LiveHub.Sink sink = new LiveHub.Sink() {
            @Override
            public synchronized void format(int width, int height, int rotation, boolean mirrored, String codec, int fps) {
                formats[0]++;
                System.out.printf(java.util.Locale.ROOT, "%7.3f s  format %dx%d@%d rotation %d%s %s (after %d packets)%n",
                        (System.nanoTime() - t0) / 1e9, width, height, fps, rotation, mirrored ? " mirrored" : "", codec, packets[0]);
                sinceFormat[0] = 0;
            }

            @Override
            public synchronized void video(int flags, long pts, ByteBuffer data) {
                if ((flags & 2) != 0) return; // codec config
                packets[0]++;
                sinceFormat[0]++;
                if ((flags & 1) != 0) {
                    keys[0]++;
                    long now = System.nanoTime();
                    System.out.printf(java.util.Locale.ROOT, "%7.3f s  key frame (packet %d, %d after the last format)%n",
                            (now - t0) / 1e9, packets[0], sinceFormat[0]);
                    lastKeyAt[0] = now;
                }
            }

            @Override public void audioFormat(String codec, int rate, int channels) {}
            @Override public void sound(int flags, long pts, byte[] data, int offset, int length) {}
            @Override public void json(org.json.JSONObject message) {}
            @Override public void ended(String why) { System.out.println("ended: " + why); }
        };
        org.json.JSONObject video = new org.json.JSONObject().put("maxSide", maxSide).put("fps", 30)
                .put("codecs", new org.json.JSONArray().put("h264"));
        if (ew > 0) video.put("exact", new org.json.JSONObject().put("width", ew).put("height", eh));
        org.json.JSONObject start = new org.json.JSONObject().put("camera", id).put("video", video);
        List<long[]> steps = new ArrayList<>();
        if (orient != null) for (String step : orient.split(",")) {
            String[] p = step.split(":");
            steps.add(new long[] {(long) (Double.parseDouble(p[0]) * 1000), p[1].equals("auto") ? -1 : Integer.parseInt(p[1])});
        }
        CameraSession s = (CameraSession) new CameraSession.Maker().start(1, start, sink);
        System.out.printf(java.util.Locale.ROOT, "%7.3f s  started%n", (System.nanoTime() - t0) / 1e9);
        long began = System.currentTimeMillis();
        for (long[] step : steps) {
            long wait = began + step[0] - System.currentTimeMillis();
            if (wait > 0) Thread.sleep(wait);
            System.out.printf(java.util.Locale.ROOT, "%7.3f s  phone held at %s%n", (System.nanoTime() - t0) / 1e9,
                    step[1] < 0 ? "its accelerometer's way" : step[1] + " degrees");
            s.capture().forceTurn((int) step[1]);
        }
        long left = began + seconds * 1000L - System.currentTimeMillis();
        if (left > 0) Thread.sleep(left);
        s.stop();
        System.out.printf(java.util.Locale.ROOT, "formats %d, packets %d, key frames %d, %.1f packets/s%n",
                formats[0], packets[0], keys[0], packets[0] / (seconds * 1.0));
    }

    // ---- latency

    // A camera result: frame number, SENSOR_TIMESTAMP, exposure, frame duration, rolling shutter
    // skew (ns), when it arrived (nanoTime), pipeline depth, stabilisation mode, noise reduction
    // mode, ISO, the ISP's digital boost (100 = none), auto exposure state.
    private static final int R_TS = 1, R_EXP = 2, R_DUR = 3, R_SKEW = 4, R_AT = 5, R_DEPTH = 6, R_STAB = 7, R_NR = 8, R_ISO = 9,
            R_BOOST = 10, R_AE = 11, R_FPS = 12;

    static void latency(Context context, String id, int w, int h, int fps, int seconds, String[] opts) throws Exception {
        boolean exact = false;
        Range<Integer> range = null;
        int template = CameraDevice.TEMPLATE_RECORD;
        Integer stab = null, nr = null;
        int base = -1;
        String codec = "h264", csv = null;
        // When to hold which rate: "seconds:state,..." with state auto (the light decides), 60 or 30.
        String adapt = "0:auto";
        // Exact only: the camera's stream this size instead of the one CameraCapture would choose.
        String stream = null;
        // How to take the phone as held, "seconds:degrees,..." (0, 90, 180, 270, or auto for its accelerometer).
        String orient = null;
        for (String o : opts) {
            String v = o.contains("=") ? o.substring(o.indexOf('=') + 1) : "";
            if (o.equals("exact")) exact = true;
            else if (o.startsWith("range=")) {
                String[] p = v.split("-");
                range = new Range<>(Integer.parseInt(p[0]), Integer.parseInt(p[1]));
            } else if (o.startsWith("template=")) {
                template = v.equals("preview") ? CameraDevice.TEMPLATE_PREVIEW : CameraDevice.TEMPLATE_RECORD;
            } else if (o.startsWith("stab=")) {
                stab = v.equals("off") ? CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                        : v.equals("on") ? CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        : CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION;
            } else if (o.startsWith("nr=")) {
                nr = v.equals("off") ? CameraMetadata.NOISE_REDUCTION_MODE_OFF
                        : v.equals("fast") ? CameraMetadata.NOISE_REDUCTION_MODE_FAST : CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY;
            } else if (o.startsWith("base=")) {
                base = v.equals("sensor") ? OutputConfiguration.TIMESTAMP_BASE_SENSOR
                        : v.equals("mono") ? OutputConfiguration.TIMESTAMP_BASE_MONOTONIC
                        : v.equals("realtime") ? OutputConfiguration.TIMESTAMP_BASE_REALTIME : OutputConfiguration.TIMESTAMP_BASE_DEFAULT;
            } else if (o.startsWith("adapt=")) adapt = v;
            else if (o.startsWith("stream=")) stream = v;
            else if (o.startsWith("orient=")) orient = v.contains(":") ? v : "0:" + v;
            else if (o.startsWith("codec=")) codec = v;
            else if (o.startsWith("csv=")) {
                if (!v.startsWith("/data/local/tmp/")) throw new IllegalArgumentException("write under /data/local/tmp");
                csv = v;
            } else throw new IllegalArgumentException("unknown option " + o);
        }

        CameraCapture capture = new CameraCapture(context, why -> System.out.println("ended: " + why));
        // Timed steps: {ms, 0 for the rate (1 60, 0 30, -1 the light) or 1 for the turn (degrees, -1 the accelerometer), value}.
        List<long[]> steps = new ArrayList<>();
        for (String step : adapt.split(",")) {
            String[] p = step.split(":");
            steps.add(new long[] {(long) (Double.parseDouble(p[0]) * 1000), 0, p[1].equals("60") ? 1 : p[1].equals("30") ? 0 : -1});
        }
        if (orient != null) {
            for (String step : orient.split(",")) {
                String[] p = step.split(":");
                steps.add(new long[] {(long) (Double.parseDouble(p[0]) * 1000), 1, p[1].equals("auto") ? -1 : Integer.parseInt(p[1])});
            }
        }
        steps.sort((a, b) -> Long.compare(a[0], b[0]));
        for (long[] step : steps) {
            if (step[0] != 0) continue;
            if (step[1] == 0) capture.forcePace = pace(step[2]);
            else capture.forceTurn((int) step[2]);
        }
        CameraCapture.Plan plan = capture.plan(id, w, h, fps, exact);
        if (exact) {
            TurnSensor t = capture.turns();
            float[] a = t != null ? t.last() : null;
            System.out.printf(Locale.ROOT, "accelerometer %s (angle %.0f), the phone taken as held at %d%n",
                    a == null ? "unread" : String.format(Locale.ROOT, "x %.1f y %.1f z %.1f", a[0], a[1], a[2]),
                    t != null ? t.angle() : Double.NaN, capture.turn());
        }
        CameraCharacteristics cc = CameraInfo.manager(context).getCameraCharacteristics(plan.device);
        if (stream != null) {
            if (!exact) throw new IllegalArgumentException("stream= is for exact plans");
            plan = exactAt(plan, cc, Integer.parseInt(stream.split("x")[0]), Integer.parseInt(stream.split("x")[1]), fps);
        }
        Integer source = cc.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        boolean realtime = source != null && source == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
        long offset = bootMinusMono();
        System.out.println("plan: " + plan + (range != null ? ", range asked " + range : "")
                + (template == CameraDevice.TEMPLATE_PREVIEW ? ", template preview" : ", template record")
                + (stab != null ? ", stabilisation " + stab : "") + (nr != null ? ", noise reduction " + nr : "")
                + (base >= 0 ? ", timestamp base " + base : "") + ", " + codec);
        System.out.printf(Locale.ROOT, "timestamp source %s; BOOTTIME - MONOTONIC at start %.3f ms; pipeline max depth %s%n",
                realtime ? "REALTIME (BOOTTIME)" : "UNKNOWN (MONOTONIC)", offset / 1e6, cc.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH));
        System.out.println("fps range a session key: " + cc.getAvailableSessionKeys().contains(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE));
        System.out.println("ISO range " + cc.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) + ", analog up to "
                + cc.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) + "; fps ranges "
                + Arrays.toString(cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)));

        List<long[]> results = Collections.synchronizedList(new ArrayList<>());
        List<long[]> draws = Collections.synchronizedList(new ArrayList<>());
        List<long[]> outs = Collections.synchronizedList(new ArrayList<>());
        capture.probe = new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult t) {
                long at = System.nanoTime();
                Byte depth = t.get(CaptureResult.REQUEST_PIPELINE_DEPTH);
                results.add(new long[] {t.getFrameNumber(), or(t.get(CaptureResult.SENSOR_TIMESTAMP)),
                        or(t.get(CaptureResult.SENSOR_EXPOSURE_TIME)), or(t.get(CaptureResult.SENSOR_FRAME_DURATION)),
                        or(t.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)), at, depth == null ? -1 : depth,
                        orI(t.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)), orI(t.get(CaptureResult.NOISE_REDUCTION_MODE)),
                        orI(t.get(CaptureResult.SENSOR_SENSITIVITY)), orI(t.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)),
                        orI(t.get(CaptureResult.CONTROL_AE_STATE)), fpsOf(t)});
            }
        };
        capture.template = template;
        Range<Integer> fr = range;
        Integer fs = stab, fn = nr;
        capture.tuning = b -> {
            if (fr != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fr);
            if (fs != null) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, fs);
            if (fn != null) b.set(CaptureRequest.NOISE_REDUCTION_MODE, fn);
        };
        if (base >= 0) capture.timestampBase = base;

        // The encoder a live session makes (CameraSession.newEncoder).
        VideoEncoder.Want want = new VideoEncoder.Want(Collections.singletonList(codec), Math.max(plan.width, plan.height), plan.fps, 0, 0, 0);
        VideoEncoder encoder = new VideoEncoder(codec, want, new VideoEncoder.Output() {
            @Override public void packet(int flags, long ptsUs, ByteBuffer data) {
                long at = System.nanoTime();
                if ((flags & VideoEncoder.FLAG_CONFIG) == 0) outs.add(new long[] {ptsUs, at});
            }

            @Override public void failed(String why) {
                System.out.println("encoder failed: " + why);
            }
        });
        encoder.stampedAhead(capture::exposureUs);
        Surface input = encoder.configure(plan.width, plan.height);
        encoder.begin();
        capture.start(plan, input);
        if (exact) {
            CameraFrames f = framesOf(capture);
            if (f != null) f.probe = (ts, began, swap, swapped, turn) -> draws.add(new long[] {ts, began, swapped, swap, turn});
        }
        int encoderWidth = encoder.width(), encoderHeight = encoder.height();
        List<long[]> turnsAt = new ArrayList<>();
        long began = System.currentTimeMillis();
        for (long[] step : steps) {
            if (step[0] == 0) continue;
            long wait = began + step[0] - System.currentTimeMillis();
            if (wait > 0) Thread.sleep(wait);
            if (step[1] == 0) {
                capture.forcePace = pace(step[2]);
                System.out.printf(Locale.ROOT, "at %.1f s: rate %s%n", step[0] / 1000.0, step[2] == 1 ? "60 asked" : step[2] == 0 ? "30 asked" : "left to the light");
            } else {
                int restreamsBefore = capture.restreams;
                long at = System.nanoTime();
                capture.forceTurn((int) step[2]);
                turnsAt.add(new long[] {at, step[2], restreamsBefore});
                System.out.printf(Locale.ROOT, "at %.1f s: the phone taken as held at %s%n", step[0] / 1000.0, step[2] < 0 ? "its accelerometer's" : step[2]);
            }
        }
        long rest = began + seconds * 1000L - System.currentTimeMillis();
        if (rest > 0) Thread.sleep(rest);
        String logged = encoder.stats();
        int switches = capture.paceSwitches, sessions = capture.sessionsMade;
        CameraFrames frames = exact ? framesOf(capture) : null;
        int skipped = frames != null ? frames.skipped : 0, stale = frames != null ? frames.stale : 0;
        CameraCapture.Plan last = capture.current();
        System.out.println("the plan at the end: " + last + "; live.format " + (last != null ? last.toJson() : null));
        System.out.printf(Locale.ROOT, "encoder %dx%d at the start, %dx%d at the end (made once, never restarted); streams set up anew for a turn %d, the last %d ms%n",
                encoderWidth, encoderHeight, encoder.width(), encoder.height(), capture.restreams, capture.lastRestreamMs);
        if (frames != null) describe(frames);
        capture.stop();
        encoder.release();
        long offsetEnd = bootMinusMono();
        System.out.println("VideoEncoder's own log: " + logged);
        System.out.printf(Locale.ROOT, "BOOTTIME - MONOTONIC at the end %.3f ms%n", offsetEnd / 1e6);
        System.out.printf(Locale.ROOT, "capture sessions made %d; rate switches %d; GL pictures let go %d, and %d of an old stream%n", sessions, switches, skipped, stale);
        turns(turnsAt, copy(draws), copy(outs));
        analyse(realtime, offset, exact, copy(results), copy(draws), copy(outs), csv);
    }

    /** The accelerometer's way round, then each camera's exact plans for each way round. */
    static void orient(Context context, int seconds) throws Exception {
        android.os.HandlerThread thread = new android.os.HandlerThread("turns");
        thread.start();
        android.os.Handler handler = new android.os.Handler(thread.getLooper());
        TurnSensor[] holder = new TurnSensor[1];
        TurnSensor t = TurnSensor.start(context, handler, () -> System.out.println("  turned: " + holder[0].turn()));
        holder[0] = t;
        if (t == null) {
            System.out.println("no accelerometer the shell can read");
        } else {
            System.out.println("first reading " + (t.awaitFirst(1000) ? "came" : "didn't come within 1 s"));
            for (int k = 0; k < seconds * 2; k++) {
                float[] a = t.last();
                System.out.printf(Locale.ROOT, "accelerometer x %.2f y %.2f z %.2f m/s2; angle %.1f (NaN: flat or moving); held at %d%n",
                        a != null ? a[0] : Float.NaN, a != null ? a[1] : Float.NaN, a != null ? a[2] : Float.NaN, t.angle(), t.turn());
                Thread.sleep(500);
            }
            t.stop();
        }
        thread.quitSafely();
        CameraCapture capture = new CameraCapture(context, null);
        int sensorTurn = t != null ? t.turn() : 0;
        for (CameraInfo c : CameraCapture.cameras(context)) {
            boolean front = c.facing.equals("front");
            CameraCharacteristics cc = CameraInfo.manager(context).getCameraCharacteristics(c.device);
            android.hardware.camera2.params.StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            StringBuilder sizes = new StringBuilder();
            for (android.util.Size z : map.getOutputSizes(android.graphics.SurfaceTexture.class)) {
                sizes.append(' ').append(z.getWidth()).append('x').append(z.getHeight()).append('@')
                        .append(CameraCapture.maxFps(map, android.graphics.SurfaceTexture.class, z));
            }
            System.out.println(c.facing + " camera " + c.id + " SurfaceTexture sizes:" + sizes);
            for (int turn : new int[] {0, 90, 180, 270}) {
                for (int[] size : new int[][] {{1280, 720}, {1920, 1080}}) {
                    CameraCapture.Plan p = capture.plan(c.id, size[0], size[1], 30, true, turn);
                    int total = Upright.total(c.orientation, front, turn);
                    double[] r = Upright.rect(p.streamWidth, p.streamHeight, total, p.width, p.height);
                    // Where the output's top left and top right come from, as fractions of the stream (top left 0,0).
                    float[] tl = p.streamPoint(0, 0, turn), tr = p.streamPoint(1, 0, turn);
                    System.out.printf(Locale.ROOT, "%s camera %s, held at %3d%s: %dx%d from %dx%d%s, turned %3d; kept x %.0f y %.0f, %.0f x %.0f (%.3f:1 upright); output top left from (%.2f, %.2f), top right from (%.2f, %.2f)%n",
                            c.facing, c.id, turn, turn == sensorTurn ? " (as now)" : "", p.width, p.height, p.streamWidth, p.streamHeight,
                            p.fastRange != null ? " (60 in good light)" : "", total, r[0], r[1], r[2], r[3],
                            total % 180 != 0 ? r[3] / r[2] : r[2] / r[3], tl[0], tl[1], tr[0], tr[1]);
                }
            }
        }
        capture.stop();
    }

    /** [p] (exact) with the camera streaming [sw] x [sh], as CameraCapture.plan would make it. */
    private static CameraCapture.Plan exactAt(CameraCapture.Plan p, CameraCharacteristics cc, int sw, int sh, int fps) {
        android.hardware.camera2.params.StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        android.util.Size size = new android.util.Size(sw, sh);
        Range<Integer>[] ranges = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        int sizeMax = CameraCapture.maxFps(map, android.graphics.SurfaceTexture.class, size);
        Range<Integer> range = CameraCapture.fpsRange(ranges, fps, sizeMax);
        return new CameraCapture.Plan(p.info, p.width, p.height, sw, sh, range,
                CameraCapture.fastRange(ranges, range, sizeMax, (long) sw * sh), true, p.turn, fps, cc);
    }

    /**
     * Each forced turn: how many pictures were still drawn the old way after it, how soon the
     * first came the new way, and, where the stream was set up anew, the gap in the pictures
     * drawn and in the encoder's own pictures around it.
     */
    private static void turns(List<long[]> turnsAt, List<long[]> draws, List<long[]> outs) {
        for (long[] t : turnsAt) {
            long at = t[0];
            int want = (int) t[1];
            int oldWay = 0;
            long firstNew = -1;
            long prevSwap = -1, worstDrawGap = 0, gapAt = -1;
            for (long[] d : draws) {
                // d: timestamp, began, swapped, swap, turn
                if (d[1] >= at && d[1] < at + 3_000_000_000L) {
                    if (want >= 0 && d[4] != want && firstNew < 0) oldWay++;
                    if (firstNew < 0 && (want < 0 || d[4] == want)) firstNew = d[2];
                }
                if (d[1] >= at && d[1] < at + 3_000_000_000L && prevSwap > 0 && d[2] - prevSwap > worstDrawGap) {
                    worstDrawGap = d[2] - prevSwap;
                    gapAt = prevSwap;
                }
                if (d[1] < at + 3_000_000_000L) prevSwap = d[2];
            }
            // The encoder's pictures in the 3 s after the turn: its longest gap between the camera's own (pts).
            long prevPts = -1, worstPts = 0;
            for (long[] o : outs) {
                if (o[1] < at - 100_000_000L || o[1] > at + 3_000_000_000L) continue;
                if (prevPts > 0) worstPts = Math.max(worstPts, o[0] - prevPts);
                prevPts = o[0];
            }
            System.out.printf(Locale.ROOT, "turn to %s: pictures still drawn the old way after it %d; the first the new way %.1f ms after it; within 3 s, the longest gap between pictures drawn %.1f ms (%.2f s after the turn), between the encoder's pictures %.1f ms%n",
                    want < 0 ? "the accelerometer's" : String.valueOf(want), oldWay, firstNew > 0 ? (firstNew - at) / 1e6 : Double.NaN,
                    worstDrawGap / 1e6, gapAt > 0 ? (gapAt - at) / 1e9 : Double.NaN, worstPts / 1e3);
        }
    }

    private static Boolean pace(long state) {
        return state == 1 ? Boolean.TRUE : state == 0 ? Boolean.FALSE : null;
    }

    /** The top of the fps range a result was taken at (from its frame duration when it doesn't say). */
    private static long fpsOf(TotalCaptureResult t) {
        Range<Integer> r = t.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE);
        if (r != null) return r.getUpper();
        Long d = t.get(CaptureResult.SENSOR_FRAME_DURATION);
        return d != null && d > 0 ? Math.round(1e9 / d) : -1;
    }

    private static List<long[]> copy(List<long[]> l) {
        synchronized (l) {
            return new ArrayList<>(l);
        }
    }

    private static long or(Long v) {
        return v == null ? -1 : v;
    }

    private static long orI(Integer v) {
        return v == null ? -1 : v;
    }

    /** CLOCK_BOOTTIME minus CLOCK_MONOTONIC (time spent asleep), read with the narrowest bracket of a few tries. */
    private static long bootMinusMono() {
        long best = Long.MAX_VALUE, off = 0;
        for (int i = 0; i < 50; i++) {
            long a = System.nanoTime();
            long b = SystemClock.elapsedRealtimeNanos();
            long c = System.nanoTime();
            if (c - a < best) {
                best = c - a;
                off = b - (a + c) / 2;
            }
        }
        return off;
    }

    /**
     * Which shift, 0 or [offset], puts [values] x [unit] onto the sensor's timestamps (the
     * consumer's timestamps as the sensor's, or moved to MONOTONIC); returns {shift, matches}.
     */
    private static long[] shiftOf(List<long[]> items, long unit, TreeMap<Long, long[]> byTs, long offset) {
        long bestShift = 0, bestCount = -1;
        for (long shift : new long[] {0, offset}) {
            long count = 0;
            for (long[] it : items) if (match(byTs, it[0] * unit + shift) != null) count++;
            if (count > bestCount) {
                bestCount = count;
                bestShift = shift;
            }
        }
        return new long[] {bestShift, bestCount};
    }

    private static long[] match(TreeMap<Long, long[]> byTs, long ts) {
        Map.Entry<Long, long[]> lo = byTs.floorEntry(ts), hi = byTs.ceilingEntry(ts);
        Map.Entry<Long, long[]> e = lo == null ? hi : hi == null ? lo : (ts - lo.getKey() <= hi.getKey() - ts ? lo : hi);
        return e != null && Math.abs(e.getKey() - ts) < 500_000 ? e.getValue() : null;
    }

    private static void analyse(boolean realtime, long offset, boolean exact, List<long[]> results, List<long[]> draws,
                                List<long[]> outs, String csv) throws Exception {
        TreeMap<Long, long[]> byTs = new TreeMap<>();
        for (long[] r : results) if (r[R_TS] > 0) byTs.put(r[R_TS], r);
        System.out.printf(Locale.ROOT, "camera results %d, GL draws %d, encoder outputs %d%n", results.size(), draws.size(), outs.size());
        if (byTs.size() < 3 || outs.isEmpty()) return;

        long[] enc = shiftOf(outs, 1000, byTs, offset);
        System.out.printf(Locale.ROOT, "encoder timestamps: the sensor's %s (%d of %d matched)%n",
                enc[0] == 0 ? "as they are" : "moved to MONOTONIC", enc[1], outs.size());
        TreeMap<Long, long[]> drawByTs = new TreeMap<>();
        long drawShift = 0;
        if (exact && !draws.isEmpty()) {
            long[] g = shiftOf(draws, 1, byTs, offset);
            drawShift = g[0];
            System.out.printf(Locale.ROOT, "GL (SurfaceTexture) timestamps: the sensor's %s (%d of %d matched)%n",
                    g[0] == 0 ? "as they are" : "moved to MONOTONIC", g[1], draws.size());
            for (long[] d : draws) drawByTs.put(d[0] + drawShift, d);
        }
        if (enc[1] == 0) {
            long[] o = outs.get(outs.size() / 2);
            System.out.printf(Locale.ROOT, "  no match: an output's pts x 1000 %d; the nearest sensor timestamp %d%n",
                    o[0] * 1000, byTs.floorKey(o[0] * 1000) != null ? byTs.floorKey(o[0] * 1000) : byTs.firstKey());
            return;
        }

        // Frame by frame, on CLOCK_MONOTONIC, in ms.
        String[] names = exact
                ? new String[] {"exposure", "exposure end -> result", "result -> GL draw begins", "GL draw (update..swap)",
                        "  of which eglSwapBuffers", "swap -> encoder out", "light (exposure end) -> encoded", "last row read -> encoded",
                        "exposure start -> encoded", "now - pts (the old log's sum)", "frame interval"}
                : new String[] {"exposure", "exposure end -> result", "result -> encoder out",
                        "light (exposure end) -> encoded", "last row read -> encoded", "exposure start -> encoded",
                        "now - pts (the old log's sum)", "frame interval"};
        List<double[]> rows = new ArrayList<>();
        List<Boolean> fastRows = new ArrayList<>();
        long prevTs = -1;
        PrintWriter out = csv != null ? new PrintWriter(new FileOutputStream(csv)) : null;
        if (out != null) out.println("sensor_mono_ns,exposure_ns,skew_ns,result_at,draw_began,draw_swapped,encoded_at,pts_us,fps");
        long t0 = -1;
        List<long[]> matched = new ArrayList<>();
        for (long[] o : outs) {
            long[] r = match(byTs, o[0] * 1000 + enc[0]);
            if (r == null) continue;
            long[] g = exact ? match(drawByTs, r[R_TS]) : null;
            if (exact && g == null) continue;
            matched.add(r);
            long start = realtime ? r[R_TS] - offset : r[R_TS];
            long expEnd = start + r[R_EXP];
            long readEnd = expEnd + Math.max(0, r[R_SKEW]);
            double interval = prevTs > 0 ? (r[R_TS] - prevTs) / 1e6 : Double.NaN;
            prevTs = r[R_TS];
            double logged = (o[1] / 1000 - o[0]) / 1e3;
            if (exact) {
                rows.add(new double[] {r[R_EXP] / 1e6, (r[R_AT] - expEnd) / 1e6, (g[1] - r[R_AT]) / 1e6, (g[2] - g[1]) / 1e6,
                        (g[2] - g[3]) / 1e6, (o[1] - g[2]) / 1e6, (o[1] - expEnd) / 1e6, (o[1] - readEnd) / 1e6, (o[1] - start) / 1e6, logged, interval});
            } else {
                rows.add(new double[] {r[R_EXP] / 1e6, (r[R_AT] - expEnd) / 1e6, (o[1] - r[R_AT]) / 1e6,
                        (o[1] - expEnd) / 1e6, (o[1] - readEnd) / 1e6, (o[1] - start) / 1e6, logged, interval});
            }
            fastRows.add(r[R_FPS] >= 60);
            if (out != null) {
                if (t0 < 0) t0 = start;
                out.printf(Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d,%d%n", start - t0, r[R_EXP], r[R_SKEW], r[R_AT] - t0,
                        g != null ? g[1] - t0 : -1, g != null ? g[2] - t0 : -1, o[1] - t0, o[0], r[R_FPS]);
            }
        }
        if (out != null) out.close();
        for (boolean fast : new boolean[] {false, true}) {
            List<double[]> group = new ArrayList<>();
            List<long[]> groupResults = new ArrayList<>();
            for (int k = 0; k < rows.size(); k++) {
                if (fastRows.get(k) != fast) continue;
                group.add(rows.get(k));
                groupResults.add(matched.get(k));
            }
            if (group.isEmpty()) continue;
            int all = 0;
            long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
            for (long[] r : results) {
                if ((r[R_FPS] >= 60) != fast) continue;
                all++;
                first = Math.min(first, r[R_TS]);
                last = Math.max(last, r[R_TS]);
            }
            System.out.printf(Locale.ROOT, "-- sensor at %s: camera results %d (%.1f a second while there)%n",
                    fast ? "60 fps" : "its own rate", all, all > 1 ? (all - 1) / ((last - first) / 1e9) : 0.0);
            table(names, group, groupResults);
        }
        pacing(outs, byTs, enc[0]);
        switches(results);
    }

    private static void table(String[] names, List<double[]> rows, List<long[]> results) {
        int n = rows.size();
        long depthSum = 0, isoSum = 0, stab = -2, nrMode = -2, skewSum = 0, boostSum = 0, aeConverged = 0;
        double lightSum = 0;
        for (long[] r : results) {
            depthSum += r[R_DEPTH];
            isoSum += r[R_ISO];
            boostSum += r[R_BOOST];
            if (r[R_AE] == CameraMetadata.CONTROL_AE_STATE_CONVERGED) aeConverged++;
            lightSum += light(r);
            skewSum += Math.max(0, r[R_SKEW]);
            stab = stab == -2 ? r[R_STAB] : stab == r[R_STAB] ? stab : -3;
            nrMode = nrMode == -2 ? r[R_NR] : nrMode == r[R_NR] ? nrMode : -3;
        }
        System.out.printf(Locale.ROOT, "%d frames matched; pipeline depth %.1f on average; ISO %.0f, boost %.0f, exposure x gain %.1f (ms x ISO/100 x boost/100); AE converged %d%%; rolling shutter skew %.1f ms; stabilisation mode %d; noise reduction mode %d%n",
                n, (double) depthSum / Math.max(1, n), (double) isoSum / Math.max(1, n), (double) boostSum / Math.max(1, n),
                lightSum / Math.max(1, n), 100 * aeConverged / Math.max(1, n), skewSum / 1e6 / Math.max(1, n), stab, nrMode);
        System.out.printf(Locale.ROOT, "%-34s %8s %8s %8s %8s %8s%n", "stage (ms)", "mean", "p10", "p50", "p90", "max");
        for (int k = 0; k < names.length; k++) {
            double[] col = new double[n];
            int m = 0;
            for (double[] row : rows) if (!Double.isNaN(row[k])) col[m++] = row[k];
            col = Arrays.copyOf(col, m);
            Arrays.sort(col);
            double sum = 0;
            for (double v : col) sum += v;
            if (m == 0) continue;
            System.out.printf(Locale.ROOT, "%-34s %8.1f %8.1f %8.1f %8.1f %8.1f%n", names[k], sum / m,
                    col[(int) (m * 0.1)], col[m / 2], col[Math.min(m - 1, (int) (m * 0.9))], col[m - 1]);
        }
    }

    /** Exposure x gain: how bright the camera made the picture, from its own numbers (no pixels). */
    private static double light(long[] r) {
        return r[R_EXP] / 1e6 * r[R_ISO] / 100.0 * (r[R_BOOST] > 0 ? r[R_BOOST] / 100.0 : 1);
    }

    /**
     * How evenly the encoder's pictures come, from their timestamps: the gaps between them while
     * the sensor is at one rate, and across its switches, against 33.3 ms; and how many a second.
     */
    private static void pacing(List<long[]> outs, TreeMap<Long, long[]> byTs, long shift) {
        // Classes: 0 at its own rate, 1 at 60, 2 across a switch (or unmatched).
        int[] count = new int[3];
        double[] sum = new double[3], worst = new double[3], over2 = new double[3];
        double[] min = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE}, max = new double[3];
        long[] prev = null;
        for (long[] o : outs) {
            long[] r = match(byTs, o[0] * 1000 + shift);
            if (prev != null && r != null) {
                long[] pr = match(byTs, prev[0] * 1000 + shift);
                double gap = (o[0] - prev[0]) / 1e3;
                int c = pr == null || (pr[R_FPS] >= 60) != (r[R_FPS] >= 60) ? 2 : r[R_FPS] >= 60 ? 1 : 0;
                count[c]++;
                sum[c] += gap;
                min[c] = Math.min(min[c], gap);
                max[c] = Math.max(max[c], gap);
                worst[c] = Math.max(worst[c], Math.abs(gap - 1000 / 30.0));
                if (Math.abs(gap - 1000 / 30.0) > 2) over2[c]++;
            }
            prev = o;
        }
        String[] names = {"at its own rate", "at 60 fps", "across a switch"};
        for (int c = 0; c < 3; c++) {
            if (count[c] == 0) continue;
            System.out.printf(Locale.ROOT, "encoder pictures %s: %d gaps, %.2f ms on average (%.2f a second), from %.1f to %.1f ms; most off 33.3 ms by %.1f ms; %d off by more than 2 ms%n",
                    names[c], count[c], sum[c] / count[c], 1000 * count[c] / sum[c], min[c], max[c], worst[c], (int) over2[c]);
        }
        // Pictures in each whole second of their timestamps.
        if (outs.size() > 2) {
            long from = outs.get(0)[0], to = outs.get(outs.size() - 1)[0];
            int seconds = (int) ((to - from) / 1_000_000);
            if (seconds >= 1) {
                int[] per = new int[seconds];
                for (long[] o : outs) {
                    int k = (int) ((o[0] - from) / 1_000_000);
                    if (k < seconds) per[k]++;
                }
                System.out.println("encoder pictures in each second: " + Arrays.toString(per));
            }
        }
    }

    /** Each switch of the sensor's rate: the gap in its pictures, and exposure x gain around it. */
    private static void switches(List<long[]> results) {
        List<long[]> rs = new ArrayList<>(results);
        rs.removeIf(r -> r[R_TS] <= 0);
        rs.sort((a, b) -> Long.compare(a[R_TS], b[R_TS]));
        if (rs.isEmpty()) return;
        long first = rs.get(0)[R_TS];
        for (int i = 1; i < rs.size(); i++) {
            boolean was = rs.get(i - 1)[R_FPS] >= 60, now = rs.get(i)[R_FPS] >= 60;
            if (was == now) continue;
            double before = 0;
            int nb = 0;
            for (int k = Math.max(0, i - 10); k < i; k++, nb++) before += light(rs.get(k));
            before /= Math.max(1, nb);
            // Where it settles: the mean of the results 1 to 1.5 s after the switch.
            long at = rs.get(i)[R_TS];
            double settled = 0;
            int ns = 0;
            for (int k = i; k < rs.size(); k++) {
                long dt = rs.get(k)[R_TS] - at;
                if (dt >= 1_000_000_000L && dt < 1_500_000_000L) {
                    settled += light(rs.get(k));
                    ns++;
                }
            }
            settled = ns > 0 ? settled / ns : Double.NaN;
            double lo = Double.MAX_VALUE, hi = 0;
            int lastOff = -1, nAfter = 0;
            StringBuilder firsts = new StringBuilder();
            for (int k = i; k < rs.size() && rs.get(k)[R_TS] - at < 1_000_000_000L; k++, nAfter++) {
                double ratio = light(rs.get(k)) / before;
                lo = Math.min(lo, ratio);
                hi = Math.max(hi, ratio);
                if (!Double.isNaN(settled) && Math.abs(light(rs.get(k)) / settled - 1) > 0.05) lastOff = k - i;
                if (k - i < 8) firsts.append(String.format(Locale.ROOT, " %.2f", ratio));
            }
            System.out.printf(Locale.ROOT, "switch at %.2f s, %s: pictures %.1f ms apart across it; exposure x gain %.0f before (exposure %.1f ms, ISO %d, boost %d), settles at %.2f x it (exposure %.1f ms, ISO %d, boost %d); within 1 s after it from %.2f to %.2f x; within 5%% of where it settles from frame %d of %d; first frames after:%s%n",
                    (at - first) / 1e9, now ? "up to 60" : "back down", (at - rs.get(i - 1)[R_TS]) / 1e6, before,
                    rs.get(i - 1)[R_EXP] / 1e6, rs.get(i - 1)[R_ISO], rs.get(i - 1)[R_BOOST], settled / before,
                    ns > 0 ? exposureAt(rs, at + 1_250_000_000L) / 1e6 : Double.NaN, ns > 0 ? (int) rs.get(indexAt(rs, at + 1_250_000_000L))[R_ISO] : -1,
                    ns > 0 ? (int) rs.get(indexAt(rs, at + 1_250_000_000L))[R_BOOST] : -1, lo, hi, lastOff + 1, nAfter, firsts);
        }
    }

    private static int indexAt(List<long[]> rs, long ts) {
        int best = 0;
        for (int k = 0; k < rs.size(); k++) if (Math.abs(rs.get(k)[R_TS] - ts) < Math.abs(rs.get(best)[R_TS] - ts)) best = k;
        return best;
    }

    private static long exposureAt(List<long[]> rs, long ts) {
        return rs.get(indexAt(rs, ts))[R_EXP];
    }
}
