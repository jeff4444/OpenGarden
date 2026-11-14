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

import dev.opengarden.core.Member
import dev.opengarden.core.toHex
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.PixelBudsDevice

/**
 * What the garden is told about earbuds this phone is paired with: their address (which is their
 * id in the garden), their name, and what picks their picture. The earbuds service says this
 * while it runs, so the garden knows a phone's earbuds whether or not the app is open.
 */
fun describedForGarden(device: Device<*, *, *>): Member.Earbuds {
    var model = ""
    var details = emptyMap<String, String>()
    when (device) {
        is AppleDevice -> {
            val known = device.metadata.value.model
            if (known != AirPodsModel.UNKNOWN) model = AirPodsSpecs.getSpec(known).name
            details = airPodsKeys(device.state.value as AppleState)
        }
        is PixelBudsDevice -> {
            val meta = device.metadata.value
            model = meta.modelName
            meta.sku?.let { details = mapOf("colour" to it.toString()) }
        }
    }
    return Member.Earbuds(device.macAddress.value, device.metadata.value.name, model, details)
}

/**
 * What lets another member tell these AirPods' broadcasts from anyone else's: their identity key
 * ("irk"), which they gave this phone. A Mac's own Bluetooth recognises AirPods it is paired with;
 * a Windows PC can't ask the AirPods for the key, so it learns it from the garden.
 */
fun airPodsKeys(state: AppleState): Map<String, String> =
    state.magicKeys[MagicKeyType.IRK]?.let { mapOf("irk" to it.toHex()) } ?: emptyMap()
