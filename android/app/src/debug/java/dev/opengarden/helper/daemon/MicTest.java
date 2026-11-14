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
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Debug builds only: can the helper, which runs as the shell, put its own audio where other
 * apps' microphones read from? (Roadmap #13: the AirPods' studio-quality mic for every app.)
 *
 *   CLASSPATH=$(pm path dev.opengarden.dev | head -1 | cut -d: -f2) app_process / dev.opengarden.helper.daemon.MicTest inject 20
 *     registers an audio policy that feeds a 440 Hz tone to anything recording from the mic, for 20 s
 *   ... MicTest record 3
 *     records 3 s from the mic and says how loud it was and how much of it is 440 Hz
 */
public final class MicTest {
    private static final int RATE = 48_000;

    public static void main(String[] args) throws Exception {
        String what = args.length > 0 ? args[0] : "record";
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        Looper.prepareMainLooper();
        Context context = ShellContext.get();
        System.out.println("context: " + context.getPackageName() + " uid " + android.os.Process.myUid());
        double freq = args.length > 2 ? Double.parseDouble(args[2]) : 440;
        int sourceRate = args.length > 3 ? Integer.parseInt(args[3]) : RATE;
        if (what.equals("beep")) beep(context, seconds, freq);
        else if (what.equals("inject")) inject(context, seconds, freq, sourceRate);
        else record(context, seconds, freq);
        System.exit(0);
    }


    static void inject(Context context, int seconds, double freq, int sourceRate) throws Exception {
        // Attributes that say "captured with the MIC preset" (hidden API).
        AudioAttributes.Builder ab = new AudioAttributes.Builder();
        Method preset;
        try { preset = AudioAttributes.Builder.class.getMethod("setCapturePreset", int.class); }
        catch (NoSuchMethodException e) { preset = AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class); }
        preset.invoke(ab, MediaRecorder.AudioSource.MIC);
        AudioAttributes micAttributes = ab.build();

        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        int matchCapturePreset = ruleClass.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null);
        int roleInjector = ruleClass.getField("MIX_ROLE_INJECTOR").getInt(null);
        Object rb = ruleBuilderClass.getConstructor().newInstance();
        ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(rb, roleInjector);
        ruleBuilderClass.getMethod("addMixRule", int.class, Object.class).invoke(rb, matchCapturePreset, micAttributes);
        Object rule = ruleBuilderClass.getMethod("build").invoke(rb);

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        int loopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null);
        Object mb = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mb, format);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mb, loopBack);
        Object mix = mixBuilderClass.getMethod("build").invoke(mb);

        Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object pb = policyBuilderClass.getConstructor(Context.class).newInstance(context);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(pb, mix);
        policyBuilderClass.getMethod("setLooper", Looper.class).invoke(pb, Looper.getMainLooper());
        Object policy = policyBuilderClass.getMethod("build").invoke(pb);

        AudioManager am = context.getSystemService(AudioManager.class);
        int result = (int) AudioManager.class.getMethod("registerAudioPolicy", policyClass).invoke(am, policy);
        System.out.println("registerAudioPolicy: " + result + (result == 0 ? " (registered)" : " (refused)"));
        if (result != 0) return;
        try {
            AudioTrack track = (AudioTrack) policyClass.getMethod("createAudioTrackSource", mixClass).invoke(policy, mix);
            System.out.println("track source: " + track.getSampleRate() + " Hz, channels " + track.getChannelCount() + ", state " + track.getState());
            if (sourceRate != RATE) {
                // A track of our own at another rate, aimed at the same mix: Android converts.
                AudioAttributes attributes = track.getAudioAttributes();
                track.release();
                track = new AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sourceRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setBufferSizeInBytes(sourceRate / 5)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                System.out.println("own track: " + track.getSampleRate() + " Hz, state " + track.getState() + ", attributes " + attributes);
            }
            track.play();
            short[] buf = new short[sourceRate / 50];
            long n = 0;
            long end = System.currentTimeMillis() + seconds * 1000L;
            while (System.currentTimeMillis() < end) {
                for (int i = 0; i < buf.length; i++, n++) buf[i] = (short) (Math.sin(2 * Math.PI * freq * n / sourceRate) * 12000);
                track.write(buf, 0, buf.length);
            }
            track.stop();
            track.release();
        } finally {
            AudioManager.class.getMethod("unregisterAudioPolicy", policyClass).invoke(am, policy);
            System.out.println("unregistered");
        }
    }

    /** A tone from the phone's own speaker (not the headphones), as a known sound for a mic to hear. */
    static void beep(Context context, int seconds, double freq) throws Exception {
        AudioManager am = context.getSystemService(AudioManager.class);
        android.media.AudioDeviceInfo speaker = null;
        for (android.media.AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
            if (d.getType() == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) speaker = d;
        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(RATE)
                .build();
        System.out.println("speaker " + (speaker != null) + ", routed " + track.setPreferredDevice(speaker));
        track.play();
        short[] buf = new short[RATE / 50];
        long n = 0;
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            // freq 0: white noise instead of a tone.
            for (int i = 0; i < buf.length; i++, n++)
                buf[i] = (short) (freq > 0 ? Math.sin(2 * Math.PI * freq * n / RATE) * 20000 : (noise.nextDouble() * 2 - 1) * 16000);
            track.write(buf, 0, buf.length);
        }
        track.stop();
        track.release();
    }

    private static final java.util.Random noise = new java.util.Random(1);

    static void record(Context context, int seconds, double freq) throws Exception {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec = new AudioRecord.Builder()
                .setContext(context)
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(Math.max(min, RATE))
                .build();
        System.out.println("recorder state " + rec.getState());
        rec.startRecording();
        short[] all = new short[RATE * seconds];
        int got = 0;
        while (got < all.length) {
            int r = rec.read(all, got, Math.min(4096, all.length - got));
            if (r <= 0) break;
            got += r;
        }
        rec.stop();
        rec.release();
        // What it heard, for listening to or measuring off the phone.
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.FileOutputStream("/data/local/tmp/mictest.wav"))) {
            java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes()).putInt(36 + got * 2).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16)
                    .putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16)
                    .put("data".getBytes()).putInt(got * 2);
            out.write(h.array());
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(got * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < got; i++) b.putShort(all[i]);
            out.write(b.array());
        }
        double sum = 0;
        for (int i = 0; i < got; i++) sum += (double) all[i] * all[i];
        double rms = Math.sqrt(sum / Math.max(1, got));
        StringBuilder line = new StringBuilder(String.format("recorded %d samples: rms %.0f; share at", got, rms));
        // The tone, and where it would land if a rate were mixed up (48 vs 64 kHz either way).
        for (double f : new double[] {freq, freq * 0.75, freq * 4 / 3}) {
            double re = 0, im = 0;
            for (int i = 0; i < got; i++) {
                double phase = 2 * Math.PI * f * i / RATE;
                re += all[i] * Math.cos(phase);
                im += all[i] * Math.sin(phase);
            }
            double tone = 2 * Math.sqrt(re * re + im * im) / Math.max(1, got) / Math.sqrt(2);
            line.append(String.format(" %.0f Hz %.0f%%", f, rms > 0 ? 100 * tone / rms : 0));
        }
        System.out.println(line);
        // Second by second: how loud, and how much of it the tone.
        for (int sec = 0; sec * RATE < got; sec++) {
            int from = sec * RATE, to = Math.min(got, from + RATE);
            double ss = 0, re = 0, im = 0;
            for (int i = from; i < to; i++) {
                ss += (double) all[i] * all[i];
                double phase = 2 * Math.PI * freq * i / RATE;
                re += all[i] * Math.cos(phase);
                im += all[i] * Math.sin(phase);
            }
            double r = Math.sqrt(ss / (to - from));
            double tone = 2 * Math.sqrt(re * re + im * im) / (to - from) / Math.sqrt(2);
            System.out.printf("  second %d: rms %.0f, tone %.0f%%%n", sec, r, r > 0 ? 100 * tone / r : 0);
        }
    }
}
