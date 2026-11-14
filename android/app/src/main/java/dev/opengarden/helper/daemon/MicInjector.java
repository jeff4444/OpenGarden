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
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The AirPods' mic as the phone's microphone (roadmap #13). Registers an audio policy whose mix
 * takes the place of the microphone for anything recording with the ordinary presets (recorders,
 * video, voice typing), and plays into it what the app sends: the AirPods' mic, decoded. Only the
 * shell may do this (it holds MODIFY_AUDIO_ROUTING); an app cannot.
 *
 * Android offers the mix as an input only while something plays into it, and moves recordings
 * onto it (and off it) as that starts and stops. So nothing plays while idle (no wakelock, no
 * audio thread): a recording starts on the phone's own mic, the app is told, the AirPods' sound
 * starts coming, and Android moves the recording over to it, about half a second in. If the sound
 * stops coming, the track stops and the recording goes back to the phone's mic by itself.
 *
 * Calls (VOICE_COMMUNICATION) are left alone: they use the AirPods' call mic as they always have.
 * Nothing here touches the real microphone; while the policy is in place, apps hear only what the
 * app sends, and the moment it goes they hear the phone's own mic again.
 */
final class MicInjector {
    interface Listener {
        /** Something started or stopped recording through the mix. */
        void wanted(boolean on);
    }

    /** What the apps are given: Android converts from the AirPods' rate to this. */
    private static final int MIX_RATE = 48_000;
    /** Sound waiting to be played into the mix, at most; older blocks are dropped first. */
    private static final int QUEUE_BLOCKS = 24;
    /** No sound for this long: stop playing into the mix, so Android hands recordings back to the phone's mic. */
    private static final long IDLE_MS = 600;
    /**
     * A recording still on another mic this long after the sound started coming chose that mic
     * itself (an app's own choice of device comes before any policy; Recorder does this), so it's
     * left alone and doesn't keep the AirPods' mic on.
     */
    private static final long PINNED_MS = 1500;

    private static final int[] PRESETS = {
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_PERFORMANCE,
    };

    private static Handler handler;

    private final Listener listener;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_BLOCKS);
    private AudioManager audio;
    private Object policy;
    private Class<?> policyClass;
    private AudioTrack track;
    private Thread writer;
    private AudioManager.AudioRecordingCallback callback;
    private volatile boolean running;
    private boolean wanted;
    private Handler on;
    /** Since when sound has been playing into the mix (uptime), or 0. */
    private volatile long playingSince;
    /** Recordings (by session) not on the mix, since when; and those that chose their own mic. */
    private final java.util.Map<Integer, Long> offMixSince = new java.util.HashMap<>();
    private final java.util.Set<Integer> pinned = new java.util.HashSet<>();
    private final Runnable recheck = () -> {
        if (running && audio != null) check(audio.getActiveRecordingConfigurations());
    };

    MicInjector(Listener listener) {
        this.listener = listener;
    }

    /**
     * One thread for audio's callbacks, made the process's main looper: Android's audio classes
     * look for one, and this process never had any.
     */
    private static synchronized Handler handler() throws InterruptedException {
        if (handler != null) return handler;
        CountDownLatch up = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            Looper.prepareMainLooper();
            handler = new Handler(Looper.myLooper());
            up.countDown();
            Looper.loop();
        }, "mic-looper");
        t.setDaemon(true);
        t.start();
        up.await();
        return handler;
    }

    /** Puts the mix in place, ready for sound at [rate] Hz. False if Android wouldn't have it. */
    boolean start(int rate) {
        try {
            Handler h = handler();
            final Exception[] failed = new Exception[1];
            CountDownLatch done = new CountDownLatch(1);
            h.post(() -> {
                try {
                    setUp(rate, h);
                } catch (Exception e) {
                    failed[0] = e;
                }
                done.countDown();
            });
            if (!done.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timed out");
            if (failed[0] != null) throw failed[0];
            return true;
        } catch (Throwable t) {
            Log.i("the microphone mix could not be made: " + t.getClass().getSimpleName() + " " + t.getMessage());
            stop();
            return false;
        }
    }

    private void setUp(int rate, Handler h) throws Exception {
        on = h;
        Context context = ShellContext.get();
        audio = context.getSystemService(AudioManager.class);

        // Attributes that say "captured with this preset" (a hidden setter).
        Method preset;
        try {
            preset = AudioAttributes.Builder.class.getMethod("setCapturePreset", int.class);
        } catch (NoSuchMethodException e) {
            preset = AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class);
        }
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        int matchCapturePreset = ruleClass.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null);
        int roleInjector = ruleClass.getField("MIX_ROLE_INJECTOR").getInt(null);
        Object rb = ruleBuilderClass.getConstructor().newInstance();
        ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(rb, roleInjector);
        Method addRule = ruleBuilderClass.getMethod("addMixRule", int.class, Object.class);
        for (int p : PRESETS) {
            AudioAttributes.Builder ab = new AudioAttributes.Builder();
            preset.invoke(ab, p);
            addRule.invoke(rb, matchCapturePreset, ab.build());
        }
        Object rule = ruleBuilderClass.getMethod("build").invoke(rb);

        AudioFormat mixFormat = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(MIX_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mb = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mb, mixFormat);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mb, mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null));
        Object mix = mixBuilderClass.getMethod("build").invoke(mb);

        policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object pb = policyBuilderClass.getConstructor(Context.class).newInstance(context);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(pb, mix);
        policyBuilderClass.getMethod("setLooper", Looper.class).invoke(pb, h.getLooper());
        Object built = policyBuilderClass.getMethod("build").invoke(pb);
        int result = (int) AudioManager.class.getMethod("registerAudioPolicy", policyClass).invoke(audio, built);
        if (result != 0) throw new IllegalStateException("registerAudioPolicy said " + result);
        policy = built;

        // Android's own way into the mix, for the attributes that aim a track at it; then a track
        // of our own with them at the AirPods' rate, which Android converts as it plays.
        AudioTrack source = (AudioTrack) policyClass.getMethod("createAudioTrackSource", mixClass).invoke(policy, mix);
        AudioAttributes into = source.getAudioAttributes();
        source.release();
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(into)
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(min, rate / 10 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) throw new IllegalStateException("the track wasn't made");

        running = true;
        queue.clear();
        final AudioTrack to = track;
        writer = new Thread(() -> {
            boolean playing = false;
            while (running) {
                try {
                    byte[] block = queue.poll(IDLE_MS, TimeUnit.MILLISECONDS);
                    if (block == null) {
                        if (playing) {
                            playing = false;
                            playingSince = 0;
                            to.pause();
                            to.flush();
                            Log.i("no sound from the AirPods; recordings go back to the phone's mic");
                        }
                        continue;
                    }
                    if (!playing) {
                        playing = true;
                        to.play();
                        playingSince = android.os.SystemClock.uptimeMillis();
                        Log.i("the AirPods' sound is coming; recordings move to it");
                        // See which recordings moved, once they have had the time to.
                        Handler hh = on;
                        if (hh != null) hh.postDelayed(recheck, PINNED_MS + 100);
                    }
                    to.write(block, 0, block.length);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable t) {
                    Log.i("writing to the microphone mix failed: " + t.getClass().getSimpleName());
                    return;
                }
            }
        }, "mic-writer");
        writer.setDaemon(true);
        writer.start();

        callback = new AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                check(configs);
            }
        };
        audio.registerAudioRecordingCallback(callback, h);
        check(audio.getActiveRecordingConfigurations());
        Log.i("the AirPods are the microphone (" + rate + " Hz into " + MIX_RATE + ")");
    }

    /**
     * Whether anything is recording that the mix takes (from the phone's mic until the AirPods'
     * sound comes, then from the mix); tells the listener when that changes.
     */
    private void check(List<AudioRecordingConfiguration> configs) {
        long time = android.os.SystemClock.uptimeMillis();
        long since = playingSince;
        boolean now = false;
        boolean again = false;
        java.util.Set<Integer> active = new java.util.HashSet<>();
        for (AudioRecordingConfiguration c : configs) {
            if (c.isClientSilenced() || !taken(c.getClientAudioSource())) continue;
            int session = c.getClientAudioSessionId();
            active.add(session);
            if (pinned.contains(session)) continue;
            AudioDeviceInfo from = c.getAudioDevice();
            int type = from == null ? -1 : from.getType();
            // It chose the AirPods' call mic itself: that is what it gets.
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET) continue;
            if (type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX || since == 0) {
                offMixSince.remove(session);
            } else {
                Long seen = offMixSince.get(session);
                if (seen == null) offMixSince.put(session, time);
                long from0 = Math.max(since, seen == null ? time : seen);
                if (time - from0 >= PINNED_MS) {
                    pinned.add(session);
                    Log.i(who(c) + " chose its own mic; leaving it be");
                    continue;
                }
                again = true;
            }
            now = true;
        }
        pinned.retainAll(active);
        offMixSince.keySet().retainAll(active);
        if (again && on != null) {
            on.removeCallbacks(recheck);
            on.postDelayed(recheck, PINNED_MS + 100);
        }
        if (now == wanted) return;
        wanted = now;
        Log.i(now ? "an app is recording through the AirPods" : "nothing is recording through the AirPods");
        try {
            listener.wanted(now);
        } catch (Throwable ignored) {
        }
    }

    /** The recording app's package (a hidden getter; the shell may read it), for the log. */
    private static String who(AudioRecordingConfiguration c) {
        try {
            return String.valueOf(AudioRecordingConfiguration.class.getMethod("getClientPackageName").invoke(c));
        } catch (Throwable t) {
            return "an app";
        }
    }

    private static boolean taken(int source) {
        for (int p : PRESETS) if (p == source) return true;
        return false;
    }

    /** Sound for the mix: 16-bit mono at the rate [start] was given. */
    void write(byte[] pcm) {
        if (!running) return;
        while (!queue.offer(pcm)) queue.poll(); // behind: drop the oldest, so it never lags
    }

    /** Takes the mix away; apps hear the phone's own mic again. */
    void stop() {
        running = false;
        Thread w = writer;
        writer = null;
        if (w != null) w.interrupt();
        try {
            if (callback != null && audio != null) audio.unregisterAudioRecordingCallback(callback);
        } catch (Throwable ignored) {
        }
        callback = null;
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.stop();
            } catch (Throwable ignored) {
            }
            t.release();
        }
        Object p = policy;
        policy = null;
        if (p != null) {
            try {
                AudioManager.class.getMethod("unregisterAudioPolicy", policyClass).invoke(audio, p);
                Log.i("the phone's own mic is back");
            } catch (Throwable e) {
                Log.i("the microphone mix could not be removed: " + e.getClass().getSimpleName());
            }
        }
        queue.clear();
        wanted = false;
        playingSince = 0;
        Handler hh = on;
        if (hh != null) hh.removeCallbacks(recheck);
    }
}
