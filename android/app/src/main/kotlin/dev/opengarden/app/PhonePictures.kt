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

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import dev.opengarden.core.DeviceKind
import dev.opengarden.ui.DevicePictureFiles
import dev.opengarden.ui.DevicePictures
import dev.opengarden.ui.PhoneFront
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.PixelBuds
import dev.opengarden.ui.PlainComputer
import dev.opengarden.ui.PlainPhone
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs

/**
 * The pictures of devices as this phone shows them: the AirPods renders the earbuds code already
 * has; Pixel Buds and each Pixel's front drawn, as on the Mac and the PC. Which picture shows
 * which device, and the drawings themselves, are the shared screens' (dev.opengarden.ui).
 */
object PhonePictures : DevicePictures {

    @Composable
    override fun Draw(of: PictureOf, modifier: Modifier) {
        Box(modifier, contentAlignment = Alignment.Center) {
            when (of.kind) {
                DeviceKind.EARBUDS -> {
                    val buds = DevicePictureFiles.pixelBuds(of)
                    if (buds != null) PixelBuds(buds) else Image(painterResource(airPods(of)), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                DeviceKind.PHONE -> DevicePictureFiles.fronts[of.model]?.let { PhoneFront(it) } ?: PlainPhone()
                DeviceKind.MAC, DeviceKind.PC -> PlainComputer(of)
            }
        }
    }

    /** AirPods by the earbuds code's own table. */
    private fun airPods(of: PictureOf): Int =
        AirPodsModel.entries.map(AirPodsSpecs::getSpec).firstOrNull { it.name == of.model }?.primaryImageRes
            ?: me.kavishdevar.librepods.core.R.drawable.img_airpods_pro_3_buds
}
