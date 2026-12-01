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

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * What Android says about a pair of earbuds' sound on this phone, for hand-off's health checks:
 * whether the Bluetooth link is up, whether their music (A2DP) and call (hands-free) profiles are
 * connected, and whether they are the phone's sound output. Holds the two profile proxies for as
 * long as the service runs, so a look costs nothing. Every answer is null when Android won't say.
 */
@SuppressLint("MissingPermission")
class AudioLinks(private val context: Context) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val audio = context.getSystemService(AudioManager::class.java)
    @Volatile private var a2dp: BluetoothA2dp? = null
    @Volatile private var headset: BluetoothHeadset? = null

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dp = proxy as? BluetoothA2dp
                BluetoothProfile.HEADSET -> headset = proxy as? BluetoothHeadset
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dp = null
                BluetoothProfile.HEADSET -> headset = null
            }
        }
    }

    init {
        runCatching { adapter?.getProfileProxy(context, listener, BluetoothProfile.A2DP) }
        runCatching { adapter?.getProfileProxy(context, listener, BluetoothProfile.HEADSET) }
    }

    /** The Bluetooth link (ACL) to [device] is up. Android hides this; null when it won't say. */
    fun linkUp(device: BluetoothDevice): Boolean? = runCatching {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
    }.getOrNull()

    /** Their music profile is connected here; null before Android has given the proxy. */
    fun musicUp(device: BluetoothDevice): Boolean? = a2dp?.let { runCatching { it.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED }.getOrNull() }

    /** Their call profile is connected here; null before Android has given the proxy. */
    fun callsUp(device: BluetoothDevice): Boolean? = headset?.let { runCatching { it.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED }.getOrNull() }

    /** Their sound is connected here: the music profile, or in a call ([onCall]) the call one. */
    fun soundUp(device: BluetoothDevice, onCall: Boolean): Boolean? {
        val music = musicUp(device)
        val calls = if (onCall) callsUp(device) else null
        return when {
            music == true || calls == true -> true
            music == null && calls == null -> null
            else -> false
        }
    }

    /**
     * Android sends this phone's sound to them now. Android lists only the active A2DP device as an
     * output, so their being listed is their being the output; in a call, the hands-free one.
     */
    fun outputHere(device: BluetoothDevice, onCall: Boolean): Boolean? = runCatching {
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || (onCall && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)) &&
                it.address.equals(device.address, ignoreCase = true)
        }
    }.getOrNull()

    /**
     * Makes [device] the active music device. Android keeps that to itself (BLUETOOTH_PRIVILEGED):
     * false when it refuses, and the caller then reconnects the music profile, which makes the
     * newest device the active one.
     */
    fun makeActive(device: BluetoothDevice): Boolean {
        val proxy = a2dp ?: return false
        return runCatching {
            proxy.javaClass.getMethod("setActiveDevice", BluetoothDevice::class.java).invoke(proxy, device) as? Boolean ?: false
        }.getOrDefault(false)
    }

    fun close() {
        a2dp?.let { proxy -> runCatching { adapter?.closeProfileProxy(BluetoothProfile.A2DP, proxy) } }
        headset?.let { proxy -> runCatching { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy) } }
        a2dp = null
        headset = null
    }
}
