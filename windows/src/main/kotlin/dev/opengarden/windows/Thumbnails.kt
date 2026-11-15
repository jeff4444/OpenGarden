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

package dev.opengarden.windows

import dev.opengarden.desktop.Native
import kotlinx.serialization.json.put
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Semaphore
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Thumbnails and previews of this PC's files, as JPEGs. The shell's own, through the native layer:
 * from Windows' thumbnail cache, or made by each file type's own thumbnail maker, so videos, HEIC
 * photos and PDFs have one too. Without the native layer, made here from JPEG, PNG, GIF and BMP
 * files, which Java reads itself.
 *
 * [folder] is where the native layer writes each one for a moment; it is read and deleted at once.
 */
class Thumbnails(private val native: Native?, private val folder: File) {
    private val fromShellAtOnce = Semaphore(3)
    // A big photo takes a lot of memory to read, even a part of its pixels.
    private val fromJavaAtOnce = Semaphore(2)

    init {
        folder.mkdirs()
        folder.listFiles()?.forEach { it.delete() }
    }

    /** Whether one can be made of a file called [name]. */
    fun canMake(name: String): Boolean =
        if (native != null) Kinds.isMedia(name) || Kinds.extension(name) == "pdf" else Kinds.extension(name) in Kinds.readable

    /** A JPEG of [path] no wider or taller than [size]; null when there's none. */
    fun of(path: Path, size: Int): ByteArray? {
        val side = size.coerceIn(16, 4096)
        return fromShell(path, side) ?: fromJava(path, side)
    }

    private fun fromShell(path: Path, side: Int): ByteArray? {
        val native = native?.takeUnless { it.stopped } ?: return null
        fromShellAtOnce.acquire()
        val out = File(folder, UUID.randomUUID().toString() + ".jpg")
        try {
            native.ask("shell.thumbnail", seconds = 20) {
                put("path", path.toString())
                put("size", side)
                put("out", out.absolutePath)
            } ?: return null
            return out.takeIf { it.length() > 0 }?.readBytes()
        } finally {
            out.delete()
            fromShellAtOnce.release()
        }
    }

    private fun fromJava(path: Path, side: Int): ByteArray? {
        if (Kinds.extension(path.fileName.toString()) !in Kinds.readable) return null
        fromJavaAtOnce.acquire()
        try {
            return runCatching { scaled(path, side)?.let(::jpeg) }.getOrNull()
        } finally {
            fromJavaAtOnce.release()
        }
    }

    companion object {
        /** The picture at [path], fitted inside [side] by [side] and laid on white. */
        internal fun scaled(path: Path, side: Int): BufferedImage? {
            val input = ImageIO.createImageInputStream(path.toFile()) ?: return null
            input.use {
                val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
                try {
                    reader.setInput(input, true, true)
                    val width = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    // Every nth pixel of a big picture, leaving about twice the size wanted to scale down smoothly from.
                    val step = max(1, max(width, height) / (side * 2))
                    val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
                    val image = reader.read(0, param)
                    val scale = min(1.0, side.toDouble() / max(image.width, image.height))
                    val w = max(1, (image.width * scale).roundToInt())
                    val h = max(1, (image.height * scale).roundToInt())
                    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
                    val g = out.createGraphics()
                    g.color = Color.WHITE
                    g.fillRect(0, 0, w, h)
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                    g.drawImage(image, 0, 0, w, h, null)
                    g.dispose()
                    return out
                } finally {
                    reader.dispose()
                }
            }
        }

        internal fun jpeg(image: BufferedImage): ByteArray? =
            ByteArrayOutputStream().also { if (!ImageIO.write(image, "jpg", it)) return null }.toByteArray()
    }
}
