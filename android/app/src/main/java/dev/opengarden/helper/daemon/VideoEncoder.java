/*
 * Derived from scrcpy (https://github.com/Genymobile/scrcpy), file
 * server/src/main/java/com/genymobile/scrcpy/video/SurfaceEncoder.java at commit
 * a60891aea193d92e7e5c3942700eca63f9d19a5f.
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 * Licensed under the Apache License, Version 2.0 (legal/LICENSE-Apache-2.0.txt).
 * Apache License 2.0, modified for OpenGarden, 2026: an encoder of its own that any capture
 * (a screen, the Camera feature's camera) feeds through its Surface; key frames on request with
 * the codec setup sent again before them, the bitrate changed on the fly, pausing, and counts of
 * frames and delay.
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

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One hardware video encoder with a Surface for its input: whatever draws into the Surface (a
 * virtual display, a camera) comes out as H.265, H.264 or AV1 access units, Annex-B, through
 * [Output]. Shared by the screen and the Camera feature's camera:
 *
 *   VideoEncoder enc = new VideoEncoder(VideoEncoder.choose(want.codecs), want, output);
 *   Surface in = enc.start(width, height);   // draw into it
 *   ...
 *   enc.stop();                               // a new size: start again
 *   enc.release();
 *
 * Tuned for delay over everything, as scrcpy is: real-time priority, one frame out as soon as one
 * frame is in, the last frame repeated after 100 ms of stillness (so a still screen sharpens and
 * the first picture shows), a key frame every 10 s and whenever asked, and the frame rate capped
 * by the encoder itself. The frame rate is otherwise variable: a still screen sends almost nothing.
 */
final class VideoEncoder {
    /** On a packet: it starts a picture afresh. */
    static final int FLAG_KEY = 1;
    /** On a packet: the codec setup (SPS/PPS, and VPS for H.265), not a picture. */
    static final int FLAG_CONFIG = 2;

    private static final int I_FRAME_INTERVAL_S = 10;
    private static final long REPEAT_FRAME_US = 100_000;
    private static final String KEY_MAX_FPS_TO_ENCODER = "max-fps-to-encoder";
    /** Smaller sizes to try when the encoder won't take one, as scrcpy does (descending). */
    private static final int[] MAX_SIZE_FALLBACK = {2560, 1920, 1600, 1280, 1024, 800};
    private static final long STATS_LOG_MS = 60_000;

    /** Where the encoded picture goes. Called on the encoder's own thread, in order. */
    interface Output {
        /** One access unit, or the setup ([FLAG_CONFIG]); [data] is only good during the call. */
        void packet(int flags, long ptsUs, ByteBuffer data);

        /** The encoder stopped by itself; nothing more comes until it is started again. */
        void failed(String why);
    }

    /** The picture a watcher wants (core's VideoWant, as JSON). */
    static final class Want {
        final List<String> codecs;
        /** The longest side, in pixels; the picture keeps its shape. */
        final int maxSide;
        final int fps;
        /** At most this many bits a second, or 0 for our own choice. */
        final int bitrate;
        /** Exactly this size (the Camera feature's webcam), or 0. */
        final int exactWidth;
        final int exactHeight;

        Want(List<String> codecs, int maxSide, int fps, int bitrate, int exactWidth, int exactHeight) {
            this.codecs = codecs;
            this.maxSide = maxSide;
            this.fps = fps;
            this.bitrate = bitrate;
            this.exactWidth = exactWidth;
            this.exactHeight = exactHeight;
        }

        static Want from(JSONObject o) {
            List<String> codecs = new ArrayList<>();
            JSONArray a = o.optJSONArray("codecs");
            if (a != null) for (int i = 0; i < a.length(); i++) codecs.add(a.optString(i).toLowerCase());
            if (codecs.isEmpty()) codecs.addAll(Arrays.asList("h265", "h264"));
            JSONObject exact = o.optJSONObject("exact");
            return new Want(codecs,
                    clamp(o.optInt("maxSide", 1920), 160, 4096),
                    clamp(o.optInt("fps", 60), 1, 120),
                    o.isNull("bitrate") ? 0 : Math.max(0, o.optInt("bitrate", 0)),
                    exact == null ? 0 : exact.optInt("width", 0),
                    exact == null ? 0 : exact.optInt("height", 0));
        }

        /** This want with what a `switch` changes (maxSide, fps, exact). */
        Want with(JSONObject change) {
            JSONObject exact = change.optJSONObject("exact");
            return new Want(codecs,
                    change.has("maxSide") ? clamp(change.optInt("maxSide"), 160, 4096) : maxSide,
                    change.has("fps") ? clamp(change.optInt("fps"), 1, 120) : fps,
                    bitrate,
                    exact != null ? exact.optInt("width", 0) : exactWidth,
                    exact != null ? exact.optInt("height", 0) : exactHeight);
        }
    }

    static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static String mime(String codec) {
        switch (codec) {
            case "h264":
                return MediaFormat.MIMETYPE_VIDEO_AVC;
            case "h265":
                return MediaFormat.MIMETYPE_VIDEO_HEVC;
            case "av1":
                return MediaFormat.MIMETYPE_VIDEO_AV1;
            default:
                return null;
        }
    }

    private static Set<String> encodable;

    /**
     * The video codecs this phone can encode in hardware, best first. AV1 counts only in hardware:
     * a software AV1 encoder (the 6a's) can't keep up with a screen.
     */
    static synchronized Set<String> encodable() {
        if (encodable != null) return encodable;
        Set<String> found = new LinkedHashSet<>();
        try {
            for (String codec : new String[]{"h265", "h264", "av1"}) {
                String mime = mime(codec);
                for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                    if (!info.isEncoder() || !supports(info, mime)) continue;
                    if (codec.equals("av1") && !info.isHardwareAccelerated()) continue;
                    found.add(codec);
                    break;
                }
            }
        } catch (Throwable t) {
            Log.i("the encoders could not be listed: " + t.getClass().getSimpleName());
        }
        encodable = found;
        return found;
    }

    private static boolean supports(MediaCodecInfo info, String mime) {
        for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return true;
        return false;
    }

    /** The first of [wanted] this phone encodes, or null. */
    static String choose(List<String> wanted) {
        Set<String> can = encodable();
        for (String c : wanted) if (can.contains(c)) return c;
        return null;
    }

    private final String codec;
    private final Want want;
    private final Output out;
    private final MediaCodec mc;
    private final String name;
    private final int alignment;
    private final Object lock = new Object();

    private int width;
    private int height;
    private int bitrate;
    private Surface surface;
    private Thread drainer;
    private volatile boolean running;
    private volatile boolean resendConfig;
    private byte[] config;

    // Counts, for the log and the debug tool.
    private long frames;
    private volatile long keyFrames;
    private long bytes;
    private long delaySumUs;
    private long delayMaxUs;
    /** Frames whose delay could be counted (the average is over these, not over every frame). */
    private long delayed;
    private long countedSince;
    private long lastLogAt;
    /** For the delay count only: see [stampedAhead]. */
    private volatile java.util.function.LongSupplier ahead;

    VideoEncoder(String codec, Want want, Output out) throws IOException {
        this.codec = codec;
        this.want = want;
        this.out = out;
        String mime = mime(codec);
        if (mime == null) throw new IOException("no such codec: " + codec);
        mc = MediaCodec.createEncoderByType(mime);
        int align = 2;
        try {
            MediaCodecInfo.VideoCapabilities caps = mc.getCodecInfo().getCapabilitiesForType(mime).getVideoCapabilities();
            align = Math.max(2, Math.max(caps.getWidthAlignment(), caps.getHeightAlignment()));
        } catch (Throwable ignored) {
        }
        alignment = align;
        name = mc.getName();
        Log.i("video encoder " + name + " for " + codec + ", sizes in steps of " + alignment);
    }

    String codec() {
        return codec;
    }

    String name() {
        return name;
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    int fps() {
        return want.fps;
    }

    /**
     * [w] by [h] made to fit the wanted longest side (never larger than it is) and the encoder's
     * size steps, keeping its shape.
     */
    int[] fit(int w, int h) {
        return fit(w, h, want.maxSide);
    }

    /** As [fit], to another longest side (a `switch` changed it). */
    int[] fit(int w, int h, int maxSide) {
        int longest = Math.max(w, h);
        if (longest > maxSide) {
            double scale = (double) maxSide / longest;
            w = (int) Math.round(w * scale);
            h = (int) Math.round(h * scale);
        }
        w = Math.max(alignment, w - w % alignment);
        h = Math.max(alignment, h - h % alignment);
        return new int[]{w, h};
    }

    /** Our choice of bitrate for this size, under the watcher's limit. */
    private int bitrateFor(int w, int h) {
        double base;
        switch (codec) {
            case "h264":
                base = 12_000_000;
                break;
            case "av1":
                base = 6_000_000;
                break;
            default:
                base = 8_000_000;
        }
        double scale = Math.max(0.3, Math.min(1.6, (double) w * h / (1920.0 * 1080.0)));
        int b = (int) (base * scale);
        if (want.bitrate > 0) b = Math.min(b, want.bitrate);
        if (cap > 0) b = Math.min(b, cap);
        return Math.max(250_000, b);
    }

    /** The watcher's last `bitrate`, kept for every size the encoder is configured at after it. */
    private volatile int cap;

    /** The watcher's limit, 0 for none: for an encoder made to replace this one. */
    int limit() {
        return cap;
    }

    /** Keeps under [bps] from the next [configure] (an encoder replacing one that was told so). */
    void limitNext(int bps) {
        cap = bps;
    }

    private MediaFormat format(int w, int h, int bps) {
        MediaFormat f = new MediaFormat();
        f.setString(MediaFormat.KEY_MIME, mime(codec));
        f.setInteger(MediaFormat.KEY_WIDTH, w);
        f.setInteger(MediaFormat.KEY_HEIGHT, h);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bps);
        // Has to be there to configure, but doesn't set the rate, which is variable.
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_S);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_US);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0); // real time
        f.setInteger(MediaFormat.KEY_LATENCY, 1); // one frame out as soon as one is in
        if (want.fps > 0) f.setFloat(KEY_MAX_FPS_TO_ENCODER, want.fps);
        return f;
    }

    /**
     * Readies the encoder for pictures of [w] by [h] and returns the Surface to draw them into.
     * Nothing comes out until [begin]. If the encoder won't take that size it tries smaller ones;
     * [width] and [height] say what it took.
     */
    Surface configure(int w, int h) throws IOException {
        synchronized (lock) {
            if (running || surface != null) throw new IllegalStateException("already started");
            List<int[]> sizes = new ArrayList<>();
            sizes.add(new int[]{w, h});
            int longest = Math.max(w, h);
            for (int m : MAX_SIZE_FALLBACK) if (m < longest) sizes.add(fit(w, h, m));
            IOException last = null;
            for (int[] s : sizes) {
                try {
                    int bps = bitrateFor(s[0], s[1]);
                    mc.configure(format(s[0], s[1], bps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    surface = mc.createInputSurface();
                    width = s[0];
                    height = s[1];
                    bitrate = bps;
                    if (s != sizes.get(0)) Log.i("the encoder took " + width + "x" + height + " instead");
                    return surface;
                } catch (IllegalArgumentException | IllegalStateException e) {
                    last = new IOException("the encoder refused " + s[0] + "x" + s[1] + ": " + e.getClass().getSimpleName(), e);
                    try {
                        mc.reset();
                    } catch (Throwable ignored) {
                    }
                }
            }
            throw last != null ? last : new IOException("the encoder refused every size");
        }
    }

    /** Starts encoding what is drawn into the Surface [configure] gave. */
    void begin() throws IOException {
        synchronized (lock) {
            if (surface == null) throw new IllegalStateException("not configured");
            try {
                mc.start();
            } catch (IllegalStateException e) {
                throw new IOException("the encoder would not start", e);
            }
            running = true;
            resendConfig = false;
            config = null;
            frames = keyFrames = bytes = delaySumUs = delayMaxUs = delayed = 0;
            countedSince = lastLogAt = android.os.SystemClock.elapsedRealtime();
            Thread t = new Thread(this::drain, "video-out");
            t.setPriority(Thread.MAX_PRIORITY);
            drainer = t;
            t.start();
            Log.i("encoding " + codec + " " + width + "x" + height + " at up to " + want.fps + " fps, " + bitrate / 1000 + " kbit/s");
        }
    }

    /** [configure] and [begin] together: returns the Surface to draw into. */
    Surface start(int w, int h) throws IOException {
        Surface s = configure(w, h);
        try {
            begin();
        } catch (IOException e) {
            stop();
            throw e;
        }
        return s;
    }

    /** Stops encoding and lets go of the Surface; [configure] may be called again. */
    void stop() {
        Thread t;
        synchronized (lock) {
            boolean was = running;
            running = false;
            t = drainer;
            drainer = null;
            if (was) {
                try {
                    mc.signalEndOfInputStream();
                } catch (Throwable ignored) {
                }
            }
        }
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(1000);
            } catch (InterruptedException ignored) {
            }
        }
        synchronized (lock) {
            try {
                mc.stop();
            } catch (Throwable ignored) {
            }
            try {
                mc.reset();
            } catch (Throwable ignored) {
            }
            if (surface != null) {
                surface.release();
                surface = null;
            }
            if (frames > 0) Log.i("video: " + stats());
            frames = 0;
        }
    }

    /**
     * For the delay in the log only (what is encoded, and how, stays the same): how far, in µs,
     * a frame's timestamp is ahead of the moment its picture was taken. A screen's frame is
     * stamped when it was drawn: nothing to take off (the default). A camera's is stamped when
     * its exposure began, an exposure before the light is all in: CameraSession gives the
     * camera's latest exposure, so the delay counts from the light, not from the shutter opening.
     */
    void stampedAhead(java.util.function.LongSupplier us) {
        ahead = us;
    }

    /** Key frames sent since [begin]: a caller can tell whether one it asked for came. */
    long keyFramesOut() {
        return keyFrames;
    }

    void release() {
        stop();
        try {
            mc.release();
        } catch (Throwable ignored) {
        }
    }

    /** A key frame as soon as can be, with the codec setup before it (a watcher joining, or one that lost something). */
    void requestKeyFrame() {
        resendConfig = true;
        param(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
    }

    /** At most [bps] from now on (never above our own choice for the size). */
    void setBitrate(int bps) {
        cap = 0;
        int b = Math.max(250_000, Math.min(bps, bitrateFor(width, height) * 2));
        cap = b;
        if (param(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, b)) {
            bitrate = b;
            Log.i("video bitrate now " + b / 1000 + " kbit/s");
        }
    }

    /** Drops what is drawn while paused; a key frame comes when it goes on. */
    void pause(boolean on) {
        param(MediaCodec.PARAMETER_KEY_SUSPEND, on ? 1 : 0);
        if (!on) requestKeyFrame();
    }

    private boolean param(String key, int value) {
        synchronized (lock) {
            if (!running) return false;
            try {
                Bundle b = new Bundle();
                b.putInt(key, value);
                mc.setParameters(b);
                return true;
            } catch (Throwable t) {
                Log.i("the encoder refused " + key + ": " + t.getClass().getSimpleName());
                return false;
            }
        }
    }

    /**
     * Frames, rate and delay since the encoder began. The delay is from the picture's capture (a
     * screen's drawing, a camera's light: see [stampedAhead]) to its coming out of the encoder.
     */
    String stats() {
        long ms = Math.max(1, android.os.SystemClock.elapsedRealtime() - countedSince);
        String uncounted = delayed < frames ? " (" + (frames - delayed) + " frames' delay not counted)" : "";
        return frames + " frames (" + keyFrames + " key) in " + ms / 1000 + " s, "
                + String.format(java.util.Locale.US, "%.1f fps, %d kbit/s, capture to encoded %.1f ms on average, %.1f ms at most",
                frames * 1000.0 / ms, bytes * 8 / ms, delayed == 0 ? 0.0 : delaySumUs / 1000.0 / delayed, delayMaxUs / 1000.0)
                + uncounted;
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            int index;
            try {
                index = mc.dequeueOutputBuffer(info, 50_000);
            } catch (Throwable t) {
                if (running) fail("the encoder stopped: " + t.getClass().getSimpleName());
                return;
            }
            if (index < 0) continue;
            boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            try {
                if (info.size > 0) {
                    ByteBuffer data = mc.getOutputBuffer(index);
                    if (data != null) {
                        data.position(info.offset);
                        data.limit(info.offset + info.size);
                        handle(info, data);
                    }
                }
            } catch (Throwable t) {
                Log.e("a video packet could not be sent", t);
            } finally {
                try {
                    mc.releaseOutputBuffer(index, false);
                } catch (Throwable ignored) {
                }
            }
            if (eos) return;
        }
    }

    private void handle(MediaCodec.BufferInfo info, ByteBuffer data) {
        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            config = new byte[data.remaining()];
            data.duplicate().get(config);
            out.packet(FLAG_CONFIG, info.presentationTimeUs, data);
            return;
        }
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (key && resendConfig) {
            resendConfig = false;
            if (config != null) out.packet(FLAG_CONFIG, info.presentationTimeUs, ByteBuffer.wrap(config));
        }
        // The Surface's frames carry the time they were captured on CLOCK_MONOTONIC, as nanoTime
        // (a camera's are asked for on it: see CameraCapture's timestampBase).
        long delay = System.nanoTime() / 1000 - info.presentationTimeUs;
        java.util.function.LongSupplier a = ahead;
        if (a != null) delay -= a.getAsLong();
        frames++;
        if (key) keyFrames++;
        bytes += info.size;
        if (delay >= 0 && delay < 5_000_000) {
            delaySumUs += delay;
            delayMaxUs = Math.max(delayMaxUs, delay);
            delayed++;
        }
        out.packet(key ? FLAG_KEY : 0, info.presentationTimeUs, data);
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastLogAt > STATS_LOG_MS) {
            lastLogAt = now;
            Log.i("video: " + stats());
        }
    }

    private void fail(String why) {
        running = false;
        Log.i(why);
        try {
            out.failed(why);
        } catch (Throwable ignored) {
        }
    }
}
