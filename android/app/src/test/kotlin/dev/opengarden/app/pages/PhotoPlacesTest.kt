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

package dev.opengarden.app.pages

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Leaving out where a JPEG was taken: its GPS block and values sent as zeros, nothing else touched. */
class PhotoPlacesTest {

    /** A small JPEG made by hand: JFIF, then Exif with the camera's make and a GPS block, then a made-up picture. */
    private class Made(val bytes: ByteArray, val make: IntRange, val gpsBlock: IntRange, val latitude: IntRange, val longitude: IntRange)

    private fun jpeg(order: ByteOrder, gps: Boolean = true): Made {
        // The TIFF part of the Exif, offsets from its start.
        val tiff = ByteBuffer.allocate(256).order(order)
        tiff.put(if (order == ByteOrder.BIG_ENDIAN) "MM".toByteArray() else "II".toByteArray()).putShort(42).putInt(8)
        val makeAt = 8 + 2 + 12 * 2 + 4
        val gpsAt = makeAt + 8
        val latitudeAt = gpsAt + 2 + 12 * 3 + 4
        val longitudeAt = latitudeAt + 24
        // IFD0: the make, and (with [gps]) where the GPS block is.
        tiff.putShort(2)
        tiff.putShort(0x010F).putShort(2).putInt(6).putInt(makeAt)
        if (gps) tiff.putShort(0x8825.toShort()).putShort(4).putInt(1).putInt(gpsAt)
        else tiff.putShort(0x0131).putShort(2).putInt(4).put("abc\u0000".toByteArray())
        tiff.putInt(0)
        tiff.put("Pixel\u0000".toByteArray()).put(ByteArray(2))
        // The GPS block: N (in its entry), and latitude and longitude (three rationals each, elsewhere).
        tiff.putShort(3)
        tiff.putShort(0x0001).putShort(2).putInt(2).put("N\u0000\u0000\u0000".toByteArray())
        tiff.putShort(0x0002).putShort(5).putInt(3).putInt(latitudeAt)
        tiff.putShort(0x0004).putShort(5).putInt(3).putInt(longitudeAt)
        tiff.putInt(0)
        repeat(6) { tiff.putInt(51 + it).putInt(1) }
        repeat(6) { tiff.putInt(7 + it).putInt(1) }
        val tiffBytes = tiff.array().copyOf(tiff.position())

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        // APP0, JFIF.
        out.write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, 16))
        out.write("JFIF\u0000".toByteArray())
        out.write(byteArrayOf(1, 1, 0, 0, 1, 0, 1, 0, 0))
        // APP1, Exif.
        val length = 2 + 6 + tiffBytes.size
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()))
        out.write("Exif\u0000\u0000".toByteArray())
        val tiffStart = out.size()
        out.write(tiffBytes)
        // The picture: a start of scan, made-up data, the end.
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 8, 1, 2, 3, 4, 5, 6))
        out.write(Random(1).nextBytes(5_000))
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return Made(
            out.toByteArray(),
            make = tiffStart + makeAt until tiffStart + makeAt + 6,
            gpsBlock = tiffStart + gpsAt until tiffStart + latitudeAt,
            latitude = tiffStart + latitudeAt until tiffStart + latitudeAt + 24,
            longitude = tiffStart + longitudeAt until tiffStart + longitudeAt + 24,
        )
    }

    private fun leftOut(bytes: ByteArray, from: Int = 0, chunk: Int = 4096): ByteArray {
        val ranges = PhotoPlaces.ranges(bytes.copyOf(minOf(bytes.size, PhotoPlaces.HEAD)))
        val stream = PhotoPlaces.leftOut(bytes.inputStream(from, bytes.size - from), from.toLong(), ranges)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(chunk)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun `where a JPEG was taken is sent as zeros, and nothing else changes`() {
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            val made = jpeg(order)
            val sent = leftOut(made.bytes)
            assertEquals(made.bytes.size, sent.size, "the same size ($order)")
            val gone = made.gpsBlock.toSet() + made.latitude + made.longitude
            for (i in made.bytes.indices) {
                if (i in gone) assertEquals(0, sent[i].toInt(), "byte $i is left out ($order)")
                else assertEquals(made.bytes[i], sent[i], "byte $i is as it was ($order)")
            }
            assertEquals("Pixel", String(sent, made.make.first, 5))
            // Before, it said where.
            assertTrue(made.latitude.any { made.bytes[it] != 0.toByte() })
        }
    }

    @Test
    fun `a copy carried on from part way, a byte or a buffer at a time, leaves out the same`() {
        val made = jpeg(ByteOrder.BIG_ENDIAN)
        val whole = leftOut(made.bytes)
        for (from in listOf(made.gpsBlock.first - 3, made.gpsBlock.first + 5, made.latitude.last, 500)) {
            assertContentEquals(whole.copyOfRange(from, whole.size), leftOut(made.bytes, from, chunk = 7), "from $from")
        }
        val ranges = PhotoPlaces.ranges(made.bytes)
        val single = PhotoPlaces.leftOut(made.bytes.inputStream(), 0, ranges)
        val oneByOne = ByteArray(made.bytes.size) { single.read().toByte() }
        assertContentEquals(whole, oneByOne)
        assertEquals(-1, single.read())
    }

    @Test
    fun `anything else is sent as it is`() {
        // A JPEG that doesn't say where.
        val plain = jpeg(ByteOrder.BIG_ENDIAN, gps = false)
        assertEquals(emptyList(), PhotoPlaces.ranges(plain.bytes))
        // Not a JPEG at all (a PNG's start), nothing, and a JPEG cut short in its Exif.
        assertEquals(emptyList(), PhotoPlaces.ranges(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)))
        assertEquals(emptyList(), PhotoPlaces.ranges(ByteArray(0)))
        val made = jpeg(ByteOrder.LITTLE_ENDIAN)
        for (cut in listOf(3, 30, made.gpsBlock.first, made.latitude.first)) {
            assertEquals(emptyList(), PhotoPlaces.ranges(made.bytes.copyOf(cut)), "cut at $cut")
        }
        // Made-up bytes after a JPEG's start never throw.
        repeat(200) { seed ->
            val noise = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + Random(seed).nextBytes(300)
            PhotoPlaces.ranges(noise)
        }
    }
}
