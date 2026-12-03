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

package dev.opengarden.ui

import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Access
import dev.opengarden.core.pages.Album
import dev.opengarden.core.pages.Attachment
import dev.opengarden.core.pages.Catalogue
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Contact
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Delivery
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Labeled
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.Network
import dev.opengarden.core.pages.Note
import dev.opengarden.core.pages.NoteAction
import dev.opengarden.core.pages.Offer
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.PageListener
import dev.opengarden.core.pages.Person
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.Playing
import dev.opengarden.core.pages.RcsPairing
import dev.opengarden.core.pages.RcsState
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.Remote
import dev.opengarden.core.pages.Ringer
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.Service
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sharing
import dev.opengarden.core.pages.Sort
import dev.opengarden.core.pages.Transfer
import dev.opengarden.core.pages.Transfers
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * A garden's pages made up from nothing, like the drawings: Pixel 10 Pro here, Pixel 6a away,
 * Jeff's MacBook Pro and Jeff's Zephyrus, with invented files, photos, conversations, contacts
 * and notifications. Never real data. For drawing every screen and state without devices
 * (desktop's Snapshots), and for trying a screen out.
 *
 * [roles] says which garden id plays which device. The rest picks a state to show: tabs whose
 * requests never answer ([loading]), fail with words ([failing]) or need a permission
 * ([permission]); devices that are [away]; RCS's state on the phone; copies in the tray.
 */
class FakeDevicePages(
    private val roles: Map<String, Role>,
    private val loading: Set<Category> = emptySet(),
    private val failing: Map<Category, String> = emptyMap(),
    private val permission: Set<Category> = emptySet(),
    private val away: Set<String> = emptySet(),
    private var rcsState: RcsState = RcsState.OFF,
    transfers: List<Transfer> = emptyList(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) : DevicePages {

    enum class Role { PIXEL_10_PRO, PIXEL_6A, MACBOOK, ZEPHYRUS }

    /** Today at a time on the clock, so the made-up times read like the drawings'. */
    private fun today(hour: Int, minute: Int) = LocalDate.now(zone).atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
    private fun daysAgo(days: Long, hour: Int, minute: Int) = LocalDate.now(zone).minusDays(days).atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun role(device: String) = roles[device]
    private fun name(device: String) = when (role(device)) {
        Role.PIXEL_10_PRO -> "Pixel 10 Pro"
        Role.PIXEL_6A -> "Pixel 6a"
        Role.MACBOOK -> "Jeff’s MacBook Pro"
        Role.ZEPHYRUS -> "Jeff’s Zephyrus"
        null -> "That device"
    }

    private val listeners = CopyOnWriteArrayList<PageListener>()

    // ---- What each device offers ----

    override fun catalogue(device: String): Catalogue? {
        val phone = setOf(Category.FILES, Category.PHOTOS, Category.MESSAGES, Category.CONTACTS, Category.NOTIFICATIONS)
        fun offer(category: Category, vararg abilities: String): Offer {
            val needs = category in permission && role(device) == Role.PIXEL_10_PRO
            return Offer(
                category,
                if (needs) Readiness.NEEDS_PERMISSION else Readiness.READY,
                if (needs) "${PageWords.tab(category)} need a permission on ${name(device)}" else null,
                abilities.toSet(),
            )
        }
        return when (role(device)) {
            Role.PIXEL_10_PRO, Role.PIXEL_6A -> Catalogue(
                offers = listOf(offer(Category.OVERVIEW, Abilities.RING, Abilities.MEDIA)) + phone.map {
                    when (it) {
                        Category.FILES -> offer(it, Abilities.WRITE, Abilities.SEARCH)
                        Category.PHOTOS -> offer(it, Abilities.WRITE)
                        Category.MESSAGES -> if (role(device) == Role.PIXEL_10_PRO) {
                            if (rcsState == RcsState.ON) offer(it, Abilities.SMS, Abilities.RCS) else offer(it, Abilities.SMS, Abilities.RCS_AVAILABLE)
                        } else offer(it, Abilities.SMS)
                        Category.NOTIFICATIONS -> offer(it, Abilities.REPLY)
                        else -> offer(it)
                    }
                },
            )
            Role.MACBOOK -> Catalogue(
                offers = listOf(
                    offer(Category.OVERVIEW, Abilities.MEDIA), offer(Category.FILES, Abilities.WRITE, Abilities.SEARCH), offer(Category.PHOTOS, Abilities.WRITE),
                    offer(Category.MESSAGES, Abilities.IMESSAGE), offer(Category.CONTACTS),
                ),
            )
            Role.ZEPHYRUS -> Catalogue(offers = listOf(offer(Category.OVERVIEW, Abilities.MEDIA), offer(Category.FILES, Abilities.WRITE), offer(Category.PHOTOS, Abilities.WRITE)))
            null -> null
        }
    }

    override fun overview(device: String): Overview? = when (role(device)) {
        Role.PIXEL_10_PRO -> Overview(78, true, 92_000_000_000, 256_000_000_000, "Android 17", Network.WIFI, Ringer.VIBRATE, Playing("Morning playlist", null, "YouTube Music", "AirPods Pro"), today(14, 30))
        Role.PIXEL_6A -> Overview(41, false, 38_000_000_000, 128_000_000_000, "Android 17", Network.WIFI, Ringer.RING, null, today(14, 5))
        Role.MACBOOK -> Overview(82, true, 210_000_000_000, 494_000_000_000, "macOS 27", Network.WIFI, null, null, today(14, 30))
        Role.ZEPHYRUS -> Overview(100, true, 412_000_000_000, 1_000_000_000_000, "Windows 11", Network.WIFI, null, Playing("Focus mix", null, "Spotify", "its speakers"), today(14, 30))
        null -> null
    }

    override fun listen(listener: PageListener): Closeable {
        listeners += listener
        return Closeable { listeners -= listener }
    }

    override fun watch(device: String, category: Category) = Closeable {}

    // ---- Answers ----

    /** Answers at once, or as the chosen state says: never, with words, or away. */
    private fun <T> answer(device: String, category: Category, kept: Boolean = false, value: () -> T): CompletableFuture<T> = when {
        category in loading -> CompletableFuture()
        failing[category] != null -> CompletableFuture.failedFuture(ServiceError(ServiceError.Code.FAILED, failing[category]!!))
        device in away && !kept -> CompletableFuture.failedFuture(ServiceError(ServiceError.Code.AWAY, "${name(device)} is away."))
        else -> CompletableFuture.completedFuture(value())
    }

    override fun ring(device: String) = answer(device, Category.OVERVIEW) {}
    override fun media(device: String, action: MediaAction) = answer(device, Category.OVERVIEW) {}
    override fun askPermission(device: String, category: Category) = answer(device, Category.OVERVIEW) {}

    // ---- Files ----

    override fun roots(device: String): CompletableFuture<List<Root>> = answer(device, Category.FILES, kept = true) {
        when (role(device)) {
            Role.MACBOOK -> listOf(Root("~/Desktop", "Desktop", asks = true), Root("~/Documents", "Documents", asks = true), Root("~/Downloads", "Downloads", asks = true))
            Role.ZEPHYRUS -> listOf(Root("C:/Users/jeff/Desktop", "Desktop"), Root("C:/Users/jeff/Documents", "Documents"), Root("C:/Users/jeff/Downloads", "Downloads"), Root("C:/Users/jeff/Pictures", "Pictures"))
            else -> listOf("Download", "DCIM", "Documents", "Pictures", "Music", "Movies", "Recordings").map { Root("/storage/emulated/0/$it", it) }
        }
    }

    private fun entry(folder: String, name: String, size: Long, modified: Long, items: Int? = null, thumbnail: Boolean = false, mime: String? = null) =
        FileEntry("$folder/$name", name, folder = items != null, size = size, modified = modified, items = items, thumbnail = thumbnail, mime = mime)

    override fun list(device: String, path: String, sort: Sort, cursor: String?): CompletableFuture<Page<FileEntry>> = answer(device, Category.FILES, kept = true) {
        val items = when {
            path.endsWith("/Download") -> listOf(
                entry(path, "Receipts", 0, daysAgo(4, 10, 0), items = 12),
                entry(path, "boarding-pass.pdf", 284_000, today(9, 12), mime = "application/pdf"),
                entry(path, "IMG_20261113_181204.jpg", 3_100_000, daysAgo(1, 18, 12), thumbnail = true, mime = "image/jpeg"),
                entry(path, "OpenGarden-0.1.0-beta.1.apk", 38_400_000, daysAgo(1, 21, 40)),
                entry(path, "Recording 14.m4a", 2_200_000, daysAgo(2, 19, 0), mime = "audio/mp4"),
                entry(path, "lease-renewal.docx", 96_000, daysAgo(5, 11, 0)),
                entry(path, "notes.txt", 4_000, daysAgo(6, 8, 30), mime = "text/plain"),
            )
            path.endsWith("/Desktop") -> listOf(
                entry(path, "Projects", 0, daysAgo(2, 9, 0), items = 6),
                entry(path, "slides-final.key", 18_000_000, today(13, 10)),
                entry(path, "Screenshot 2026-11-14 at 12.03.png", 1_400_000, today(12, 3), thumbnail = true, mime = "image/png"),
                entry(path, "budget.numbers", 412_000, daysAgo(3, 16, 20)),
            ) + (1..5).map { entry(path, "draft-$it.txt", 2_000L * it, daysAgo(10L + it, 9, 0), mime = "text/plain") }
            path.endsWith("/Downloads") -> listOf(
                entry(path, "invoice-0412.pdf", 220_000, today(11, 48), mime = "application/pdf"),
                entry(path, "Installer.dmg", 128_000_000, daysAgo(2, 15, 0)),
            ) + (1..36).map { entry(path, "file-$it.zip", 1_000_000L * it, daysAgo(4L + it, 12, 0)) }
            path.endsWith("/Documents") -> (1..142).map { entry(path, "Document $it.pdf", 120_000L + it, daysAgo(it.toLong(), 10, 0), mime = "application/pdf") }
            else -> emptyList()
        }
        val ordered = when (sort) {
            Sort.NAME -> items.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
            Sort.MODIFIED -> items.sortedByDescending { it.modified }
            Sort.SIZE -> items.sortedByDescending { it.size }
        }
        Page(ordered.take(200), total = ordered.size)
    }

    override fun search(device: String, query: String, cursor: String?) = answer(device, Category.FILES) {
        Page(listOf(entry("/storage/emulated/0/Download", "boarding-pass.pdf", 284_000, today(9, 12))).filter { it.name.contains(query, ignoreCase = true) })
    }

    override fun fileThumbnail(device: String, entry: FileEntry, size: Int) = answer(device, Category.FILES) {
        png(if (entry.name.startsWith("Screenshot")) 0x8FA6B5 else 0xC9B8A3) as ByteArray?
    }

    override fun open(device: String, entry: FileEntry): CompletableFuture<File> = answer(device, Category.FILES) { File(System.getProperty("java.io.tmpdir"), entry.name) }

    // ---- Photos ----

    private val colours = listOf(0xC9B8A3, 0x8FA6B5, 0x6E7F63, 0xD7C6B8, 0x4F5B66, 0xB7A58C, 0x9CB09A, 0xE2D4C4, 0x7C8C99, 0xA88F7A, 0x5E6E5A, 0xC2B0A0, 0x93A4AE, 0xD9CBBB, 0x6F665C, 0xAFC0B4, 0x84909C, 0xCDBBA7, 0x7E8E78, 0xB5A899, 0x9AA7B0)

    private fun photosOf(device: String): List<Photo> = if (role(device) == Role.PIXEL_6A) {
        listOf(today(13, 51), today(13, 50), today(12, 30), today(11, 20), today(10, 5), today(9, 40)).mapIndexed { i, at ->
            Photo("six-today-$i", video = i == 3, taken = at, width = 4000, height = 3000, durationMs = if (i == 3) 38_000 else null, size = 3_000_000)
        } +
            (0 until 12).map { i ->
                Photo("six-old-$i", video = i == 2, taken = daysAgo(3, 20 - i, 0), width = 4000, height = 3000, durationMs = if (i == 2) 52_000 else null, size = 2_800_000)
            }
    } else {
        (0 until 10).map { i -> Photo("today-$i", video = i == 4, taken = today(14 - i, 20), width = 4000, height = 3000, durationMs = if (i == 4) 24_000 else null, size = 3_100_000) } +
            (0 until 11).map { i -> Photo("yesterday-$i", video = i == 4, taken = daysAgo(1, 21 - i, 40), width = 4000, height = 3000, durationMs = if (i == 4) 72_000 else null, size = 2_600_000) }
    }

    override fun albums(device: String): CompletableFuture<List<Album>> = answer(device, Category.PHOTOS, kept = true) {
        if (role(device) == Role.ZEPHYRUS) listOf(Album("pictures", "Pictures"), Album("camera-roll", "Camera Roll"), Album("screenshots", "Screenshots"))
        else listOf(Album("camera", "Camera"), Album("screenshots", "Screenshots"), Album("download", "Download"), Album("pictures", "Pictures"), Album("favourites", "Favourites"))
    }

    override fun photos(device: String, album: String?, cursor: String?): CompletableFuture<Page<Photo>> {
        // An away phone still shows the first page this device kept; the next needs it back.
        if (cursor != null) return answer(device, Category.PHOTOS) { Page(emptyList()) }
        return answer(device, Category.PHOTOS, kept = true) {
            val all = photosOf(device)
            val total = if (role(device) == Role.PIXEL_6A) 1204 else 2431
            Page(all, next = if (device in away) "more" else null, total = total)
        }
    }

    override fun photoThumbnail(device: String, photo: Photo, size: Int): CompletableFuture<ByteArray?> {
        val all = photosOf(device)
        val index = all.indexOfFirst { it.id == photo.id }
        // The away phone's last few weren't kept here.
        val kept = !(device in away && index >= all.size - 5)
        return answer(device, Category.PHOTOS, kept = kept) { png(colours[(if (role(device) == Role.PIXEL_6A) index + 12 else index) % colours.size]) as ByteArray? }
    }

    override fun preview(device: String, photo: Photo, maxSide: Int): CompletableFuture<ByteArray> = answer(device, Category.PHOTOS) {
        png(colours[Math.floorMod(photo.id.hashCode(), colours.size)], 40, 30)
    }

    // ---- Contacts ----

    private val people = listOf(
        "Alex Morgan", "Amara Okafor", "Ben Carter", "Chloe Price", "Dan Whitfield", "Ella Novak", "Mum", "Priya Shah", "Sam Lee", "Smile Dental", "Tom Reyes", "Zoe Hart",
    )

    override fun contacts(device: String, query: String?, cursor: String?): CompletableFuture<Page<Contact>> = answer(device, Category.CONTACTS, kept = true) {
        val all = people.mapIndexed { i, name ->
            Contact("c$i", name, phones = listOf(Labeled("+44 7700 900${(100 + i * 37).toString().padStart(3, '0')}", "mobile")), emails = if (i % 3 == 0) listOf(Labeled("${name.lowercase().replace(' ', '.')}@example.com", "home")) else emptyList())
        }
        val found = if (query.isNullOrBlank()) all else all.filter { it.name.contains(query, ignoreCase = true) }
        Page(found, total = found.size)
    }

    override fun contactPhoto(device: String, contact: Contact, size: Int) = answer(device, Category.CONTACTS) { null as ByteArray? }

    // ---- Notifications ----

    override fun notifications(device: String): CompletableFuture<List<Note>> = answer(device, Category.NOTIFICATIONS) {
        listOf(
            Note("n1", "com.google.android.apps.messaging", "Messages", "Sam", "Are we still on for tonight?", today(14, 12), listOf(NoteAction(0, "Reply", reply = true), NoteAction(1, "Mark as read"))),
            Note("n2", "com.google.android.apps.messaging", "Messages", "Sunday five-a-side", "Priya: Pitch 3 this week", today(13, 40), listOf(NoteAction(0, "Reply", reply = true), NoteAction(1, "Mark as read"))),
            Note("n3", "com.google.android.gm", "Gmail", "Your order is on its way", "It should arrive on Monday between 9 and 12.", today(12, 5), listOf(NoteAction(0, "Archive"), NoteAction(1, "Reply", reply = true))),
            Note("n4", "com.google.android.calendar", "Calendar", "Five-a-side", "Today at 18:00 · Pitch 3", today(11, 0)),
            Note("n5", "com.google.android.apps.youtube.music", "YouTube Music", "Morning playlist", "Playing on AirPods Pro", today(9, 30), dismissable = false),
        )
    }

    override fun appIcon(device: String, app: String) = answer(device, Category.NOTIFICATIONS) { null as ByteArray? }
    override fun dismiss(device: String, key: String) = answer(device, Category.NOTIFICATIONS) {}
    override fun reply(device: String, key: String, action: Int, text: String) = answer(device, Category.NOTIFICATIONS) {}
    override fun action(device: String, key: String, action: Int) = answer(device, Category.NOTIFICATIONS) {}

    // ---- Messages ----

    private val service get() = if (rcsState == RcsState.ON) Service.RCS else Service.SMS

    private fun conversationsOf(device: String): List<Conversation> = if (role(device) == Role.MACBOOK) listOf(
        Conversation("sam", "Sam", listOf(Person("+447700900137", "Sam")), snippet = "Half six outside the station?", snippetMine = true, last = today(14, 11), service = Service.IMESSAGE),
        Conversation("ella", "Ella Novak", listOf(Person("ella@example.com", "Ella Novak")), snippet = "See you there", last = today(10, 2), service = Service.IMESSAGE),
    ) else listOf(
        Conversation("mum", "Mum", listOf(Person("+447700900322", "Mum")), snippet = "Save me some please", snippetMine = true, last = today(14, 31), service = service),
        Conversation("sam", "Sam", listOf(Person("+447700900137", "Sam")), snippet = "Are we still on for tonight?", last = today(14, 12), unread = 1, service = service),
        Conversation("five", "Sunday five-a-side", listOf(Person("+447700900396", "Priya"), Person("+447700900137", "Sam")), group = true, snippet = "Priya: Pitch 3 this week", last = today(13, 40), unread = 2, service = service),
        Conversation("priya", "Priya", listOf(Person("+447700900396", "Priya")), snippet = "Thanks for the photos!", last = today(11, 5), service = service),
        Conversation("dental", "Smile Dental", listOf(Person("+447700900555", "Smile Dental")), snippet = "Reminder: your appointment is on 18 Nov at 09:30", last = daysAgo(1, 9, 0), service = Service.SMS),
        Conversation("alex", "Alex", listOf(Person("+447700900100", "Alex")), snippet = "Ha, fair enough", last = daysAgo(4, 20, 15), service = service),
    )

    override fun conversations(device: String, cursor: String?) = answer(device, Category.MESSAGES) { Page(conversationsOf(device)) }

    override fun thread(device: String, conversation: String, before: String?): CompletableFuture<Page<Message>> = answer(device, Category.MESSAGES) {
        val mum = Person("+447700900322", "Mum")
        val sam = Person("+447700900137", "Sam")
        val messages = when {
            role(device) == Role.MACBOOK && conversation == "sam" -> listOf(
                Message("s1", "sam", sam, "Did you get the tickets?", today(12, 40), service = Service.IMESSAGE),
                Message("s2", "sam", null, "Yes, two for Saturday", today(12, 52), delivery = Delivery.READ, service = Service.IMESSAGE),
                Message("s3", "sam", null, null, today(12, 52), listOf(Attachment("tickets", "image/jpeg", "tickets.jpg", 900_000, 1000, 700)), Delivery.READ, Service.IMESSAGE),
                Message("s4", "sam", sam, "Amazing. What time are we meeting?", today(14, 10), service = Service.IMESSAGE),
                Message("s5", "sam", null, "Half six outside the station?", today(14, 11), delivery = Delivery.DELIVERED, service = Service.IMESSAGE),
            )
            conversation == "mum" -> listOf(
                Message("m1", "mum", mum, "Are you still coming on Sunday?", today(13, 58), service = service),
                Message("m2", "mum", null, "Yes! Should be there around 1", today(14, 2), delivery = Delivery.READ, service = service),
                Message("m3", "mum", mum, null, today(14, 19), listOf(Attachment("cake", "image/jpeg", "IMG_4410.jpg", 1_800_000, 1200, 850)), service = service),
                Message("m4", "mum", mum, "Made your favourite", today(14, 20), service = service),
                Message("m5", "mum", null, "Save me some please", today(14, 32), delivery = Delivery.READ, service = service),
            )
            else -> listOf(Message("x1", conversation, sam, conversationsOf(device).firstOrNull { it.id == conversation }?.snippet, today(14, 12), service = service))
        }
        Page(messages.reversed())
    }

    override fun send(device: String, conversation: String?, to: List<String>, text: String?, attachments: List<File>) = answer(device, Category.MESSAGES) {
        Message("sent-${System.nanoTime()}", conversation ?: "new", null, text, System.currentTimeMillis(), delivery = Delivery.SENT, service = service)
    }

    override fun markRead(device: String, conversation: String) = answer(device, Category.MESSAGES) {}

    override fun attachmentThumbnail(device: String, attachment: Attachment, size: Int) = answer(device, Category.MESSAGES) {
        png(if (attachment.id == "tickets") 0x93A4AE else 0xC9B8A3, 10, 7) as ByteArray?
    }

    override fun rcs(device: String): CompletableFuture<RcsPairing?> = answer(device, Category.MESSAGES) {
        if (role(device) == Role.PIXEL_10_PRO) pairing() else null
    }

    override fun setRcs(device: String, on: Boolean): CompletableFuture<RcsPairing?> = answer(device, Category.MESSAGES) {
        rcsState = if (on) RcsState.PAIRING else RcsState.OFF
        pairing().also { p -> listeners.forEach { it.rcsChanged(device, p) } }
    }

    private fun pairing() = RcsPairing(rcsState, if (rcsState == RcsState.PAIRING) "made-up-pairing-code:" + "x".repeat(120) else null)

    // ---- Copies ----

    override val transfers: Transfers = FakeTransfers(transfers)

    private class FakeTransfers(start: List<Transfer>) : Transfers {
        private val list = CopyOnWriteArrayList(start)
        override val all: List<Transfer> get() = list.toList()
        override fun send(device: String, files: List<File>, to: Destination, folder: String?) =
            files.map { Transfer("t${System.nanoTime()}", device, true, it.name, it.length(), state = Transfer.State.QUEUED).also(list::add) }
        override fun fetch(device: String, what: Remote, name: String, size: Long, into: File?) =
            Transfer("t${System.nanoTime()}", device, false, name, size, state = Transfer.State.QUEUED).also(list::add)
        override fun copy(from: String, what: Remote, name: String, size: Long, to: String, destination: Destination, folder: String?) =
            Transfer("t${System.nanoTime()}", to, true, name, size, state = Transfer.State.QUEUED, from = from).also(list::add)
        private fun change(id: String, state: Transfer.State) {
            list.replaceAll { if (it.id == id) it.copy(state = state) else it }
        }
        override fun pause(id: String) = change(id, Transfer.State.PAUSED)
        override fun resume(id: String) = change(id, Transfer.State.RUNNING)
        override fun cancel(id: String) { list.removeIf { it.id == id } }
        override fun retry(id: String) = change(id, Transfer.State.QUEUED)
        override fun clearFinished() { list.removeIf { it.state in setOf(Transfer.State.DONE, Transfer.State.FAILED, Transfer.State.CANCELLED) } }
    }

    companion object {
        /**
         * A picture of one flat colour, as PNG bytes: what the made-up photos and thumbnails are.
         * Written here so the fake needs nothing from the platform.
         */
        fun png(rgb: Int, width: Int = 4, height: Int = 4): ByteArray {
            val row = ByteArray(1 + width * 3)
            for (x in 0 until width) {
                row[1 + x * 3] = (rgb shr 16).toByte()
                row[2 + x * 3] = (rgb shr 8).toByte()
                row[3 + x * 3] = rgb.toByte()
            }
            val raw = ByteArrayOutputStream().apply { repeat(height) { write(row) } }.toByteArray()
            val deflater = Deflater().apply { setInput(raw); finish() }
            val packed = ByteArrayOutputStream().apply {
                val buffer = ByteArray(1024)
                while (!deflater.finished()) write(buffer, 0, deflater.deflate(buffer))
            }.toByteArray()
            deflater.end()
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
            fun chunk(type: String, data: ByteArray) {
                fun int(v: Int) = out.write(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
                int(data.size)
                val typed = type.toByteArray(Charsets.US_ASCII) + data
                out.write(typed)
                int(CRC32().apply { update(typed) }.value.toInt())
            }
            val header = ByteArrayOutputStream().apply {
                fun int(v: Int) = write(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
                int(width); int(height)
                write(byteArrayOf(8, 2, 0, 0, 0))
            }.toByteArray()
            chunk("IHDR", header)
            chunk("IDAT", packed)
            chunk("IEND", ByteArray(0))
            return out.toByteArray()
        }
    }
}

/** This device's own switches, made up: every category offerable, with who looked. */
class FakeSharing(
    override val offerable: Set<Category> = setOf(Category.OVERVIEW, Category.FILES, Category.PHOTOS, Category.CONTACTS, Category.NOTIFICATIONS, Category.MESSAGES),
    shared: Set<Category> = setOf(Category.OVERVIEW, Category.FILES, Category.PHOTOS, Category.NOTIFICATIONS),
    private val looked: List<Access> = emptyList(),
) : Sharing {
    private val on = shared.toMutableSet()
    override fun shared(category: Category) = category in on
    override fun setShared(category: Category, on: Boolean) {
        if (on) this.on += category else this.on -= category
    }
    override fun recent(): List<Access> = looked
    override fun clearKept() {}
}
