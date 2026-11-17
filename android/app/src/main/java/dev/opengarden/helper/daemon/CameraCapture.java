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
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A camera of this phone, captured as the shell into a Surface the caller gives (an encoder's
 * input surface): the helper's side of a live session of kind camera.
 *
 * <pre>
 *   CameraCapture capture = new CameraCapture(ShellContext.get(), listener);
 *   Plan plan = capture.plan("0", 1920, 1080, 30, false);  // exact true: upright, unmirrored, that size
 *   // the encoder made plan.width x plan.height at plan.fps, then:
 *   capture.start(plan, encoderInputSurface);               // live.format from plan.toJson()
 *   capture.zoom(2f); capture.focus(0.5f, 0.4f); capture.torch(false);
 *   capture.switchTo(capture.plan("1", 1920, 1080, 30, false), null);  // null: the same Surface
 *   capture.stop();
 * </pre>
 *
 * The camera is opened and driven on a thread of its own. {@link #plan} and the controls return at
 * once; {@link #start} and {@link #switchTo} wait for the camera to open and its session to be
 * set up (a few hundred milliseconds, at most a few seconds); {@link #stop} waits at most two.
 *
 * Follows scrcpy's camera capture (server/src/main/java/com/genymobile/scrcpy/video/
 * CameraCapture.java, Apache-2.0, Genymobile): a CameraManager made with a Context that says it is
 * the shell, the camera opened on its own HandlerThread, one TEMPLATE_RECORD repeating request
 * into the encoder's surface, and the camera's errors turned into exceptions.
 */
public final class CameraCapture {

    /** Why the camera couldn't start or stopped, in words for the person. */
    public static final class Failure extends Exception {
        public enum Why { NO_SUCH_CAMERA, IN_USE, DISABLED, FAILED }

        public final Why why;

        Failure(Why why, String words) {
            this(why, words, null);
        }

        Failure(Why why, String words, Throwable cause) {
            super(words, cause);
            this.why = why;
        }

        static final String IN_USE = "The camera is in use by another app on the phone.";
        static final String DISABLED = "The phone's camera is turned off: camera access is off, or a policy blocks the camera.";

        static Failure from(CameraAccessException e, String id) {
            switch (e.getReason()) {
                case CameraAccessException.CAMERA_DISABLED: return new Failure(Why.DISABLED, DISABLED, e);
                case CameraAccessException.CAMERA_IN_USE: return new Failure(Why.IN_USE, IN_USE, e);
                case CameraAccessException.MAX_CAMERAS_IN_USE:
                    return new Failure(Why.IN_USE, "Another app on the phone is using its cameras.", e);
                case CameraAccessException.CAMERA_DISCONNECTED:
                    return new Failure(Why.FAILED, "The camera isn't available right now.", e);
                default: return new Failure(Why.FAILED, "The camera stopped working.", e);
            }
        }

        static Failure fromError(int error) {
            switch (error) {
                case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE: return new Failure(Why.IN_USE, IN_USE);
                case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                    return new Failure(Why.IN_USE, "Another app on the phone is using its cameras.");
                case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED: return new Failure(Why.DISABLED, DISABLED);
                case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                    return new Failure(Why.FAILED, "The phone's camera service stopped.");
                default: return new Failure(Why.FAILED, "The camera stopped working.");
            }
        }
    }

    /** Hears a running capture. Called on the camera's thread; don't block. */
    public interface Listener {
        /** It stopped by itself (another app took the camera, or it failed); the capture is closed. */
        void ended(String why);

        /** A focus at a point ({@link #focus}) settled: sharp, or as sharp as it got. */
        default void focused(boolean sharp) {}

        /**
         * A plan that isn't exact: the phone settled on another way round ({@link #turn}), so the
         * watcher's rotation is now {@link Plan#rotationFor} it. The pictures stay as they are.
         */
        default void turned(int held) {}
    }

    /**
     * What a capture of one camera produces: the size the Surface must be (the encoder's), the rate,
     * and how the watcher turns it. Made by {@link #plan}; {@link #toJson} is live.format's
     * {width, height, fps, rotation, mirrored}.
     */
    public static final class Plan {
        /** The camera, as listed ({@link CameraInfo#id}). */
        public final String camera;
        /** The pictures' size: make the encoder, and so its Surface, exactly this. */
        public final int width, height;
        /** The rate asked of the camera (the top of its range; it may go as low as half in the dark). */
        public final int fps;
        /**
         * Degrees clockwise the watcher turns the picture to show it upright, with the phone in its
         * natural (portrait) orientation; 0 when exact, whose picture is upright however the phone
         * is held (CameraFrames follows it). Not exact, the phone held another way round needs
         * {@link #rotationFor}, sent anew as the phone turns (CameraSession).
         */
        public final int rotation;
        /** After turning, the watcher shows it mirrored left to right (a front camera, as a mirror); false when exact. */
        public final boolean mirrored;
        /** Through CameraFrames: upright, unmirrored, exactly width x height, cropped to fill. */
        public final boolean exact;

        final CameraInfo info;
        final String device;
        final int streamWidth, streamHeight;
        final Range<Integer> range;
        final int sensorRotation;
        final boolean front;
        /** Exact: how the phone was held when the stream was chosen for it (PhoneTurn); 0 when not exact. */
        final int turn;
        /** The rate asked for, before the stream's own limit. */
        final int askedFps;
        final int activeWidth, activeHeight;
        final int afRegions, aeRegions;
        final boolean afAuto;
        /**
         * [60, 60], where the camera streams the plan's size at it and the plan's own rate is
         * lower; else null. The camera may run at it in good light (CameraPace) while the
         * pictures still go out at [fps].
         */
        final Range<Integer> fastRange;
        /** The sensor's top analog gain (ISO), or 0 where it doesn't say. */
        final int maxAnalog;

        Plan(CameraInfo info, int width, int height, int streamWidth, int streamHeight, Range<Integer> range,
             Range<Integer> fastRange, boolean exact, int turn, int askedFps, CameraCharacteristics cc) {
            this.camera = info.id;
            this.info = info;
            this.device = info.device;
            this.width = width;
            this.height = height;
            this.streamWidth = streamWidth;
            this.streamHeight = streamHeight;
            this.range = range;
            this.fps = range.getUpper();
            this.exact = exact;
            this.front = info.facing.equals("front");
            this.sensorRotation = info.orientation;
            this.rotation = exact ? 0 : info.orientation;
            this.mirrored = !exact && front;
            this.turn = exact ? turn : 0;
            this.askedFps = askedFps;
            Rect active = cc.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            this.activeWidth = active != null ? active.width() : streamWidth;
            this.activeHeight = active != null ? active.height() : streamHeight;
            Integer af = cc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            Integer ae = cc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            this.afRegions = af != null ? af : 0;
            this.aeRegions = ae != null ? ae : 0;
            boolean auto = false;
            int[] modes = cc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (modes != null) for (int m : modes) if (m == CameraMetadata.CONTROL_AF_MODE_AUTO) auto = true;
            this.afAuto = auto;
            this.fastRange = fastRange;
            Integer analog = cc.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY);
            this.maxAnalog = analog != null ? analog : 0;
        }

        /**
         * The camera goes to 60 fps by itself in good light: an exact plan's, whose GL pass
         * (CameraFrames) keeps every other picture so that 30 a second, evenly spaced, reach the
         * encoder. A plan streaming straight into the encoder stays at its own rate: nothing of
         * ours sees its pictures to drop them evenly (the encoder's own limit to 30 goes by an
         * average, letting an extra one through or leaving a gap every second or two), and the
         * fps range is a session parameter on the Pixel 6a, so a change has the camera set its
         * stream up again: the GL pass's SurfaceTexture takes that in a quarter of a second, but
         * the encoder fed straight by the camera stopped for good (CameraTest latency, adapt=).
         */
        boolean adapts() {
            return fastRange != null && exact && maxAnalog > 0;
        }

        /**
         * Degrees clockwise the watcher turns the picture to show it upright, with the phone held
         * at [held] (PhoneTurn): the camera's own sum, as for JPEG_ORIENTATION (a back camera's
         * sensor plus the turn, a front camera's minus it), the mirroring after it. 0 when exact.
         */
        public int rotationFor(int held) {
            return exact ? 0 : Upright.total(sensorRotation, front, held);
        }

        /** live.format's picture fields with the phone in its natural orientation (the plumbing adds slot and codec). */
        public JSONObject toJson() throws JSONException {
            return new JSONObject().put("width", width).put("height", height).put("fps", fps)
                    .put("rotation", rotation).put("mirrored", mirrored);
        }

        /**
         * A point of the picture as the watcher shows it (turned upright, mirrored as said, top
         * left 0,0), as a point of the camera's own stream (the sensor's way round); exact, with
         * the phone held at [held] (CameraFrames' turn).
         */
        float[] streamPoint(float u, float v, int held) {
            if (exact) {
                int total = Upright.total(sensorRotation, front, held);
                double[] k = Upright.keep(streamWidth, streamHeight, total, width, height);
                return Upright.streamPoint(u, v, k[0], k[1], total);
            }
            if (mirrored) u = 1 - u;
            return Upright.streamPoint(u, v, 1, 1, rotationFor(held));
        }

        @Override public String toString() {
            return camera + " " + width + "x" + height + "@" + fps + " (camera " + streamWidth + "x" + streamHeight
                    + " " + range + (fastRange != null ? (adapts() ? ", " : ", can ") + fastRange + " in good light" : "")
                    + ", rotation " + rotation + (mirrored ? ", mirrored" : "") + (exact ? ", exact, for the phone held at " + turn : "") + ")";
        }
    }

    private final Context context;
    private final Listener listener;
    private final HandlerThread thread = new HandlerThread("camera");
    private final Handler handler;
    private final Executor executor;
    private final Object starting = new Object();
    private volatile boolean stopped;
    private final java.util.concurrent.atomic.AtomicBoolean stopping = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile CompletableFuture<?> pending;

    // The camera thread's own.
    private CameraDevice device;
    private CameraCaptureSession session;
    private CaptureRequest.Builder builder;
    private Surface output;
    private Surface target;
    private CameraFrames frames;
    /** Decides the rate from the results (exact plans) or holds the debug harness's; null when the plan has no fast range. */
    private CameraPace pace;
    /** Written on the camera's thread; read anywhere. */
    private volatile Plan plan;
    private volatile float zoom = 1f;
    private volatile boolean torchOn;
    /** The last result's exposure time, in ns. */
    private volatile long exposureNs;

    /**
     * Where the pictures' timestamps count from: CLOCK_MONOTONIC (System.nanoTime), as a screen's
     * and the encoder's delay count are. Left to the default, a camera whose clock is
     * CLOCK_BOOTTIME (SENSOR_INFO_TIMESTAMP_SOURCE REALTIME, the Pixels') may stamp a
     * SurfaceTexture's pictures (exact) on it, which counts the time the phone spent asleep,
     * while an encoder's own Surface gets them on CLOCK_MONOTONIC: the two then differ by hours,
     * and on the same encoder a switch between them would jump the timestamps back. The debug
     * harness may set another base to compare.
     */
    volatile int timestampBase = OutputConfiguration.TIMESTAMP_BASE_MONOTONIC;
    private int focusToken;
    private boolean focusing;

    // For the debug harness: what the camera says back.
    volatile int completed, failed;
    volatile float resultZoom = Float.NaN;
    volatile int afState = -1, afMode = -1;
    /** For the debug harness: hears each result first, as it arrives. */
    volatile CameraCaptureSession.CaptureCallback probe;
    /** For the debug harness: the request's template, and a change to each request made from it. */
    volatile int template = CameraDevice.TEMPLATE_RECORD;
    volatile java.util.function.Consumer<CaptureRequest.Builder> tuning;
    /**
     * For the debug harness: TRUE holds the plan's fast range (any plan that has one, exact or
     * not), FALSE its own, null lets the light decide (CameraPace, exact plans).
     */
    volatile Boolean forcePace;
    /** For the debug harness: switches between the rates so far, and capture sessions made. */
    volatile int paceSwitches, sessionsMade;
    /** For the debug harness: streams set up anew for a turn of the phone, and the last one's time without pictures (ms). */
    volatile int restreams;
    volatile long lastRestreamMs = -1;

    /** The phone's accelerometer, read while an exact plan wants it (see {@link #turn}); null until then, or where it can't be. */
    private volatile TurnSensor turns;
    private final Object turnsLock = new Object();
    /** For the debug harness: the phone taken as held at this (0, 90, 180, 270), or -1 for its accelerometer's. */
    private volatile int forcedTurn = -1;
    /** Each turn of the phone's own: a restream waits for the turn to hold (camera thread). */
    private int turnToken;

    /**
     * @param context  {@link ShellContext#get()}
     * @param listener hears the camera stop by itself; may be null
     */
    public CameraCapture(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        thread.start();
        handler = new Handler(thread.getLooper());
        executor = r -> {
            if (!handler.post(r)) throw new java.util.concurrent.RejectedExecutionException("camera thread ended");
        };
    }

    /** This phone's cameras, as data (no camera is opened). {@link CameraInfo#toJson(java.util.List)} for live.offer. */
    public static java.util.List<CameraInfo> cameras(Context context) throws Failure {
        return CameraInfo.list(context);
    }

    /**
     * What capturing [id] at about [width] x [height] (either way round) and [fps] will produce.
     * Not exact: the camera's own size nearest it, 16:9 and 4:3 alike as asked, at most 1920 on
     * the long side unless asked for more, in the sensor's orientation; make the encoder that size.
     * Exact: [width] x [height] itself (rounded down to even), upright and unmirrored, from a
     * stream chosen for the way the phone is held now (its accelerometer: see {@link #turn}).
     */
    public Plan plan(String id, int width, int height, int fps, boolean exact) throws Failure {
        return plan(id, width, height, fps, exact, heldNow());
    }

    /** As {@link #plan(String, int, int, int, boolean)}, for the phone held at [turn] (exact). */
    Plan plan(String id, int width, int height, int fps, boolean exact, int turn) throws Failure {
        CameraInfo info = CameraInfo.find(context, id);
        CameraCharacteristics cc = characteristics(info.device);
        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) throw new Failure(Failure.Why.FAILED, "The " + info.name.toLowerCase() + " can't stream video.");
        if (fps <= 0) fps = 30;
        if (width <= 0 || height <= 0) {
            width = 1920;
            height = 1080;
        }
        Range<Integer>[] ranges = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (!exact) {
            Size stream = directSize(map.getOutputSizes(MediaCodec.class), width, height);
            if (stream == null) throw new Failure(Failure.Why.FAILED, "The " + info.name.toLowerCase() + " can't stream video.");
            int sizeMax = maxFps(map, MediaCodec.class, stream);
            Range<Integer> range = fpsRange(ranges, fps, sizeMax);
            return new Plan(info, stream.getWidth(), stream.getHeight(), stream.getWidth(), stream.getHeight(), range,
                    fastRange(ranges, range, sizeMax, (long) stream.getWidth() * stream.getHeight()),
                    false, 0, fps, cc);
        }
        width &= ~1;
        height &= ~1;
        if (width < 2 || height < 2) throw new IllegalArgumentException("size " + width + "x" + height);
        Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
        int total = Upright.total(info.orientation, info.facing.equals("front"), turn);
        Size stream = exactSize(map, sizes, width, height, fps, total % 180 != 0);
        if (stream == null) throw new Failure(Failure.Why.FAILED, "The " + info.name.toLowerCase() + " can't stream video.");
        int sizeMax = maxFps(map, SurfaceTexture.class, stream);
        Range<Integer> range = fpsRange(ranges, fps, sizeMax);
        return new Plan(info, width, height, stream.getWidth(), stream.getHeight(), range,
                fastRange(ranges, range, sizeMax, (long) stream.getWidth() * stream.getHeight()), true, turn, fps, cc);
    }

    /** {@link #plan}, then {@link #start(Plan, Surface)}: for a Surface already of the plan's size. */
    public Plan start(String id, Surface output, int width, int height, int fps, boolean exact) throws Failure {
        Plan p = plan(id, width, height, fps, exact);
        return start(p, output);
    }

    /**
     * Starts capturing as [plan] says into [output], whose size must be the plan's. Returns once
     * the camera is streaming into it (the first pictures follow within a frame or two).
     */
    public Plan start(Plan plan, Surface output) throws Failure {
        if (output == null) throw new IllegalArgumentException("no Surface");
        return begin(plan, output, false);
    }

    /**
     * Captures as [plan] says from now on, into [output], or into the Surface it has when null
     * (whose size must then be the new plan's: the same size, or exact on the same Surface). The
     * zoom goes back to the new camera's own; the torch stays only on the same camera.
     */
    public Plan switchTo(Plan plan, Surface output) throws Failure {
        Surface same = onThread(() -> this.output);
        if (output == null && same == null) throw new IllegalStateException("not started");
        return begin(plan, output != null ? output : same, false);
    }

    /** Zooms to [ratio], within the camera's range; returns the ratio asked of it. */
    public float zoom(float ratio) {
        Plan p = plan;
        if (p == null) return 1f;
        handler.post(() -> {
            // The plan now, should a switch have come in between.
            Plan q = plan;
            if (builder == null || q == null || q.info.zoomMax <= q.info.zoomMin) return;
            zoom = clampZoom(q, ratio);
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
            resubmit();
        });
        return clampZoom(p, ratio);
    }

    private static float clampZoom(Plan p, float ratio) {
        if (Float.isNaN(ratio)) return p.info.startZoom;
        return Math.max(p.info.zoomMin, Math.min(p.info.zoomMax, ratio));
    }

    /** The torch, where the camera has one. */
    public void torch(boolean on) {
        handler.post(() -> {
            if (builder == null || plan == null || !plan.info.torch) return;
            torchOn = on;
            builder.set(CaptureRequest.FLASH_MODE, on ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
            resubmit();
        });
    }

    /**
     * Focuses and sets the exposure at a point of the picture as the watcher shows it ([x], [y]
     * fractions 0 to 1, top left 0,0, after the plan's rotation and mirroring), then goes back to
     * focusing continuously, there. A camera without autofocus sets only its exposure there.
     */
    public void focus(float x, float y) {
        handler.post(() -> {
            if (builder == null || plan == null) return;
            Plan p = plan;
            float[] s = p.streamPoint(clamp01(x), clamp01(y), frames != null ? frames.turn() : turn());
            MeteringRectangle[] region = {region(p, s[0], s[1])};
            if (p.aeRegions > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, region);
            if (p.afRegions <= 0 || !p.afAuto) {
                resubmit();
                return;
            }
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, region);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            if (!resubmit()) return;
            try {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
                session.capture(builder.build(), results, handler);
            } catch (CameraAccessException | IllegalStateException e) {
                return;
            } finally {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            }
            int token = ++focusToken;
            focusing = true;
            // Back to continuous a second after it settles, or after four seconds at the most.
            handler.postDelayed(() -> continuous(token), 4000);
        });
    }

    /** The zoom ratio asked of the camera now, for camera.state (it goes back to the camera's own on a switch). */
    public float zoomRatio() {
        return zoom;
    }

    /** Whether the torch is asked on now, for camera.state. */
    public boolean torchOn() {
        return torchOn;
    }

    /**
     * The latest picture's exposure, in µs: a picture's timestamp is when its exposure began, so
     * its light is all in this much later (VideoEncoder.stampedAhead). 0 before the first.
     */
    long exposureUs() {
        return exposureNs / 1000;
    }

    /** The plan it is capturing to, or null before it starts. */
    public Plan current() {
        return plan;
    }

    /**
     * How the phone is held now, degrees clockwise from its natural portrait (PhoneTurn: 0, 90,
     * 180, 270), as its accelerometer says (0 where it can't); the debug harness may set it.
     * An exact picture follows it: CameraFrames turns the picture at once, and once a new way
     * round has held a second, the camera's stream changes to the one best for it, where that
     * differs (see {@link #restream}). Any other picture is turned by its watcher: the listener
     * hears each new way round ({@link Listener#turned}) and the session sends the rotation anew.
     */
    public int turn() {
        int f = forcedTurn;
        if (f >= 0) return f;
        TurnSensor t = turns;
        return t != null ? t.turn() : 0;
    }

    /** For the debug harness: the phone's accelerometer, or null. */
    TurnSensor turns() {
        return turns;
    }

    /** For the debug harness: take the phone as held at [degrees] (-1: as its accelerometer says), at once. */
    void forceTurn(int degrees) {
        forcedTurn = degrees < 0 ? -1 : ((degrees % 360) + 360) % 360;
        handler.post(this::turned);
    }

    /** The way round now, the accelerometer started (and a first reading awaited, briefly) if it wasn't. */
    private int heldNow() {
        TurnSensor started = null;
        synchronized (turnsLock) {
            if (turns == null && !stopped) {
                started = TurnSensor.start(context, handler, this::turned);
                turns = started;
            }
        }
        // Outside the lock, so stop() needn't wait for it.
        if (started != null) started.awaitFirst(400);
        return turn();
    }

    /** On the camera's thread: the phone was turned (or a turn forced). */
    private void turned() {
        Plan q = plan;
        if (q != null && !q.exact) {
            // Straight into the encoder: nothing to turn here, the watcher turns it (CameraSession).
            int held = turn();
            Log.i("camera " + q.camera + ": the phone held at " + held + " degrees, the watcher turns the picture "
                    + q.rotationFor(held));
            if (listener != null) listener.turned(held);
            return;
        }
        CameraFrames f = frames;
        if (q == null || !q.exact || f == null) return;
        int held = turn();
        if (f.turn() == held) return;
        f.turn(held);
        Log.i("camera " + q.camera + ": the phone held at " + held + " degrees, the picture turned to stay upright");
        int token = ++turnToken;
        handler.postDelayed(() -> restream(token, held), 1000);
    }

    /**
     * On the camera's thread, a second after a turn: if the phone is still held that way and
     * another stream suits it better (see {@link #exactSize}), the camera streams that from now
     * on, into the same CameraFrames and encoder, its output's size unchanged. The camera stays
     * open; its session is set up anew, and the encoder repeats the last picture meanwhile.
     */
    private void restream(int token, int held) {
        if (token != turnToken || stopped || turn() != held) return;
        Plan q = plan;
        Surface out = output;
        if (q == null || !q.exact || out == null) return;
        Plan next;
        try {
            next = plan(q.camera, q.width, q.height, q.askedFps, true, held);
        } catch (Failure e) {
            return;
        }
        if (next.streamWidth == q.streamWidth && next.streamHeight == q.streamHeight) return;
        if (next.fps != q.fps) {
            Log.i("camera " + q.camera + ": keeps its " + q.streamWidth + "x" + q.streamHeight + " stream, the better one streams at another rate");
            return;
        }
        Thread t = new Thread(() -> {
            long t0 = System.nanoTime();
            try {
                synchronized (starting) {
                    // Unless another start, switch or turn came first: it has its own stream.
                    if (plan != q || stopped || turn() != held) return;
                    begin(next, out, true);
                }
                restreams++;
                lastRestreamMs = (System.nanoTime() - t0) / 1_000_000;
                Log.i("camera " + q.camera + ": streams " + next.streamWidth + "x" + next.streamHeight + " for the phone held at "
                        + held + " (" + lastRestreamMs + " ms)");
            } catch (Failure e) {
                if (!stopped && listener != null) listener.ended(e.getMessage());
            }
        }, "camera-turn");
        t.start();
    }

    /** Stops and closes everything. Quick, and safe to call twice. */
    public void stop() {
        if (!stopping.compareAndSet(false, true)) return;
        stopped = true;
        synchronized (turnsLock) {
            TurnSensor t = turns;
            if (t != null) t.stop();
        }
        CompletableFuture<?> p = pending;
        if (p != null) p.completeExceptionally(new Failure(Failure.Why.FAILED, "The camera was stopped."));
        CountDownLatch done = new CountDownLatch(1);
        if (handler.post(() -> {
            try {
                closeAll();
            } finally {
                done.countDown();
            }
        })) {
            try {
                done.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        thread.quitSafely();
    }

    // ---- Starting.

    /** [keepZoom]: the same camera keeps its zoom (a restream for a turn of the phone). */
    private Plan begin(Plan next, Surface out, boolean keepZoom) throws Failure {
        synchronized (starting) {
            if (stopped) throw new Failure(Failure.Why.FAILED, "The camera was stopped.");
            try {
                // The same camera into the same Surface at the same size (a lens of it reached by
                // zoom, another rate): the session stays, only the request changes.
                Boolean same = onThread(() -> {
                    if (session == null || device == null || plan == null || out != output) return false;
                    if (!device.getId().equals(next.device) || plan.exact != next.exact) return false;
                    if (plan.streamWidth != next.streamWidth || plan.streamHeight != next.streamHeight) return false;
                    repeat(next, device, session, target, keepZoom);
                    return true;
                });
                if (same) return next;
                // The camera device: the one open if it is the same, else this one opened.
                CameraDevice open = onThread(() -> {
                    stopRepeating();
                    boolean modeChange = plan != null && plan.exact != next.exact && out == output;
                    // A Surface has one producer at a time: the camera, or CameraFrames' GL. Going
                    // from one to the other on the same Surface, the camera lets go of it first.
                    if (device != null && (!device.getId().equals(next.device) || modeChange)) closeDevice();
                    if (frames != null && (!next.exact || frames.output != out)) {
                        frames.release();
                        frames = null;
                    }
                    return device;
                });
                if (open == null) open = openDevice(next.device);
                CameraDevice d = open;
                // Where its pictures go: the Surface, or CameraFrames' texture in front of it.
                Surface into = onThread(() -> {
                    device = d;
                    output = out;
                    if (!next.exact) return out;
                    if (frames == null) frames = new CameraFrames(out);
                    frames.turn(turn());
                    return frames.input(next.streamWidth, next.streamHeight, next.fps);
                });
                CameraCaptureSession s = createSession(d, into, next);
                onThread(() -> {
                    repeat(next, d, s, into, keepZoom);
                    return null;
                });
                return next;
            } catch (Failure f) {
                // Left clean, for another try or stop().
                if (!stopped) {
                    try {
                        onThread(() -> {
                            closeAll();
                            plan = null;
                            return null;
                        });
                    } catch (Failure ignored) {
                    }
                }
                throw f;
            }
        }
    }

    /** On the camera's thread: [next]'s request, repeating, in place of what was. */
    private void repeat(Plan next, CameraDevice d, CameraCaptureSession s, Surface into, boolean keepZoom)
            throws CameraAccessException {
        boolean sameCamera = plan != null && plan.device.equals(next.device);
        session = s;
        target = into;
        plan = next;
        if (!keepZoom || !sameCamera) zoom = next.info.startZoom;
        if (!sameCamera || !next.info.torch) torchOn = false;
        focusing = false;
        focusToken++;
        builder = d.createCaptureRequest(template);
        builder.addTarget(into);
        // At the plan's own rate to begin with (or the fast one, asked by the debug harness).
        boolean fast = next.fastRange != null && Boolean.TRUE.equals(forcePace);
        pace = next.fastRange != null ? new CameraPace(next.maxAnalog) : null;
        if (pace != null) pace.set(fast, 0);
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fast ? next.fastRange : next.range);
        if (next.info.zoomMax > next.info.zoomMin) builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        if (next.info.torch) {
            builder.set(CaptureRequest.FLASH_MODE, torchOn ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        }
        java.util.function.Consumer<CaptureRequest.Builder> t = tuning;
        if (t != null) t.accept(builder);
        s.setRepeatingRequest(builder.build(), results, handler);
    }

    private CameraDevice openDevice(String id) throws Failure {
        CompletableFuture<CameraDevice> opened = new CompletableFuture<>();
        pending = opened;
        CameraManager cm = CameraInfo.manager(context);
        CameraDevice.StateCallback callback = new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice d) {
                if (stopped || !opened.complete(d)) d.close();
            }

            @Override public void onDisconnected(CameraDevice d) {
                // Before it opened: someone with a better claim has it. After: they took it.
                if (opened.completeExceptionally(new Failure(Failure.Why.IN_USE, Failure.IN_USE))) d.close();
                else lost(d, "Another app on the phone took the camera.");
            }

            @Override public void onError(CameraDevice d, int error) {
                Failure f = Failure.fromError(error);
                if (!opened.completeExceptionally(f)) lost(d, f.getMessage());
                else d.close();
            }
        };
        if (!handler.post(() -> {
            try {
                cm.openCamera(id, callback, handler);
            } catch (CameraAccessException e) {
                opened.completeExceptionally(Failure.from(e, id));
            } catch (IllegalArgumentException e) {
                opened.completeExceptionally(new Failure(Failure.Why.NO_SUCH_CAMERA, "This phone has no camera \"" + id + "\".", e));
            } catch (SecurityException e) {
                opened.completeExceptionally(new Failure(Failure.Why.DISABLED, "The phone didn't let the helper use its camera.", e));
            }
        })) {
            throw new Failure(Failure.Why.FAILED, "The camera was stopped.");
        }
        return await(opened, 5000, "The camera didn't open.");
    }

    private CameraCaptureSession createSession(CameraDevice d, Surface into, Plan next) throws Failure {
        CompletableFuture<CameraCaptureSession> configured = new CompletableFuture<>();
        pending = configured;
        onThread(() -> {
            OutputConfiguration oc = new OutputConfiguration(into);
            oc.setTimestampBase(timestampBase);
            SessionConfiguration sc = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(oc), executor, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    sessionsMade++;
                    if (stopped || !configured.complete(s)) s.close();
                }

                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    configured.completeExceptionally(new Failure(Failure.Why.FAILED, "The " + next.info.name.toLowerCase()
                            + " couldn't stream at " + next.streamWidth + "x" + next.streamHeight + "."));
                }
            });
            d.createCaptureSession(sc);
            return null;
        });
        return await(configured, 5000, "The camera didn't start streaming.");
    }

    // ---- On the camera's thread.

    private final CameraCaptureSession.CaptureCallback results = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
            CameraCaptureSession.CaptureCallback p = probe;
            if (p != null) p.onCaptureCompleted(s, request, result);
            completed++;
            Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (exposure != null) exposureNs = exposure;
            if (s == session) pace(result);
            Float z = result.get(CaptureResult.CONTROL_ZOOM_RATIO);
            if (z != null) resultZoom = z;
            Integer mode = result.get(CaptureResult.CONTROL_AF_MODE);
            if (mode != null) afMode = mode;
            Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
            if (af == null) return;
            afState = af;
            if (focusing && s == session && (af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED
                    || af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)) {
                focusing = false;
                int token = focusToken;
                if (listener != null) listener.focused(af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED);
                handler.postDelayed(() -> continuous(token), 1000);
            }
        }

        @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request, CaptureFailure failure) {
            failed++;
        }
    };

    /** On each result: whether the camera should go to its fast rate or back (see CameraPace). */
    private void pace(TotalCaptureResult r) {
        CameraPace p = pace;
        Plan q = plan;
        if (p == null || q == null || q.fastRange == null || builder == null) return;
        Long ts = r.get(CaptureResult.SENSOR_TIMESTAMP);
        Long exposure = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = r.get(CaptureResult.SENSOR_SENSITIVITY);
        if (ts == null || exposure == null || iso == null) return;
        Boolean force = forcePace;
        if (force != null) {
            if (force != p.fast()) {
                p.set(force, ts);
                setPace(q, force, "asked", exposure, iso);
            }
            return;
        }
        if (!q.adapts()) {
            // Released by the debug harness on a plan that doesn't adapt: back to its own rate.
            if (p.fast()) {
                p.set(false, ts);
                setPace(q, false, "released", exposure, iso);
            }
            return;
        }
        Integer boost = r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
        Range<Integer> used = r.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE);
        Long frame = r.get(CaptureResult.SENSOR_FRAME_DURATION);
        boolean takenFast = used != null ? used.getUpper() >= 60 : frame != null && frame < 25_000_000L;
        CameraPace.Move m = p.result(ts, exposure, iso, boost != null ? boost : 100, takenFast);
        if (m != CameraPace.Move.STAY) setPace(q, m == CameraPace.Move.UP, "the light", exposure, iso);
    }

    private void setPace(Plan q, boolean fast, String why, long exposure, int iso) {
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fast ? q.fastRange : q.range);
        if (!resubmit()) {
            // The session is going: the camera stays as it was, and so does the count.
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fast ? q.range : q.fastRange);
            if (pace != null) pace.set(!fast, 0);
            return;
        }
        paceSwitches++;
        Log.i(String.format(java.util.Locale.US, "camera %s: sensor at %s fps (%s; exposure %.1f ms, ISO %d), pictures out at %d",
                q.camera, fast ? q.fastRange : q.range, why, exposure / 1e6, iso, q.fps));
    }

    /** After a focus at a point: back to continuous focus, at that point, unless another tap came. */
    private void continuous(int token) {
        if (token != focusToken || builder == null || session == null) return;
        focusing = false;
        try {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(builder.build(), results, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            return;
        } finally {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        }
        builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        resubmit();
    }

    private boolean resubmit() {
        if (session == null || builder == null) return false;
        try {
            session.setRepeatingRequest(builder.build(), results, handler);
            return true;
        } catch (CameraAccessException | IllegalStateException e) {
            return false;
        }
    }

    private void stopRepeating() {
        if (session == null) return;
        try {
            session.stopRepeating();
            session.abortCaptures();
        } catch (CameraAccessException | IllegalStateException ignored) {
        }
    }

    private void closeDevice() {
        stopRepeating();
        session = null;
        builder = null;
        if (device != null) device.close();
        device = null;
    }

    private void closeAll() {
        focusToken++;
        closeDevice();
        if (frames != null) frames.release();
        frames = null;
        target = null;
    }

    private void lost(CameraDevice d, String why) {
        if (d != device) {
            d.close();
            return;
        }
        closeAll();
        plan = null;
        if (!stopped && listener != null) listener.ended(why);
    }

    private static MeteringRectangle region(Plan p, float x, float y) {
        // The stream is the middle of the active array at the stream's shape; with a zoom ratio
        // set, regions are in the zoomed field of view, which the active array's size stands for.
        float aw = p.activeWidth, ah = p.activeHeight;
        float streamAspect = (float) p.streamWidth / p.streamHeight;
        float rw = aw, rh = ah;
        if (streamAspect > aw / ah) rh = aw / streamAspect;
        else rw = ah * streamAspect;
        float cx = (aw - rw) / 2 + x * rw, cy = (ah - rh) / 2 + y * rh;
        int half = Math.max(8, (int) (Math.min(rw, rh) * 0.075f));
        int left = (int) Math.max(0, Math.min(aw - 2 * half, cx - half));
        int top = (int) Math.max(0, Math.min(ah - 2 * half, cy - half));
        return new MeteringRectangle(left, top, 2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX - 1);
    }

    private static float clamp01(float v) {
        return Float.isNaN(v) ? 0.5f : Math.max(0f, Math.min(1f, v));
    }

    // ---- Choosing.

    private CameraCharacteristics characteristics(String device) throws Failure {
        try {
            return CameraInfo.manager(context).getCameraCharacteristics(device);
        } catch (CameraAccessException e) {
            throw Failure.from(e, device);
        } catch (IllegalArgumentException e) {
            throw new Failure(Failure.Why.NO_SUCH_CAMERA, "This phone has no camera \"" + device + "\".", e);
        }
    }

    /** The camera's own size nearest the one asked: the same shape, the largest within it, else the smallest past it. */
    static Size directSize(Size[] sizes, int width, int height) {
        if (sizes == null) return null;
        int wantLong = Math.max(width, height), wantShort = Math.min(width, height);
        double wantAspect = Math.log((double) wantLong / wantShort);
        int limit = Math.max(1920, wantLong);
        Size best = null;
        double[] bestKey = null;
        for (Size s : sizes) {
            int l = Math.max(s.getWidth(), s.getHeight()), sh = Math.min(s.getWidth(), s.getHeight());
            if (l > limit || (s.getWidth() & 1) != 0 || (s.getHeight() & 1) != 0) continue;
            double aspectErr = Math.abs(Math.log((double) l / sh) - wantAspect);
            boolean fits = l <= wantLong && sh <= wantShort;
            double area = (double) l * sh;
            double[] key = {aspectErr < 0.03 ? 0 : 1, fits ? 0 : 1, fits ? -area : area, aspectErr};
            if (best == null || lexLess(key, bestKey)) {
                best = s;
                bestKey = key;
            }
        }
        return best;
    }

    /**
     * For an exact picture: Upright.choose over the camera's SurfaceTexture sizes, [turned] when
     * the stream's sides swap to stand upright the way the phone is held.
     */
    static Size exactSize(StreamConfigurationMap map, Size[] sizes, int width, int height, int fps, boolean turned) {
        if (sizes == null) return null;
        int[][] table = new int[sizes.length][];
        for (int i = 0; i < sizes.length; i++) {
            int top = maxFps(map, SurfaceTexture.class, sizes[i]);
            table[i] = new int[] {sizes[i].getWidth(), sizes[i].getHeight(), Math.min(top, 1000)};
        }
        int i = Upright.choose(table, width, height, fps, turned);
        return i < 0 ? null : sizes[i];
    }

    /**
     * The auto exposure range for [fps]: one that tops out at it (else the nearest above, else
     * below), going down no lower than half of it, as low as that allows: a steady rate in good
     * light, and in the dark half the rate rather than a black picture.
     */
    static Range<Integer> fpsRange(Range<Integer>[] ranges, int fps, int sizeMax) {
        int want = Math.min(fps, sizeMax);
        if (ranges == null || ranges.length == 0) return new Range<>(want, want);
        Range<Integer> best = null;
        double[] bestKey = null;
        for (Range<Integer> r : ranges) {
            int top = r.getUpper(), bottom = r.getLower();
            double topKey = top == want ? 0 : top > want ? (top <= sizeMax ? top - want : 10_000 + top) : 1000 + want - top;
            double half = top / 2.0;
            double bottomKey = bottom >= half ? bottom - half : 100 + half - bottom;
            double[] key = {topKey, bottomKey};
            if (best == null || lexLess(key, bestKey)) {
                best = r;
                bestKey = key;
            }
        }
        return best;
    }

    /**
     * [60, 60] where the camera has it, the size streams at it, is no bigger than 1920x1088
     * ([pixels]) and [range] tops out lower; else null. The 6a declares 60 up to 4032x2268, but
     * at 2688x1512 its camera gave 48.6 pictures a second, unevenly; at 1920x1080, 59.5.
     */
    static Range<Integer> fastRange(Range<Integer>[] ranges, Range<Integer> range, int sizeMax, long pixels) {
        if (ranges == null || range.getUpper() >= 60 || sizeMax < 60 || pixels > 1920L * 1088) return null;
        for (Range<Integer> r : ranges) if (r.getLower() == 60 && r.getUpper() == 60) return r;
        return null;
    }

    static int maxFps(StreamConfigurationMap map, Class<?> klass, Size size) {
        try {
            long ns = map.getOutputMinFrameDuration(klass, size);
            return ns > 0 ? (int) Math.round(1e9 / ns) : Integer.MAX_VALUE;
        } catch (IllegalArgumentException e) {
            return Integer.MAX_VALUE;
        }
    }

    private static boolean lexLess(double[] a, double[] b) {
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) return a[i] < b[i];
        }
        return false;
    }

    // ---- Waiting.

    private <T> T onThread(Callable<T> work) throws Failure {
        FutureTask<T> task = new FutureTask<>(work);
        if (!handler.post(task)) throw new Failure(Failure.Why.FAILED, "The camera was stopped.");
        return await(task, 5000, "The camera's thread is stuck.");
    }

    private static <T> T await(Future<T> future, long ms, String timeoutWords) throws Failure {
        try {
            return future.get(ms, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof Failure) throw (Failure) c;
            if (c instanceof CameraAccessException) throw Failure.from((CameraAccessException) c, null);
            if (c instanceof IllegalStateException) throw new Failure(Failure.Why.FAILED, "The camera closed while starting.", c);
            throw new Failure(Failure.Why.FAILED, "The camera couldn't start: " + c, c);
        } catch (TimeoutException e) {
            future.cancel(false);
            throw new Failure(Failure.Why.FAILED, timeoutWords, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure(Failure.Why.FAILED, "The camera was stopped.", e);
        }
    }
}
