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

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Album
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.PhotosSource
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import java.io.InputStream

/**
 * The phone's photos and videos, from MediaStore: newest first, its folders ("buckets": Camera,
 * Screenshots, Download…) as albums. It needs Photos and videos allowed in full: Android's
 * "selected photos" access shows only a few, which the page would pass off as the whole library,
 * so it counts as not allowed. All files access also lets it read them.
 *
 * An id is "i" or "v" (image or video) and the item's MediaStore number.
 *
 * An original sent to another device keeps where it was taken, unless the person turns off Keep
 * where photos were taken ([keepPlaces]): then Android is asked for the copy without it, and a
 * JPEG's location is left out here as well ([PhotoPlaces]).
 */
class PhonePhotos(private val phone: PhoneSources) : PhotosSource {

    private val context = phone.context
    private val resolver = context.contentResolver
    private val receiving = Receiving(phone)
    private val settings = context.getSharedPreferences("pages_photos", android.content.Context.MODE_PRIVATE)

    /** Whether originals sent from here keep where they were taken. On unless the person turns it off. */
    var keepPlaces: Boolean
        get() = settings.getBoolean(KEEP_PLACES, true)
        set(value) = settings.edit().putBoolean(KEEP_PLACES, value).apply()

    private fun allowed() =
        phone.granted(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO) || Environment.isExternalStorageManager()

    override fun readiness(): Pair<Readiness, String?> =
        if (allowed()) Readiness.READY to null
        else Readiness.NEEDS_PERMISSION to "Photos need access to all photos and videos on ${phone.name()}"

    override fun abilities(): Set<String> = setOf(Abilities.WRITE)

    private val files: Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    /** Photos and videos only, in the library (not pending, not in the bin: MediaStore leaves those out itself). */
    private val media = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"

    /** Newest first by when it was taken; MediaStore fills that in from the file when the photo doesn't say. */
    private val newest = "${MediaStore.MediaColumns.DATE_TAKEN} DESC, ${MediaStore.MediaColumns._ID} DESC"

    private fun query(projection: Array<String>, selection: String, args: Array<String>, limit: Int? = null, offset: Int? = null): Cursor? =
        resolver.query(
            files,
            projection,
            Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, newest)
                if (limit != null) putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                if (offset != null) putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
            },
            null,
        )

    override fun albums(): List<Album> {
        phone.need(this)
        // Every item's bucket, newest first: the albums come out in the order they were last added to.
        val albums = LinkedHashMap<String, Pair<String, Int>>()
        query(arrayOf(MediaStore.MediaColumns.BUCKET_ID, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME), media, emptyArray())?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val (name, count) = albums[id] ?: ((c.getString(1)?.takeIf { it.isNotBlank() } ?: "Other") to 0)
                albums[id] = name to count + 1
            }
        }
        return albums.map { (id, it) -> Album(id, it.first, it.second) }
    }

    override fun list(album: String?, cursor: String?, limit: Int): Page<Photo> {
        phone.need(this)
        val selection = if (album != null) "$media AND ${MediaStore.MediaColumns.BUCKET_ID} = ?" else media
        val args = if (album != null) arrayOf(album) else emptyArray()
        val from = cursor?.toIntOrNull() ?: 0
        val items = mutableListOf<Photo>()
        query(PROJECTION, selection, args, limit, from)?.use { c -> while (c.moveToNext()) items += photo(c) }
        // How many in all, said with the first page only.
        val total = if (from == 0) query(arrayOf(MediaStore.MediaColumns._ID), selection, args)?.use { it.count } else null
        return Page(items, next = if (items.size >= limit) (from + items.size).toString() else null, total = total)
    }

    private fun photo(c: Cursor): Photo {
        val video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
        var width = c.getInt(4)
        var height = c.getInt(5)
        // The size as it is seen: a photo taken on its side is stored the other way round.
        if (c.getInt(6) % 180 != 0) width = height.also { height = width }
        return Photo(
            id = (if (video) "v" else "i") + c.getLong(0),
            video = video,
            taken = c.getLong(2).takeIf { it > 0 } ?: (c.getLong(3) * 1000),
            width = width,
            height = height,
            durationMs = if (video) c.getLong(7).takeIf { it > 0 } else null,
            name = c.getString(8),
            size = c.getLong(9).takeIf { it > 0 },
            mime = c.getString(10),
        )
    }

    /** The item's own URI, from its id. */
    private fun uri(id: String): Uri {
        val number = id.drop(1).toLongOrNull() ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That photo isn’t on ${phone.name()} any more.")
        return when (id.firstOrNull()) {
            'i' -> ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), number)
            'v' -> ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), number)
            else -> throw ServiceError(ServiceError.Code.NOT_FOUND, "That photo isn’t on ${phone.name()} any more.")
        }
    }

    override fun stat(id: String): Photo {
        phone.need(this)
        val number = id.drop(1).toLongOrNull()
        query(PROJECTION, "$media AND ${MediaStore.MediaColumns._ID} = ?", arrayOf(number.toString()))?.use { c ->
            if (c.moveToFirst()) return photo(c)
        }
        throw ServiceError(ServiceError.Code.NOT_FOUND, "That photo isn’t on ${phone.name()} any more.")
    }

    override fun thumbnail(id: String, size: Int): ByteArray? {
        phone.need(this)
        val uri = uri(id)
        return phone.thumbnail {
            runCatching { resolver.loadThumbnail(uri, Size(size, size), null) }.getOrNull()?.fit(size)?.jpeg()
        }
    }

    override fun preview(id: String, maxSide: Int): ByteArray {
        phone.need(this)
        val uri = uri(id)
        return phone.thumbnail {
            val bitmap = if (id.startsWith("i")) {
                runCatching {
                    // Decoded at the size asked for, never in full, and turned the way it was taken.
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                        val longer = maxOf(info.size.width, info.size.height)
                        if (longer > maxSide) {
                            val scale = maxSide.toFloat() / longer
                            decoder.setTargetSize(maxOf(1, (info.size.width * scale).toInt()), maxOf(1, (info.size.height * scale).toInt()))
                        }
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }.getOrNull()
            } else {
                // A video's preview is a frame of it; the video itself streams with read().
                runCatching { resolver.loadThumbnail(uri, Size(maxSide, maxSide), null) }.getOrNull()
            }
            bitmap?.fit(maxSide)?.jpeg(85) ?: throw ServiceError(ServiceError.Code.FAILED, "Couldn’t open that photo on ${phone.name()}.")
        }
    }

    override fun read(id: String, offset: Long): InputStream {
        phone.need(this)
        var uri = uri(id)
        val keep = keepPlaces
        // Asked for as the original, with this allowed, it keeps where it was taken; otherwise Android takes that out.
        if (keep && phone.granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) uri = MediaStore.setRequireOriginal(uri)
        // Left out: a JPEG's own record of it is found first, to send as zeros.
        val hidden = if (keep || !id.startsWith("i")) emptyList() else PhotoPlaces.ranges(head(uri))
        val file = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
            ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That photo isn’t on ${phone.name()} any more.")
        val stream = ParcelFileDescriptor.AutoCloseInputStream(file)
        if (offset > 0) stream.channel.position(offset)
        return phone.locks.holding(PhotoPlaces.leftOut(stream, offset, hidden))
    }

    /** The first bytes of [uri], where a photo says where it was taken. */
    private fun head(uri: Uri): ByteArray = runCatching {
        resolver.openInputStream(uri)?.use { input ->
            val bytes = ByteArray(PhotoPlaces.HEAD)
            var got = 0
            while (got < bytes.size) {
                val n = input.read(bytes, got, bytes.size - got)
                if (n < 0) break
                got += n
            }
            bytes.copyOf(got)
        }
    }.getOrNull() ?: ByteArray(0)

    override fun generation(): String? = runCatching {
        "${MediaStore.getVersion(context, MediaStore.VOLUME_EXTERNAL_PRIMARY)}/${MediaStore.getGeneration(context, MediaStore.VOLUME_EXTERNAL_PRIMARY)}"
    }.getOrNull()

    override fun write(name: String, size: Long, mime: String?): Incoming {
        val type = mime ?: Receiving.mimeOf(name)
        if (type == null || !(type.startsWith("image/") || type.startsWith("video/"))) {
            throw ServiceError(ServiceError.Code.FAILED, "Only photos and videos go in ${phone.name()}’s photos.")
        }
        return receiving.intoGallery(name, size, type)
    }

    // ---- Hearing changes ----

    private var observer: ContentObserver? = null
    @Volatile private var generationSent: String? = null
    private val tell = Runnable {
        val now = generation()
        if (now != null && now == generationSent) return@Runnable
        generationSent = now
        phone.out.photosChanged()
    }

    /** Hears the library change once it is allowed; a burst of changes (a run of shots) is told once. */
    internal fun listen() {
        phone.worker.post {
            if (observer != null || !allowed()) return@post
            generationSent = generation()
            observer = object : ContentObserver(phone.worker) {
                override fun onChange(selfChange: Boolean) {
                    phone.worker.removeCallbacks(tell)
                    phone.worker.postDelayed(tell, 2_000)
                }
            }.also {
                // MediaStore tells of a change under the volume's own name ("external_primary") as well as "external".
                for (volume in listOf(MediaStore.VOLUME_EXTERNAL, MediaStore.VOLUME_EXTERNAL_PRIMARY)) {
                    resolver.registerContentObserver(MediaStore.Images.Media.getContentUri(volume), true, it)
                    resolver.registerContentObserver(MediaStore.Video.Media.getContentUri(volume), true, it)
                }
            }
            android.util.Log.i(PhoneSources.TAG, "photos: listening for changes")
        }
    }

    private companion object {
        const val KEEP_PLACES = "keep_places"
        val PROJECTION = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.ORIENTATION,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
        )
    }
}
