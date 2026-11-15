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

package dev.opengarden.core.pages

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * What this device keeps of the others, on disk under [folder], one folder per device: its last
 * catalogue and overview, and a cache of lists and thumbnails shared by all devices and capped at
 * [cap] bytes, the least lately used going first. Nothing here is message or notification text:
 * those are held in memory only, by the client.
 */
internal class KeptStore(private val folder: File, @Volatile var cap: Long = CAP) {
    private val sizes = HashMap<File, Long>()
    private var total = 0L

    init {
        folder.mkdirs()
    }

    /**
     * Counts what earlier runs kept, to know how full the cache is. It can be many files, so it
     * is done off the thread that made this (a window's), once, soon after.
     */
    fun scan() {
        for (device in folder.listFiles().orEmpty()) {
            // A catalogue or overview half-written when a run ended.
            for (file in device.listFiles().orEmpty()) if (file.isFile && file.name.endsWith(".new")) file.delete()
            for (file in File(device, CACHE).listFiles().orEmpty()) {
                // Half-written ones from a run that ended mid-write.
                if (file.name.endsWith(".new")) { file.delete(); continue }
                synchronized(this) {
                    if (file !in sizes) {
                        sizes[file] = file.length()
                        total += file.length()
                    }
                }
            }
        }
        synchronized(this) { if (total > cap) trim() }
    }

    /** Forgets every device not in [keep]: those taken out of the garden. Returns whether any went. */
    fun forgetOthers(keep: Set<String>): Boolean {
        val keepDirs = keep.mapNotNull(::dirOf).toSet()
        val gone = folder.listFiles().orEmpty().filter { it.isDirectory && it !in keepDirs }
        for (dir in gone) synchronized(this) {
            for (file in sizes.keys.filter { it.parentFile?.parentFile == dir }) total -= sizes.remove(file) ?: 0L
            dir.deleteRecursively()
        }
        return gone.isNotEmpty()
    }

    fun catalogue(device: String): Catalogue? = read(device, "catalogue.json")?.let { runCatching { Wire.json.decodeFromString<Catalogue>(it.toString(Charsets.UTF_8)) }.getOrNull() }

    fun keepCatalogue(device: String, catalogue: Catalogue) = write(device, "catalogue.json", Wire.json.encodeToString(catalogue).toByteArray(Charsets.UTF_8))

    fun overview(device: String): Overview? = read(device, "overview.json")?.let { runCatching { Wire.json.decodeFromString<Overview>(it.toString(Charsets.UTF_8)) }.getOrNull() }

    fun keepOverview(device: String, overview: Overview) = write(device, "overview.json", Wire.json.encodeToString(overview).toByteArray(Charsets.UTF_8))

    /** A cached thing and when it was kept, or null. Using it makes it the last to go. */
    fun get(device: String, key: String): Pair<ByteArray, Long>? {
        val file = cacheFile(device, key) ?: return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 8) return null
        runCatching { file.setLastModified(System.currentTimeMillis()) }
        val at = ByteBuffer.wrap(bytes, 0, 8).long
        return bytes.copyOfRange(8, bytes.size) to at
    }

    fun put(device: String, key: String, bytes: ByteArray, at: Long = System.currentTimeMillis()) {
        val file = cacheFile(device, key) ?: return
        if (bytes.size + 8 > cap) return
        val whole = ByteBuffer.allocate(8 + bytes.size).putLong(at).put(bytes).array()
        file.parentFile.mkdirs()
        if (!replace(file, whole)) return
        synchronized(this) {
            total += whole.size - (sizes.put(file, whole.size.toLong()) ?: 0L)
            if (total > cap) trim()
        }
    }

    /** How much the cache holds now. */
    @Synchronized
    fun held(): Long = total

    /** Everything kept of [device]: its catalogue, overview, lists and thumbnails. */
    fun forget(device: String) {
        val dir = dirOf(device) ?: return
        synchronized(this) {
            val gone = sizes.keys.filter { it.parentFile?.parentFile == dir }
            for (file in gone) total -= sizes.remove(file) ?: 0L
            dir.deleteRecursively()
        }
    }

    /** Every list and thumbnail kept, of every device (their catalogues and overviews stay). */
    fun clear() {
        synchronized(this) {
            for (device in folder.listFiles().orEmpty()) File(device, CACHE).deleteRecursively()
            sizes.clear()
            total = 0
        }
    }

    /** Drops the least lately used until the cache is a tenth under its cap. */
    private fun trim() {
        val target = cap - cap / 10
        val oldest = sizes.keys.map { it to it.lastModified() }.sortedBy { it.second }
        for ((file, _) in oldest) {
            if (total <= target) break
            file.delete()
            total -= sizes.remove(file) ?: 0L
        }
    }

    private fun read(device: String, name: String): ByteArray? {
        val file = dirOf(device)?.let { File(it, name) }?.takeIf { it.exists() } ?: return null
        // On Windows a read can meet the file while it is being replaced: it is tried again.
        repeat(TRIES) { attempt ->
            runCatching { return file.readBytes() }
            if (attempt < TRIES - 1) Thread.sleep(PAUSE_MS)
        }
        return null
    }

    private fun write(device: String, name: String, bytes: ByteArray) {
        val dir = dirOf(device) ?: return
        dir.mkdirs()
        replace(File(dir, name), bytes)
    }

    /** One write at a time to a file, so two saves of a catalogue can't mix their halves. */
    private val stripes = Array(32) { Any() }

    /**
     * Puts [bytes] in [target] whole or not at all: written beside it under a name of its own,
     * then moved over it. On Windows the move fails while anything has the old file open (a read
     * of it, a virus check), so it is tried a few times before the write is given up.
     */
    private fun replace(target: File, bytes: ByteArray): Boolean = synchronized(stripes[(target.path.hashCode() and Int.MAX_VALUE) % stripes.size]) {
        val fresh = File(target.parentFile, target.name + "." + UUID.randomUUID().toString().take(8) + ".new")
        try {
            fresh.writeBytes(bytes)
            repeat(TRIES) { attempt ->
                try {
                    Files.move(fresh.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    return true
                } catch (e: java.io.IOException) {
                    if (attempt == TRIES - 1) throw e
                    Thread.sleep(PAUSE_MS)
                }
            }
            false
        } catch (e: Exception) {
            fresh.delete()
            false
        }
    }

    private fun cacheFile(device: String, key: String): File? = dirOf(device)?.let { File(File(it, CACHE), Wire.sha(key.toByteArray(Charsets.UTF_8)).take(40)) }

    /** A device's folder. A device id is letters and digits, never a path. */
    private fun dirOf(device: String): File? =
        device.takeIf { id -> id.isNotEmpty() && id.length <= 64 && id.all { it.isLetterOrDigit() || it == ':' || it == '-' } }?.let { File(folder, it.replace(':', '-')) }

    companion object {
        /** 500 MB to start, as the plan says. */
        const val CAP = 500L * 1024 * 1024
        private const val TRIES = 8
        private const val PAUSE_MS = 25L
        private const val CACHE = "cache"
    }
}
