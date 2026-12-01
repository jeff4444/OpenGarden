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

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * The sound the phone plays while the buds check their seal: OpenGarden's own, made here when it
 * is needed rather than shipped as a recording. The buds measure how much of whatever is playing
 * leaks past each ear tip, so what matters is that it is broadband, steady and loud enough, and
 * pleasant to sit through: four slow, warm chords over a soft bass, with a little air on top.
 *
 * It matches what Google's app played (and what the buds were tuned with) in the ways that can
 * matter to the measurement: 13.7 seconds long, about -10 dBFS RMS throughout, most of its energy
 * between 60 and 180 Hz and falling away by about 5 dB an octave above 1 kHz, out to 16 kHz.
 * Whether the buds' check accepts it as readily is untested: try it on real Pixel Buds Pro 2.
 */
object PixelBudsFitSound {
    const val RATE = 48_000
    const val SECONDS = 13.7f

    /** The level it is brought to, as RMS in dB below full scale. */
    const val LEVEL_DB = -10f

    /** The chords, one after another, each a bass note and the notes above it (MIDI numbers: 60 is middle C). */
    private val chords = listOf(
        listOf(41, 53, 57, 60, 64, 67), // F major 9
        listOf(38, 50, 53, 57, 60, 64), // D minor 9
        listOf(34, 46, 50, 53, 57, 64), // B-flat major 7, sharp 11
        listOf(36, 48, 53, 55, 60, 62), // C sus 4, with a 9
    )

    /** The whole sound, mono, as 16-bit samples at [rate]. */
    fun make(rate: Int = RATE): ShortArray {
        val n = (SECONDS * rate).toInt()
        val mix = FloatArray(n)
        val random = Random(0x0E9A4DE7L)
        val chordLength = n / chords.size
        // Each chord swells in over the last one's fading tail, so there is never a gap.
        val overlap = (0.9f * rate).toInt()
        for ((i, chord) in chords.withIndex()) {
            val from = (i * chordLength - overlap / 2).coerceAtLeast(0)
            val to = if (i == chords.lastIndex) n else min(n, (i + 1) * chordLength + overlap / 2)
            for ((k, note) in chord.withIndex()) {
                // The bass and the root above it are fullest; the notes over them softer the higher they are.
                val gain = when (k) {
                    0 -> 1.0f
                    1 -> 1.1f
                    else -> 0.36f * 0.88f.pow(k - 2)
                }
                voice(mix, rate, hertz(note), gain, from, to, if (i == 0) rate / 20 else overlap, if (i == chords.lastIndex) rate / 20 else overlap, random)
                // A soft sub-octave under the bass, for the lowest band.
                if (k == 0) voice(mix, rate, hertz(note - 12), 0.35f, from, to, if (i == 0) rate / 20 else overlap, if (i == chords.lastIndex) rate / 20 else overlap, random, brightness = 3f)
            }
        }
        air(mix, rate, random)
        // Very slow breathing, so it doesn't feel static.
        for (j in 0 until n) mix[j] *= 1f + 0.06f * sin(2f * PI.toFloat() * 0.21f * j / rate)
        level(mix)
        // In and out without a click.
        val edgeIn = rate / 6
        val edgeOut = rate / 3
        for (j in 0 until edgeIn) mix[j] *= raised(j.toFloat() / edgeIn)
        for (j in 0 until edgeOut) mix[n - 1 - j] *= raised(j.toFloat() / edgeOut)
        return ShortArray(n) { (mix[it] * 32767f).toInt().coerceIn(-32767, 32767).toShort() }
    }

    private fun hertz(note: Int) = 440.0 * 2.0.pow((note - 69) / 12.0)

    /** 0 to 1 along half a cosine: a fade without corners. */
    private fun raised(x: Float) = 0.5f - 0.5f * cos(PI.toFloat() * x.coerceIn(0f, 1f))

    /**
     * One note from [from] to [to], faded in over [fadeIn] samples and out over [fadeOut]: a soft,
     * rich tone (every harmonic up to 16 kHz, each quieter than the last by [brightness]), played
     * twice a few cents apart, as a slow chorus.
     */
    private fun voice(mix: FloatArray, rate: Int, frequency: Double, gain: Float, from: Int, to: Int, fadeIn: Int, fadeOut: Int, random: Random, brightness: Float = 1.25f) {
        val size = 4096
        val table = FloatArray(size)
        val harmonics = (16_000.0 / frequency).toInt().coerceIn(1, 120)
        var power = 0.0
        for (h in 1..harmonics) {
            val amplitude = h.toDouble().pow(-brightness.toDouble())
            // A random starting phase for each harmonic keeps the peaks down.
            val phase = random.nextDouble() * 2 * PI
            for (j in 0 until size) table[j] += (amplitude * sin(2 * PI * h * j / size + phase)).toFloat()
            power += amplitude * amplitude / 2
        }
        val unit = (1 / sqrt(power)).toFloat()
        for (j in 0 until size) table[j] *= unit
        for (detune in listOf(0.9983, 1.0017)) {
            val step = frequency * detune * size / rate
            var phase = random.nextDouble() * size
            for (j in from until to) {
                val at = phase.toInt()
                val frac = (phase - at).toFloat()
                val a = table[at and (size - 1)]
                val b = table[(at + 1) and (size - 1)]
                val envelope = min(raised((j - from).toFloat() / fadeIn), raised((to - 1 - j).toFloat() / fadeOut))
                mix[j] += (a + (b - a) * frac) * gain * 0.5f * envelope
                phase += step
                if (phase >= size) phase -= size
            }
        }
    }

    /** A soft hiss of air across the top, so every band up to 16 kHz has something in it. */
    private fun air(mix: FloatArray, rate: Int, random: Random) {
        // Pink noise (equal energy in each octave), tipped downwards above about 3 kHz.
        var b0 = 0f; var b1 = 0f; var b2 = 0f; var b3 = 0f; var b4 = 0f; var b5 = 0f; var b6 = 0f
        var low = 0f
        var high = 0f
        val lowpass = 1f - kotlin.math.exp(-2f * PI.toFloat() * 3000f / rate)
        val highpass = 1f - kotlin.math.exp(-2f * PI.toFloat() * 900f / rate)
        for (j in mix.indices) {
            val white = (random.nextFloat() * 2f - 1f)
            b0 = 0.99886f * b0 + white * 0.0555179f
            b1 = 0.99332f * b1 + white * 0.0750759f
            b2 = 0.96900f * b2 + white * 0.1538520f
            b3 = 0.86650f * b3 + white * 0.3104856f
            b4 = 0.55000f * b4 + white * 0.5329522f
            b5 = -0.7616f * b5 - white * 0.0168980f
            val pink = (b0 + b1 + b2 + b3 + b4 + b5 + b6 + white * 0.5362f) * 0.11f
            b6 = white * 0.115926f
            low += (pink - low) * lowpass
            high += (low - high) * highpass
            mix[j] += (low - high) * 0.13f
        }
    }

    /** Brings [mix] to [LEVEL_DB] RMS, rounding off any peak that would clip. */
    private fun level(mix: FloatArray) {
        repeat(3) {
            val gain = 10f.pow(LEVEL_DB / 20f) / rms(mix)
            for (j in mix.indices) {
                val x = mix[j] * gain
                // Below 0.7 untouched; above, bent smoothly towards (never past) 0.98.
                mix[j] = if (abs(x) <= 0.7f) x else sign(x) * (0.7f + 0.28f * tanh((abs(x) - 0.7f) / 0.28f))
            }
        }
    }

    internal fun rms(samples: FloatArray): Float {
        var sum = 0.0
        for (x in samples) sum += x.toDouble() * x
        return sqrt(sum / samples.size).toFloat()
    }

    /** The RMS of [samples] in dB below full scale. */
    internal fun decibels(samples: ShortArray): Float {
        var sum = 0.0
        for (x in samples) sum += (x / 32768.0).let { it * it }
        return (10 * log10(sum / samples.size)).toFloat()
    }
}
