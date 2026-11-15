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

import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sort
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.system.measureTimeMillis

/**
 * For trying this PC's device-page sources on the PC itself, before another device can ask for
 * them: `gradlew :windows:run --args=--check-pages` (or `--check-pages=write` to also send a small
 * file to Downloads and take it away again). It asks each source what another device would, and
 * prints what came back in counts and shapes only: never a file's name, a folder's, or anything
 * in them. It uses a folder of its own, not the garden's, and presses no play button.
 */
internal object PagesCheck {
    private var problems = 0

    private fun say(line: String) = println(line)

    private fun check(what: String, ok: Boolean) {
        if (!ok) problems++
        say((if (ok) "  ok    " else "  WRONG ") + what)
    }

    private fun code(block: () -> Unit): ServiceError.Code? = try {
        block()
        null
    } catch (e: ServiceError) {
        e.code
    }

    private fun oneDriveRunning(): Boolean = ProcessHandle.allProcesses().anyMatch { p ->
        p.info().command().map { it.endsWith("\\OneDrive.exe", ignoreCase = true) }.orElse(false)
    }

    private fun size(bytes: ByteArray?): String = bytes?.let { b ->
        runCatching { ImageIO.read(ByteArrayInputStream(b)) }.getOrNull()?.let { "${it.width}x${it.height}, ${b.size / 1024} KB" } ?: "${b.size} bytes, not a picture"
    } ?: "none"

    fun run(write: Boolean): Int {
        val native = WindowsHost.startNative()
        say("Native layer: " + if (native != null) "running" else "not found: no battery or media, thumbnails of JPEG, PNG, GIF and BMP only")
        val folder = File(System.getProperty("java.io.tmpdir"), "opengarden-check").apply { mkdirs() }
        val platform = WindowsPlatform(native, folder)
        val made = WindowsSources(native, platform)
        val told = CopyOnWriteArrayList<Overview>()
        val folders = CopyOnWriteArrayList<String>()
        val photosTold = CopyOnWriteArrayList<Unit>()
        made.serving(object : Changes {
            override fun catalogueChanged() {}
            override fun overviewChanged(overview: Overview) { told += overview }
            override fun folderChanged(path: String) { folders += path }
            override fun photosChanged() { photosTold += Unit }
        })

        say("\nOverview")
        val overview = made.overview
        lateinit var o: Overview
        val took = measureTimeMillis { o = overview.overview() }
        say("  battery ${o.battery ?: "none (a desktop)"}, plugged in ${o.charging}, system ${o.system}, network ${o.network}, in $took ms")
        say("  storage ${o.storageFree?.let { it / 1_000_000_000 }} GB free of ${o.storageTotal?.let { it / 1_000_000_000 }} GB")
        val playing = o.playing
        say(
            "  playing: " + if (playing == null) "nothing has a media session" else
                "playing ${playing.playing}, a title ${playing.title != null}, an artist ${playing.artist != null}, " +
                    "app ${playing.app?.let { "named" } ?: "unnamed"}, output ${if (playing.output == "its speakers") "its speakers" else if (playing.output != null) "named" else "none"}",
        )
        check("a system is named", o.system?.startsWith("Windows") == true)
        check("storage is known", (o.storageTotal ?: 0) > 0 && (o.storageFree ?: -1) >= 0)
        check("play and pause are offered with the native layer", (native != null) == ("media" in overview.abilities()))
        check("it doesn't ring", code { overview.ring() } == ServiceError.Code.NOT_OFFERED)

        say("\nFiles")
        val files = made.files
        val roots = files.roots()
        val home = System.getProperty("user.home").orEmpty()
        for (root in roots) {
            val first = files.list(root.path, Sort.NAME, null, 200)
            val where = if (root.path.contains("\\OneDrive", ignoreCase = true)) "in OneDrive" else if (root.path.startsWith(home, ignoreCase = true)) "in the home folder" else "elsewhere"
            say("  ${root.name}: $where, ${first.total} things, ${first.items.count { it.folder }} folders on the first page")
        }
        check("six or fewer roots, each once", roots.size in 1..6 && roots.map { it.path.lowercase() }.distinct().size == roots.size)
        val biggest = roots.maxByOrNull { files.list(it.path, Sort.NAME, null, 1).total ?: 0 }
        if (biggest != null) {
            var cursor: String? = null
            var walked = 0
            var pages = 0
            val time = measureTimeMillis {
                do {
                    val page = files.list(biggest.path, Sort.NAME, cursor, 200)
                    walked += page.items.size
                    cursor = page.next
                    pages++
                } while (cursor != null && pages < 500)
            }
            val total = files.list(biggest.path, Sort.NAME, null, 1).total
            check("${biggest.name} pages through: $walked in $pages pages of 200, total $total, in $time ms", walked == total)
            for (sort in Sort.entries) {
                val page = files.list(biggest.path, sort, null, 200).items
                val foldersFirst = page.dropWhile { it.folder }.none { it.folder }
                val ordered = when (sort) {
                    Sort.NAME -> true
                    Sort.MODIFIED -> page.filterNot { it.folder }.zipWithNext().all { (a, b) -> a.modified >= b.modified }
                    Sort.SIZE -> page.filterNot { it.folder }.zipWithNext().all { (a, b) -> a.size >= b.size }
                }
                check("sorted by ${sort.name.lowercase()}, folders first", foldersFirst && ordered)
            }
        }
        val windows = System.getenv("SystemRoot") ?: "C:\\Windows"
        check("a system file isn't offered", code { files.stat("$windows\\System32\\drivers\\etc\\hosts") } == ServiceError.Code.NOT_FOUND)
        check("nor the app data folder", code { files.list(System.getenv("APPDATA") ?: "C:\\", Sort.NAME, null, 10) } == ServiceError.Code.NOT_FOUND)
        roots.firstOrNull()?.let { root ->
            check("nor climbing out of a root", code { files.list(root.path + "\\..\\..", Sort.NAME, null, 10) } == ServiceError.Code.NOT_FOUND)
        }
        // A file on this PC's disk: one only in OneDrive would be downloaded, or can't be read at all
        // while OneDrive isn't running (tried below, apart).
        val listed = roots.asSequence().flatMap { files.list(it.path, Sort.SIZE, null, 200).items.asSequence() }.filter { !it.folder }.toList()
        val cloudOnly = listed.filter { Thumbnails.onlyInCloud(Paths.get(it.path)) }
        say("  of ${listed.size} files on the first pages, ${cloudOnly.size} are only in OneDrive; OneDrive running: ${oneDriveRunning()}")
        val small = listed.filter { it.size in 1..10_000_000 && it !in cloudOnly }.minByOrNull { it.size }
        if (small != null) {
            val half = small.size / 2
            val read = runCatching { files.read(small.path, half).use { it.readBytes().size.toLong() } }.getOrDefault(-1L)
            check("a file read from its middle: $read of ${small.size} bytes", read == small.size - half)
        }
        if (!oneDriveRunning()) cloudOnly.firstOrNull()?.let { away ->
            check("one only in OneDrive, with OneDrive not running, is refused plainly", code { files.read(away.path, 0).close() } == ServiceError.Code.FAILED)
        }
        val document = roots.asSequence().flatMap { files.list(it.path, Sort.NAME, null, 200).items.asSequence() }.firstOrNull { !it.folder && !it.thumbnail }
        if (document != null) check("no thumbnail of a file that has none", files.thumbnail(document.path, 256) == null)

        say("\nPhotos")
        val photos = made.photos
        lateinit var albums: List<dev.opengarden.core.pages.Album>
        val looked = measureTimeMillis { albums = photos.albums() }
        val special = setOf("Camera Roll", "Screenshots", "Pictures")
        for (album in albums.filter { it.name in special }) say("  ${album.name}: ${album.count}")
        say("  and ${albums.count { it.name !in special }} folders in Pictures with ${albums.filter { it.name !in special }.sumOf { it.count ?: 0 }} photos and videos, looked through in $looked ms")
        val all = photos.list(null, null, 200)
        val onDisk = { id: String -> !Thumbnails.onlyInCloud(Paths.get(id)) }
        say("  all: ${all.total}, of them videos on the first page: ${all.items.count { it.video }}, only in OneDrive on the first page: ${all.items.count { !onDisk(it.id) }}")
        check("newest first", all.items.zipWithNext().all { (a, b) -> a.taken >= b.taken })
        check("albums add up to all", albums.sumOf { it.count ?: 0 } == all.total)
        all.items.firstOrNull { !it.video && !onDisk(it.id) }?.let { away ->
            var thumb: ByteArray? = null
            val time = measureTimeMillis { thumb = photos.thumbnail(away.id, 256) }
            say("  newest picture only in OneDrive: thumbnail ${size(thumb)} in $time ms (none while OneDrive isn't running)")
            check("its thumbnail didn't download it", Thumbnails.onlyInCloud(Paths.get(away.id)))
        }
        // The rest with ones on the disk, so what's tried is this code and not OneDrive.
        val picture = photos.list(null, null, 1000).items.firstOrNull { !it.video && onDisk(it.id) }
        if (picture != null) {
            var thumb: ByteArray? = null
            var preview: ByteArray? = null
            val thumbTime = measureTimeMillis { thumb = photos.thumbnail(picture.id, 256) }
            val previewTime = measureTimeMillis { preview = runCatching { photos.preview(picture.id, 1600) }.getOrNull() }
            say("  newest picture: thumbnail ${size(thumb)} in $thumbTime ms, preview ${size(preview)} in $previewTime ms")
            check("its thumbnail fits 256", thumb?.let { b -> ImageIO.read(ByteArrayInputStream(b))?.let { maxOf(it.width, it.height) <= 256 } } == true)
            val stat = photos.stat(picture.id)
            check("stat gives the same photo", stat.id == picture.id && stat.size == picture.size)
            val head = runCatching { photos.read(picture.id, 0).use { it.readNBytes(16) } }.getOrDefault(ByteArray(0))
            check("its original starts as a picture does", head.size == 16)
        }
        val video = photos.list(null, null, 1000).items.firstOrNull { it.video && onDisk(it.id) }
        if (video != null) {
            var thumb: ByteArray? = null
            val time = measureTimeMillis { thumb = photos.thumbnail(video.id, 256) }
            say("  newest video: thumbnail ${size(thumb)} in $time ms")
            if (native != null) check("a video has a thumbnail from the shell", thumb != null)
        }
        check("a path outside isn't a photo", code { photos.stat("$windows\\Web\\Wallpaper\\Windows\\img0.jpg") } == ServiceError.Code.NOT_FOUND)
        check("the library has a generation once watched", photos.generation() != null)

        say("\nChanges")
        Thread.sleep(3000)
        say("  overview told ${told.size} times since starting (Windows tells the power state once on its own)")
        if (native != null) check("the native layer's power and media events arrive", told.isNotEmpty())
        if (write) {
            val incoming = files.write("OpenGarden check.txt", 11, "text/plain", Destination.DOWNLOADS, null)
            incoming.stream.write("hello there".toByteArray())
            val placed: FileEntry = incoming.commit()
            Thread.sleep(2500)
            val downloads = roots.firstOrNull { it.name == "Downloads" }?.path
            check("a file sent to Downloads lands there, and its folder is told as changed", placed.size == 11L && downloads != null && folders.any { it.equals(downloads, ignoreCase = true) })
            Files.deleteIfExists(Paths.get(placed.path))
            say("  (and taken away again)")
        }
        say("  photos told as changed ${photosTold.size} times")

        native?.close()
        say("\n" + if (problems == 0) "Everything as it should be." else "$problems wrong.")
        return if (problems == 0) 0 else 1
    }
}
