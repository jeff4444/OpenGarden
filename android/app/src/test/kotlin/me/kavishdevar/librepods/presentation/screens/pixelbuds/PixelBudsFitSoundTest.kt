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

package me.kavishdevar.librepods.presentation.screens.pixelbuds

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The seal check's sound is made on the phone; these hold it to what the buds were measuring
 * with before (Google's recording): its length, its level, and roughly where its energy lies.
 * It is also written out (build/fit-sound/) to be listened to.
 */
class PixelBudsFitSoundTest {

    private val sound = PixelBudsFitSound.make()

    @Test
    fun lastsAsLongAsBefore() {
        assertEquals(13.7, sound.size / PixelBudsFitSound.RATE.toDouble(), 0.05)
    }

    @Test
    fun isAsLoudAsBeforeWithoutClipping() {
        assertEquals(-10.0, PixelBudsFitSound.decibels(sound).toDouble(), 0.75)
        assertTrue("peaks stay under full scale", sound.maxOf { abs(it.toInt()) } < 32700)
    }

    @Test
    fun staysSteadyThroughout() {
        // Second by second (leaving out the fades at each end), within a few dB of the whole.
        val rate = PixelBudsFitSound.RATE
        for (second in 1 until sound.size / rate - 1) {
            val level = PixelBudsFitSound.decibels(sound.copyOfRange(second * rate, (second + 1) * rate))
            assertEquals("second $second", -10.0, level.toDouble(), 2.5)
        }
    }

    @Test
    fun spreadsAcrossTheBandsLikeBefore() {
        // Octave bands, in dB relative to the whole sound, as measured from Google's recording.
        val before = mapOf(63 to -6.7, 125 to -1.8, 250 to -8.3, 500 to -9.0, 1000 to -11.6, 2000 to -18.2, 4000 to -23.8, 8000 to -28.8, 16000 to -32.1)
        val bands = octaveBands(sound, PixelBudsFitSound.RATE)
        val total = PixelBudsFitSound.decibels(sound)
        val report = before.keys.joinToString { "$it Hz ${"%.1f".format(bands.getValue(it) - total)} (was ${before[it]})" }
        println("octave bands: $report")
        for ((centre, was) in before) {
            assertEquals("$centre Hz band: $report", was, (bands.getValue(centre) - total).toDouble(), 6.0)
        }
    }

    @Test
    fun isTheSameEveryTime() {
        assertArrayEquals(sound, PixelBudsFitSound.make())
    }

    @Test
    fun writesAFileToListenTo() {
        val folder = File("build/fit-sound").apply { mkdirs() }
        File(folder, "pixel_buds_fit_test_sound.wav").writeBytes(wav(sound, PixelBudsFitSound.RATE))
    }

    /** Each octave band's level in dBFS, from an averaged spectrum. */
    private fun octaveBands(samples: ShortArray, rate: Int): Map<Int, Double> {
        val size = 8192
        val power = DoubleArray(size / 2)
        var frames = 0
        var start = 0
        while (start + size <= samples.size) {
            val re = DoubleArray(size) { samples[start + it] / 32768.0 * (0.5 - 0.5 * cos(2 * PI * it / size)) }
            val im = DoubleArray(size)
            fft(re, im)
            for (k in 0 until size / 2) power[k] += re[k] * re[k] + im[k] * im[k]
            frames++
            start += size / 2
        }
        // Scale so the bands add up to the mean square (Parseval, with the Hann window's power).
        val window = 0.375
        val scale = 2.0 / (frames * size.toDouble() * size * window)
        return listOf(63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000).associateWith { centre ->
            val low = centre / sqrt(2.0)
            val high = centre * sqrt(2.0)
            var sum = 0.0
            for (k in 1 until size / 2) {
                val f = k.toDouble() * rate / size
                if (f >= low && f < high) sum += power[k] * scale
            }
            10 * log10(sum + 1e-20)
        }
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { re[i] = re[j].also { re[j] = re[i] }; im[i] = im[j].also { im[j] = im[i] } }
        }
        var length = 2
        while (length <= n) {
            val angle = -2 * PI / length
            for (i in 0 until n step length) {
                for (k in 0 until length / 2) {
                    val wr = cos(angle * k)
                    val wi = sin(angle * k)
                    val a = i + k
                    val b = a + length / 2
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                }
            }
            length = length shl 1
        }
    }

    private fun wav(samples: ShortArray, rate: Int): ByteArray {
        val data = samples.size * 2
        return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(data)
            for (s in samples) putShort(s)
        }.array()
    }
}
