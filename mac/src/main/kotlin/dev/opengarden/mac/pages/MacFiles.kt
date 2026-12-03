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
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.FilesSource
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sort
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The home folder's places: Desktop, Documents, Downloads, Pictures, Music and Movies, and nothing
 * outside them (no system folders, no app data, nothing hidden, no app or library packages).
 *
 * macOS asks the person once before an app may look in Desktop, Documents or Downloads. That
 * question isn't asked behind their back: until this Mac's page has been asked for them (another
 * device pressed Ask, which brings up macOS's question here), those three answer NEEDS_PERMISSION
 * without being touched. Once asked, a folder macOS keeps closed says where to open it.
 *
 * A look into a folder that macOS holds while its question waits for the person (Desktop,
 * Documents or Downloads after the app's signature changed, Music's or Movies' library) is given
 * a few seconds; then that place answers "macOS is asking" at once until the look gets through,
 * so one unanswered question never takes the threads that every other request needs (finding 2).
 */
class MacFiles(
    home: File,
    folder: File,
    private val layer: Layer?,
    private val pages: MacPages,
) : FilesSource {
    private val home: Path = home.toPath().toAbsolutePath().normalize()

    /** The places offered, in the order Finder lists them. */
    private val places: List<Pair<Path, String>> = PLACES.map { this.home.resolve(it) to it }

    /** Which of the guarded folders have had macOS's question, kept between runs. */
    private val askedFile = File(folder, "mac-pages-asked.txt")

    @Volatile private var asked: Set<String> = runCatching { askedFile.readLines().filter { it in GUARDED }.toSet() }.getOrDefault(emptySet())

    private val canSearch = File("/usr/bin/mdfind").canExecute()

    /** Looks macOS is holding (its question about a folder, waiting for the person), by what they look at. */
    private val held = java.util.concurrent.ConcurrentHashMap<Path, java.util.concurrent.CompletableFuture<*>>()

    /** Where looks into the places run, so that one macOS holds can be left waiting. */
    private val lookers = java.util.concurrent.Executors.newCachedThreadPool { java.lang.Thread(it, "pages-files-look").apply { isDaemon = true } }

    /**
     * Runs [work], which looks at [key], for at most [ms]: what it gives, or null when it took
     * longer (it is then left to finish, [key] counts as held meanwhile, and [freed] runs when it
     * does). Null at once while an earlier look at [key] is held. Its own exceptions come out as
     * they are.
     */
    private fun <T> inTime(key: Path, ms: Long, freed: () -> Unit, work: () -> T): Result<T>? {
        if (held[key]?.isDone == false) return null
        val look = java.util.concurrent.CompletableFuture.supplyAsync({ work() }, lookers)
        return try {
            Result.success(look.get(ms, TimeUnit.MILLISECONDS))
        } catch (e: java.util.concurrent.TimeoutException) {
            held[key] = look
            look.whenComplete { _, _ ->
                held.remove(key, look)
                runCatching(freed)
            }
            null
        } catch (e: java.util.concurrent.ExecutionException) {
            Result.failure(e.cause ?: e)
        }
    }

    @Volatile private var lastSearch: Pair<String, List<FileEntry>>? = null

    override fun abilities(): Set<String> = buildSet {
        add(Abilities.WRITE)
        if (canSearch) add(Abilities.SEARCH)
    }

    // Desktop, Documents and Downloads are always there on a Mac, and aren't looked at to see.
    override fun roots(): List<Root> = places.filter { (path, name) -> name in GUARDED || Files.isDirectory(path) }.map { (path, name) -> Root(path.toString(), name, asks = name in GUARDED) }

    override fun list(path: String, sort: Sort, cursor: String?, limit: Int): Page<FileEntry> {
        val folder = place(path)
        if (!Files.isDirectory(folder)) throw failed(pages.words.gone("folder"), ServiceError.Code.NOT_FOUND)
        val all = guarded(folder) { Files.newDirectoryStream(folder).use { stream -> stream.mapNotNull(::entry) } }
        val sorted = all.sortedWith(order(sort))
        return page(sorted, cursor, limit) { entry -> if (entry.folder) entry.copy(items = count(Path.of(entry.path))) else entry }
    }

    override fun stat(path: String): FileEntry {
        val at = place(path)
        return guarded(at) { entry(at) } ?: throw failed(pages.words.gone("file"), ServiceError.Code.NOT_FOUND)
    }

    /** Spotlight's own index, by name, in the places this Mac offers. Newest first. */
    override fun search(query: String, cursor: String?, limit: Int): Page<FileEntry> {
        val wanted = query.trim()
        if (wanted.isEmpty() || !canSearch) return Page(emptyList())
        val found = lastSearch?.takeIf { it.first == wanted && cursor != null }?.second ?: spotlight(wanted).also { lastSearch = wanted to it }
        return page(found, cursor, limit) { it }
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
        val at = place(path)
        if (!thumbnailable(at.fileName.toString())) return null
        val answer = layer?.ask("files.thumb", 20) {
            put("path", at.toString())
            put("size", size)
        } ?: return null
        return answer.bytes("data")
    }

    override fun read(path: String, offset: Long): InputStream {
        val at = place(path)
        return guarded(at) {
            if (!Files.isRegularFile(at)) throw failed(pages.words.gone("file"), ServiceError.Code.NOT_FOUND)
            val channel = FileChannel.open(at, StandardOpenOption.READ)
            channel.position(offset.coerceAtLeast(0))
            Channels.newInputStream(channel)
        }
    }

    override fun write(name: String, size: Long, mime: String?, to: Destination, folder: String?): Incoming {
        val into = when (to) {
            Destination.FOLDER -> place(folder ?: throw failed(pages.words.notShared(), ServiceError.Code.NOT_FOUND))
            // A Mac keeps what is sent to it in Downloads, photos too (they can be added to Photos from there).
            Destination.DOWNLOADS, Destination.GALLERY -> home.resolve("Downloads")
        }
        // Saving into a guarded folder is itself the moment macOS asks, if it hasn't yet.
        rootOf(into)?.second?.takeIf { it in GUARDED }?.let(::markAsked)
        return guarded(into) {
            if (!Files.isDirectory(into)) throw failed(pages.words.gone("folder"), ServiceError.Code.NOT_FOUND)
            if (size > 0 && Files.getFileStore(into).usableSpace < size) throw failed(pages.words.noRoom(), ServiceError.Code.TOO_LARGE)
            Arriving(into, cleanName(name))
        }
    }

    /**
     * Brings up macOS's question for each guarded folder not yet asked about, one after another
     * (each waits for the person's answer). If all were asked already and some are still closed,
     * opens Files & Folders in System Settings instead, where they are turned on. Returns at once:
     * the waiting is done on a thread of its own, never on one that answers requests.
     */
    internal fun ask() {
        // A question macOS already has up for one of them waits for the person there.
        if (GUARDED.any { held[home.resolve(it)]?.isDone == false }) return
        val unasked = GUARDED.filter { it !in asked }
        if (unasked.isEmpty()) {
            thread {
                if (GUARDED.all { open(home.resolve(it)) }) {
                    changedAll()
                    return@thread
                }
                pages.openSettings("Privacy_FilesAndFolders")
                for (attempt in 1..150) {
                    Thread.sleep(2_000)
                    if (GUARDED.all { open(home.resolve(it)) }) {
                        changedAll()
                        break
                    }
                }
            }
            return
        }
        for (name in unasked) markAsked(name)
        thread {
            for (name in unasked) open(home.resolve(name))
            changedAll()
        }
    }

    private fun thread(run: () -> Unit) = kotlin.concurrent.thread(name = "pages-files", isDaemon = true) { run() }

    private fun changedAll() {
        pages.changes.catalogueChanged()
        for (name in GUARDED) pages.changes.folderChanged(home.resolve(name).toString())
    }

    /** Whether macOS lets this app look in [folder] (asking, if it never has). */
    private fun open(folder: Path): Boolean = runCatching { Files.newDirectoryStream(folder).use { it.iterator().hasNext() }; true }.getOrDefault(false)

    @Synchronized
    private fun markAsked(name: String) {
        if (name in asked) return
        asked = asked + name
        runCatching {
            askedFile.parentFile.mkdirs()
            askedFile.writeText(asked.joinToString("\n", postfix = "\n"))
        }
    }

    private fun rootOf(path: Path): Pair<Path, String>? = places.firstOrNull { (root, _) -> path.startsWith(root) }

    /**
     * Where [path] is, checked to be inside one of the places: not hidden, not inside a package,
     * and (followed through any links) still inside them. Guarded folders not yet asked about are
     * refused without being touched.
     */
    private fun place(path: String): Path {
        val at = runCatching { Path.of(path).toAbsolutePath().normalize() }.getOrNull() ?: throw failed(pages.words.notShared(), ServiceError.Code.NOT_FOUND)
        val (root, name) = rootOf(at) ?: throw failed(pages.words.notShared(), ServiceError.Code.NOT_FOUND)
        val inside = root.relativize(at)
        if (inside.toString().isNotEmpty() && inside.any { hidden(it.toString()) || packaged(it.toString()) }) throw failed(pages.words.notShared(), ServiceError.Code.NOT_FOUND)
        if (name in GUARDED && name !in asked) throw failed(pages.words.folder(name, asked = false), ServiceError.Code.NEEDS_PERMISSION)
        if (at != root) {
            // A link inside may lead anywhere: where it really leads must be one of the places too.
            val real = guarded(at) {
                try {
                    at.toRealPath()
                } catch (e: NoSuchFileException) {
                    throw failed(pages.words.gone("file"), ServiceError.Code.NOT_FOUND, e)
                }
            }
            val realRoots = places.filter { (_, n) -> n !in GUARDED || n in asked }.mapNotNull { (p, _) -> runCatching { p.toRealPath() }.getOrNull() }
            if (realRoots.none { real.startsWith(it) }) throw failed(pages.words.notShared(), ServiceError.Code.NOT_FOUND)
        }
        return at
    }

    /**
     * Runs [work] on something in [path]'s place, turning macOS's refusals into words. Held by
     * macOS's question for longer than [HELD_MS], or while an earlier look in the same place is,
     * it says macOS is asking; the place's listing is told to refresh once the look gets through.
     */
    private fun <T> guarded(path: Path, work: () -> T): T {
        val (root, name) = rootOf(path) ?: (path to (path.fileName?.toString() ?: "it"))
        val result = inTime(root, HELD_MS, freed = { pages.changes.folderChanged(root.toString()) }) { refusals(path, work) }
            ?: throw failed(pages.words.macAsking(name), ServiceError.Code.NEEDS_PERMISSION)
        return result.getOrThrow()
    }

    private fun <T> refusals(path: Path, work: () -> T): T = try {
        work()
    } catch (e: ServiceError) {
        throw e
    } catch (e: NoSuchFileException) {
        throw failed(pages.words.gone("file"), ServiceError.Code.NOT_FOUND, e)
    } catch (e: FileSystemException) {
        if (!refused(e)) throw failed(pages.words.wrong(), cause = e)
        val name = rootOf(path)?.second
        if (name in GUARDED) throw failed(pages.words.folder(name!!, asked = true), ServiceError.Code.NEEDS_PERMISSION, e)
        throw failed("That can't be opened on ${pages.words.device}.", ServiceError.Code.NEEDS_PERMISSION, e)
    } catch (e: java.io.IOException) {
        throw failed(pages.words.wrong(), cause = e)
    }

    private fun refused(e: FileSystemException) = e is AccessDeniedException || e.reason?.contains("not permitted") == true

    /** How [path] is listed; null for what isn't offered (hidden, a package, a broken link). */
    private fun entry(path: Path): FileEntry? {
        val name = path.fileName?.toString() ?: return null
        if (hidden(name)) return null
        val attributes = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java) }.getOrNull() ?: return null
        if (attributes.isDirectory && packaged(name)) return null
        if (!attributes.isDirectory && !attributes.isRegularFile) return null
        val folder = attributes.isDirectory
        return FileEntry(
            path = path.toString(),
            name = name,
            folder = folder,
            size = if (folder) 0 else attributes.size(),
            modified = attributes.lastModifiedTime().toMillis(),
            mime = if (folder) null else mimeOf(name),
            thumbnail = !folder && thumbnailable(name),
        )
    }

    /**
     * How many things a folder shows, up to a point; null if it can't be told quickly (Music's
     * own library, which macOS asks about before anyone may look in, says nothing until answered).
     */
    private fun count(folder: Path): Int? = inTime(folder, COUNT_MS, freed = {}) {
        Files.newDirectoryStream(folder).use { stream -> stream.asSequence().take(10_000).count { !hidden(it.fileName.toString()) } }
    }?.getOrNull()

    private fun spotlight(query: String): List<FileEntry> {
        val found = LinkedHashSet<String>()
        for ((root, name) in places) {
            if (name in GUARDED && name !in asked) continue
            val process = runCatching {
                ProcessBuilder("/usr/bin/mdfind", "-onlyin", root.toString(), "-name", query)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            }.getOrNull() ?: continue
            process.inputStream.bufferedReader().useLines { lines -> lines.take(SEARCH_MAX).forEach { found += it } }
            if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroy()
        }
        return found.asSequence()
            .mapNotNull { runCatching { place(it) }.getOrNull() }
            .mapNotNull { runCatching { entry(it) }.getOrNull() }
            .take(SEARCH_MAX)
            .sortedByDescending { it.modified }
            .toList()
    }

    private fun <T> page(all: List<T>, cursor: String?, limit: Int, finish: (T) -> T): Page<T> {
        val from = cursor?.toIntOrNull()?.coerceIn(0, all.size) ?: 0
        val take = limit.coerceIn(1, 500)
        val items = all.subList(from, minOf(all.size, from + take)).map(finish)
        val next = (from + take).takeIf { it < all.size }?.toString()
        return Page(items, next, all.size)
    }

    /** A file arriving from another device: written beside where it lands, hidden, then put in place under a name not yet taken. */
    private inner class Arriving(private val folder: Path, private val name: String) : Incoming {
        private val partial: Path = folder.resolve(".$name.${UUID.randomUUID().toString().take(8)}.opengarden-part")
        override val stream: OutputStream = Files.newOutputStream(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)

        override fun commit(): FileEntry {
            stream.close()
            // Sent from another device: marked as downloaded before it is in place (security #12).
            dev.opengarden.core.pages.Downloaded.mark(partial)
            val target = reserve(folder, name)
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return entry(target) ?: FileEntry(target.toString(), target.fileName.toString(), size = Files.size(target))
        }

        override fun abort() {
            runCatching { stream.close() }
            runCatching { Files.deleteIfExists(partial) }
        }
    }

    companion object {
        val PLACES = listOf("Desktop", "Documents", "Downloads", "Pictures", "Music", "Movies")

        /** The folders macOS asks about before an app may look in them. */
        val GUARDED = setOf("Desktop", "Documents", "Downloads")

        /** How long a look into a place may be held by macOS's question before it says macOS is asking. */
        const val HELD_MS = 5_000L

        /** How long a folder's count may take before it is left out. */
        const val COUNT_MS = 1_500L

        private const val SEARCH_MAX = 1000

        /** Folders macOS shows as one thing: apps, libraries, bundles. Their insides are app data. */
        private val PACKAGES = setOf(
            "app", "photoslibrary", "musiclibrary", "tvlibrary", "imovielibrary", "photolibrary", "aplibrary", "migratedphotolibrary",
            "fcpbundle", "logicx", "band", "bundle", "framework", "plugin", "kext", "pkg", "mpkg", "xcodeproj", "xcworkspace",
            "playground", "rtfd", "key", "pages", "numbers", "theater", "photosLibrary",
        ).map { it.lowercase() }.toSet()

        internal fun hidden(name: String) = name.startsWith(".") || name == "Icon\r" || name.endsWith(".opengarden-part")

        internal fun packaged(name: String) = name.substringAfterLast('.', "").lowercase().let { it.isNotEmpty() && it in PACKAGES } || name == "Photo Booth Library"

        /** A name safe to save under: no folders in it, nothing hidden, not empty. */
        internal fun cleanName(name: String): String {
            val base = name.replace('/', '-').replace(':', '-').replace(Char(0), '-').trim().trimStart('.')
            return base.ifEmpty { "file" }.take(240)
        }

        /** Reserves "name", or "name (2).ext" and on, so nothing is ever written over. */
        internal fun reserve(folder: Path, name: String): Path {
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            val stem = name.substring(0, dot)
            val ext = name.substring(dot)
            var n = 1
            while (true) {
                val candidate = folder.resolve(if (n == 1) name else "$stem ($n)$ext")
                try {
                    Files.createFile(candidate)
                    return candidate
                } catch (_: FileAlreadyExistsException) {
                    n++
                }
            }
        }

        private fun order(sort: Sort): Comparator<FileEntry> {
            val folders = compareByDescending<FileEntry> { it.folder }
            val byName = Comparator<FileEntry> { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name) }
            return when (sort) {
                Sort.NAME -> folders.then(byName)
                Sort.MODIFIED -> folders.thenByDescending<FileEntry> { it.modified }.then(byName)
                Sort.SIZE -> folders.thenByDescending<FileEntry> { it.size }.then(byName)
            }
        }

        private val TYPES = mapOf(
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "heic" to "image/heic",
            "heif" to "image/heif", "webp" to "image/webp", "tif" to "image/tiff", "tiff" to "image/tiff", "bmp" to "image/bmp",
            "svg" to "image/svg+xml", "dng" to "image/x-adobe-dng", "raw" to "image/x-raw", "cr2" to "image/x-canon-cr2",
            "mov" to "video/quicktime", "mp4" to "video/mp4", "m4v" to "video/x-m4v", "avi" to "video/x-msvideo", "mkv" to "video/x-matroska",
            "webm" to "video/webm", "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "wav" to "audio/wav",
            "aiff" to "audio/aiff", "flac" to "audio/flac", "ogg" to "audio/ogg", "pdf" to "application/pdf", "txt" to "text/plain",
            "md" to "text/markdown", "rtf" to "application/rtf", "html" to "text/html", "htm" to "text/html", "csv" to "text/csv",
            "json" to "application/json", "xml" to "application/xml", "zip" to "application/zip", "dmg" to "application/x-apple-diskimage",
            "doc" to "application/msword", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xls" to "application/vnd.ms-excel", "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "ppt" to "application/vnd.ms-powerpoint", "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "key" to "application/vnd.apple.keynote", "pages" to "application/vnd.apple.pages", "numbers" to "application/vnd.apple.numbers",
            "epub" to "application/epub+zip", "apk" to "application/vnd.android.package-archive",
        )

        internal fun mimeOf(name: String): String? = TYPES[name.substringAfterLast('.', "").lowercase()]

        /** What QuickLook makes a real thumbnail of: pictures, videos, PDFs and documents. */
        internal fun thumbnailable(name: String): Boolean {
            val mime = mimeOf(name) ?: return false
            return mime.startsWith("image/") || mime.startsWith("video/") || mime == "application/pdf" || mime.startsWith("text/") ||
                mime.contains("officedocument") || mime.contains("apple.") || mime == "application/rtf" || mime == "application/epub+zip"
        }
    }
}
