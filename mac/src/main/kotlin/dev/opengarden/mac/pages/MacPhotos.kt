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

package dev.opengarden.mac.pages

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Album
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.PhotosSource
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * The Photos library, through PhotoKit in the native layer: albums, everything newest first,
 * thumbnails and previews made by Photos itself, and originals. An original that is only in
 * iCloud is fetched from there first (Photos does it), which can take a while for a long video.
 *
 * Photos asks the person once. Until they have said yes, this offers the tab as needing it, and
 * nothing in the library is touched.
 */
class MacPhotos(
    private val layer: Layer,
    private val pages: MacPages,
    /** Where originals are written while they are sent, and photos arriving before Photos takes them: emptied at start. */
    private val originals: File,
) : PhotosSource {
    init {
        originals.deleteRecursively()
        originals.mkdirs()
    }

    /** Originals already written, so a copy that resumes doesn't fetch it again. */
    private val written = ConcurrentHashMap<String, Original>()

    private class Original(val file: File, val name: String?, val mime: String?, @Volatile var used: Long)

    @Volatile private var watching = false

    init {
        layer.on("photos.changed") { pages.changes.photosChanged() }
        thread(name = "pages-photos", isDaemon = true) { if (status().first == "allowed") watch() }
    }

    /** Hears the library change, once it may be read (it may have been allowed in System Settings since). */
    private fun watch() {
        if (!watching) watching = layer.ask("photos.watch")?.bool("watching") == true
    }

    @Volatile private var lastStatus: Pair<String, String>? = null

    /**
     * What Photos says: whether the library may be read, and whether things may be added. When
     * the layer is too busy to say (making a large picture), what it said last: a page shouldn't
     * flip to "needs a permission" because the answer was slow.
     */
    private fun status(): Pair<String, String> {
        val answer = layer.ask("photos.status", 10) ?: return lastStatus ?: ("unknown" to "unknown")
        val read = answer.str("read") ?: "unknown"
        return ((if (read == "limited") "allowed" else read) to (answer.str("add") ?: "unknown")).also { lastStatus = it }
    }

    override fun readiness(): Pair<Readiness, String?> {
        val (read, _) = status()
        return when (read) {
            "allowed" -> Readiness.READY to null
            "denied", "restricted" -> Readiness.NEEDS_PERMISSION to pages.words.allowIn("Photos", "Photos")
            else -> Readiness.NEEDS_PERMISSION to pages.words.needs("Photos")
        }
    }

    override fun abilities(): Set<String> {
        val (read, add) = status()
        return if (read == "allowed" || add == "allowed" || add == "limited") setOf(Abilities.WRITE) else emptySet()
    }

    /** macOS's own question the first time; after a no, Photos in System Settings. */
    internal fun ask() {
        when (status().first) {
            "allowed" -> pages.changes.catalogueChanged()
            "unasked" -> {
                // Waits for the person's answer.
                layer.ask("photos.ask", 600)
                if (status().first == "allowed") watch()
                pages.changes.catalogueChanged()
            }
            else -> {
                pages.openSettings("Privacy_Photos")
                pages.watchUntilReady(this)
            }
        }
    }

    override fun albums(): List<Album> = call("photos.albums", 60).list("albums").mapNotNull { element ->
        val album = element as? JsonObject ?: return@mapNotNull null
        Album(id = album.str("id") ?: return@mapNotNull null, name = album.str("name") ?: return@mapNotNull null, count = album.int("count"))
    }

    override fun list(album: String?, cursor: String?, limit: Int): Page<Photo> {
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val take = limit.coerceIn(1, 500)
        val answer = call("photos.list", 30) {
            album?.let { put("album", it) }
            put("offset", offset)
            put("limit", take)
        }
        val total = answer.int("total") ?: 0
        val items = answer.list("items").mapNotNull { (it as? JsonObject)?.let(::photo) }
        return Page(items, (offset + take).takeIf { it < total }?.toString(), total)
    }

    override fun stat(id: String): Photo {
        val photo = photo(call("photos.stat", 30) { put("item", id) }) ?: throw failed(pages.words.gone("photo"), ServiceError.Code.NOT_FOUND)
        return written[id]?.let { photo.copy(size = it.file.length()) } ?: photo
    }

    /**
     * Whether the original is only in iCloud, so fetching it means Photos downloading it first
     * ("Getting it from iCloud on Jeff's MacBook Pro"). Null if Photos won't say.
     */
    fun inCloud(id: String): Boolean? = runCatching { call("photos.stat", 30) { put("item", id) }.bool("inCloud") }.getOrNull()

    override fun thumbnail(id: String, size: Int): ByteArray? = call("photos.picture", 30) {
        put("item", id)
        put("size", size)
    }.bytes("data")

    override fun preview(id: String, maxSide: Int): ByteArray = call("photos.picture", 90) {
        put("item", id)
        put("size", maxSide)
    }.bytes("data") ?: throw failed(pages.words.wrong())

    override fun read(id: String, offset: Long): InputStream {
        tidy()
        val original = written[id]?.takeIf { it.file.isFile } ?: export(id)
        original.used = System.currentTimeMillis()
        val input = FileInputStream(original.file)
        input.channel.position(offset.coerceAtLeast(0))
        return object : FilterInputStream(input) {
            override fun close() {
                super.close()
                original.used = System.currentTimeMillis()
            }
        }
    }

    override fun generation(): String? = runCatching { call("photos.token", 10).str("token") }.getOrNull()

    override fun write(name: String, size: Long, mime: String?): Incoming {
        val clean = MacFiles.cleanName(name)
        val file = File(originals, "in-" + UUID.randomUUID() + "-" + clean)
        val video = mime?.startsWith("video/") ?: (MacFiles.mimeOf(clean)?.startsWith("video/") == true)
        return object : Incoming {
            override val stream: OutputStream = Files.newOutputStream(file.toPath())

            override fun commit(): FileEntry {
                stream.close()
                val answer = layer.ask("photos.add", 300) {
                    put("path", file.absolutePath)
                    put("name", clean)
                    put("video", video)
                }
                val length = file.length()
                file.delete()
                if (answer == null) throw failed(pages.words.noNative())
                when (answer.error) {
                    null -> return FileEntry(path = answer.str("id") ?: "", name = clean, size = length, modified = System.currentTimeMillis(), mime = mime ?: MacFiles.mimeOf(clean))
                    "denied" -> throw failed(pages.words.allowIn("Photos", "Photos"), ServiceError.Code.NEEDS_PERMISSION)
                    else -> throw failed("Photos on ${pages.words.device} couldn't add it.")
                }
            }

            override fun abort() {
                runCatching { stream.close() }
                file.delete()
            }
        }
    }

    /** Has Photos write the original out (from iCloud if need be) and keeps it a while. */
    private fun export(id: String): Original {
        // Long videos only in iCloud take minutes to come down.
        val answer = call("photos.original", 30 * 60) {
            put("item", id)
            put("folder", originals.absolutePath)
        }
        val file = answer.str("path")?.let(::File)?.takeIf { it.isFile } ?: throw failed(pages.words.gone("photo"), ServiceError.Code.NOT_FOUND)
        return Original(file, answer.str("name"), answer.str("mime"), System.currentTimeMillis()).also { written[id] = it }
    }

    /** Forgets originals nobody has read for ten minutes. */
    private fun tidy() {
        val old = System.currentTimeMillis() - 10 * 60_000
        for ((id, original) in written) if (original.used < old) {
            written.remove(id)
            original.file.delete()
        }
    }

    private fun photo(found: JsonObject): Photo? = Photo(
        id = found.str("id") ?: return null,
        video = found.bool("video") == true,
        taken = found.long("taken") ?: 0,
        width = found.int("width") ?: 0,
        height = found.int("height") ?: 0,
        durationMs = found.long("durationMs"),
        name = found.str("name"),
        mime = found.str("mime"),
    )

    /** Asks the native layer, turning its one-word refusals into words for the page. */
    private fun call(command: String, seconds: Long, with: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val answer = layer.ask(command, seconds, with) ?: throw failed(pages.words.noNative(), ServiceError.Code.BUSY)
        return when (answer.error) {
            null -> answer.also { watch() }
            "denied" -> throw failed(readiness().second ?: pages.words.needs("Photos"), ServiceError.Code.NEEDS_PERMISSION)
            "missing" -> throw failed(pages.words.gone("photo"), ServiceError.Code.NOT_FOUND)
            else -> throw failed(pages.words.wrong())
        }
    }
}
