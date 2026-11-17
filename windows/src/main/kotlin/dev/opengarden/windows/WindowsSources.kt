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

import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Shell32Util
import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sources
import dev.opengarden.desktop.Native
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributes

/**
 * What this PC shows the rest of the garden on its device page: its overview, the person's own
 * folders, and the pictures in them. A PC offers no contacts, notifications or messages. Each
 * answer is read from Windows when it is asked for; nothing is gathered ahead, and the folders are
 * watched only once a page has asked for files or photos. No permission is needed for any of it.
 */
class WindowsSources(native: Native?, platform: WindowsPlatform, folders: UserFolders = UserFolders.find()) {
    private val thumbnails = Thumbnails(native, File(platform.folder, "shell-thumbnails"))
    private val watch = FolderWatch(folders.watched, ::heard)
    val overview = WindowsOverview(native, platform)
    val files = WindowsFiles(folders, thumbnails, watch, platform.name)
    val photos = WindowsPhotos(folders, thumbnails, watch, platform.name)
    val sources = Sources(overview = overview, files = files, photos = photos)

    /** The person's Downloads, where Windows keeps it (often in OneDrive, or on another drive): where copies from other devices go. */
    val downloads: File? = folders.downloads?.toFile()

    @Volatile private var changes: Changes? = null

    /** Where the sources say what changed, once the device's services run. */
    fun serving(changes: Changes) {
        this.changes = changes
        overview.serving(changes)
    }

    private fun heard(changed: Set<Path>) {
        files.changed(changed)
        val photosToo = photos.changed(changed)
        val changes = changes ?: return
        for (folder in changed) changes.folderChanged(folder.toString())
        if (photosToo) changes.photosChanged()
    }
}

/**
 * The person's own folders, where Windows says they are now. Any of them may have been moved, into
 * OneDrive most often, so they are asked of Windows (SHGetKnownFolderPath) and never assumed. Each
 * is kept as its real path, links and junctions followed, so a path handed back can be checked
 * against them exactly.
 */
class UserFolders(
    desktop: Path?,
    documents: Path?,
    downloads: Path?,
    pictures: Path?,
    music: Path?,
    videos: Path?,
    cameraRoll: Path?,
    screenshots: Path?,
) {
    val downloads: Path? = real(downloads)
    val pictures: Path? = real(pictures)
    val cameraRoll: Path? = real(cameraRoll)
    val screenshots: Path? = real(screenshots)

    /** What Files offers, in the order Explorer lists them: those that are there, each once. */
    val roots: List<Pair<String, Path>> = listOf(
        "Desktop" to real(desktop),
        "Documents" to real(documents),
        "Downloads" to this.downloads,
        "Pictures" to this.pictures,
        "Music" to real(music),
        "Videos" to real(videos),
    ).mapNotNull { (name, path) -> path?.let { name to it } }.distinctBy { it.second }

    val rootPaths: List<Path> = roots.map { it.second }

    /** Where photos are: Pictures, and Camera Roll and Screenshots wherever they are kept (inside Pictures, as a rule). */
    val photoRoots: List<Path> = outermost(listOfNotNull(this.pictures, this.cameraRoll, this.screenshots))

    /** Where photos sent here go: Pictures\OpenGarden, as on a phone. */
    val received: Path? = this.pictures?.resolve("OpenGarden")

    /** Every folder to watch: the roots and the photo roots, none inside another. */
    val watched: List<Path> = outermost(rootPaths + photoRoots)

    /**
     * [path] as this PC's own, if it lies inside one of [within]: its real path, so no link leads
     * out. Null if not, or not there, or hidden.
     *
     * Another device's word is checked before anything is looked up (security #10): only a plain
     * path on a drive of this PC ([local]), and inside [within] as written. Looking up a network
     * path (`\\host\share\...`) would make Windows connect to that host and hand it the person's
     * sign-in (their NTLM hash). Only then is it resolved, and checked again where it really is.
     * A hidden or system file or folder on the way is refused as if it weren't there, as listings
     * leave them out (security #19).
     */
    fun inside(path: String, within: List<Path>): Path? {
        if (!local(path)) return null
        val asked = runCatching { Paths.get(path) }.getOrNull()?.takeIf { it.isAbsolute }?.normalize() ?: return null
        val root = within.firstOrNull { asked.startsWith(it) } ?: return null
        val real = runCatching { asked.toRealPath() }.getOrNull() ?: return null
        val inside = within.firstOrNull { real.startsWith(it) } ?: return null
        var step: Path? = real
        while (step != null && step != inside) {
            val attributes = runCatching { Files.readAttributes(step, BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: return null
            if (hidden(step, attributes)) return null
            step = step.parent
        }
        return real.takeIf { root.root == it.root }
    }

    companion object {
        /**
         * Whether [path], as another device sent it, is a plain path on one of this PC's drives:
         * `C:\...`, no network or device path (`\\server\share`, `//server`, `\\?\`, `\\.\`), no
         * alternate data stream (`file:stream`), no characters Windows doesn't allow in names.
         */
        fun local(path: String): Boolean {
            if (path.length < 3 || path.length > 32_000) return false
            val p = path.replace('/', '\\')
            if (!p[0].isLetter() || p[0].code > 127 || p[1] != ':' || p[2] != '\\') return false
            if (p.indexOf(':', 2) >= 0) return false
            return p.none { it < ' ' || it in "<>\"|?*" }
        }

        private val CAMERA_ROLL = Guid.GUID.fromString("{AB5FB87B-7CE2-4F83-915D-550846C9537B}")
        private val SCREENSHOTS = Guid.GUID.fromString("{B7BEDE81-DF94-4682-A7D8-57A52620B86F}")

        /** The folders of the person running the app, as Windows says; under their home folder where it can't say. */
        fun find(): UserFolders {
            val home = System.getProperty("user.home")
            fun known(id: Guid.GUID, vararg usual: String): Path? =
                runCatching { Paths.get(Shell32Util.getKnownFolderPath(id)) }.getOrNull()
                    ?: home?.let { runCatching { Paths.get(it, *usual) }.getOrNull() }
            return UserFolders(
                desktop = known(KnownFolders.FOLDERID_Desktop, "Desktop"),
                documents = known(KnownFolders.FOLDERID_Documents, "Documents"),
                downloads = known(KnownFolders.FOLDERID_Downloads, "Downloads"),
                pictures = known(KnownFolders.FOLDERID_Pictures, "Pictures"),
                music = known(KnownFolders.FOLDERID_Music, "Music"),
                videos = known(KnownFolders.FOLDERID_Videos, "Videos"),
                cameraRoll = known(CAMERA_ROLL, "Pictures", "Camera Roll"),
                screenshots = known(SCREENSHOTS, "Pictures", "Screenshots"),
            )
        }

        private fun real(path: Path?): Path? = path?.let { runCatching { it.toRealPath() }.getOrNull() }?.takeIf { Files.isDirectory(it) }

        private fun outermost(paths: List<Path>): List<Path> =
            paths.distinct().filter { path -> paths.none { other -> other != path && path.startsWith(other) } }
    }
}

/** What a file is, by its name: its type, and whether it is a picture or a video. */
internal object Kinds {
    private val pictures = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "jpe" to "image/jpeg", "jfif" to "image/jpeg",
        "png" to "image/png", "gif" to "image/gif", "bmp" to "image/bmp", "webp" to "image/webp",
        "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif", "tif" to "image/tiff", "tiff" to "image/tiff",
        "dng" to "image/x-adobe-dng", "cr2" to "image/x-canon-cr2", "cr3" to "image/x-canon-cr3", "nef" to "image/x-nikon-nef",
        "arw" to "image/x-sony-arw",
    )
    private val videos = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mov" to "video/quicktime", "avi" to "video/x-msvideo",
        "wmv" to "video/x-ms-wmv", "mkv" to "video/x-matroska", "webm" to "video/webm", "3gp" to "video/3gpp",
        "mts" to "video/mp2t", "m2ts" to "video/mp2t",
    )
    private val others = mapOf(
        "pdf" to "application/pdf", "txt" to "text/plain", "log" to "text/plain", "md" to "text/markdown", "csv" to "text/csv",
        "htm" to "text/html", "html" to "text/html", "json" to "application/json", "xml" to "application/xml",
        "rtf" to "application/rtf", "svg" to "image/svg+xml", "ico" to "image/x-icon",
        "zip" to "application/zip", "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar",
        "gz" to "application/gzip", "tar" to "application/x-tar",
        "doc" to "application/msword", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel", "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint", "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text", "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "wav" to "audio/wav", "flac" to "audio/flac",
        "ogg" to "audio/ogg", "opus" to "audio/opus", "wma" to "audio/x-ms-wma",
        "exe" to "application/vnd.microsoft.portable-executable", "msi" to "application/x-msi",
        "apk" to "application/vnd.android.package-archive", "iso" to "application/x-iso9660-image",
    )

    /** Pictures Java reads itself, for a thumbnail without the native layer. */
    val readable = setOf("jpg", "jpeg", "jpe", "jfif", "png", "gif", "bmp")

    fun extension(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun mime(name: String): String? = extension(name).let { pictures[it] ?: videos[it] ?: others[it] }

    fun isPicture(name: String): Boolean = extension(name) in pictures

    fun isVideo(name: String): Boolean = extension(name) in videos

    fun isMedia(name: String): Boolean = extension(name).let { it in pictures || it in videos }
}

/** Whether Explorer hides it (hidden or a system file, such as desktop.ini). Elsewhere, for trying it out: a name starting with a dot. */
internal fun hidden(path: Path, attributes: BasicFileAttributes): Boolean =
    (attributes as? DosFileAttributes)?.let { it.isHidden || it.isSystem } ?: (path.fileName?.toString()?.startsWith(".") == true)

/**
 * Whether a folder or file that is a link, or a junction, leads only to somewhere inside [within].
 * A folder in OneDrive is a reparse point too, but it leads to itself.
 */
internal fun leadsInside(path: Path, attributes: BasicFileAttributes, within: List<Path>): Boolean {
    if (!attributes.isSymbolicLink && !attributes.isOther) return true
    val real = runCatching { path.toRealPath() }.getOrNull() ?: return false
    return real == path || within.any { real.startsWith(it) }
}

/** Names as Explorer sorts them: case aside, and numbers by their value ("IMG_2" before "IMG_10"). */
internal fun natural(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i] in '0'..'9' && b[j] in '0'..'9') {
            val startA = i
            val startB = j
            while (i < a.length && a[i] in '0'..'9') i++
            while (j < b.length && b[j] in '0'..'9') j++
            val numberA = a.substring(startA, i).trimStart('0')
            val numberB = b.substring(startB, j).trimStart('0')
            if (numberA.length != numberB.length) return numberA.length - numberB.length
            numberA.compareTo(numberB).let { if (it != 0) return it }
        } else {
            a[i].lowercaseChar().compareTo(b[j].lowercaseChar()).let { if (it != 0) return it }
            i++
            j++
        }
    }
    return ((a.length - i) - (b.length - j)).takeIf { it != 0 } ?: a.compareTo(b)
}

/** Not there, or not one of this PC's: the words the asking device shows. */
internal fun gone(pc: String) = ServiceError(ServiceError.Code.NOT_FOUND, "That isn’t on $pc any more.")
