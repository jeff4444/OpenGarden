/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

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
package me.kavishdevar.librepods.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import dev.opengarden.helper.HelperLink
import dev.opengarden.helper.HelperState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ComponentStatus

/**
 * Roadmap #13: the AirPods' own high-quality mic as the phone's microphone, for every app that
 * records (recorders, video, voice typing), while music keeps playing in stereo.
 *
 * Android only reaches the AirPods' mic through the call profile, which drops the music to call
 * quality and gives a narrow, phone-call sound. The AirPods also stream their mic over the link
 * OpenGarden already holds (AAC-ELD, 64 kHz mono, about 80 kbit/s, sound up to about 12 kHz), with
 * the music untouched. OpenGarden's helper (which, as the shell, may change where recordings come
 * from) puts a mix in place of the microphone while the AirPods are worn and playing on this phone;
 * when an app starts recording through it, this asks the AirPods for their mic, decodes it and
 * hands it to the helper, which plays it into the mix. Calls are left alone.
 */
object SystemMicrophone {
    private const val TAG = "SystemMicrophone"
    private const val PREF = "system_microphone"
    /** This feature's name among the AirPods mic's users (the recorder is another). */
    private const val USER = "android"
    /** The AirPods' mic, decoded. */
    const val RATE = 64_000
    /** The stream stays on this long after the last recording ends, so a quick next one starts at once. */
    private const val LINGER_MS = 10_000L
    /** No sound from the AirPods for this long while an app records: ask again, then give the phone's mic back. */
    private const val SILENT_MS = 2_500L
    /** After giving up, wait this long before putting the AirPods back in. */
    private const val GIVE_UP_MS = 30_000L

    enum class HelperStatus { NOT_SET_UP, NOT_RUNNING, READY }

    data class State(
        val enabled: Boolean = false,
        val helper: HelperStatus = HelperStatus.NOT_RUNNING,
        /** AirPods are connected to this phone. */
        val airPods: Boolean = false,
        /** At least one bud is in an ear. */
        val worn: Boolean = false,
        /** Their sound is with this phone (not another device with only a link here). */
        val here: Boolean = false,
        /** A call, or an app that chose it, is using the AirPods' call mic: this steps aside. */
        val callMic: Boolean = false,
        /** The helper has the AirPods in as the microphone. */
        val inPlace: Boolean = false,
        /** An app is recording through them now. */
        val recording: Boolean = false,
        /** The AirPods' mic is streaming. */
        val streaming: Boolean = false,
        /** Gave the phone's mic back because no sound came; trying again soon. */
        val gaveUp: Boolean = false,
        val failed: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var context: Context? = null
    private var findAirPods: () -> AppleDevice? = { null }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var loop: Job? = null
    private var link: HelperLink? = null

    private var inPlaceFor: AppleDevice? = null
    private var failures = 0
    private var retryAt = 0L
    private var gaveUpAt = 0L

    private var streamingFor: AppleDevice? = null
    private var frameJob: Job? = null
    private var decoder: EldDecoder? = null
    private var streamStartedAt = 0L
    private var lastWantedAt = 0L
    private var askedAgain = false
    @Volatile private var lastFrameAt = 0L

    /** Called once by the service: [findAirPods] gives the connected AirPods, if any. */
    fun init(context: Context, findAirPods: () -> AppleDevice?) {
        if (loop != null) return
        this.context = context.applicationContext
        this.findAirPods = findAirPods
        val enabled = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(PREF, false)
        _state.update { it.copy(enabled = enabled) }
        link = HelperLink.of(context).also { helper ->
            helper.onMicChanged = { wake.trySend(Unit) }
            scope.launch { helper.state.collect { wake.trySend(Unit) } }
        }
        // An app choosing the AirPods' call mic, or a call starting, has this step aside at once.
        context.getSystemService(AudioManager::class.java)?.let { audio ->
            val now = java.util.concurrent.Executor { it.run() }
            runCatching { audio.addOnCommunicationDeviceChangedListener(now) { wake.trySend(Unit) } }
            runCatching { audio.addOnModeChangedListener(now) { wake.trySend(Unit) } }
        }
        loop = scope.launch {
            while (isActive) {
                runCatching { tick() }.onFailure { Log.e(TAG, "tick failed", it) }
                withTimeoutOrNull(if (_state.value.enabled) 1000L else 3000L) { wake.receive() }
            }
        }
    }

    fun setEnabled(on: Boolean) {
        context?.getSharedPreferences("settings", Context.MODE_PRIVATE)?.edit()?.putBoolean(PREF, on)?.apply()
        failures = 0
        retryAt = 0
        gaveUpAt = 0
        _state.update { it.copy(enabled = on, failed = false, gaveUp = false) }
        wake.trySend(Unit)
    }

    /** Re-checks everything now (the settings screen calls this when it opens). */
    fun refresh() {
        wake.trySend(Unit)
    }

    private suspend fun tick() {
        val ctx = context ?: return
        val link = link ?: return
        val now = SystemClock.elapsedRealtime()
        val helper = when (link.state.value) {
            is HelperState.Running -> HelperStatus.READY
            HelperState.NotSetUp, HelperState.WaitingForCode, HelperState.Pairing, is HelperState.Failed -> HelperStatus.NOT_SET_UP
            else -> HelperStatus.NOT_RUNNING
        }
        val airPods = findAirPods()
        val worn = airPods != null && airPods.state.value.componentState.any { it.status == ComponentStatus.IN_EAR }
        val here = airPods != null && soundHere(ctx, airPods)
        val callMic = callMicInUse(ctx)
        val gaveUp = gaveUpAt != 0L && now - gaveUpAt < GIVE_UP_MS
        val want = _state.value.enabled && helper == HelperStatus.READY && airPods != null && worn && here && !callMic && !gaveUp

        val placed = inPlaceFor
        if (placed != null && (!want || placed != airPods || !link.micUp)) {
            Log.i(TAG, when {
                !link.micUp -> "the helper's microphone went away"
                callMic -> "the AirPods' call mic is in use (a call, or an app chose it); stepping aside"
                else -> "giving apps the phone's own mic back"
            })
            stopStream()
            link.micOff()
            inPlaceFor = null
        }
        if (want && inPlaceFor == null && now >= retryAt && airPods != null) {
            if (link.micOn(RATE)) {
                inPlaceFor = airPods
                failures = 0
                Log.i(TAG, "the AirPods are the phone's microphone")
            } else {
                failures++
                retryAt = now + (5_000L shl failures.coerceAtMost(4)).coerceAtMost(60_000L)
                Log.w(TAG, "couldn't put the AirPods in as the microphone (attempt $failures)")
            }
        }

        // The AirPods' mic streams while an app records through it, and a little after.
        val device = inPlaceFor
        if (device != null && link.micWanted) {
            lastWantedAt = now
            startStream(device)
        } else if (streamingFor != null && (device == null || now - lastWantedAt > LINGER_MS)) {
            stopStream()
        }

        // An app records but no sound is coming: ask the AirPods again once, then give the phone's
        // mic back rather than leave the app recording silence.
        if (streamingFor != null && link.micWanted) {
            val heardAt = maxOf(lastFrameAt, streamStartedAt)
            if (now - heardAt > SILENT_MS) {
                if (!askedAgain) {
                    askedAgain = true
                    streamStartedAt = now
                    Log.w(TAG, "no sound from the AirPods' mic; asking again")
                    streamingFor?.reopenMicrophone()
                } else {
                    Log.w(TAG, "still no sound from the AirPods' mic; giving the phone's mic back for now")
                    gaveUpAt = now
                    stopStream()
                    link.micOff()
                    inPlaceFor = null
                }
            }
        }

        _state.update {
            it.copy(
                helper = helper,
                airPods = airPods != null,
                worn = worn,
                here = here,
                callMic = callMic,
                inPlace = inPlaceFor != null,
                recording = inPlaceFor != null && link.micWanted,
                streaming = streamingFor != null,
                gaveUp = gaveUpAt != 0L && now - gaveUpAt < GIVE_UP_MS,
                failed = failures > 0,
            )
        }
    }

    private fun startStream(device: AppleDevice) {
        if (streamingFor == device) return
        val link = link ?: return
        val decoding = EldDecoder()
        val leveller = Leveller(RATE)
        decoder = decoding
        streamingFor = device
        streamStartedAt = SystemClock.elapsedRealtime()
        lastFrameAt = 0L
        askedAgain = false
        // Listening before asking, so the first sound isn't missed.
        frameJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            device.microphoneFrames.collect { frame ->
                lastFrameAt = SystemClock.elapsedRealtime()
                runCatching {
                    decoding.decode(frame.accessUnit) { pcm ->
                        leveller.process(pcm)
                        link.micSound(pcm)
                    }
                }
            }
        }
        val asked = device.openMicrophone(USER)
        Log.i(TAG, "an app is recording; asked the AirPods for their mic: $asked")
    }

    private suspend fun stopStream() {
        val device = streamingFor ?: return
        streamingFor = null
        device.closeMicrophone(USER)
        frameJob?.cancelAndJoin()
        frameJob = null
        decoder?.let { runCatching { it.close() } }
        decoder = null
        Log.i(TAG, "stopped the AirPods' mic")
    }

    /**
     * A call, or an app that asked for it (Recorder does, when Bluetooth headphones are on), has the
     * AirPods in call mode. Then their high-quality stream doesn't run, and the app should get what
     * it asked for: the AirPods' call mic, untouched.
     */
    private fun callMicInUse(ctx: Context): Boolean = runCatching {
        val audio = ctx.getSystemService(AudioManager::class.java)
        audio.mode != AudioManager.MODE_NORMAL || audio.communicationDevice?.type.let {
            it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }.getOrDefault(false)

    /** Android is sending sound to these AirPods now: this phone has them, not just a link to them. */
    private fun soundHere(ctx: Context, device: AppleDevice): Boolean = runCatching {
        ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) &&
                it.address.equals(device.macAddress.value, ignoreCase = true)
        }
    }.getOrDefault(false)
}
