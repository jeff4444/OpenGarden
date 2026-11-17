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
import dev.opengarden.ui.PlainComputer
import dev.opengarden.ui.PlainPhone
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs

/**
 * The pictures of devices as this phone loads them: the earbuds renders the app already has, and
 * each Pixel's own front. Which picture shows which device, and the plain drawings for devices
 * there is no picture of, are the shared screens' (dev.opengarden.ui.DevicePictureFiles).
 */
object PhonePictures : DevicePictures {

    @Composable
    override fun Draw(of: PictureOf, modifier: Modifier) {
        Box(modifier, contentAlignment = Alignment.Center) {
            when (of.kind) {
                DeviceKind.EARBUDS -> Image(painterResource(earbuds(of)), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                DeviceKind.PHONE -> {
                    val front = DevicePictureFiles.fronts[of.model]
                    val frame = front?.let { fronts[it.file] }
                    if (front != null && frame != null) PhoneFront(front, painterResource(frame)) else PlainPhone()
                }
                DeviceKind.MAC, DeviceKind.PC -> PlainComputer(of)
            }
        }
    }

    /** AirPods by the earbuds code's own table; Pixel Buds by the shared one. */
    private fun earbuds(of: PictureOf): Int {
        if (!of.model.startsWith("Pixel Buds")) {
            AirPodsModel.entries.map(AirPodsSpecs::getSpec).firstOrNull { it.name == of.model }?.let { return it.primaryImageRes }
        }
        return named[DevicePictureFiles.earbuds(of)] ?: me.kavishdevar.librepods.core.R.drawable.img_airpods_pro_3_buds
    }

    private val named = mapOf(
        "img_pixel_buds_pro_2_porcelain_white" to R.drawable.img_pixel_buds_pro_2_porcelain_white,
        "img_pixel_buds_pro_2_mojito" to R.drawable.img_pixel_buds_pro_2_mojito,
        "img_pixel_buds_pro_2_raspberry" to R.drawable.img_pixel_buds_pro_2_raspberry,
        "img_pixel_buds_pro_2_sterling" to R.drawable.img_pixel_buds_pro_2_sterling,
        "img_pixel_buds_pro_2_dark_haze" to R.drawable.img_pixel_buds_pro_2_dark_haze,
    )

    internal val fronts = mapOf(
        "img_phone_pixel_6" to R.drawable.img_phone_pixel_6,
        "img_phone_pixel_6_pro" to R.drawable.img_phone_pixel_6_pro,
        "img_phone_pixel_6a" to R.drawable.img_phone_pixel_6a,
        "img_phone_pixel_7" to R.drawable.img_phone_pixel_7,
        "img_phone_pixel_7_pro" to R.drawable.img_phone_pixel_7_pro,
        "img_phone_pixel_7a" to R.drawable.img_phone_pixel_7a,
        "img_phone_pixel_8" to R.drawable.img_phone_pixel_8,
        "img_phone_pixel_8_pro" to R.drawable.img_phone_pixel_8_pro,
        "img_phone_pixel_8a" to R.drawable.img_phone_pixel_8a,
        "img_phone_pixel_9" to R.drawable.img_phone_pixel_9,
        "img_phone_pixel_9_pro" to R.drawable.img_phone_pixel_9_pro,
        "img_phone_pixel_9_pro_xl" to R.drawable.img_phone_pixel_9_pro_xl,
        "img_phone_pixel_9a" to R.drawable.img_phone_pixel_9a,
        "img_phone_pixel_10" to R.drawable.img_phone_pixel_10,
        "img_phone_pixel_10_pro" to R.drawable.img_phone_pixel_10_pro,
        "img_phone_pixel_10_pro_xl" to R.drawable.img_phone_pixel_10_pro_xl,
        "img_phone_pixel_10a" to R.drawable.img_phone_pixel_10a,
    )
}
