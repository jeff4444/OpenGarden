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

import dev.opengarden.core.DeviceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevicePicturesTest {

    private fun buds(model: String, colour: String? = null) =
        PictureOf(DeviceKind.EARBUDS, model, colour?.let { mapOf("colour" to it) } ?: emptyMap())

    @Test
    fun pixelBudsAreDrawnInTheColourTheyReport() {
        assertEquals(BudsColour.PORCELAIN, DevicePictureFiles.pixelBuds(buds("Pixel Buds Pro 2", "6")))
        assertEquals(BudsColour.MOJITO, DevicePictureFiles.pixelBuds(buds("Pixel Buds Pro 2", "12")))
        assertEquals(BudsColour.RASPBERRY, DevicePictureFiles.pixelBuds(buds("Pixel Buds Pro 2", "11")))
        assertEquals(BudsColour.STERLING, DevicePictureFiles.pixelBuds(buds("Pixel Buds Pro 2", "17")))
        assertEquals(BudsColour.HAZEL, DevicePictureFiles.pixelBuds(buds("Pixel Buds Pro 2", "10")))
        // Not read yet, or a code nobody knows: Hazel, as Google's app does.
        assertEquals(BudsColour.HAZEL, DevicePictureFiles.pixelBuds(buds("Pixel Buds Pro 2")))
        assertEquals(BudsColour.HAZEL, DevicePictureFiles.pixelBuds(buds("Pixel Buds Pro 2", "99")))
    }

    @Test
    fun airPodsKeepTheirPictures() {
        assertNull(DevicePictureFiles.pixelBuds(buds("AirPods Pro 3")))
        assertEquals("img_airpods_pro_3_buds", DevicePictureFiles.earbuds(buds("AirPods Pro 3")))
        assertEquals("img_airpods_max_2_black", DevicePictureFiles.earbuds(buds("AirPods Max 2")))
        assertEquals("img_airpods_pro_3_buds", DevicePictureFiles.earbuds(buds("Some earbuds")))
    }

    @Test
    fun everyPhoneFrontHasItsScreenInsideIt() {
        for ((model, front) in DevicePictureFiles.fronts) {
            assertTrue(front.shape in 0.4f..0.55f, "$model is phone-shaped")
            assertTrue(front.left > 0f && front.top > 0f, "$model has a bezel")
            assertTrue(front.left + front.width < 1f && front.top + front.height < 1f, "$model's screen is inside its front")
            assertTrue(front.corner in 0f..0.2f, "$model's screen corner is a corner")
        }
    }
}
