/*
 * Derived from scrcpy (https://github.com/Genymobile/scrcpy), files
 * server/src/main/java/com/genymobile/scrcpy/audio/{AudioPlaybackCapture,AudioEncoder}.java and
 * device/Streamer.java (the Opus header) at commit a60891aea193d92e7e5c3942700eca63f9d19a5f.
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 * Licensed under the Apache License, Version 2.0 (legal/LICENSE-Apache-2.0.txt).
 * Apache License 2.0, modified for OpenGarden, 2026: one app's sound by its uid, or the media,
 * game and unknown sounds; moved off the phone or played on both, switched on the fly; read and
 * encoded on one thread; PCM as an option; registered beside the helper's microphone mix.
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

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Looper;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Sound diverted from the phone: an audio policy whose mix takes the players it matches (one app
 * by its uid, or the media, game and unknown sounds of the whole phone), records them, and either
 * keeps them off the phone's own speaker (ROUTE_FLAG_LOOP_BACK) or lets them play there too
 * (LOOP_BACK_RENDER). Calls, alarms and notifications aren't matched, so they stay on the phone.
 * Encoded as Opus (or AAC), 48 kHz stereo, or sent as PCM.
 *
 * The same reflection as MicInjector's microphone mix, and the two live side by side: that one
 * stands in for the microphone (MIX_ROLE_INJECTOR), this one listens to players (MIX_ROLE_PLAYERS).
 */
final class AudioMirror {
    interface Listener {
        void format(String codec, int rate, int channels);

        /** One packet (or the codec's setup, [FLAG_CONFIG]); [data] is only good during the call. */
        void sound(int flags, long pts, byte[] data, int offset, int length);

        void ended(String why);
    }

    static final int FLAG_CONFIG = 2;
    static final int RATE = 48_000;
    static final int CHANNELS = 2;
    /** 20 ms a packet: Opus's own frame, and small enough for a short buffer at the watcher. */
    private static final int FRAME_SAMPLES = 960;
    private static final int FRAME_BYTES = FRAME_SAMPLES * CHANNELS * 2;
    private static final int OPUS_BITRATE = 128_000;
    private static final int AAC_BITRATE = 160_000;

    /** What `screen` diverts: the sound of what is watched, never calls, alarms or notifications. */
    private static final int[] SCREEN_USAGES = {
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN,
    };

    private final int slot;
    private final Listener listener;
    private final String kind;
    private final String codec;
    private int uid = -1;
    private volatile boolean divert;
    private volatile boolean divertChanged;
    private volatile boolean running;
    private Thread thread;

    // Owned by the reading thread once it runs.
    private AudioManager audio;
    private Class<?> policyClass;
    private Object policy;
    private AudioRecord record;
    private MediaCodec encoder;

    private AudioMirror(int slot, String kind, String codec, boolean divert, Listener listener) {
        this.slot = slot;
        this.kind = kind;
        this.codec = codec;
        this.divert = divert;
        this.listener = listener;
    }

    private static Set<String> encodable;

    /** The sound codecs this phone can make: PCM always. */
    static synchronized Set<String> encodable() {
        if (encodable != null) return encodable;
        Set<String> found = new LinkedHashSet<>();
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (String c : new String[]{"opus", "aac"}) {
                String mime = mime(c);
                outer:
                for (MediaCodecInfo info : infos) {
                    if (!info.isEncoder()) continue;
                    for (String t : info.getSupportedTypes()) {
                        if (t.equalsIgnoreCase(mime)) {
                            found.add(c);
                            break outer;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i("the sound encoders could not be listed: " + t.getClass().getSimpleName());
        }
        found.add("pcm");
        encodable = found;
        return found;
    }

    private static String mime(String codec) {
        return "opus".equals(codec) ? MediaFormat.MIMETYPE_AUDIO_OPUS : MediaFormat.MIMETYPE_AUDIO_AAC;
    }

    static String choose(List<String> wanted) {
        Set<String> can = encodable();
        for (String c : wanted) if (can.contains(c)) return c;
        return null;
    }

    /**
     * Starts diverting: for kind `app`, [uid] is the app's (see [uidOf], [playingNow]); for kind
     * `screen` it is ignored. Throws with words for the person if Android won't have it.
     */
    static AudioMirror start(int slot, String kind, int uid, List<String> codecs, boolean divert, Listener listener) throws Exception {
        String codec = choose(codecs);
        if (codec == null) throw new LiveHub.Refused("This phone can't make any of the sound formats asked for.");
        AudioMirror m = new AudioMirror(slot, kind, codec, divert, listener);
        m.uid = uid;
        try {
            m.open();
        } catch (Exception e) {
            m.closeAll();
            Log.i("slot " + slot + ": the sound could not be diverted: " + e.getClass().getSimpleName() + " " + e.getMessage());
            throw e instanceof LiveHub.Refused ? e : new LiveHub.Refused("The phone wouldn't hand over its sound.");
        }
        m.running = true;
        Thread t = new Thread(m::loop, "sound-" + slot);
        t.setPriority(Thread.MAX_PRIORITY);
        m.thread = t;
        t.start();
        return m;
    }

    String codec() {
        return codec;
    }

    /** Sound on the watcher only (true), or on both (false). Takes effect within a packet or two. */
    void divert(boolean on) {
        if (on == divert) return;
        divert = on;
        divertChanged = true;
    }

    void stop() {
        running = false;
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
            }
        }
        // The thread lets go itself; this is for one stuck in read().
        closeAll();
    }

    // ------------------------------------------------------------------ the policy

    private void open() throws Exception {
        Context context = MainLooper.context();
        audio = context.getSystemService(AudioManager.class);
        registerPolicy(context);
        if ("pcm".equals(codec)) {
            listener.format("pcm", RATE, CHANNELS);
        } else {
            MediaFormat f = new MediaFormat();
            f.setString(MediaFormat.KEY_MIME, mime(codec));
            f.setInteger(MediaFormat.KEY_SAMPLE_RATE, RATE);
            f.setInteger(MediaFormat.KEY_CHANNEL_COUNT, CHANNELS);
            f.setInteger(MediaFormat.KEY_BIT_RATE, "opus".equals(codec) ? OPUS_BITRATE : AAC_BITRATE);
            if ("aac".equals(codec)) f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            encoder = MediaCodec.createEncoderByType(mime(codec));
            encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            listener.format(codec, RATE, CHANNELS);
        }
    }

    /** Builds and registers the policy and its recorder, for the current [divert]. */
    private void registerPolicy(Context context) throws Exception {
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object rb = ruleBuilderClass.getConstructor().newInstance();
        ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(rb, ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null));
        Method addRule = ruleBuilderClass.getMethod("addMixRule", int.class, Object.class);
        if ("app".equals(kind)) {
            addRule.invoke(rb, ruleClass.getField("RULE_MATCH_UID").getInt(null), uid);
        } else {
            int byUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
            for (int usage : SCREEN_USAGES) addRule.invoke(rb, byUsage, new AudioAttributes.Builder().setUsage(usage).build());
        }
        Object rule = ruleBuilderClass.getMethod("build").invoke(rb);

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mb = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mb, format);
        String route = divert ? "ROUTE_FLAG_LOOP_BACK" : "ROUTE_FLAG_LOOP_BACK_RENDER";
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mb, mixClass.getField(route).getInt(null));
        Object mix = mixBuilderClass.getMethod("build").invoke(mb);

        policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object pb = policyBuilderClass.getConstructor(Context.class).newInstance(context);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(pb, mix);
        Looper looper = MainLooper.get().getLooper();
        policyBuilderClass.getMethod("setLooper", Looper.class).invoke(pb, looper);
        Object built = policyBuilderClass.getMethod("build").invoke(pb);
        int result = (int) AudioManager.class.getMethod("registerAudioPolicy", policyClass).invoke(audio, built);
        if (result != 0) throw new IllegalStateException("registerAudioPolicy said " + result);
        policy = built;
        AudioRecord r = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(built, mix);
        if (r == null || r.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("the recorder wasn't made");
        r.startRecording();
        record = r;
        Log.i("slot " + slot + ": diverting " + ("app".equals(kind) ? "one app's sound" : "the phone's media sound")
                + (divert ? ", silent on the phone" : ", also on the phone"));
    }

    private void unregisterPolicy() {
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
        Object p = policy;
        policy = null;
        if (p != null) {
            try {
                AudioManager.class.getMethod("unregisterAudioPolicy", policyClass).invoke(audio, p);
            } catch (Throwable t) {
                Log.i("slot " + slot + ": the sound policy could not be removed: " + t.getClass().getSimpleName());
            }
        }
    }

    private synchronized void closeAll() {
        unregisterPolicy();
        MediaCodec e = encoder;
        encoder = null;
        if (e != null) {
            try {
                e.stop();
            } catch (Throwable ignored) {
            }
            try {
                e.release();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ the thread

    private void loop() {
        byte[] pcm = new byte[FRAME_BYTES];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long packets = 0;
        long since = android.os.SystemClock.elapsedRealtime();
        String why = null;
        try {
            while (running) {
                if (divertChanged) {
                    divertChanged = false;
                    synchronized (this) {
                        unregisterPolicy();
                        registerPolicy(MainLooper.context());
                    }
                }
                AudioRecord r = record;
                if (r == null) break;
                int got = 0;
                while (got < FRAME_BYTES && running) {
                    int n = r.read(pcm, got, FRAME_BYTES - got);
                    if (n < 0) throw new IllegalStateException("read said " + n);
                    if (n == 0) break;
                    got += n;
                }
                if (!running) break;
                if (got == 0) continue;
                // The first sample of this block, on the same clock as the pictures.
                long pts = System.nanoTime() / 1000 - (long) got / (CHANNELS * 2) * 1_000_000L / RATE;
                if (encoder == null) {
                    listener.sound(0, pts, pcm, 0, got);
                    packets++;
                } else {
                    packets += encode(pcm, got, pts, info);
                }
            }
        } catch (Throwable t) {
            if (running) why = "The phone's sound stopped coming.";
            Log.i("slot " + slot + ": sound: " + t.getClass().getSimpleName() + " " + t.getMessage());
        } finally {
            long s = Math.max(1, (android.os.SystemClock.elapsedRealtime() - since) / 1000);
            Log.i("slot " + slot + ": sound: " + packets + " packets in " + s + " s");
            closeAll();
            if (why != null) listener.ended(why);
        }
    }

    private int encode(byte[] pcm, int length, long pts, MediaCodec.BufferInfo info) {
        MediaCodec e = encoder;
        int in = e.dequeueInputBuffer(20_000);
        if (in >= 0) {
            ByteBuffer b = e.getInputBuffer(in);
            b.clear();
            b.put(pcm, 0, length);
            e.queueInputBuffer(in, 0, length, pts, 0);
        }
        int sent = 0;
        while (true) {
            int out = e.dequeueOutputBuffer(info, 0);
            if (out < 0) {
                if (out == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                continue; // format or buffers changed
            }
            try {
                if (info.size > 0) {
                    ByteBuffer b = e.getOutputBuffer(out);
                    b.position(info.offset);
                    b.limit(info.offset + info.size);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (config && "opus".equals(codec)) b = opusHead(b);
                    byte[] data = new byte[b.remaining()];
                    b.get(data);
                    // The software Opus encoder counts samples for its timestamps, ignoring gaps
                    // and drift (scrcpy's note): kept while they agree with the clock (which the
                    // pictures use too), else the clock's.
                    long p = info.presentationTimeUs;
                    if (config || Math.abs(System.nanoTime() / 1000 - p) > 500_000) p = pts;
                    listener.sound(config ? FLAG_CONFIG : 0, p, data, 0, data.length);
                    if (!config) sent++;
                }
            } finally {
                e.releaseOutputBuffer(out, false);
            }
        }
        return sent;
    }

    /**
     * Android's Opus setup packet wraps the OpusHead in its own sections ("AOPUSHDR", length,
     * then the head; then "AOPUSDLY" and "AOPUSPRL"); the watcher wants the OpusHead alone.
     */
    static ByteBuffer opusHead(ByteBuffer b) {
        ByteBuffer d = b.slice().order(ByteOrder.LITTLE_ENDIAN);
        if (d.remaining() < 16) return b;
        byte[] id = new byte[8];
        d.get(id);
        if (!Arrays.equals(id, new byte[]{'A', 'O', 'P', 'U', 'S', 'H', 'D', 'R'})) return b; // already bare
        long size = d.getLong();
        if (size < 0 || size > d.remaining()) return b;
        ByteBuffer head = d.slice();
        head.limit((int) size);
        return head;
    }

    // ------------------------------------------------------------------ which app

    private static boolean mediaReady;

    /**
     * The media sessions, as the shell sees them. Android hands the media services to an app
     * process as it starts (ActivityThread sets MediaFrameworkInitializer's service manager); this
     * process never had that, so it is done here once, the same way.
     */
    static synchronized MediaSessionManager mediaSessions() throws Exception {
        if (!mediaReady) {
            Class<?> services = Class.forName("android.media.MediaServiceManager");
            // The platform's own (MediaSessionManager's) and the media module's.
            for (String name : new String[]{"android.media.MediaFrameworkPlatformInitializer", "android.media.MediaFrameworkInitializer"}) {
                try {
                    Class<?> init = Class.forName(name);
                    Object current = init.getMethod("getMediaServiceManager").invoke(null);
                    if (current == null) init.getMethod("setMediaServiceManager", services).invoke(null, services.getConstructor().newInstance());
                } catch (ReflectiveOperationException ignored) {
                    // not on this version
                }
            }
            mediaReady = true;
        }
        return MainLooper.context().getSystemService(MediaSessionManager.class);
    }

    /** The uid of [pkg] for the phone's own user, or -1. */
    static int uidOf(String pkg) {
        try {
            return MainLooper.context().getPackageManager().getPackageUid(pkg, 0);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * The app playing now: the media session that says it is playing (the shell may read them,
     * MEDIA_CONTENT_CONTROL), or else the app with a media player started. Null if none.
     */
    static String playingNow() {
        try {
            MediaSessionManager sessions = mediaSessions();
            if (sessions != null) {
                List<MediaController> list = sessions.getActiveSessions(null);
                for (MediaController mc : list) {
                    PlaybackState s = mc.getPlaybackState();
                    if (s != null && s.getState() == PlaybackState.STATE_PLAYING) return mc.getPackageName();
                }
            }
        } catch (Throwable t) {
            Log.i("the media sessions could not be read: " + t.getClass().getSimpleName());
        }
        try {
            Context c = MainLooper.context();
            AudioManager am = c.getSystemService(AudioManager.class);
            Method uidOf = AudioPlaybackConfiguration.class.getMethod("getClientUid");
            Method stateOf = AudioPlaybackConfiguration.class.getMethod("getPlayerState");
            for (AudioPlaybackConfiguration p : am.getActivePlaybackConfigurations()) {
                int usage = p.getAudioAttributes().getUsage();
                if (usage != AudioAttributes.USAGE_MEDIA && usage != AudioAttributes.USAGE_GAME) continue;
                if ((int) stateOf.invoke(p) != 2 /* PLAYER_STATE_STARTED */) continue;
                int uid = (int) uidOf.invoke(p);
                String[] pkgs = c.getPackageManager().getPackagesForUid(uid);
                if (pkgs != null && pkgs.length > 0) return pkgs[0];
            }
        } catch (Throwable t) {
            Log.i("the players could not be read: " + t.getClass().getSimpleName());
        }
        return null;
    }
}
