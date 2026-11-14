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

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dev.opengarden.core.Member
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Finding the garden's other members on the Wi-Fi network, with Android's own Bonjour/mDNS. This
 * phone announces itself as "_opengarden._tcp" with its garden's id and its own (neither gives
 * the key away), and reports each other member of the same garden it hears.
 */
class Discovery(
    context: Context,
    private val gardenId: String,
    private val selfId: String,
    private val port: Int,
    private val onFound: (deviceId: String, hosts: List<String>, port: Int) -> Unit,
) : Member.Discovery {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    private val name = NAME_PREFIX + selfId.take(12)
    private val known = ConcurrentHashMap<String, Pair<List<String>, Int>>()
    @Volatile private var running = false

    /** Members heard so far and where they were, for trying again after a link drops. */
    override fun known(): Map<String, Pair<List<String>, Int>> = known.toMap()

    private val registration = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) {}
        override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { Log.w(TAG, "couldn't announce this phone: $error") }
        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
    }

    private val browsing = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, error: Int) { Log.w(TAG, "couldn't look for members: $error") }
        override fun onStopDiscoveryFailed(type: String, error: Int) {}
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onServiceFound(info: NsdServiceInfo) {
            if (info.serviceName == name || !info.serviceName.startsWith(NAME_PREFIX)) return
            resolve(info, triesLeft = 3)
        }
    }

    fun start() {
        if (running) return
        running = true
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = TYPE
            port = this@Discovery.port
            setAttribute("g", gardenId)
            setAttribute("d", selfId)
        }
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration) }
            .onFailure { Log.w(TAG, "couldn't announce this phone", it) }
        runCatching { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, browsing) }
            .onFailure { Log.w(TAG, "couldn't look for members", it) }
    }

    override fun close() {
        if (!running) return
        running = false
        runCatching { nsd.unregisterService(registration) }
        runCatching { nsd.stopServiceDiscovery(browsing) }
        known.clear()
    }

    @Suppress("DEPRECATION") // The replacement keeps a callback open per member; one answer is all that's needed.
    private fun resolve(info: NsdServiceInfo, triesLeft: Int) {
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                if (running && triesLeft > 1) executor.execute {
                    Thread.sleep(500)
                    resolve(info, triesLeft - 1)
                }
            }

            override fun onServiceResolved(resolved: NsdServiceInfo) {
                val garden = resolved.attributes["g"]?.toString(Charsets.UTF_8)
                val device = resolved.attributes["d"]?.toString(Charsets.UTF_8)
                if (!running || garden != gardenId || device == null || device == selfId) return
                val addresses = if (Build.VERSION.SDK_INT >= 34) resolved.hostAddresses else listOfNotNull(resolved.host)
                // IPv4 first: an IPv6 link-local address is no use without knowing which network it is on.
                val hosts = addresses.filter { it is Inet4Address || !it.isLinkLocalAddress }
                    .sortedBy { if (it is Inet4Address) 0 else 1 }
                    .mapNotNull { it.hostAddress }
                if (hosts.isEmpty()) return
                known[device] = hosts to resolved.port
                onFound(device, hosts, resolved.port)
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) nsd.resolveService(info, executor, listener) else nsd.resolveService(info, listener)
        }
    }

    private companion object {
        const val TAG = "GardenDiscovery"
        const val TYPE = "_opengarden._tcp"
        const val NAME_PREFIX = "OpenGarden-"
    }
}
