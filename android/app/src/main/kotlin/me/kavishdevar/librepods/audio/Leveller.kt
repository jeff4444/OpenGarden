/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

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
package me.kavishdevar.librepods.audio

import kotlin.math.abs
import kotlin.math.exp

/**
 * Brings the AirPods' mic up to the level apps expect from a phone mic. Their stream comes in
 * 10 to 15 dB quieter than a phone's mic, so voices sound far away. Follows the peaks (straight
 * down on a loud one, so nothing clips; back up over about [releaseSeconds]) and amplifies up to
 * [maxGain] so they sit near [target]; quiet stretches get no more than [maxGain].
 */
class Leveller(
    rate: Int,
    private val target: Float = 20_000f,
    private val maxGain: Float = 8f,
    releaseSeconds: Float = 1.5f,
) {
    private val release = exp(-1.0 / (releaseSeconds * rate)).toFloat()
    private val floor = target / maxGain
    private var envelope = floor

    /** Levels 16-bit little-endian mono [pcm] in place. */
    fun process(pcm: ByteArray) {
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toFloat()
            val a = abs(s)
            envelope = if (a > envelope) a else maxOf(envelope * release, floor)
            val gain = (target / envelope).coerceIn(1f, maxGain)
            val out = (s * gain).toInt().coerceIn(-32767, 32767)
            pcm[i] = out.toByte()
            pcm[i + 1] = (out shr 8).toByte()
            i += 2
        }
    }
}
