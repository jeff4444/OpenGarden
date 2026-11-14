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

package dev.opengarden.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord

/**
 * Which device to draw. Devices are shown with real pictures of that model, never a stand-in
 * icon; the pictures aren't the same files on a phone and a Mac, so each platform draws them.
 */
data class PictureOf(
    val kind: DeviceKind,
    /** The model as the device list has it ("AirPods Pro 3", "Pixel 10 Pro", "MacBookPro18,3"). */
    val model: String = "",
    /** Anything else that picks the picture, such as the colour ("colour" in the record's details). */
    val details: Map<String, String> = emptyMap(),
    /** Which device exactly, when it is one in the garden: a Mac shares a picture of itself under its id. */
    val id: String = "",
) {
    constructor(record: DeviceRecord) : this(record.kind, record.model, record.details, record.id)
}

interface DevicePictures {
    /** Draws the device to fit inside [modifier]'s bounds, keeping its shape. */
    @Composable
    fun Draw(of: PictureOf, modifier: Modifier)
}

val LocalDevicePictures = staticCompositionLocalOf<DevicePictures> { error("wrap the screen in GardenLook") }

@Composable
fun DevicePicture(of: PictureOf, modifier: Modifier = Modifier) = LocalDevicePictures.current.Draw(of, modifier)
