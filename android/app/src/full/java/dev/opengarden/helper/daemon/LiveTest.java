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


import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import dev.opengarden.core.GardenKey;
import dev.opengarden.core.SecureChannel;

/**
 * A stand-in for the app, for trying live sessions on a phone without a Mac (debug builds only).
 * Run as the shell, it starts one session, writes what comes on channels 5 and 6 to files, puts
 * in input on the way, and says what it measured:
 *
 *   CLASSPATH=$(pm path dev.opengarden.dev | head -1 | cut -d: -f2) app_process / \
 *       dev.opengarden.helper.daemon.Tool live 10 '{"kind":"screen","video":{"maxSide":1280}}' tap:0.5,0.5@3 nav:home@6
 *
 * `live` runs the helper's live code (LiveHub and all it uses) in this process, behind a
 * SecureChannel on a loopback port of its own, exactly as the helper serves the app; the app's
 * own connection to the running helper is left alone. `live-daemon` talks to the running helper
 * instead, as the app; the helper takes one app at a time, so that only works while the app is
 * kept from connecting (it comes back within a second of a force-stop).
 *
 * Files go to /data/local/tmp/opengarden/live-test: video.h265 or video.h264 (Annex-B, as
 * ffprobe reads it), sound.ogg (Opus) or sound.pcm (16-bit, 48 kHz, stereo), timeline.txt, and
 * with `live` the hub's own daemon.log.
 *
 * Actions, each at a second from the start: tap:X,Y  swipe:X1,Y1,X2,Y2  scroll:DY  nav:home|back|recents
 * key:CODE  type:WORD  switch:JSON  divert:on|off  pause:on|off  keyframe  bitrate:BPS
 * msg:JSON (any live.* message, e.g. msg:{"t":"live.camera.photo","id":"p1","full":true}@4; a
 * photo's pieces on channel 8 are counted, not kept)
 */
final class LiveTest {
    private static final String DIR = "/data/local/tmp/opengarden";
    private static final int SLOT = 7;
    private static MicInjector mic;

    private LiveTest() {
    }

    static void run(String[] args) throws Exception {
        if (!me.kavishdevar.librepods.BuildConfig.DEBUG) {
            System.out.println("live: debug builds only");
            return;
        }
        if (args.length < 3) {
            System.out.println("usage: Tool live SECONDS START_JSON [ACTION@SECONDS ...]");
            return;
        }
        double seconds = Double.parseDouble(args[1]);
        JSONObject start = new JSONObject(args[2]).put("t", "live.start").put("slot", SLOT);
        if (!start.has("control")) start.put("control", true);
        File out = new File(DIR, "live-test");
        Io.deleteRecursively(out);
        out.mkdirs();

        Socket socket;
        GardenKey key;
        if (args[0].equals("live-daemon")) {
            // The running helper itself: only while the app isn't connected to it.
            // Its token, asked of the app as the helper asks it (this runs as the shell too).
            JSONObject config = new JSONObject(new String(Io.readAll(new File(DIR, "config.json")), StandardCharsets.UTF_8));
            key = new AppToken(config.getString("package"), config.getString("authority")).key();
            socket = null;
            for (int port : Main.PORTS) {
                if (PeerUid.listening(port) != android.os.Process.SHELL_UID) continue;
                socket = new Socket(InetAddress.getByName("127.0.0.1"), port);
                break;
            }
            if (socket == null) socket = new Socket(InetAddress.getByName("127.0.0.1"), Main.PORT);
        } else {
            // A hub of its own in this process, behind the same kind of channel, so the app's
            // connection to the helper is left alone.
            Log.init(out);
            byte[] token = new byte[32];
            new java.security.SecureRandom().nextBytes(token);
            key = new GardenKey(token);
            socket = serveOwnHub(key);
        }
        socket.setTcpNoDelay(true);
        SecureChannel channel = SecureChannel.Companion.open(new BufferedInputStream(socket.getInputStream(), 256 * 1024),
                socket.getOutputStream(), key, "00000000000000000000000000000002", true);
        Reader reader = new Reader(channel, out, !java.util.Arrays.asList(args).contains("nosave"));
        Thread t = new Thread(reader, "reader");
        t.start();
        long t0 = System.nanoTime();
        send(channel, new JSONObject().put("t", "live.offer"));

        List<String[]> actions = new ArrayList<>();
        boolean later = false;
        for (int i = 3; i < args.length; i++) {
            if (args[i].equals("nosave")) continue;
            int at = args[i].lastIndexOf('@');
            String[] a = {at > 0 ? args[i].substring(0, at) : args[i], at > 0 ? args[i].substring(at + 1) : "0"};
            later |= a[0].equals("start"); // start@T: the session starts then, not at once
            actions.add(a);
        }
        if (!later) {
            send(channel, start);
            System.out.println("started at 0.0 s: " + args[2]);
        }
        actions.sort((a, b) -> Double.compare(Double.parseDouble(a[1]), Double.parseDouble(b[1])));
        for (String[] a : actions) {
            long due = t0 + (long) (Double.parseDouble(a[1]) * 1e9);
            sleepUntil(due);
            try {
                if (a[0].equals("start")) send(channel, start);
                else act(channel, a[0]);
            } catch (Exception e) {
                System.out.println("the action failed: " + e);
            }
            System.out.println(String.format(java.util.Locale.US, "%.1f s: %s", (System.nanoTime() - t0) / 1e9, a[0]));
        }
        sleepUntil(t0 + (long) (seconds * 1e9));
        try {
            send(channel, new JSONObject().put("t", "live.stop").put("slot", SLOT));
        } catch (IOException e) {
            System.out.println("the helper had already hung up (another connection replaced this one?)");
        }
        long until = System.nanoTime() + 3_000_000_000L;
        while (!reader.ended && System.nanoTime() < until) Thread.sleep(20);
        socket.close();
        t.join(1000);
        reader.report();
    }

    /**
     * `Tool encode SECONDS WIDTH HEIGHT FPS [CODEC]`: the shared VideoEncoder alone, fed a moving
     * picture drawn into its Surface at FPS (as the camera feeds it), to measure what it can do
     * whatever the screen shows. Writes live-test/encode.CODEC.
     */
    static void encode(String[] args) throws Exception {
        if (!me.kavishdevar.librepods.BuildConfig.DEBUG) {
            System.out.println("encode: debug builds only");
            return;
        }
        double seconds = Double.parseDouble(args[1]);
        int w = Integer.parseInt(args[2]), h = Integer.parseInt(args[3]), fps = Integer.parseInt(args[4]);
        String codec = args.length > 5 ? args[5] : "h265";
        File out = new File(DIR, "live-test");
        out.mkdirs();
        OutputStream file = new FileOutputStream(new File(out, "encode-" + w + "x" + h + "." + codec));
        long[] count = new long[2]; // frames out, key frames
        List<Long> delays = Collections.synchronizedList(new ArrayList<>());
        VideoEncoder.Want want = new VideoEncoder.Want(java.util.Arrays.asList(codec), Math.max(w, h), fps, 0, 0, 0);
        VideoEncoder enc = new VideoEncoder(codec, want, new VideoEncoder.Output() {
            @Override
            public void packet(int flags, long ptsUs, ByteBuffer data) {
                byte[] b = new byte[data.remaining()];
                data.get(b);
                try {
                    file.write(b);
                } catch (IOException ignored) {
                }
                if ((flags & VideoEncoder.FLAG_CONFIG) != 0) return;
                count[0]++;
                if ((flags & VideoEncoder.FLAG_KEY) != 0) count[1]++;
                delays.add(System.nanoTime() / 1000 - ptsUs);
            }

            @Override
            public void failed(String why) {
                System.out.println("encoder failed: " + why);
            }
        });
        android.view.Surface in = enc.start(w, h);
        android.graphics.Paint paint = new android.graphics.Paint();
        long t0 = System.nanoTime(), period = 1_000_000_000L / fps;
        long drawn = 0;
        while (System.nanoTime() - t0 < seconds * 1e9) {
            android.graphics.Canvas c = in.lockHardwareCanvas();
            float f = (float) ((drawn % fps) / (double) fps);
            c.drawColor(android.graphics.Color.rgb((int) (255 * f), 64, 160));
            paint.setColor(android.graphics.Color.WHITE);
            c.drawRect(f * w, 0, f * w + w / 10f, h, paint);
            // No text: this process has no fonts loaded. The frame number as sixteen blocks instead.
            for (int bit = 0; bit < 16; bit++) {
                if ((drawn >> bit & 1) != 0) c.drawRect(bit * w / 16f, h / 2f, (bit + 1) * w / 16f - 2, h / 2f + w / 16f, paint);
            }
            in.unlockCanvasAndPost(c);
            drawn++;
            sleepUntil(t0 + drawn * period);
        }
        Thread.sleep(300);
        enc.release();
        file.close();
        List<Long> d = new ArrayList<>(delays);
        Collections.sort(d);
        double span = (System.nanoTime() - t0) / 1e9 - 0.3;
        System.out.println(String.format(java.util.Locale.US,
                "%s %dx%d: drew %d, encoded %d (%d key), %.1f fps; drawn to encoded: median %.1f ms, 95%% %.1f, max %.1f",
                enc.name(), enc.width(), enc.height(), drawn, count[0], count[1], count[0] / span,
                d.isEmpty() ? 0 : d.get(d.size() / 2) / 1000.0, d.isEmpty() ? 0 : d.get((int) (d.size() * 0.95)) / 1000.0,
                d.isEmpty() ? 0 : d.get(d.size() - 1) / 1000.0));
    }

    /**
     * Starts a LiveHub in this process, answering on a loopback port as the helper answers the
     * app (a SecureChannel, channel 1 for live.* and 7 for input), and returns the app's end.
     */
    private static Socket serveOwnHub(GardenKey key) throws Exception {
        java.net.ServerSocket server = new java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        Thread helper = new Thread(() -> {
            try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                SecureChannel ch = SecureChannel.Companion.open(new BufferedInputStream(s.getInputStream(), 64 * 1024),
                        s.getOutputStream(), key, Main.SELF_ID, false);
                Main.Session session = new Main.Session(s, ch);
                LiveHub hub = new LiveHub();
                hub.attach(session);
                try {
                    while (true) {
                        SecureChannel.Frame f = ch.receive();
                        if (f.getChannel() == Main.CH_INPUT) {
                            hub.input(session, f.getBody());
                        } else if (f.getChannel() == Main.CH_JSON) {
                            JSONObject m = new JSONObject(new String(f.getBody(), StandardCharsets.UTF_8));
                            if (m.optString("t").startsWith("live.")) hub.handle(session, m);
                        }
                    }
                } catch (Exception e) {
                    // the stand-in app hung up
                } finally {
                    session.close();
                    hub.detach(session);
                }
            } catch (Exception e) {
                Log.e("the test hub failed", e);
            }
        }, "test-helper");
        helper.setDaemon(true);
        helper.start();
        return new Socket(InetAddress.getByName("127.0.0.1"), server.getLocalPort());
    }

    private static void act(SecureChannel channel, String a) throws Exception {
        String name = a.contains(":") ? a.substring(0, a.indexOf(':')) : a;
        String arg = a.contains(":") ? a.substring(a.indexOf(':') + 1) : "";
        switch (name) {
            case "tap": {
                String[] p = arg.split(",");
                input(channel, new JSONObject().put("t", "touch").put("a", "down").put("id", 1).put("x", Double.parseDouble(p[0])).put("y", Double.parseDouble(p[1])));
                Thread.sleep(60);
                input(channel, new JSONObject().put("t", "touch").put("a", "up").put("id", 1).put("x", Double.parseDouble(p[0])).put("y", Double.parseDouble(p[1])));
                break;
            }
            case "swipe": {
                String[] p = arg.split(",");
                double x1 = Double.parseDouble(p[0]), y1 = Double.parseDouble(p[1]), x2 = Double.parseDouble(p[2]), y2 = Double.parseDouble(p[3]);
                input(channel, new JSONObject().put("t", "touch").put("a", "down").put("id", 1).put("x", x1).put("y", y1));
                for (int i = 1; i <= 20; i++) {
                    Thread.sleep(16);
                    double f = i / 20.0;
                    input(channel, new JSONObject().put("t", "touch").put("a", "move").put("id", 1).put("x", x1 + (x2 - x1) * f).put("y", y1 + (y2 - y1) * f));
                }
                input(channel, new JSONObject().put("t", "touch").put("a", "up").put("id", 1).put("x", x2).put("y", y2));
                break;
            }
            case "scroll":
                input(channel, new JSONObject().put("t", "scroll").put("x", 0.5).put("y", 0.5).put("dx", 0).put("dy", Double.parseDouble(arg)));
                break;
            case "nav":
                input(channel, new JSONObject().put("t", "nav").put("k", arg));
                break;
            case "key":
                input(channel, new JSONObject().put("t", "key").put("a", "down").put("code", arg));
                input(channel, new JSONObject().put("t", "key").put("a", "up").put("code", arg));
                break;
            case "type":
                input(channel, new JSONObject().put("t", "text").put("s", arg));
                break;
            case "switch":
                send(channel, new JSONObject(arg).put("t", "live.switch").put("slot", SLOT));
                break;
            case "divert":
                send(channel, new JSONObject().put("t", "live.divert").put("slot", SLOT).put("on", arg.equals("on")));
                break;
            case "pause":
                send(channel, new JSONObject().put("t", "live.pause").put("slot", SLOT).put("on", arg.equals("on")));
                break;
            case "keyframe":
                send(channel, new JSONObject().put("t", "live.keyframe").put("slot", SLOT));
                break;
            case "tone":
                tone(Double.parseDouble(arg));
                break;
            case "msg": // any live.* message for the slot, e.g. msg:{"t":"live.camera.zoom","ratio":2}
                send(channel, new JSONObject(arg).put("slot", SLOT));
                break;
            case "mic": // mic:on / mic:off: the microphone mix (MicInjector) in place beside the session's
                if (arg.equals("on")) {
                    if (mic == null) {
                        mic = new MicInjector(on -> System.out.println("mic wanted " + on));
                        System.out.println("microphone mix " + (mic.start(16_000) ? "in place" : "refused"));
                    }
                } else if (mic != null) {
                    mic.stop();
                    mic = null;
                }
                break;
            case "mplay": // mplay:PACKAGE or mpause:PACKAGE, through that app's own media session
            case "mpause":
                media(arg, name.equals("mplay"));
                break;
            case "bitrate":
                send(channel, new JSONObject().put("t", "live.bitrate").put("slot", SLOT).put("bps", Integer.parseInt(arg)));
                break;
            default:
                System.out.println("unknown action " + name);
        }
    }

    /**
     * Plays a 440 Hz tone for [seconds] as the shell, as media: something of our own for the sound
     * to divert (kind `screen`, or kind `app` with app com.android.shell), instead of a person's music.
     */
    private static void tone(double seconds) {
        Thread t = new Thread(() -> {
            int rate = 48_000;
            android.media.AudioTrack track = new android.media.AudioTrack.Builder()
                    .setAudioAttributes(new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new android.media.AudioFormat.Builder().setSampleRate(rate)
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                    .build();
            track.play();
            short[] block = new short[960 * 2];
            long n = 0;
            long total = (long) (seconds * rate);
            while (n < total) {
                for (int i = 0; i < 960; i++, n++) {
                    short v = (short) (Math.sin(2 * Math.PI * 440 * n / rate) * 8000);
                    block[2 * i] = v;
                    block[2 * i + 1] = v;
                }
                track.write(block, 0, block.length);
            }
            track.stop();
            track.release();
        }, "tone");
        t.setDaemon(true);
        t.start();
    }

    /** Plays or pauses [pkg]'s media session (the shell may: MEDIA_CONTENT_CONTROL). Says only whether it found one. */
    private static void media(String pkg, boolean play) throws Exception {
        android.media.session.MediaSessionManager m = AudioMirror.mediaSessions();
        for (android.media.session.MediaController c : m.getActiveSessions(null)) {
            if (!c.getPackageName().equals(pkg)) continue;
            if (play) c.getTransportControls().play();
            else c.getTransportControls().pause();
            return;
        }
        System.out.println("no media session for that app");
    }

    private static void send(SecureChannel channel, JSONObject m) throws IOException {
        channel.send(Main.CH_JSON, m.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void input(SecureChannel channel, JSONObject m) throws IOException {
        byte[] json = m.toString().getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[1 + json.length];
        body[0] = (byte) SLOT;
        System.arraycopy(json, 0, body, 1, json.length);
        channel.send(Main.CH_INPUT, body);
    }

    private static void sleepUntil(long nanos) throws InterruptedException {
        long left;
        while ((left = nanos - System.nanoTime()) > 0) Thread.sleep(Math.min(50, Math.max(1, left / 1_000_000)));
    }

    /** Reads everything the helper sends and keeps count. */
    private static final class Reader implements Runnable {
        final SecureChannel channel;
        final File dir;
        volatile boolean ended;
        OutputStream video;
        OutputStream sound;
        OggOpus ogg;
        String soundCodec;
        final List<Long> delays = new ArrayList<>();
        long frames, keyFrames, configs, videoBytes, firstFrameAt, lastFrameAt, soundPackets, soundBytes, loudPackets;
        long firstSoundPts, lastSoundPts;
        final long started = System.nanoTime();
        final StringBuilder timeline = new StringBuilder();

        /** False: count and measure only, keep nothing (a mirror of a locked phone shows its lock screen). */
        final boolean save;

        Reader(SecureChannel channel, File dir, boolean save) {
            this.channel = channel;
            this.dir = dir;
            this.save = save;
        }

        @Override
        public void run() {
            try {
                while (true) {
                    SecureChannel.Frame f = channel.receive();
                    long now = System.nanoTime();
                    if (f.getChannel() == Main.CH_JSON) {
                        JSONObject m = new JSONObject(new String(f.getBody(), StandardCharsets.UTF_8));
                        String t = m.optString("t");
                        if (t.startsWith("live.") || t.equals("hello")) {
                            if (t.equals("hello")) m = new JSONObject().put("t", "hello").put("version", m.optString("version"));
                            System.out.println(String.format(java.util.Locale.US, "%.2f s < %s", (now - started) / 1e9, m));
                        }
                        if (t.equals("live.format")) openVideo(m.optString("codec"));
                        if (t.equals("live.audio")) openSound(m.optString("codec"));
                        if (t.equals("live.ended")) ended = true;
                        if (t.equals("live.started") && !m.optBoolean("ok")) ended = true;
                    } else if (f.getChannel() == Main.CH_PHOTO) {
                        // A photo's piece (live.camera.photo): its offset and size, never its bytes.
                        ByteBuffer b = ByteBuffer.wrap(f.getBody());
                        b.get();
                        b.get();
                        long offset = b.getLong();
                        System.out.println(String.format(java.util.Locale.US, "%.2f s < photo piece at %d, %d bytes", (now - started) / 1e9, offset, b.remaining()));
                    } else if (f.getChannel() == Main.CH_VIDEO) {
                        ByteBuffer b = ByteBuffer.wrap(f.getBody());
                        b.get(); // slot
                        int flags = b.get();
                        long pts = b.getLong();
                        int size = b.remaining();
                        if (video != null) video.write(f.getBody(), 10, size);
                        if ((flags & 2) != 0) {
                            configs++;
                            continue;
                        }
                        frames++;
                        if ((flags & 1) != 0) keyFrames++;
                        videoBytes += size;
                        if (firstFrameAt == 0) firstFrameAt = now;
                        lastFrameAt = now;
                        long d = now / 1000 - pts;
                        delays.add(d);
                        timeline.append(String.format(java.util.Locale.US, "%.3f %d %d %d\n", (now - started) / 1e9, flags, size, d));
                    } else if (f.getChannel() == Main.CH_SOUND) {
                        ByteBuffer b = ByteBuffer.wrap(f.getBody());
                        b.get();
                        int flags = b.get();
                        long pts = b.getLong();
                        int size = b.remaining();
                        if ((flags & 2) != 0) {
                            if (ogg != null) ogg.head(f.getBody(), 10, size);
                            continue;
                        }
                        if (soundPackets == 0) firstSoundPts = pts;
                        lastSoundPts = pts;
                        soundPackets++;
                        soundBytes += size;
                        if ("pcm".equals(soundCodec)) {
                            // Loud or quiet, nothing more: whether the sound came, not what it was.
                            ByteBuffer s = ByteBuffer.wrap(f.getBody(), 10, size).order(ByteOrder.LITTLE_ENDIAN);
                            double sum = 0;
                            int count = size / 2;
                            for (int i = 0; i < count; i++) {
                                double v = s.getShort();
                                sum += v * v;
                            }
                            if (count > 0 && Math.sqrt(sum / count) > 500) loudPackets++;
                        }
                        if (ogg != null) ogg.packet(f.getBody(), 10, size);
                        else if (sound != null) sound.write(f.getBody(), 10, size);
                    }
                }
            } catch (Exception e) {
                // the connection closed
            } finally {
                Io.closeQuietly(video);
                Io.closeQuietly(sound);
                if (ogg != null) ogg.close();
            }
        }

        void openVideo(String codec) throws IOException {
            if (video == null && save) video = new FileOutputStream(new File(dir, "video." + codec));
        }

        void openSound(String codec) throws IOException {
            soundCodec = codec;
            if (!save) return;
            if ("opus".equals(codec)) ogg = new OggOpus(new FileOutputStream(new File(dir, "sound.ogg")));
            else sound = new FileOutputStream(new File(dir, "sound." + codec));
        }

        void report() throws IOException {
            System.out.println("--- measured by the stand-in app");
            double span = (lastFrameAt - firstFrameAt) / 1e9;
            System.out.println(String.format(java.util.Locale.US,
                    "video: %d frames (%d key, %d setup), %.1f fps over %.1f s, %d kbit/s, first frame %.0f ms after start",
                    frames, keyFrames, configs, span > 0 ? (frames - 1) / span : 0, span, span > 0 ? (long) (videoBytes * 8 / span / 1000) : 0,
                    firstFrameAt == 0 ? -1.0 : (firstFrameAt - started) / 1e6));
            if (!delays.isEmpty()) {
                List<Long> d = new ArrayList<>(delays);
                Collections.sort(d);
                long sum = 0;
                for (long x : d) sum += x;
                System.out.println(String.format(java.util.Locale.US,
                        "capture to here: %.1f ms on average, %.1f median, %.1f at 95%%, %.1f at most",
                        sum / 1000.0 / d.size(), d.get(d.size() / 2) / 1000.0, d.get((int) (d.size() * 0.95)) / 1000.0, d.get(d.size() - 1) / 1000.0));
            }
            if (soundPackets > 0) {
                System.out.println(String.format(java.util.Locale.US, "sound: %s, %d packets, %d bytes, pts span %.1f s%s",
                        soundCodec, soundPackets, soundBytes, (lastSoundPts - firstSoundPts) / 1e6,
                        "pcm".equals(soundCodec) ? ", " + loudPackets + " of them loud" : ""));
            }
            try (FileOutputStream o = new FileOutputStream(new File(dir, "timeline.txt"))) {
                o.write(("# seconds flags bytes capture-to-here-us\n" + timeline).getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /** Just enough Ogg to put Opus packets where ffprobe and ffmpeg can read them (RFC 7845). */
    private static final class OggOpus {
        private final OutputStream out;
        private final int serial = 0x4f47; // "OG"
        private int sequence;
        private long granule;
        private boolean headed;

        OggOpus(OutputStream out) {
            this.out = out;
        }

        void head(byte[] b, int off, int len) throws IOException {
            if (headed) return;
            headed = true;
            page(b, off, len, 0x02, 0);
            byte[] vendor = "OpenGarden".getBytes(StandardCharsets.US_ASCII);
            ByteBuffer tags = ByteBuffer.allocate(8 + 4 + vendor.length + 4).order(ByteOrder.LITTLE_ENDIAN);
            tags.put("OpusTags".getBytes(StandardCharsets.US_ASCII)).putInt(vendor.length).put(vendor).putInt(0);
            page(tags.array(), 0, tags.capacity(), 0, 0);
        }

        void packet(byte[] b, int off, int len) throws IOException {
            if (!headed) return;
            granule += 960; // 20 ms at 48 kHz, as the helper's encoder makes them
            page(b, off, len, 0, granule);
        }

        private void page(byte[] b, int off, int len, int type, long gran) throws IOException {
            int segments = len / 255 + 1;
            ByteBuffer h = ByteBuffer.allocate(27 + segments).order(ByteOrder.LITTLE_ENDIAN);
            h.put("OggS".getBytes(StandardCharsets.US_ASCII)).put((byte) 0).put((byte) type).putLong(gran)
                    .putInt(serial).putInt(sequence++).putInt(0).put((byte) segments);
            for (int i = 0; i < segments - 1; i++) h.put((byte) 255);
            h.put((byte) (len % 255));
            byte[] header = h.array();
            int crc = crc(0, header, 0, header.length);
            crc = crc(crc, b, off, len);
            ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc);
            out.write(header);
            out.write(b, off, len);
        }

        void close() {
            Io.closeQuietly(out);
        }

        private static int crc(int crc, byte[] b, int off, int len) {
            for (int i = off; i < off + len; i++) {
                crc ^= (b[i] & 0xFF) << 24;
                for (int k = 0; k < 8; k++) crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
            return crc;
        }
    }
}
