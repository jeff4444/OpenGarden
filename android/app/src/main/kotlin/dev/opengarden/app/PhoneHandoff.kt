/*
    OpenGarden - your devices, one garden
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

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.media.AudioManager
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import dev.opengarden.core.Beacon
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Handoff
import dev.opengarden.core.HandoffChannel
import dev.opengarden.core.HandoffEngine
import dev.opengarden.core.Repair
import dev.opengarden.core.Trouble
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.data.apple.AccessoryState
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.utils.MediaController
import java.util.UUID

/**
 * Hand-off on this phone: AirPods move, by themselves, to the device the person is using.
 *
 * The core's [HandoffEngine] decides, the same one the Mac runs, so the two can't disagree
 * about the rules. This is the phone around it: what it sees of the AirPods and of the phone
 * goes in about ten times a second, what the engine asks for is carried out by the earbuds
 * service ([Phone]), and what it says about the AirPods goes to the garden over its links and,
 * for members this phone has no link to, as a Bluetooth beacon.
 *
 * Each pair of AirPods the phone knows has an engine of its own.
 */
@SuppressLint("MissingPermission")
class PhoneHandoff(private val context: Context, private val garden: GardenHost, private val scope: CoroutineScope, private val phone: Phone) {

    /** What only the earbuds service sees and can do. */
    interface Phone {
        /** The AirPods this phone is paired with. */
        fun airPods(): List<AppleDevice>

        /**
         * This phone has the keys to read [device]'s broadcasts: whether they're about, worn, and
         * which device has them. The AirPods hand them over on connecting; until then another
         * member may have shared them in the garden.
         */
        fun recognises(device: AppleDevice): Boolean

        /** How long ago their own broadcast was last heard; null if never. */
        fun heardAgo(device: AppleDevice): Long?

        /** They are connected to this phone. */
        fun here(device: AppleDevice): Boolean

        /** Both are in their case, or the person disconnected them: leave them alone. */
        fun leftAlone(device: AppleDevice): Boolean

        /** The screen is on and unlocked: the nearest thing to "this phone is being used". */
        fun inUse(): Boolean

        /** The screen is on at all. */
        fun screenOn(): Boolean

        /** The phone is ringing or in a call. */
        fun onCall(): Boolean

        /** Connects [device] and makes it the sound output; with [resume], carries on what was paused for it. [done] says whether they came. */
        fun bringOver(device: AppleDevice, resume: Boolean, done: (Boolean) -> Unit)

        /** Disconnects [device] from this phone, without holding it disconnected. */
        fun letGo(device: AppleDevice)

        // For hand-off's health checks (see HandoffEngine.Seen): null when Android won't say.

        /** The Bluetooth link (ACL) to [device] is up. */
        fun linkUp(device: AppleDevice): Boolean? = null

        /** Their sound is connected here: A2DP, or in a call hands-free. */
        fun audioUp(device: AppleDevice): Boolean? = null

        /** They are this phone's sound output now. */
        fun outputHere(device: AppleDevice): Boolean? = null

        /** The AirPods' own control channel is open. */
        fun controlUp(device: AppleDevice): Boolean? = null

        /** Puts right one missing piece of the connection to [device] ([Repair]); returns at once. */
        fun repair(device: AppleDevice, what: Repair) {}
    }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** One pair of AirPods: its engine, and this phone's voice about it. */
    private inner class Pair(val device: AppleDevice) {
        /** The AirPods' id in the garden: their address, as every member writes it. */
        val address: String = device.macAddress.value.uppercase()
        private var saying: UUID? = null
        private var voice: AdvertiseCallback? = null
        /** What was last seen and said, for [report]. */
        @Volatile var seen: HandoffEngine.Seen? = null
        @Volatile var said: Beacon.State? = null

        private val hands: HandoffEngine.Hands = object : HandoffEngine.Hands {
            override fun take() {
                scope.launch(Dispatchers.Main) {
                    // Hold what is playing until they are here, so it doesn't start on the phone's speaker.
                    val resume = MediaController.mediaPlaying
                    if (resume) {
                        MediaController.pausedWhileTakingOver = true
                        MediaController.sendPause(force = true)
                    }
                    phone.bringOver(device, resume) { came -> engine.takeEnded(came) }
                }
            }

            override fun release() {
                scope.launch(Dispatchers.IO) { phone.letGo(device) }
            }

            override fun pause() {
                scope.launch(Dispatchers.Main) { MediaController.sendPause(force = true) }
            }

            override fun quiet(on: Boolean) = this@PhoneHandoff.quiet(on)

            override fun say(state: Beacon.State?) {
                said = state
                channel.say(address, state, engine.ownTag, engine.chosen, engine.onCall)
                // "Away" can go on for hours with the phone in a pocket, and nothing waits on it.
                beacon(state?.let { garden.member.beacon(address, it) }, slow = state == Beacon.State.AWAY)
            }

            override fun note(text: String) = log(text)

            override fun repair(what: Repair) {
                scope.launch(Dispatchers.IO) { phone.repair(device, what) }
            }

            override fun resume() {
                scope.launch(Dispatchers.Main) { MediaController.sendPlay(force = true) }
            }

            override fun trouble(trouble: Trouble?) = troubleNotice.show(address, trouble)
        }

        val engine: HandoffEngine = HandoffEngine(DeviceKind.PHONE, hands, wanted())

        fun wanted(): Handoff.Settings {
            val chosen = device.settings.value
            return Handoff.Settings(
                switchOnPlay = chosen.connectOnMediaWhenAccessoryIdle,
                takeFromBusy = chosen.takeWhenOtherPlaying,
                follow = chosen.followDeviceInUse,
                // "Connect when no other device is connected": worn, with no device holding them.
                connectWhenFree = chosen.alwaysConnectWhenAccessoryDisconnected,
            )
        }

        /** Broadcasts [uuid], which is one thing this phone says about these AirPods; null stops. */
        @Synchronized
        fun beacon(uuid: UUID?, slow: Boolean = false) {
            if (uuid == saying) return
            val advertiser = adapter?.bluetoothLeAdvertiser
            voice?.let { old -> runCatching { advertiser?.stopAdvertising(old) } }
            voice = null
            saying = null
            if (uuid == null || advertiser == null) return
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(if (slow) AdvertiseSettings.ADVERTISE_MODE_BALANCED else AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .setTimeout(0)
                .build()
            // One 128-bit service UUID and nothing else: all a Mac can broadcast, so all anyone says.
            val data = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false).addServiceUuid(ParcelUuid(uuid)).build()
            val started = object : AdvertiseCallback() {
                override fun onStartFailure(errorCode: Int) {
                    Log.w(TAG, "the beacon couldn't start: error $errorCode")
                }
            }
            runCatching {
                advertiser.startAdvertising(settings, data, started)
                voice = started
                saying = uuid
            }.onFailure { Log.w(TAG, "the beacon couldn't start", it) }
        }
    }

    private val pairs = HashMap<String, Pair>()

    /** What hand-off did and why, kept on the phone: adb shell run-as <app id> cat no_backup/handoff.log */
    private val file = dev.opengarden.core.HandoffLog(java.io.File(context.noBackupFilesDir, "handoff.log"))

    /** Writes [text] to the log and the hand-off log file. The earbuds service says here what it does with the AirPods' sound, too. */
    fun log(text: String) {
        Log.i(TAG, text)
        file.write(text)
    }

    private val channel: HandoffChannel = HandoffChannel(garden.member) { from, kind, about, state, tag, chosen, call ->
        synchronized(pairs) { pairs[about] }?.engine?.heard(from, kind, state, System.currentTimeMillis(), tag, chosen, call)
    }

    // Since when the phone has been out of the person's hands.
    private var lastInUse = System.currentTimeMillis()
    // When a media player was first seen in Android's list, this time round (0: none listed).
    private var listedSince = 0L

    // Says how to let this phone recognise the AirPods, when that's why they can't come.
    private val connectOnce = ConnectOnceNotice(context)

    // Says what hand-off couldn't put right by itself, with a tap to try again.
    private val troubleNotice = HandoffTroubleNotice(context)

    // The garden key, and the five minutes, this phone's beacons were last made for.
    private var sayingWith = ""

    init {
        garden.member.add(channel)
        scope.launch(Dispatchers.Default) {
            while (isActive) {
                val lively = runCatching { tick() }.onFailure { Log.w(TAG, "hand-off tick failed", it) }.getOrDefault(false)
                // In a pocket with nothing playing there is nothing to be quick about.
                delay(if (lively) 100 else 1_000)
            }
        }
    }

    /**
     * A bud of [device] just came out of the case, or they were just found nearby out of it, with no
     * other device: hand-off's turns (the same on every device) decide which one connects them.
     */
    fun outOfCase(device: AppleDevice) {
        val pair = synchronized(pairs) { pairs.getOrPut(device.macAddress.value.uppercase()) { Pair(device) } }
        pair.engine.outOfCase(System.currentTimeMillis())
    }

    /** The person asked to try again, from a notice about the AirPods at [address]. */
    fun tryAgain(address: String) {
        synchronized(pairs) { pairs[address.uppercase()] }?.engine?.tryAgain(System.currentTimeMillis())
    }

    /**
     * The AirPods' broadcast says another device has [device]'s sound: this phone may have a link
     * to them, but their sound isn't its to switch on by itself.
     */
    fun soundElsewhere(device: AppleDevice): Boolean =
        synchronized(pairs) { pairs[device.macAddress.value.uppercase()] }?.engine?.namedElsewhere == true

    /** Stops saying anything and listening; the service is going away. */
    fun close() {
        synchronized(pairs) { pairs.values.toList() }.forEach { it.beacon(null) }
        listen(emptyMap(), force = true)
        quiet(false)
        channel.close()
    }

    /** One look at everything, for every pair. True if it is worth looking again soon. */
    private fun tick(): Boolean {
        val now = System.currentTimeMillis()
        val inUse = phone.inUse() || now < RigUse.until
        if (inUse) lastInUse = now
        // While hand-off has muted the phone (waiting to take the AirPods, so the song doesn't play on
        // the speaker meanwhile), Android leaves the muted player out of the list MediaController
        // watches: "playing" went off, the engine unmuted, it came back on, and so on every tick, so
        // the wait restarted forever, the volume pumped and the AirPods never came. Android's own
        // "music active" stays true through the mute.
        // A feed's autoplay video starts with its sound up for a moment, then its app mutes it and
        // Android drops it from the list: on the 10 Pro (2 Dec) Reddit's took the AirPods while Jeff
        // scrolled, since a sound the person starts needs only 150 ms. So a player counts once it has
        // stayed listed for [PLAYER_SETTLES], and as soon as it leaves the list, whatever the callbacks say.
        val listed = MediaController.mediaPlaying && MediaController.mediaListedNow()
        listedSince = if (!listed) 0L else listedSince.takeIf { it != 0L } ?: now
        val playing = (listed && now - listedSince >= PLAYER_SETTLES) || (quieted && audio.isMusicActive)
        val onCall = phone.onCall()
        val known = phone.airPods()

        val current = synchronized(pairs) {
            pairs.keys.retainAll(known.map { it.macAddress.value.uppercase() }.toSet())
            known.map { device -> pairs.getOrPut(device.macAddress.value.uppercase()) { Pair(device) } }
        }
        for (pair in current) {
            val device = pair.device
            pair.engine.settings = pair.wanted()
            pair.engine.me = garden.member.state.selfId
            val state = device.state.value
            val seen = HandoffEngine.Seen(
                here = phone.here(device),
                // Left alone, they are as good as not there.
                heardEarbudsAgo = if (phone.leftAlone(device)) null else phone.heardAgo(device),
                worn = state.componentState.any { it.status == ComponentStatus.IN_EAR },
                hostState = hostState(device),
                playing = playing,
                sinceTouched = if (inUse) 0 else now - lastInUse,
                callHere = onCall,
                // What counts as playing here is media already (a player's or a game's sound, not a
                // notification's: see MediaController), so it may take at once when just started.
                media = playing,
                // Who the AirPods' broadcast says has them, when this phone can read it.
                holder = state.holderTag.takeIf { it.length == 6 },
                // For the health checks: whether "here" is really here.
                linkUp = phone.linkUp(device),
                audioUp = phone.audioUp(device),
                outputHere = phone.outputHere(device),
                controlUp = phone.controlUp(device),
                quieted = quieted,
            )
            pair.seen = seen
            pair.engine.tick(seen, now)
            // Something plays here and the AirPods are elsewhere, but this phone can't tell they're
            // about or worn, so hand-off can't ask for them: say what to do rather than nothing.
            if (playing && !seen.here && !phone.recognises(device)) connectOnce.needed(device.metadata.value.name)
            else if (seen.here || phone.recognises(device)) connectOnce.notNeeded()
        }

        // A new garden key, or the next five minutes, makes new beacons: say this phone's again.
        // (What it listens for is worked out below each time.)
        val keyId = garden.member.state.keyId + "/" + Beacon.window()
        if (keyId != sayingWith) {
            sayingWith = keyId
            for (pair in current) pair.engine.sayAgain()
        }

        // Members this phone has no link to are heard by their beacons, while there is a reason to listen.
        // A health check counting down (worn AirPods nobody has, a take being checked) looks often too.
        val lively = phone.screenOn() || playing || listed || onCall || current.any { it.engine.watching }
        val wanted = HashMap<UUID, Heard>()
        if (lively) for (pair in current) for ((uuid, said) in garden.member.beacons(pair.address)) wanted[uuid] = Heard(pair, said.first, said.second)
        listen(wanted)
        return lively
    }

    /**
     * What the AirPods' host is doing, as the byte they broadcast: flags, of which bit 0 is media
     * playing and bit 1 a call; zero is no host at all. Before the byte is known, the nearest
     * thing to the state they name.
     */
    private fun hostState(device: AppleDevice): Int {
        val state = device.state.value
        return when {
            state.accessoryStateByte >= 0 -> state.accessoryStateByte
            state.state == AccessoryState.Disconnected -> 0x00
            state.state == AccessoryState.Call -> 0x06
            state.state == AccessoryState.Music -> 0x05
            else -> 0x04
        }
    }

    // Whether the phone's own sound is off because the engine asked, and not because the person muted it.
    @Volatile private var quieted = false

    /** Keeps what plays here from sounding on the phone's speaker while the AirPods are on their way. */
    @Synchronized
    private fun quiet(on: Boolean) {
        if (on == quieted) return
        if (on) {
            if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) return
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        } else {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        }
        quieted = on
    }

    private class Heard(val pair: Pair, val member: String, val state: Beacon.State)

    private var listeningFor: Map<UUID, Heard> = emptyMap()
    private var ear: ScanCallback? = null
    private var listenedAt = 0L

    /** Listens for exactly these beacons; none stops listening. */
    @Synchronized
    private fun listen(wanted: Map<UUID, Heard>, force: Boolean = false) {
        if (wanted.keys == listeningFor.keys && !force) return
        // Android refuses an app that starts scanning more than five times in thirty seconds.
        val since = SystemClock.elapsedRealtime() - listenedAt
        if (wanted.isNotEmpty() && since < 7_000 && !force) return
        val scanner = adapter?.bluetoothLeScanner
        ear?.let { old -> runCatching { scanner?.stopScan(old) } }
        ear = null
        listeningFor = emptyMap()
        if (wanted.isEmpty() || scanner == null) return
        val heard = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val said = result.scanRecord?.serviceUuids?.firstNotNullOfOrNull { wanted[it.uuid] } ?: return
                val kind = garden.state.value.devices.firstOrNull { it.id == said.member }?.kind ?: DeviceKind.MAC
                said.pair.engine.heard(said.member, kind, said.state, System.currentTimeMillis())
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "couldn't listen for beacons: error $errorCode")
            }
        }
        val filters = wanted.keys.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        runCatching {
            scanner.startScan(filters, settings, heard)
            ear = heard
            listeningFor = wanted
            listenedAt = SystemClock.elapsedRealtime()
        }.onFailure { Log.w(TAG, "couldn't listen for beacons", it) }
    }

    /** A line about each pair for a debugging command: what it sees, says and last decided, then the log's last lines. Nothing private. */
    fun report(): String = synchronized(pairs) { pairs.values.toList() }.joinToString("\n", postfix = "\n" + file.tail(12).joinToString("\n")) { pair ->
        val holder = pair.engine.holding(System.currentTimeMillis())
        val seen = pair.seen
        val sees = if (seen == null) "not looked yet" else listOf(
            if (seen.here) "here" else "not here",
            seen.heardEarbudsAgo?.let { "heard ${it / 1000} s ago" } ?: "not heard (or left alone)",
            if (seen.worn) "worn" else "not worn",
            "host 0x%02x".format(seen.hostState),
            if (seen.playing) "playing here" else "silent here",
            "touched ${seen.sinceTouched / 1000} s ago",
            seen.linkUp?.let { "link ${if (it) "up" else "down"}" },
            seen.audioUp?.let { "sound ${if (it) "connected" else "not connected"}" },
            seen.outputHere?.let { if (it) "the output" else "not the output" },
            seen.controlUp?.let { "control ${if (it) "up" else "down"}" },
        ).filterNotNull().joinToString(", ")
        "AirPods: $sees; this phone says ${pair.said ?: "nothing"}; " +
            (holder?.let { "a member says ${it.second}" } ?: "no member says it holds them") + "; last: ${pair.engine.last.ifEmpty { "nothing yet" }}" +
            (pair.engine.trouble?.let { "; telling the person: ${it.title(DeviceKind.PHONE)}" } ?: "")
    }

    private companion object {
        const val TAG = "PhoneHandoff"
        /** A muted feed video is listed for about 0.4 s (6a, 2 Dec); a song plays on. */
        const val PLAYER_SETTLES = 500L
    }
}

/**
 * The rig (RigProbe, in debug builds) can say the person is using this phone, which a locked lab
 * phone can't otherwise show. Release builds never set it.
 */
internal object RigUse {
    @Volatile var until = 0L
}
