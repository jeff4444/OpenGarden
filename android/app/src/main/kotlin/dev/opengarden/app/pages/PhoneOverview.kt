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

import android.app.NotificationManager
import android.app.usage.StorageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.view.KeyEvent
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.OverviewSource
import dev.opengarden.core.pages.Playing
import dev.opengarden.core.pages.Ringer

/**
 * The side panel's facts: battery, storage, Android's version, the network, the ringer and what
 * is playing. All of it but what is playing needs nothing; that needs Notification access, the
 * only way Android lets an app see other apps' media sessions. Without it the page still learns
 * that something is playing, and play and pause still work, as media keys.
 *
 * Changes to the battery, the ringer, the network and what is playing go to the device services
 * as they happen, but only when a fact the page shows has changed.
 */
class PhoneOverview(private val phone: PhoneSources) : OverviewSource {

    private val context = phone.context
    private val audio = context.getSystemService(AudioManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(context, PagesListener::class.java)

    override fun abilities(): Set<String> = setOf(Abilities.RING, Abilities.MEDIA)

    override fun overview(): Overview {
        val (free, total) = storage()
        val (level, charging) = battery()
        return Overview(
            battery = level,
            charging = charging,
            storageFree = free,
            storageTotal = total,
            system = "Android ${Build.VERSION.RELEASE}",
            network = network(),
            ringer = when (audio.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> Ringer.SILENT
                AudioManager.RINGER_MODE_VIBRATE -> Ringer.VIBRATE
                else -> Ringer.RING
            },
            playing = playing(),
            at = System.currentTimeMillis(),
        )
    }

    override fun ring() = phone.ringing.start()

    override fun media(action: MediaAction) {
        val controller = controller()
        if (controller != null) {
            val controls = controller.transportControls
            when (action) {
                MediaAction.PLAY -> controls.play()
                MediaAction.PAUSE -> controls.pause()
                MediaAction.NEXT -> controls.skipToNext()
                MediaAction.PREVIOUS -> controls.skipToPrevious()
            }
        } else {
            // No Notification access: the same as pressing a headset's button.
            val code = when (action) {
                MediaAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
                MediaAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
                MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
                MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            }
            val now = SystemClock.uptimeMillis()
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        }
    }

    // ---- The facts ----

    private fun battery(): Pair<Int?, Boolean?> {
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null to null
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || (plugged && status == BatteryManager.BATTERY_STATUS_FULL)
        return (if (level >= 0 && scale > 0) level * 100 / scale else null) to charging
    }

    @Volatile private var storageAt = 0L
    @Volatile private var storageWas: Pair<Long?, Long?> = null to null

    /** Free and total, on the phone's own storage. Asked at most once a minute. */
    private fun storage(): Pair<Long?, Long?> {
        val now = SystemClock.elapsedRealtime()
        if (storageAt != 0L && now - storageAt < 60_000) return storageWas
        val stats = context.getSystemService(StorageStatsManager::class.java)
        // The storage manager's total is the size the phone is sold as (128 GB), not what is left after the system.
        val got: Pair<Long?, Long?> = runCatching { stats.getFreeBytes(StorageManager.UUID_DEFAULT) to stats.getTotalBytes(StorageManager.UUID_DEFAULT) }
            .getOrElse { runCatching { StatFs(Environment.getDataDirectory().path).let { it.availableBytes to it.totalBytes } }.getOrElse { null to null } }
        storageWas = got
        storageAt = now
        return got
    }

    private fun network(): Network {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return Network.NONE
        fun kind(caps: NetworkCapabilities): Network? = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Network.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Network.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Network.CELLULAR
            else -> null
        }
        kind(caps)?.let { return it }
        // A VPN: say what it runs over.
        @Suppress("DEPRECATION")
        return connectivity.allNetworks.asSequence()
            .mapNotNull { connectivity.getNetworkCapabilities(it) }
            .filter { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
            .mapNotNull(::kind)
            .firstOrNull() ?: Network.NONE
    }

    private fun accessAllowed(): Boolean =
        context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(listener)

    private fun activeSessions(): List<MediaController>? =
        if (!accessAllowed()) null else runCatching { sessions.getActiveSessions(listener) }.getOrNull()

    /** The session the page means: the one playing, else the latest paused one with something to say. */
    private fun controller(): MediaController? {
        val all = activeSessions() ?: return null
        return all.firstOrNull { it.playbackState?.state.let { s -> s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING } }
            ?: all.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED && it.metadata != null }
    }

    private fun playing(): Playing? {
        val controller = controller()
        if (controller == null) {
            // Without Notification access, all Android says is that something plays.
            return if (activeSessions() == null && audio.isMusicActive) Playing(output = output(), playing = true) else null
        }
        val meta = controller.metadata
        val state = controller.playbackState?.state
        fun text(key: String) = meta?.getString(key)?.takeIf { it.isNotBlank() }
        return Playing(
            title = text(MediaMetadata.METADATA_KEY_TITLE) ?: text(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            artist = text(MediaMetadata.METADATA_KEY_ARTIST) ?: text(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: text(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
            app = appName(controller.packageName),
            output = output(),
            playing = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING,
        )
    }

    private fun appName(app: String): String? = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(app, 0)).toString()
    }.getOrNull()

    /** Where it is heard: the earbuds' name, "headphones", or the phone's own speaker. */
    private fun output(): String {
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val wireless = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID)
        outputs.firstOrNull { it.type in wireless }?.productName?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        val wired = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
        return if (outputs.any { it.type in wired }) "headphones" else "its speaker"
    }

    // ---- Hearing changes ----

    @Volatile private var lastSent: Overview? = null

    /** Sends the overview if anything the page shows is different from what was last sent. */
    private fun changed() {
        val now = overview()
        val before = lastSent
        if (before != null && before.copy(at = 0) == now.copy(at = 0)) return
        lastSent = now
        phone.out.overviewChanged(now)
    }

    /** Level, plugged and status, the battery facts that matter: the broadcast comes for every change of voltage too. */
    private var batteryWas: Triple<Int, Int, Int>? = null
    private var networkWas: Network? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                val now = Triple(
                    intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                    intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
                    intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0),
                )
                if (now == batteryWas) return
                batteryWas = now
            }
            changed()
        }
    }

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) = networkMayHaveChanged()
        override fun onLost(network: android.net.Network) = networkMayHaveChanged()
    }

    private fun networkMayHaveChanged() {
        // Called for every change of signal strength: only a different kind of network matters.
        val now = network()
        if (now == networkWas) return
        networkWas = now
        changed()
    }

    internal fun listen() {
        phone.worker.post {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            }
            context.registerReceiver(receiver, filter, null, phone.worker, Context.RECEIVER_NOT_EXPORTED)
            runCatching { connectivity.registerDefaultNetworkCallback(networks, phone.worker) }
        }
        listenToSessions()
    }

    private var sessionsHeard = false
    private val watched = mutableMapOf<MediaSession, MediaController.Callback>()

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        watch(controllers.orEmpty())
        changed()
    }

    /** Listens to media sessions once Notification access allows it; stops if it is taken away. */
    internal fun listenToSessions() {
        phone.worker.post {
            val allowed = accessAllowed()
            if (allowed && !sessionsHeard) {
                runCatching {
                    sessions.addOnActiveSessionsChangedListener(sessionsChanged, listener, phone.worker)
                    sessionsHeard = true
                    watch(sessions.getActiveSessions(listener))
                }
            } else if (!allowed && sessionsHeard) {
                runCatching { sessions.removeOnActiveSessionsChangedListener(sessionsChanged) }
                sessionsHeard = false
                watch(emptyList())
            }
            changed()
        }
    }

    private fun watch(controllers: List<MediaController>) {
        val now = controllers.associateBy { MediaSession(it.sessionToken) }
        for ((session, callback) in watched.entries.toList()) {
            if (session !in now) {
                session.controller?.unregisterCallback(callback)
                watched.remove(session)
            }
        }
        for ((session, controller) in now) {
            if (session in watched) continue
            val callback = object : MediaController.Callback() {
                private var stateWas = controller.playbackState?.state
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    // Position updates come often; only a change of state is news.
                    if (state?.state == stateWas) return
                    stateWas = state?.state
                    changed()
                }
                override fun onMetadataChanged(metadata: MediaMetadata?) = changed()
                override fun onSessionDestroyed() = changed()
            }
            controller.registerCallback(callback, phone.worker)
            session.controller = controller
            watched[session] = callback
        }
    }

    /** A session, known by its token (controllers for one session are new objects each time). */
    private class MediaSession(val token: android.media.session.MediaSession.Token) {
        var controller: MediaController? = null
        override fun equals(other: Any?) = other is MediaSession && other.token == token
        override fun hashCode() = token.hashCode()
    }
}
