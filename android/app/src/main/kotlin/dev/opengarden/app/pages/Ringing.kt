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

package dev.opengarden.app.pages

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R

/**
 * "Ring": a loud sound to find the phone, asked for from another device's page. It plays on the
 * alarm stream at full volume, so it sounds through silent mode and vibrate, and stops from its
 * notification, when the phone is unlocked, or by itself after a few minutes.
 */
class Ringing(private val phone: PhoneSources) {

    private val context = phone.context
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val vibrator = context.getSystemService(VibratorManager::class.java).defaultVibrator
    private val notifications = context.getSystemService(NotificationManager::class.java)

    private var player: MediaPlayer? = null
    private var tones: ToneGenerator? = null
    private var volumeBefore: Int? = null
    private var unlocked: BroadcastReceiver? = null

    private val enough = Runnable { end() }
    private val beep: Runnable = object : Runnable {
        override fun run() {
            tones?.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 900)
            main.postDelayed(this, 1_400)
        }
    }

    val ringing: Boolean get() = player != null || tones != null

    fun start() {
        main.post { begin() }
    }

    fun stop() {
        main.post { end() }
    }

    private fun begin() {
        val canStop = phone.granted(Manifest.permission.POST_NOTIFICATIONS) && notifications.areNotificationsEnabled()
        main.removeCallbacks(enough)
        main.postDelayed(enough, if (canStop) RING_MS else RING_WITHOUT_NOTIFICATION_MS)
        if (ringing) return
        Log.i(PhoneSources.TAG, "ringing")

        volumeBefore = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        // The alarm sound, else the ringtone, through the settings' own copies (readable by any app).
        player = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE).firstNotNullOfOrNull { type ->
            runCatching {
                MediaPlayer().apply {
                    try {
                        setAudioAttributes(attributes)
                        setDataSource(context, RingtoneManager.getDefaultUri(type))
                        isLooping = true
                        prepare()
                        start()
                    } catch (e: Exception) {
                        release()
                        throw e
                    }
                }
            }.getOrNull()
        }
        if (player == null) {
            // No sound set, or it can't be read: beeps, on the same stream.
            Log.w(PhoneSources.TAG, "ring: no alarm sound would play, beeping instead")
            tones = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME) }.getOrNull()
            main.post(beep)
        }
        runCatching {
            vibrator.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 700, 500), 0),
                VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM),
            )
        }

        if (canStop) notifications.notify(NOTIFICATION, notification())
        // Picking the phone up and unlocking it is the surest sign it has been found.
        unlocked = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = end()
        }.also { context.registerReceiver(it, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_NOT_EXPORTED) }
    }

    private fun end() {
        main.removeCallbacks(enough)
        main.removeCallbacks(beep)
        if (!ringing) return
        Log.i(PhoneSources.TAG, "ringing stopped")
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        tones?.release()
        tones = null
        runCatching { vibrator.cancel() }
        volumeBefore?.let { runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) } }
        volumeBefore = null
        notifications.cancel(NOTIFICATION)
        unlocked?.let { runCatching { context.unregisterReceiver(it) } }
        unlocked = null
    }

    private fun notification(): Notification {
        if (notifications.getNotificationChannel(CHANNEL) == null) {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, "Ringing to find this phone", NotificationManager.IMPORTANCE_HIGH).apply {
                    // The sound is the ring itself.
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
        val stop = PendingIntent.getBroadcast(context, 0, Intent(context, RingStopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle("Ringing so you can find this phone")
            .setContentText("Tap to stop.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(stop)
            .setDeleteIntent(stop)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private companion object {
        const val CHANNEL = "ring"
        const val NOTIFICATION = 0x6f67_0001
        /** As long as a phone rings to be found, like Find Hub's. */
        const val RING_MS = 5 * 60 * 1000L
        /** Without a notification there is nothing to press to stop it: ring for less. */
        const val RING_WITHOUT_NOTIFICATION_MS = 60 * 1000L
    }
}

/** The ringing notification's Stop. */
class RingStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as LibrePodsApplication).garden.pages.ringing.stop()
    }
}
