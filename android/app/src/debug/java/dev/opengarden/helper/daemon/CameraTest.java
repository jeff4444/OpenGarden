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
 *   ... CameraTest latency <id> <width> <height> <fps> <seconds> [exact] [range=15-30]
 *           [template=record|preview] [stab=off|on|preview] [nr=off|fast|hq] [base=default|sensor|mono|realtime]
 *           [codec=h264|h265] [csv=/data/local/tmp/...]
 *     (base: the camera's OutputConfiguration timestamp base; CameraCapture's own is mono)
 *     where a frame's time goes from light to encoded, through the helper's own VideoEncoder as a
 *     live session has it: each frame's camera result, GL draw (exact) and encoder output matched
 *     by timestamp, then averaged. Timestamps and counts only; nothing of the pictures is kept.
 */
public final class CameraTest {

    public static void main(String[] args) throws Exception {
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
                default:
                    System.out.println("list | record | zoomtest | switchtest | latency");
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

    // ---- latency

    // A camera result: frame number, SENSOR_TIMESTAMP, exposure, frame duration, rolling shutter
    // skew (ns), when it arrived (nanoTime), pipeline depth, stabilisation mode, noise reduction
    // mode, ISO, the ISP's digital boost (100 = none), auto exposure state.
    private static final int R_TS = 1, R_EXP = 2, R_DUR = 3, R_SKEW = 4, R_AT = 5, R_DEPTH = 6, R_STAB = 7, R_NR = 8, R_ISO = 9,
            R_BOOST = 10, R_AE = 11;

    static void latency(Context context, String id, int w, int h, int fps, int seconds, String[] opts) throws Exception {
        boolean exact = false;
        Range<Integer> range = null;
        int template = CameraDevice.TEMPLATE_RECORD;
        Integer stab = null, nr = null;
        int base = -1;
        String codec = "h264", csv = null;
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
            } else if (o.startsWith("codec=")) codec = v;
            else if (o.startsWith("csv=")) {
                if (!v.startsWith("/data/local/tmp/")) throw new IllegalArgumentException("write under /data/local/tmp");
                csv = v;
            } else throw new IllegalArgumentException("unknown option " + o);
        }

        CameraCapture capture = new CameraCapture(context, why -> System.out.println("ended: " + why));
        CameraCapture.Plan plan = capture.plan(id, w, h, fps, exact);
        CameraCharacteristics cc = CameraInfo.manager(context).getCameraCharacteristics(plan.device);
        Integer source = cc.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        boolean realtime = source != null && source == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
        long offset = bootMinusMono();
        System.out.println("plan: " + plan + (range != null ? ", range asked " + range : "")
                + (template == CameraDevice.TEMPLATE_PREVIEW ? ", template preview" : ", template record")
                + (stab != null ? ", stabilisation " + stab : "") + (nr != null ? ", noise reduction " + nr : "")
                + (base >= 0 ? ", timestamp base " + base : "") + ", " + codec);
        System.out.printf(Locale.ROOT, "timestamp source %s; BOOTTIME - MONOTONIC at start %.3f ms; pipeline max depth %s%n",
                realtime ? "REALTIME (BOOTTIME)" : "UNKNOWN (MONOTONIC)", offset / 1e6, cc.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH));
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
                        orI(t.get(CaptureResult.CONTROL_AE_STATE))});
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
            if (f != null) f.probe = (ts, began, swap, swapped) -> draws.add(new long[] {ts, began, swapped, swap});
        }
        Thread.sleep(seconds * 1000L);
        String logged = encoder.stats();
        capture.stop();
        encoder.release();
        long offsetEnd = bootMinusMono();
        System.out.println("VideoEncoder's own log: " + logged);
        System.out.printf(Locale.ROOT, "BOOTTIME - MONOTONIC at the end %.3f ms%n", offsetEnd / 1e6);
        analyse(realtime, offset, exact, copy(results), copy(draws), copy(outs), csv);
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
        long prevTs = -1;
        long depthSum = 0, isoSum = 0, stab = -2, nrMode = -2, skewSum = 0, boostSum = 0, aeConverged = 0;
        double lightSum = 0;
        PrintWriter out = csv != null ? new PrintWriter(new FileOutputStream(csv)) : null;
        if (out != null) out.println("sensor_mono_ns,exposure_ns,skew_ns,result_at,draw_began,draw_swapped,encoded_at,pts_us");
        long t0 = -1;
        for (long[] o : outs) {
            long[] r = match(byTs, o[0] * 1000 + enc[0]);
            if (r == null) continue;
            long[] g = exact ? match(drawByTs, r[R_TS]) : null;
            if (exact && g == null) continue;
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
            depthSum += r[R_DEPTH];
            isoSum += r[R_ISO];
            boostSum += r[R_BOOST];
            if (r[R_AE] == CameraMetadata.CONTROL_AE_STATE_CONVERGED) aeConverged++;
            // Exposure x gain: how bright the camera made the picture, from its own numbers (no pixels).
            lightSum += r[R_EXP] / 1e6 * r[R_ISO] / 100.0 * (r[R_BOOST] > 0 ? r[R_BOOST] / 100.0 : 1);
            skewSum += Math.max(0, r[R_SKEW]);
            stab = stab == -2 ? r[R_STAB] : stab == r[R_STAB] ? stab : -3;
            nrMode = nrMode == -2 ? r[R_NR] : nrMode == r[R_NR] ? nrMode : -3;
            if (out != null) {
                if (t0 < 0) t0 = start;
                out.printf(Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d%n", start - t0, r[R_EXP], r[R_SKEW], r[R_AT] - t0,
                        g != null ? g[1] - t0 : -1, g != null ? g[2] - t0 : -1, o[1] - t0, o[0]);
            }
        }
        if (out != null) out.close();
        int n = rows.size();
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
}
