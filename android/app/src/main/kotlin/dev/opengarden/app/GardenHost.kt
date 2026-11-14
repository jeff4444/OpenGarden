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

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Garden
import dev.opengarden.core.Invite
import dev.opengarden.core.Join
import dev.opengarden.core.JoinRequest
import dev.opengarden.core.Node
import dev.opengarden.core.Registry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * This phone's garden, for as long as the app runs: it keeps the garden on disk, runs the
 * [Node] that links to other members, finds them on the network, and tells the screens what
 * there is to show. All the rules are in the core; this is the Android around them.
 */
class GardenHost(private val context: Context) {

    /** What the screens need to know, as it changes. */
    data class State(
        /** Null until the saved garden has been read; then whether this phone is in one. */
        val inGarden: Boolean? = null,
        val selfId: String = "",
        val devices: List<DeviceRecord> = emptyList(),
        /** Members this phone is linked to right now. */
        val linked: Set<String> = emptySet(),
        /** When each member was last linked, by this phone's clock. */
        val lastHere: Map<String, Long> = emptyMap(),
    ) {
        val self: DeviceRecord? get() = devices.firstOrNull { it.id == selfId }
    }

    /** Earbuds this phone is paired with, as the earbuds code knows them. */
    data class Earbuds(val address: String, val name: String, val model: String, val details: Map<String, String> = emptyMap())

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    // One thing at a time: every change to the garden happens on this.
    private val turn = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + turn)

    // Not backed up: the key is the membership, and a restored copy would be a second this-phone.
    private val gardenFile = File(context.noBackupFilesDir, "garden.json")
    private val seenFile = File(context.noBackupFilesDir, "garden-seen.json")

    private var garden: Garden? = null
    private var node: Node? = null
    private var discovery: Discovery? = null
    private var lastHere = HashMap<String, Long>()
    /** Where the device whose invite was scanned is, until this phone has linked to it once. */
    private var inviter: Pair<List<String>, Int>? = null

    private val events = object : Node.Events {
        override fun linksChanged(linked: Set<String>) {
            scope.launch {
                val now = System.currentTimeMillis()
                // Stamp both those here now and those that just left.
                for (id in linked + _state.value.linked) lastHere[id] = now
                if (linked.isNotEmpty()) inviter = null
                // One member a line: its id, a space, when it was last here.
                runCatching { seenFile.writeText(lastHere.entries.joinToString("\n") { "${it.key} ${it.value}" }) }
                publish()
            }
        }

        override fun devicesChanged(changed: List<DeviceRecord>) {
            scope.launch {
                val garden = garden ?: return@launch
                if (garden.registry.removed(garden.selfId)) {
                    // Another device took this phone out of the garden.
                    forget()
                } else {
                    save()
                    publish()
                }
            }
        }
    }

    init {
        scope.launch {
            runCatching {
                seenFile.readLines().forEach { line ->
                    val (id, at) = line.split(' ')
                    lastHere[id] = at.toLong()
                }
            }
            val saved = runCatching { gardenFile.readText() }.getOrNull()?.let(Garden::load)
            if (saved != null) {
                garden = saved
                refreshSelf(saved)
                open(saved)
            }
            publish()
            // A link that dropped while the other member is still there is made again from here.
            while (isActive) {
                delay(RETRY_EVERY_MS)
                reach()
            }
        }
    }

    /** Makes a new garden with this phone as its first device. */
    suspend fun start() = withContext(turn) {
        if (garden != null) return@withContext
        val made = Garden.start(describe(Registry.newDeviceId(), joined = System.currentTimeMillis()))
        garden = made
        save()
        open(made)
        publish()
    }

    /** Joins the garden of a scanned invite. The phone is a member from here on; linking follows. */
    suspend fun join(invite: Invite) = withContext(turn) {
        if (garden != null) return@withContext
        val joined = Garden.join(invite, describe(Registry.newDeviceId(), joined = System.currentTimeMillis()))
        garden = joined
        inviter = invite.hosts to invite.port
        save()
        open(joined)
        publish()
        reach()
    }

    /** Lets in a device whose join request was scanned (a Mac). Throws if it can't be reached. */
    suspend fun admit(request: JoinRequest): DeviceRecord = withContext(turn) {
        val garden = checkNotNull(garden) { "not in a garden" }
        val node = checkNotNull(node)
        val record = Join.admit(request, garden, node.port)
        // It was just here, even if the link proper takes a moment more.
        lastHere[record.id] = System.currentTimeMillis()
        save()
        node.announce(listOf(record))
        publish()
        record
    }

    /** Takes another device out of the garden. */
    suspend fun remove(id: String) = withContext(turn) {
        val garden = garden ?: return@withContext
        val gone = garden.registry.remove(id) ?: return@withContext
        save()
        node?.announce(listOf(gone))
        publish()
    }

    /** Takes this phone out of its garden and forgets the garden. */
    suspend fun leave() = withContext(turn) {
        val garden = garden ?: return@withContext
        garden.registry.remove(garden.selfId)?.let { gone ->
            node?.announce(listOf(gone))
            delay(300) // let the goodbye leave before the links close
        }
        forget()
    }

    /** The pairing code another phone scans to join, or null if this phone has no address to give. */
    suspend fun invite(): String? = withContext(turn) {
        val garden = garden ?: return@withContext null
        val self = garden.self ?: return@withContext null
        val port = node?.port?.takeIf { it != 0 } ?: return@withContext null
        val hosts = addresses().ifEmpty { return@withContext null }
        Invite.create(garden.key, self, hosts, port).encode()
    }

    /** The earbuds code knows these earbuds; put them in the garden, or update how they're described. */
    fun earbuds(known: List<Earbuds>) {
        scope.launch {
            val garden = garden ?: return@launch
            val changed = known.mapNotNull { buds ->
                val old = garden.registry.find(buds.address)
                val described = old != null && old.name == buds.name && old.model == buds.model && old.details == buds.details
                // Once another member has described them better (a model, say), don't overwrite with less.
                if (described || (old != null && buds.model.isEmpty() && old.model.isNotEmpty())) return@mapNotNull null
                garden.registry.put(
                    DeviceRecord(id = buds.address, kind = DeviceKind.EARBUDS, name = buds.name, model = buds.model, bluetoothAddress = buds.address, details = buds.details),
                )
            }
            if (changed.isEmpty()) return@launch
            save()
            node?.announce(changed)
            publish()
        }
    }

    /** Call when the person has just allowed nearby devices: finding and linking can begin. */
    fun allowed() {
        scope.launch {
            garden?.let(::discover)
            reach()
        }
    }

    private fun open(garden: Garden) {
        node = Node(garden, events).also { it.start(Node.DEFAULT_PORT) }
        discover(garden)
    }

    private fun discover(garden: Garden) {
        val node = node ?: return
        if (discovery != null || !mayUseNetwork()) return
        discovery = Discovery(context, garden.key.id, garden.selfId, node.port) { id, hosts, port -> node.found(id, hosts, port) }.also { it.start() }
    }

    /** Tries everyone this phone knows the whereabouts of and isn't linked to. */
    private fun reach() {
        val node = node ?: return
        if (!mayUseNetwork()) return
        inviter?.let { (hosts, port) -> Thread { node.connect(hosts, port) }.start() }
        val linked = node.linked()
        discovery?.known()?.forEach { (id, where) -> if (id !in linked) node.found(id, where.first, where.second) }
    }

    private fun forget() {
        discovery?.stop()
        discovery = null
        node?.close()
        node = null
        garden = null
        inviter = null
        lastHere.clear()
        gardenFile.delete()
        seenFile.delete()
        publish()
    }

    private fun save() {
        val garden = garden ?: return
        runCatching {
            val fresh = File(gardenFile.parentFile, gardenFile.name + ".new")
            fresh.writeText(garden.save())
            if (!fresh.renameTo(gardenFile)) error("couldn't replace the saved garden")
        }.onFailure { Log.e(TAG, "couldn't save the garden", it) }
    }

    private fun publish() {
        val garden = garden
        _state.value = if (garden == null) {
            State(inGarden = false)
        } else {
            State(true, garden.selfId, garden.registry.devices(), node?.linked() ?: emptySet(), HashMap(lastHere))
        }
    }

    /** The phone's name or Android version may have changed since it last described itself. */
    private fun refreshSelf(garden: Garden) {
        val old = garden.self ?: return
        val now = describe(old.id, joined = old.details["joined"]?.toLongOrNull() ?: System.currentTimeMillis())
        if (now.copy(updatedAt = old.updatedAt, updatedBy = old.updatedBy) != old) {
            garden.describe(now)
            save()
        }
    }

    private fun describe(id: String, joined: Long) = DeviceRecord(
        id = id,
        kind = DeviceKind.PHONE,
        name = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL,
        model = Build.MODEL,
        system = "Android ${Build.VERSION.RELEASE}",
        features = setOf("earbuds"),
        details = mapOf("joined" to joined.toString()),
    )

    /** From Android 17 an app needs the person's say-so to talk to devices on the local network. */
    private fun mayUseNetwork(): Boolean =
        Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    /** This phone's addresses on local networks, Wi-Fi first. */
    private fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private companion object {
        const val TAG = "GardenHost"
        const val RETRY_EVERY_MS = 30_000L
    }
}
