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
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Looper;
import android.view.Surface;

import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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
                default:
                    System.out.println("list | record | zoomtest | switchtest");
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
}
