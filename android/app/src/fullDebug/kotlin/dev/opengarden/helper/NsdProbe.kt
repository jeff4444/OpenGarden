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

package dev.opengarden.helper

import android.app.Activity
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.util.Log
import dev.opengarden.helper.adb.WirelessHelper
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Debug builds only: whether one app's mDNS service is found by another app on the same phone,
 * as an app posing as Wireless debugging would be (security #1). Logs under NsdProbe.
 *
 *   adb shell am start -n <app>/dev.opengarden.helper.NsdProbe --es what advertise
 *       a made-up _adb-tls-connect._tcp service from this app, on a port it listens on; logs
 *       whoever connects and the first bytes they send. Stays until --es what stop.
 *   adb shell am start -n <app>/dev.opengarden.helper.NsdProbe --es what find
 *       every _adb-tls-connect._tcp this app finds in 8 s, resolved, with whether it is on this phone.
 */
class NsdProbe : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val nsd = getSystemService(NsdManager::class.java)
        when (intent.getStringExtra("what")) {
            "advertise" -> advertise(nsd)
            "stop" -> {
                registered?.let { runCatching { nsd.unregisterService(it) } }
                registered = null
                runCatching { server?.close() }
                Log.i(TAG, "stopped")
            }
            "find" -> find(nsd)
        }
        finish()
    }

    private fun advertise(nsd: NsdManager) {
        if (registered != null) {
            Log.i(TAG, "already advertising")
            return
        }
        val socket = ServerSocket(0).also { server = it }
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.soTimeout = 5_000
                    val first = ByteArray(64)
                    val n = runCatching { client.getInputStream().read(first) }.getOrDefault(-1)
                    Log.i(TAG, "connection from ${client.inetAddress.hostAddress}: ${if (n > 0) first.copyOf(n).joinToString(" ") { "%02x".format(it) } else "nothing"}")
                    runCatching { client.close() }
                }
            }
        }
        val info = NsdServiceInfo().apply {
            serviceName = "adb-OGFAKE-probe"
            serviceType = WirelessHelper.CONNECT_SERVICE
            port = socket.localPort
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "advertising ${info.serviceName} on port ${socket.localPort}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                Log.i(TAG, "couldn't advertise: $error")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "no longer advertising")
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        registered = listener
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun find(nsd: NsdManager) {
        val mine = WirelessHelper.localAddressesForProbe()
        val seen = mutableListOf<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(seen) { seen += info }
            }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(type: String) {
                Log.i(TAG, "looking for $type")
            }
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, error: Int) {
                Log.i(TAG, "couldn't look: $error")
            }
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        }
        nsd.discoverServices(WirelessHelper.CONNECT_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
        thread(isDaemon = true) {
            Thread.sleep(8_000)
            runCatching { nsd.stopServiceDiscovery(listener) }
            val found = synchronized(seen) { seen.toList() }
            Log.i(TAG, "found ${found.size}: ${found.joinToString { it.serviceName }}")
            for (info in found) {
                val done = java.util.concurrent.CountDownLatch(1)
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val addresses = resolved.hostAddresses
                        Log.i(TAG, "${resolved.serviceName}: port ${resolved.port}, ${addresses.joinToString { it.hostAddress ?: "?" }}, on this phone: ${addresses.any { it in mine }}")
                        done.countDown()
                    }
                    override fun onResolveFailed(failed: NsdServiceInfo, error: Int) {
                        Log.i(TAG, "${failed.serviceName}: couldn't resolve ($error)")
                        done.countDown()
                    }
                })
                done.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    companion object {
        private const val TAG = "NsdProbe"
        private var registered: NsdManager.RegistrationListener? = null
        private var server: ServerSocket? = null
    }
}
