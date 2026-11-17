package dev.opengarden.core.pages

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pictures from other devices are measured before they are decoded (security #22). */
class PictureLimitsTest {
    private fun png(width: Int, height: Int) = ByteBuffer.allocate(33)
        .put(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        .putInt(13).put("IHDR".toByteArray()).putInt(width).putInt(height).array()

    @Test
    fun aPngSaysItsSize() {
        assertEquals(112 to 112, PictureLimits.pngSize(png(112, 112)))
        assertNull(PictureLimits.pngSize(ByteArray(40)))
    }

    @Test
    fun onlyAPictureThatFitsIsDecoded() {
        assertTrue(PictureLimits.fits(8064, 6048)) // a 48-megapixel phone camera
        assertFalse(PictureLimits.fits(100_000, 100_000))
        assertFalse(PictureLimits.fits(1, 2_000_000))
        assertFalse(PictureLimits.fits(0, 10))
        assertFalse(PictureLimits.fits(-5, 10))
    }
}
