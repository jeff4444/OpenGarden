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

package dev.opengarden.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Debug builds only: sounds for the earbuds test rig (tools/rig), so a run can make this phone
 * play, or be on a call, without a person or a music app.
 *
 *     adb shell am broadcast -n dev.opengarden.dev/dev.opengarden.app.RigProbe --es what tone --ei hz 523 --ei ms 6000
 *     … --es what call --ei ms 20000    a made-up call: communication mode, with a voice-call tone
 *     … --es what stop                  ends either at once
 *
 * (two dashes before "es"/"ei"). The tone is media, as a player's would be, with a media session
 * that pause and play reach (hand-off pauses what plays when the earbuds are taken), and soft:
 * pulses at a tenth of full scale, so each device can have its own note and a person wearing the
 * earbuds hears which device has them.
 */
class RigProbe : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val what = intent.getStringExtra("what") ?: "tone"
        val hz = intent.getIntExtra("hz", 523).coerceIn(100, 2_000)
        val ms = intent.getIntExtra("ms", 6_000).coerceIn(200, 600_000)
        Log.i(TAG, "$what hz=$hz ms=$ms")
        when (what) {
            "tone" -> sound(context.applicationContext, hz, ms, call = false)
            "call" -> sound(context.applicationContext, hz, ms, call = true)
            // A notification's sound: not media, so not taken as the person playing something.
            "chime" -> sound(context.applicationContext, hz, ms, call = false, chime = true)
            // A feed's autoplay video: media its app keeps muted, after a moment unmuted at the start.
            "muted" -> sound(context.applicationContext, hz, ms, call = false, muted = true)
            // The person using the phone (screen on and unlocked), for [ms]: the lab phone stays locked.
            "using" -> RigUse.until = System.currentTimeMillis() + ms
            else -> stop()
        }
    }

    companion object {
        private const val TAG = "RigProbe"
        private const val RATE = 48_000
        private var playing: Thread? = null
        @Volatile private var stopping = false
        private var session: MediaSession? = null
        private var last: Triple<Int, Int, Boolean>? = null

        @Synchronized
        private fun stop() {
            stopping = true
            playing?.join(2_000)
            playing = null
            session?.setPlaybackState(state(PlaybackState.STATE_PAUSED))
        }

        private fun state(state: Int) = PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
            .setState(state, 0, 1f).build()

        /** A player's session, so pause and play from anywhere (hand-off, a stem press) reach the tone. */
        private fun session(context: Context): MediaSession = session ?: MediaSession(context, TAG).also { made ->
            made.setCallback(object : MediaSession.Callback() {
                override fun onPause() { Log.i(TAG, "told to pause"); stop() }
                override fun onStop() { Log.i(TAG, "told to stop"); stop() }
                override fun onPlay() {
                    Log.i(TAG, "told to play")
                    last?.let { (hz, ms, call) -> sound(context, hz, ms, call) }
                }
            }, Handler(Looper.getMainLooper()))
            made.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Rig tone").build())
            session = made
        }

        /** Sends the call's sound to a Bluetooth headset's hands-free side, if one is there and it isn't already. */
        private fun handsFree(audio: AudioManager) {
            runCatching {
                if (audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return
                val headset = audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ?: return
                Log.i(TAG, "call: to the headset's hands-free side: ${audio.setCommunicationDevice(headset)}")
            }
        }

        @Synchronized
        private fun sound(context: Context, hz: Int, ms: Int, call: Boolean, chime: Boolean = false, muted: Boolean = false) {
            stop()
            stopping = false
            last = Triple(hz, ms, call)
            if (!call && !chime) session(context).apply { isActive = true; setPlaybackState(state(PlaybackState.STATE_PLAYING)) }
            val audio = context.getSystemService(AudioManager::class.java)
            playing = Thread {
                val attributes = AudioAttributes.Builder()
                    .setUsage(if (call) AudioAttributes.USAGE_VOICE_COMMUNICATION else if (chime) AudioAttributes.USAGE_NOTIFICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(if (call) AudioAttributes.CONTENT_TYPE_SPEECH else if (chime) AudioAttributes.CONTENT_TYPE_SONIFICATION else AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val format = AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                val size = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2
                val track = AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
                    .setBufferSizeInBytes(size).setTransferMode(AudioTrack.MODE_STREAM).build()
                if (call) audio.mode = AudioManager.MODE_IN_COMMUNICATION
                track.play()
                Log.i(TAG, "${if (call) "call" else "tone"} started")
                val mutedFrom = SystemClock.elapsedRealtime() + 100
                // 0.6 s of the note, 0.4 s of silence, with soft edges; the track keeps running
                // through the silence, so the phone counts it as playing all along.
                val chunk = ShortArray(RATE / 50)
                var n = 0L
                val end = SystemClock.elapsedRealtime() + ms
                while (!stopping && SystemClock.elapsedRealtime() < end) {
                    for (i in chunk.indices) {
                        val inSecond = ((n + i) % RATE).toDouble() / RATE
                        val edge = min(1.0, min(inSecond / 0.02, (0.6 - inSecond) / 0.05)).coerceAtLeast(0.0)
                        chunk[i] = (sin(2 * PI * hz * (n + i) / RATE) * 0.1 * Short.MAX_VALUE * edge).toInt().toShort()
                    }
                    n += chunk.size
                    if (muted && SystemClock.elapsedRealtime() >= mutedFrom) track.setVolume(0f)
                    track.write(chunk, 0, chunk.size)
                    // What an app (not the shell) is told about playing players, for the rig's log.
                    if (n % RATE < chunk.size && n / RATE in 1L..3L) {
                        Log.i(TAG, "app view: music active ${audio.isMusicActive}; " +
                            audio.activePlaybackConfigurations.joinToString(" | ") { it.toString().substringBefore(", audioAttributes") })
                    }
                    // Like a real call app: its sound goes to a headset's hands-free side once
                    // there is one (Android leaves a call app's sound on the earpiece otherwise).
                    if (call && n % (RATE / 2) < chunk.size) handsFree(audio)
                }
                track.stop()
                track.release()
                if (call) {
                    runCatching { audio.clearCommunicationDevice() }
                    audio.mode = AudioManager.MODE_NORMAL
                }
                if (!stopping) session?.setPlaybackState(state(PlaybackState.STATE_STOPPED))
                Log.i(TAG, "${if (call) "call" else "tone"} ended")
            }.also { it.start() }
        }
    }
}
