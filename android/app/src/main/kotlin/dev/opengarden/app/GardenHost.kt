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
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Invite
import dev.opengarden.core.JoinRequest
import dev.opengarden.core.Member
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * This phone's garden, for as long as the app runs. Everything it does is the core's [Member];
 * this is the Android around it: where the garden is kept, how the phone describes itself,
 * whether the person has allowed the local network, and finding other members by mDNS.
 */
class GardenHost(private val context: Context) {

    private val _state = MutableStateFlow(Member.State())
    val state: StateFlow<Member.State> = _state.asStateFlow()

    private val member = Member(
        object : Member.Platform {
            // Not backed up: the key is the membership, and a restored copy would be a second this-phone.
            override val folder: File get() = context.noBackupFilesDir

            override fun describe(id: String, joined: Long) = DeviceRecord(
                id = id,
                kind = DeviceKind.PHONE,
                name = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL,
                model = Build.MODEL,
                system = "Android ${Build.VERSION.RELEASE}",
                features = setOf("earbuds"),
                details = mapOf("joined" to joined.toString()),
            )

            // From Android 17 an app needs the person's say-so to talk to devices on the local network.
            override fun mayUseNetwork(): Boolean =
                Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

            override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery =
                Discovery(context, gardenId, selfId, port, found).also { it.start() }
        },
    ) { _state.value = it }

    /** Makes a new garden with this phone as its first device. */
    suspend fun start() = io { member.start() }

    /** Joins the garden of a scanned invite. The phone is a member from here on; linking follows. */
    suspend fun join(invite: Invite) = io { member.join(invite) }

    /** Lets in a device whose join request was scanned (a Mac). Throws if it can't be reached. */
    suspend fun admit(request: JoinRequest): DeviceRecord = io { member.admit(request) }

    /** Takes another device out of the garden. */
    suspend fun remove(id: String) = io { member.remove(id) }

    /** Takes this phone out of its garden and forgets the garden. */
    suspend fun leave() = io { member.leave() }

    /** The pairing code another phone scans to join, or null if this phone has no address to give. */
    suspend fun invite(): String? = io { member.invite() }

    /** The earbuds code knows these earbuds: they belong in the garden. */
    fun earbuds(known: List<Member.Earbuds>) = member.earbuds(known)

    /** Call when the person has just allowed nearby devices: finding and linking can begin. */
    fun allowed() = member.allowed()

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
}
