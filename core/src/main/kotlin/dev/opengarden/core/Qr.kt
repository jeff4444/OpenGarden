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

package dev.opengarden.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * A pairing code as a picture: a square of dark and light modules, for a screen to draw however
 * it likes. Both apps show codes, so the encoding is here and the drawing is theirs.
 */
class Qr private constructor(val size: Int, private val dark: BooleanArray) {

    /** Whether the module at column [x], row [y] is dark. */
    operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]

    companion object {
        /**
         * Makes the code with a quarter of it to spare (error correction level Q), so a screen can
         * put a mark over the middle and a camera still reads it at an angle or through glare.
         */
        fun encode(text: String): Qr {
            val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.Q, EncodeHintType.MARGIN to 0)
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
            val size = matrix.width
            return Qr(size, BooleanArray(size * size) { matrix[it % size, it / size] })
        }

        /**
         * How many modules across a mark in the middle may cover: about a sixth of the width (under
         * 3% of the code, well inside what it can lose), and odd like the code so it sits centred.
         */
        fun markModules(size: Int): Int = (size / 6).let { if (it % 2 == 1) it else it + 1 }
    }
}
