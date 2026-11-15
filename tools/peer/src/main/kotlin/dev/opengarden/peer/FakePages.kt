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

package dev.opengarden.peer

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Album
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.Contact
import dev.opengarden.core.pages.ContactsSource
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Delivery
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.FilesSource
import dev.opengarden.core.pages.Incoming
import dev.opengarden.core.pages.Labeled
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.MessagesSource
import dev.opengarden.core.pages.Names
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Note
import dev.opengarden.core.pages.NoteAction
import dev.opengarden.core.pages.NotificationsSource
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.OverviewSource
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Person
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.PhotosSource
import dev.opengarden.core.pages.Playing
import dev.opengarden.core.pages.RcsPairing
import dev.opengarden.core.pages.RcsState
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.Ringer
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Service
import dev.opengarden.core.pages.Sort
import dev.opengarden.core.pages.Sources
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.random.Random

/*
 * A made-up phone for trying the apps' device pages against something that isn't a real device:
 * the overview, files, photos, contacts, notifications and texts of the drawings ("Pixel 10 Pro,
 * 78%, charging", Mum, Sam and the five-a-side group). Nothing here is anyone's real data. The
 * files and photos are made in [folder] the first time, so a copy from the app has real bytes to
 * move; what the app sends here lands in [folder] too.
 */
class FakePages(private val folder: File, private val name: String, private val needs: Set<Category>) {
    /** Where the made-up sources say what changed; set once the device services exist. */
    @Volatile var changes: Changes? = null

    private val day = 24 * 60 * 60 * 1000L
    private val now = System.currentTimeMillis()

    fun sources(): Sources {
        System.setProperty("java.awt.headless", "true")
        return Sources(overview = overview, files = files, photos = photos, contacts = contacts, notifications = notifications, messages = messages) { category ->
            println("Asked here for what ${category.name.lowercase()} need. (A phone would show a notification.)")
        }
    }

    private fun ready(category: Category): Pair<Readiness, String?> =
        if (category in needs) Readiness.NEEDS_PERMISSION to "${category.name.lowercase().replaceFirstChar(Char::uppercase)} need a permission on $name" else Readiness.READY to null

    // ---- Overview ------------------------------------------------------------------------------

    private val overview = object : OverviewSource {
        @Volatile var playing = true
        override fun abilities() = setOf(Abilities.RING, Abilities.MEDIA)
        override fun overview() = Overview(
            battery = 78, charging = true, storageFree = 92_000_000_000, storageTotal = 256_000_000_000, system = "Android 17",
            network = Network.WIFI, ringer = Ringer.VIBRATE,
            playing = Playing(title = "Morning playlist", app = "YouTube Music", output = "AirPods Pro", playing = playing),
            at = System.currentTimeMillis(),
        )
        override fun ring() = println("Ringing (made up: no sound).")
        override fun media(action: MediaAction) {
            playing = action != MediaAction.PAUSE
            println("Media: ${action.name.lowercase()}.")
            changes?.overviewChanged(overview())
        }
    }

    // ---- Files: a real folder of made-up files -----------------------------------------------

    private val storage = File(folder, "storage")
    private val rootNames = listOf("Download", "DCIM", "Documents", "Pictures", "Music", "Movies", "Recordings")

    private val files = object : FilesSource {
        init {
            if (!File(storage, "Download").exists()) makeFiles()
        }

        override fun readiness() = ready(Category.FILES)
        override fun abilities() = setOf(Abilities.WRITE, Abilities.SEARCH)
        override fun roots() = rootNames.map { Root(File(storage, it).path, it) }

        override fun list(path: String, sort: Sort, cursor: String?, limit: Int): Page<FileEntry> {
            val dir = File(path)
            if (!dir.isDirectory) throw ServiceError(ServiceError.Code.NOT_FOUND, "That folder isn't on $name any more.")
            val all = dir.listFiles().orEmpty().filter { !it.name.startsWith(".") }.sortedWith(
                when (sort) {
                    Sort.NAME -> compareBy({ !it.isDirectory }, { it.name.lowercase() })
                    Sort.MODIFIED -> compareBy({ !it.isDirectory }, { -it.lastModified() })
                    Sort.SIZE -> compareBy({ !it.isDirectory }, { -it.length() })
                },
            ).map(::entry)
            return page(all, cursor, limit)
        }

        override fun stat(path: String) = File(path).takeIf { it.exists() }?.let(::entry) ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That isn't on $name any more.")

        override fun search(query: String, cursor: String?, limit: Int) =
            page(storage.walk().filter { it.isFile && !it.name.startsWith(".") && it.name.contains(query, ignoreCase = true) }.map(::entry).toList(), cursor, limit)

        override fun thumbnail(path: String, size: Int): ByteArray? = if (path.endsWith(".jpg")) scaled(File(path).readBytes(), size) else null

        override fun read(path: String, offset: Long): InputStream = File(path).inputStream().also { it.skip(offset) }

        override fun write(name: String, size: Long, mime: String?, to: Destination, folder: String?): Incoming {
            val dir = when (to) {
                Destination.FOLDER -> File(folder!!)
                Destination.GALLERY -> File(storage, "Pictures/OpenGarden").apply { mkdirs() }
                Destination.DOWNLOADS -> File(storage, "Download")
            }
            return incoming(dir, name) { changes?.folderChanged(dir.path) }
        }
    }

    private fun entry(file: File) = FileEntry(
        path = file.path, name = file.name, folder = file.isDirectory, size = if (file.isDirectory) 0 else file.length(), modified = file.lastModified(),
        mime = if (file.isDirectory) null else java.net.URLConnection.guessContentTypeFromName(file.name), items = if (file.isDirectory) file.list()?.size else null,
        thumbnail = file.name.endsWith(".jpg"),
    )

    private fun <T> page(all: List<T>, cursor: String?, limit: Int): Page<T> {
        val from = cursor?.toIntOrNull() ?: 0
        val to = minOf(all.size, from + limit)
        return Page(all.subList(minOf(from, all.size), to), next = if (to < all.size) to.toString() else null, total = all.size)
    }

    private fun incoming(dir: File, name: String, placed: () -> Unit): Incoming {
        dir.mkdirs()
        val partial = File(dir, ".${Names.safe(name)}.${System.nanoTime()}.part")
        val out = partial.outputStream().buffered()
        return object : Incoming {
            override val stream = out
            override fun commit(): FileEntry {
                out.close()
                val file = Names.free(dir, name)
                partial.renameTo(file)
                println("Received a file: ${file.length()} bytes.")
                placed()
                return entry(file)
            }
            override fun abort() {
                runCatching { out.close() }
                partial.delete()
            }
        }
    }

    private fun makeFiles() {
        val random = Random(7)
        for (root in rootNames) File(storage, root).mkdirs()
        fun make(path: String, size: Int, daysAgo: Double, bytes: ByteArray? = null) {
            val file = File(storage, path)
            file.parentFile.mkdirs()
            file.writeBytes(bytes ?: random.nextBytes(size))
            file.setLastModified(now - (daysAgo * day).toLong())
        }
        make("Download/boarding-pass.pdf", 284_000, 0.1, "%PDF-1.4\n% made up\n".toByteArray() + random.nextBytes(284_000))
        make("Download/IMG_20261113_181204.jpg", 0, 1.0, picture(2400, 1800, "13 Nov, 18:12", 11))
        make("Download/OpenGarden-0.1.0-beta.1.apk", 3_840_000, 1.2)
        make("Download/Recording 14.m4a", 2_200_000, 2.0)
        make("Download/lease-renewal.docx", 96_000, 5.0)
        make("Download/notes.txt", 0, 6.0, "Made-up notes for trying device pages.\n".repeat(100).toByteArray())
        make("Download/slides-final.key", 1_800_000, 6.5)
        for (i in 1..12) make("Download/Receipts/receipt-%02d.pdf".format(i), 40_000 + i * 1000, 4.0 + i)
        for (i in 1..8) make("DCIM/Camera/IMG_202611%02d_%02d0000.jpg".format(14 - i, 9 + i), 0, i.toDouble(), picture(1600, 1200, "Camera $i", 20 + i))
        make("Documents/CV.pdf", 120_000, 30.0)
        make("Documents/Tax 2025.pdf", 340_000, 200.0)
        make("Music/Morning playlist/01 Sunrise.mp3", 3_100_000, 40.0)
        make("Recordings/Recording 13.m4a", 1_200_000, 9.0)
        make("Pictures/Screenshots/Screenshot_20261112.jpg", 0, 2.0, picture(1080, 2400, "Screenshot", 40))
    }

    // ---- Photos: made-up pictures, newest first ------------------------------------------------

    private data class Made(val photo: Photo, val album: String, val bytes: () -> ByteArray)

    private val made = CopyOnWriteArrayList<Made>().apply {
        val albums = listOf("camera", "camera", "camera", "screenshots", "download", "pictures", "favourites")
        for (i in 0 until 120) {
            val album = albums[i % albums.size]
            val taken = now - (i * 0.37 * day).toLong()
            val video = i % 17 == 5
            val (w, h) = if (album == "screenshots") 1080 to 2400 else if (i % 3 == 0) 3000 to 4000 else 4000 to 3000
            val seed = i
            val photo = Photo(
                id = "p$i", video = video, taken = taken, width = w, height = h, durationMs = if (video) (24_000L + i * 1000) else null,
                name = if (video) "VID_$i.mp4" else "IMG_$i.jpg", mime = if (video) "video/mp4" else "image/jpeg",
            )
            add(Made(photo, album, { if (video) Random(seed).nextBytes(600_000) else picture(w / 4, h / 4, "Photo ${seed + 1}", seed) }))
        }
    }

    private val photos = object : PhotosSource {
        override fun readiness() = ready(Category.PHOTOS)
        override fun abilities() = setOf(Abilities.WRITE)
        override fun albums() = listOf(Album("camera", "Camera"), Album("screenshots", "Screenshots"), Album("download", "Download"), Album("pictures", "Pictures"), Album("favourites", "Favourites"))
            .map { album -> album.copy(count = made.count { it.album == album.id }) }

        override fun list(album: String?, cursor: String?, limit: Int) =
            page(made.filter { album == null || it.album == album }.sortedByDescending { it.photo.taken }.map { it.photo.copy(size = sizeOf(it)) }, cursor, limit)

        override fun thumbnail(id: String, size: Int) = find(id).let { if (it.photo.video) scaled(picture(400, 300, "Video", 3), size) else scaled(it.bytes(), size) }
        override fun preview(id: String, maxSide: Int) = find(id).let { scaled(if (it.photo.video) picture(1200, 900, "Video", 3) else it.bytes(), maxSide) }
        override fun read(id: String, offset: Long): InputStream = find(id).bytes().inputStream().also { it.skip(offset) }
        override fun stat(id: String) = find(id).let { it.photo.copy(size = sizeOf(it)) }

        override fun write(name: String, size: Long, mime: String?): Incoming =
            incoming(File(storage, "Pictures/OpenGarden"), name) { changes?.photosChanged() }

        private fun find(id: String) = made.firstOrNull { it.photo.id == id } ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That photo isn't on $name any more.")
    }

    private val sizes = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun sizeOf(m: Made) = sizes.getOrPut(m.photo.id) { m.bytes().size.toLong() }

    init {
        // Learning each made-up picture's size means drawing it: done once, in the background.
        Thread { for (m in made) sizeOf(m) }.apply { isDaemon = true }.start()
    }

    // ---- Contacts ------------------------------------------------------------------------------

    private val people = (
        listOf("Alex", "Mum", "Priya", "Sam", "Smile Dental", "Dad", "Grandma", "Jordan", "Kemi", "Lena", "Marco", "Noor") +
            (1..230).map { "Made-up Person %03d".format(it) }
        ).sortedBy { it.lowercase() }
        .mapIndexed { i, who -> Contact(id = "c$i", name = who, phones = listOf(Labeled("+1 555 01%02d %04d".format(i % 100, 1000 + i), "Mobile")), emails = if (i % 3 == 0) listOf(Labeled("person$i@example.com", "Home")) else emptyList(), photo = i % 4 == 0) }

    private val contacts = object : ContactsSource {
        override fun readiness() = ready(Category.CONTACTS)
        override fun list(query: String?, cursor: String?, limit: Int) =
            page(people.filter { query == null || it.name.contains(query, ignoreCase = true) || it.phones.any { p -> p.value.replace(" ", "").contains(query.replace(" ", "")) } }, cursor, limit)
        override fun photo(id: String, size: Int): ByteArray? {
            val person = people.firstOrNull { it.id == id }?.takeIf { it.photo } ?: return null
            return scaled(picture(256, 256, person.name.take(1), person.name.hashCode()), size)
        }
    }

    // ---- Notifications ---------------------------------------------------------------------------

    private val notes = CopyOnWriteArrayList(
        listOf(
            Note("n1", "com.google.android.apps.messaging", "Messages", "Sam", "Are we still on for tonight?", now - 20 * 60_000, listOf(NoteAction(0, "Reply", reply = true), NoteAction(1, "Mark as read"))),
            Note("n2", "com.whatsapp", "WhatsApp", "Sunday five-a-side", "Priya: Pitch 3 this week", now - 50 * 60_000, listOf(NoteAction(0, "Reply", reply = true), NoteAction(1, "Mark as read"))),
            Note("n3", "com.google.android.gm", "Gmail", "Smile Dental", "Reminder: your appointment is on 18 Nov at 09:30", now - 3 * 60 * 60_000, listOf(NoteAction(0, "Archive"))),
            Note("n4", "com.google.android.calendar", "Calendar", "Five-a-side", "Sunday 10:00 · Pitch 3", now - 5 * 60 * 60_000),
            Note("n5", "com.google.android.apps.youtube.music", "YouTube Music", "Morning playlist", "Playing on AirPods Pro", now - 6 * 60 * 60_000, dismissable = false),
        ),
    )

    private val notifications = object : NotificationsSource {
        override fun readiness() = ready(Category.NOTIFICATIONS)
        override fun abilities() = setOf(Abilities.REPLY)
        override fun list() = notes.sortedByDescending { it.posted }
        override fun icon(app: String) = picture(96, 96, app.substringAfterLast('.').take(1).uppercase(), app.hashCode(), jpeg = false)
        override fun dismiss(key: String) {
            if (notes.removeIf { it.key == key }) changes?.noteRemoved(key)
        }
        override fun reply(key: String, action: Int, text: String) = println("Replied to a notification (${text.length} characters).")
        override fun action(key: String, action: Int) = println("Pressed a notification's button.")
    }

    // ---- Texts -----------------------------------------------------------------------------------

    private val mum = Person("+15550100001", "Mum")
    private val threads = linkedMapOf(
        "t-mum" to mutableListOf(
            Message("m1", "t-mum", mum, "Are you still coming on Sunday?", now - 33 * 60_000),
            Message("m2", "t-mum", null, "Yes! Should be there around 1", now - 29 * 60_000, delivery = Delivery.READ),
            Message("m3", "t-mum", mum, "Made your favourite", now - 11 * 60_000),
            Message("m4", "t-mum", null, "Save me some please", now - 1 * 60_000, delivery = Delivery.READ),
        ),
        "t-sam" to mutableListOf(Message("m5", "t-sam", Person("+15550100002", "Sam"), "Are we still on for tonight?", now - 20 * 60_000)),
        "t-five" to mutableListOf(Message("m6", "t-five", Person("+15550100003", "Priya"), "Pitch 3 this week", now - 50 * 60_000)),
        "t-priya" to mutableListOf(Message("m7", "t-priya", Person("+15550100003", "Priya"), "Thanks for the photos!", now - 3 * 60 * 60_000)),
        "t-dental" to mutableListOf(Message("m8", "t-dental", Person("+15550100004", "Smile Dental"), "Reminder: your appointment is on 18 Nov at 09:30", now - day)),
        "t-alex" to mutableListOf(Message("m9", "t-alex", Person("+15550100005", "Alex"), "Ha, fair enough", now - 3 * day)),
    )
    private val titles = mapOf("t-mum" to "Mum", "t-sam" to "Sam", "t-five" to "Sunday five-a-side", "t-priya" to "Priya", "t-dental" to "Smile Dental", "t-alex" to "Alex")
    private val unread = mutableMapOf("t-sam" to 1, "t-five" to 2)
    @Volatile private var rcs = RcsPairing(RcsState.OFF)

    private fun conversation(id: String): Conversation {
        val last = threads.getValue(id).maxBy { it.at }
        return Conversation(
            id = id, title = titles.getValue(id), people = threads.getValue(id).mapNotNull { it.from }.distinct(), group = id == "t-five",
            snippet = last.text, snippetMine = last.from == null, last = last.at, unread = unread[id] ?: 0,
        )
    }

    private val messages = object : MessagesSource {
        override fun readiness() = ready(Category.MESSAGES)
        override fun abilities() = setOf(Abilities.SMS, Abilities.RCS_AVAILABLE)

        override fun conversations(cursor: String?, limit: Int) = synchronized(threads) { page(threads.keys.map(::conversation).sortedByDescending { it.last }, cursor, limit) }

        override fun thread(conversation: String, before: String?, limit: Int) = synchronized(threads) {
            val all = threads[conversation]?.sortedByDescending { it.at } ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That conversation isn't on $name any more.")
            page(all, before, limit)
        }

        override fun send(conversation: String?, to: List<String>, text: String?, attachments: List<File>): Message {
            val id = conversation ?: "t-new-${to.joinToString()}".also { synchronized(threads) { threads.getOrPut(it) { mutableListOf() } } }
            val message = Message("m${System.nanoTime()}", id, null, text, System.currentTimeMillis(), delivery = Delivery.SENDING, service = Service.SMS)
            synchronized(threads) { threads.getOrPut(id) { mutableListOf() } += message }
            println("A text was sent here (made up: it goes nowhere), ${text?.length ?: 0} characters and ${attachments.size} attachments.")
            Thread {
                Thread.sleep(1500)
                val delivered = message.copy(delivery = Delivery.DELIVERED)
                synchronized(threads) { threads[id]?.replaceAll { if (it.id == message.id) delivered else it } }
                changes?.messageChanged(delivered)
                runCatching { changes?.conversationChanged(synchronized(threads) { conversation(id) }) }
            }.apply { isDaemon = true }.start()
            return message
        }

        override fun markRead(conversation: String) {
            synchronized(threads) { unread.remove(conversation) }
        }

        override fun attachment(id: String, offset: Long): InputStream = throw ServiceError(ServiceError.Code.NOT_FOUND, "That attachment isn't on $name any more.")

        override fun rcs() = rcs

        override fun setRcs(on: Boolean) {
            rcs = if (on) RcsPairing(RcsState.PAIRING, code = "made-up-pairing-code-${Random.nextInt(1000, 9999)}", expires = System.currentTimeMillis() + 60_000) else RcsPairing(RcsState.OFF)
            changes?.rcsChanged(rcs)
        }
    }

    // ---- Pictures ------------------------------------------------------------------------------

    /** A made-up picture: a gradient and a label. */
    private fun picture(width: Int, height: Int, label: String, seed: Int, jpeg: Boolean = true): ByteArray {
        val random = Random(seed)
        val image = BufferedImage(width, height, if (jpeg) BufferedImage.TYPE_INT_RGB else BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val a = Color.getHSBColor(random.nextFloat(), 0.45f, 0.85f)
        val b = Color.getHSBColor(random.nextFloat(), 0.55f, 0.55f)
        g.paint = GradientPaint(0f, 0f, a, width.toFloat(), height.toFloat(), b)
        g.fillRect(0, 0, width, height)
        g.color = Color(255, 255, 255, 220)
        g.font = Font(Font.SANS_SERIF, Font.BOLD, maxOf(12, minOf(width, height) / 8))
        val metrics = g.fontMetrics
        g.drawString(label, (width - metrics.stringWidth(label)) / 2, (height + metrics.ascent) / 2)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, if (jpeg) "jpg" else "png", it) }.toByteArray()
    }

    /** [bytes] (a JPEG) no wider or taller than [size]. */
    private fun scaled(bytes: ByteArray, size: Int): ByteArray {
        val image = ImageIO.read(bytes.inputStream()) ?: return bytes
        val scale = minOf(1.0, size.toDouble() / maxOf(image.width, image.height))
        if (scale >= 1.0) return bytes
        val w = maxOf(1, (image.width * scale).toInt())
        val h = maxOf(1, (image.height * scale).toInt())
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(image, 0, 0, w, h, null)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(out, "jpg", it) }.toByteArray()
    }
}
