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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.MediaAction
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.Note
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sort
import me.kavishdevar.librepods.LibrePodsApplication
import java.io.File
import java.security.MessageDigest

/**
 * Debug builds only: calls this phone's device-page sources from adb, as the device services
 * will, and logs what they answer under the tag PagesProbe.
 *
 *     adb shell am broadcast -n dev.opengarden.dev/dev.opengarden.app.pages.PagesProbe --es what overview
 *     … --es what list --es a /storage/emulated/0/Download --es b modified
 *     … --es what remotelist --es a <device> [--es b <path there> | --es b photos]   another device's pages
 *     … --es what remoteopen --es a <device> --es b <path there>   fetch by path alone (size and SHA-256 only)
 *     … --es what folders | addfolder | removefolder --es a <name>   the Play build's picked folders
 *
 * What is shared and asked first (the disclosures, a new install's defaults, texts from other devices):
 *
 *     … --es what sharing                       each category: shared, waiting or off; the live switches
 *     … --es what ask --es a photos [--es b "Jeff’s MacBook Pro"]   the asking notification, as if that device asked
 *     … --es what disclose --es a TEXTS         one disclosure alone (OpenGarden must be on screen)
 *     … --es what startoff                      this phone's switches as a new install's, then the app restarts
 *     … --es what senders                       each device's answer about sending texts from here
 *     … --es what textask [--es a <device id>] [--es b <name>]   the question before a device's first text, and what
 *                                               a text would hear; nothing is ever sent
 *     … --es what sender --es a <device id> --es b allow|deny|forget
 *     … --es what places [--es a on|off]        Keep where photos were taken
 *     … --es what photogps [--es a <photo id>]  whether an original sent now says where it was taken (newest photo by default)
 *
 * (two dashes before "es"). On a real phone it logs only counts and shapes, never what is in
 * them: the phone holds someone's own messages, contacts and photos. On the emulator, which holds
 * made-up ones, it logs them in full. Sending a text works only on the emulator.
 */
class PagesProbe : BroadcastReceiver() {

    private val emulator = Build.HARDWARE in setOf("ranchu", "goldfish") || Build.FINGERPRINT.contains("generic")

    override fun onReceive(context: Context, intent: Intent) {
        val pages = (context.applicationContext as LibrePodsApplication).garden.pages
        val what = intent.getStringExtra("what") ?: "catalogue"
        // "-" stands for nothing (null), since adb can't pass an empty word.
        val a = intent.getStringExtra("a")?.takeIf { it != "-" }
        val b = intent.getStringExtra("b")?.takeIf { it != "-" }
        val c = intent.getStringExtra("c")?.takeIf { it != "-" }
        folder = intent.getStringExtra("folder")
        val pending = goAsync()
        Thread {
            try {
                run(context, pages, what, a, b, c)
            } catch (e: ServiceError) {
                say("$what: ServiceError ${e.code}: ${e.words}")
            } catch (e: Throwable) {
                say("$what: ${e.javaClass.simpleName}: ${e.message}")
                Log.w(TAG, e)
            } finally {
                say("$what: done")
                pending.finish()
            }
        }.start()
    }

    private fun say(line: String) {
        Log.i(TAG, line)
    }

    /** [text] itself on the emulator; on a phone, only how long it is. */
    private fun shown(text: String?): String = when {
        text == null -> "null"
        emulator -> "\"$text\""
        else -> "<${text.length} chars>"
    }

    private fun run(context: Context, pages: PhoneSources, what: String, a: String?, b: String?, c: String?) {
        val out = File(context.cacheDir, "probe").apply { mkdirs() }
        fun image(name: String, bytes: ByteArray?) {
            if (bytes == null) return say("$what: no image")
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            File(out, name).writeBytes(bytes)
            say("$what: image ${o.outWidth}x${o.outHeight} ${o.outMimeType} ${bytes.size} bytes, in ${File(out, name).path}")
        }
        fun stream(s: java.io.InputStream) {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            s.use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    total += n
                }
            }
            say("$what: $total bytes, sha256 ${digest.digest().joinToString("") { "%02x".format(it) }.take(16)}…")
        }

        when (what) {
            "catalogue" -> for (category in Category.entries) {
                val source = pages.sources.of(category) ?: continue
                val (ready, needs) = source.readiness()
                say("catalogue: ${category.name.lowercase()} $ready needs=${needs ?: "-"} abilities=${source.abilities().sorted()}")
            }
            "garden" -> {
                // Counts only: whether the phone is still in its garden, and with what.
                val state = (context.applicationContext as LibrePodsApplication).garden.state.value
                say("garden: inGarden=${state.inGarden} devices=${state.devices.size} kinds=${state.devices.groupingBy { it.kind }.eachCount()} linked=${state.linked.size} self=${state.selfId.isNotEmpty()}")
            }
            "tap" -> {
                pages.tap = Tap()
                say("tap: listening to changes")
            }
            "untap" -> pages.tap = null
            "recheck" -> pages.recheck()

            "overview" -> {
                val o = pages.overview.overview()
                if (emulator) say("overview: $o")
                else say("overview: battery=${o.battery != null} charging=${o.charging} storage=${o.storageFree != null && o.storageTotal != null} system=${o.system} network=${o.network} ringer=${o.ringer != null} playing=${if (o.playing == null) "none" else "present, title=${o.playing?.title != null}"}")
            }
            "ring" -> pages.overview.ring()
            "stopring" -> pages.ringing.stop()
            "media" -> pages.overview.media(MediaAction.valueOf((a ?: "pause").uppercase()))

            "roots" -> pages.files.roots().forEach { say("roots: ${it.name} ${if (emulator) it.path else ""}") }
            "list" -> {
                val page = pages.files.list(a!!, b?.let { Sort.valueOf(it.uppercase()) } ?: Sort.NAME, c, 200)
                say("list: ${page.items.size} of ${page.total}, next=${page.next}")
                page.items.forEach { say("list:  ${if (it.folder) "[folder ${it.items}]" else "${it.size} ${it.mime}"} ${shown(it.name)} thumb=${it.thumbnail} modified=${it.modified}") }
            }
            "stat" -> pages.files.stat(a!!).let { say("stat: ${shown(it.name)} folder=${it.folder} size=${it.size}") }
            "search" -> pages.files.search(a!!, b, 200).let { page ->
                say("search: ${page.items.size}, next=${page.next}")
                page.items.forEach { say("search:  ${shown(it.path)}") }
            }
            "thumb" -> image("file-thumb.jpg", pages.files.thumbnail(a!!, b?.toInt() ?: 256))
            "read" -> stream(pages.files.read(a!!, b?.toLong() ?: 0))
            "write" -> {
                // Writes [c] bytes of a made-up file, then puts it in place.
                val incoming = pages.files.write(a ?: "probe.txt", c?.toLong() ?: 1000, null, Destination.valueOf((b ?: "downloads").uppercase()), folder)
                incoming.stream.use { s -> repeat(((c?.toLong() ?: 1000) / 100).toInt()) { s.write(ByteArray(100) { 'x'.code.toByte() }) } }
                val entry = incoming.commit()
                say("write: put in place as ${shown(entry.path)} size=${entry.size} mime=${entry.mime}")
            }
            "writeabort" -> {
                val incoming = pages.files.write(a ?: "probe-aborted.txt", 1000, null, Destination.valueOf((b ?: "downloads").uppercase()), folder)
                incoming.stream.write(ByteArray(500))
                incoming.abort()
                say("writeabort: thrown away")
            }

            "albums" -> pages.photos.albums().forEach { say("albums: ${it.id} ${shown(it.name)} ${it.count}") }
            "photos" -> {
                val page = pages.photos.list(a, b, c?.toInt() ?: 200)
                say("photos: ${page.items.size} of ${page.total}, next=${page.next}")
                page.items.forEach { say("photos:  ${it.id} video=${it.video} ${it.width}x${it.height} taken=${it.taken} dur=${it.durationMs} size=${it.size} ${it.mime} ${shown(it.name)}") }
            }
            "pstat" -> pages.photos.stat(a!!).let { say("pstat: ${it.id} ${it.width}x${it.height} ${shown(it.name)}") }
            "pthumb" -> image("photo-thumb.jpg", pages.photos.thumbnail(a!!, b?.toInt() ?: 256))
            "preview" -> image("photo-preview.jpg", pages.photos.preview(a!!, b?.toInt() ?: 1600))
            "original" -> stream(pages.photos.read(a!!, b?.toLong() ?: 0))
            "generation" -> say("generation: ${pages.photos.generation()}")
            "pwrite" -> {
                // A real little JPEG, into the gallery.
                val bitmap = android.graphics.Bitmap.createBitmap(64, 48, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(0xff1a7f45.toInt()) }
                val bytes = bitmap.jpeg()
                val incoming = pages.photos.write(a ?: "probe.jpg", bytes.size.toLong(), "image/jpeg")
                incoming.stream.use { it.write(bytes) }
                say("pwrite: put in place as ${shown(incoming.commit().path)}")
            }

            "contacts" -> {
                val page = pages.contacts.list(a, b, c?.toInt() ?: 200)
                say("contacts: ${page.items.size} of ${page.total}, next=${page.next}")
                page.items.forEach { say("contacts:  ${it.id} ${shown(it.name)} phones=${if (emulator) it.phones else it.phones.size} emails=${if (emulator) it.emails else it.emails.size} photo=${it.photo}") }
            }
            "cphoto" -> image("contact.jpg", pages.contacts.photo(a!!, b?.toInt() ?: 128))
            "name" -> say("name: ${shown(pages.contacts.nameOf(a!!))}")
            "unnamed" -> {
                // Counts only: what the numbers with no name are, and whether a contact nearly matches.
                val unnamed = pages.messages.conversations(null, 200).items.flatMap { it.people }.filter { it.name == null }.map { it.address }.distinct()
                val saved = buildList {
                    var cursor: String? = null
                    do {
                        val page = pages.contacts.list(null, cursor, 500)
                        page.items.forEach { contact -> contact.phones.forEach { add(it.value.filter(Char::isDigit)) } }
                        cursor = page.next
                    } while (cursor != null && size < 5000)
                }.filter { it.length >= 7 }
                val last7 = saved.map { it.takeLast(7) }.toHashSet()
                val last6 = saved.map { it.takeLast(6) }.toHashSet()
                val digits = unnamed.map { a -> a.filter(Char::isDigit) }
                say("unnamed: ${unnamed.size} different addresses")
                say("unnamed: letters in them (a sender's name) ${unnamed.count { a -> a.any(Char::isLetter) && '@' !in a }}, emails ${unnamed.count { '@' in it }}")
                say("unnamed: short codes (under 7 digits) ${unnamed.indices.count { digits[it].length < 7 && unnamed[it].none(Char::isLetter) }}")
                say("unnamed: full numbers ${digits.count { it.length >= 7 }}, of which a contact matches the last 7 digits ${digits.count { it.length >= 7 && it.takeLast(7) in last7 }}, the last 6 ${digits.count { it.length >= 7 && it.takeLast(6) in last6 }}")
                say("unnamed: full number lengths ${digits.filter { it.length >= 7 }.groupingBy { it.length }.eachCount().toSortedMap()}")
                say("unnamed: saved number lengths ${saved.groupingBy { it.length }.eachCount().toSortedMap()}")
                // How many of the names Android's own lookup finds alone, before the garden's rule.
                val named = pages.messages.conversations(null, 200).items.flatMap { it.people }.filter { it.name != null && '@' !in it.address }.map { it.address }.distinct()
                val alone = named.count { address ->
                    val uri = android.net.Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, android.net.Uri.encode(address))
                    context.contentResolver.query(uri, arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { it.moveToFirst() } == true
                }
                say("unnamed: numbers with a name ${named.size}, of which Android's lookup alone finds $alone")
            }
            "namecheck" -> {
                // Counts only: whether every saved number finds its name again, written three ways.
                val numbers = buildList {
                    var cursor: String? = null
                    do {
                        val page = pages.contacts.list(null, cursor, 500)
                        page.items.forEach { contact -> contact.phones.forEach { add(it.value) } }
                        cursor = page.next
                    } while (cursor != null && size < 3000)
                }
                val digits = numbers.map { n -> n.filter(Char::isDigit) }
                say("namecheck: ${numbers.size} numbers")
                say("namecheck: as saved ${numbers.count { pages.contacts.nameOf(it) != null }}")
                say("namecheck: digits only ${digits.count { pages.contacts.nameOf(it) != null }}")
                say("namecheck: with + ${digits.count { pages.contacts.nameOf("+$it") != null }}")
            }

            "notes" -> pages.notifications.list().forEach { n ->
                say("notes:  ${if (emulator) n.key else "<key>"} ${n.app} ${shown(n.title)} ${shown(n.text)} actions=${n.actions.map { "${it.index}:${if (emulator) it.title else "…"}${if (it.reply) "(reply)" else ""}" }} dismissable=${n.dismissable}")
            }
            "icon" -> image("icon.png", pages.notifications.icon(a!!))
            "dismiss" -> pages.notifications.dismiss(a!!)
            "reply" -> { requireEmulator(); pages.notifications.reply(a!!, b!!.toInt(), c ?: "Made-up reply") }
            "action" -> { requireEmulator(); pages.notifications.action(a!!, b!!.toInt()) }

            "convs" -> {
                val page = pages.messages.conversations(a, b?.toInt() ?: 200)
                say("convs: ${page.items.size}, next=${page.next}")
                page.items.forEach { say("convs:  ${it.id} ${shown(it.title)} people=${it.people.size} group=${it.group} ${shown(it.snippet)} mine=${it.snippetMine} last=${it.last} unread=${it.unread}") }
            }
            "thread" -> {
                val page = pages.messages.thread(a!!, b, c?.toInt() ?: 50)
                say("thread: ${page.items.size}, next=${page.next}")
                page.items.forEach { m -> say("thread:  ${m.id} from=${shown(m.from?.name ?: m.from?.address)} ${shown(m.text)} at=${m.at} delivery=${m.delivery} attachments=${m.attachments.map { "${it.id} ${it.mime}" }}") }
            }
            "send" -> {
                requireEmulator()
                val message = pages.messages.send(a?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) && it.length < 6 }, if (a != null && a.length >= 6) listOf(a) else emptyList(), b, emptyList())
                say("send: ${message.id} in ${message.conversation} ${message.delivery}")
            }
            "markread" -> pages.messages.markRead(a!!)
            "attachment" -> stream(pages.messages.attachment(a!!, b?.toLong() ?: 0))
            "athumb" -> image("attachment.jpg", pages.messages.attachmentThumbnail(a!!, b?.toInt() ?: 256))
            "rcs" -> say("rcs: ${pages.messages.rcs()}")

            "rawmms" -> {
                requireEmulator()
                val resolver = context.contentResolver
                resolver.query(android.net.Uri.parse("content://mms"), arrayOf("_id", "thread_id", "m_type", "msg_box", "date"), null, null, null)?.use { c ->
                    say("rawmms: ${c.count} rows")
                    while (c.moveToNext()) say("rawmms:  id=${c.getLong(0)} thread=${c.getLong(1)} type=${c.getInt(2)} box=${c.getInt(3)} date=${c.getLong(4)}")
                } ?: say("rawmms: no cursor")
                runCatching { resolver.openInputStream(android.net.Uri.parse("content://mms/part/${a ?: "3"}"))?.use { say("rawmms: part opens, ${it.readBytes().size} bytes") } }
                    .onFailure { say("rawmms: part: ${it.javaClass.simpleName}: ${it.message}") }
                runCatching { resolver.openFileDescriptor(android.net.Uri.parse("content://mms/part/${a ?: "3"}"), "r")?.use { say("rawmms: part descriptor ${it.statSize}") } }
                    .onFailure { say("rawmms: part descriptor: ${it.javaClass.simpleName}: ${it.message}") }
            }
            "fakeplay" -> {
                // A made-up player, so what is playing can be seen and pressed on the emulator.
                val session = fake ?: android.media.session.MediaSession(context, "PagesProbe").also { fake = it }
                session.setCallback(object : android.media.session.MediaSession.Callback() {
                    override fun onPlay() { state(session, true); say("fakeplay: told to play") }
                    override fun onPause() { state(session, false); say("fakeplay: told to pause") }
                    override fun onSkipToNext() { say("fakeplay: told to skip") }
                }, android.os.Handler(android.os.Looper.getMainLooper()))
                session.setMetadata(
                    android.media.MediaMetadata.Builder()
                        .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, "Morning playlist")
                        .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, "Made-up Band")
                        .build(),
                )
                session.isActive = true
                state(session, true)
            }
            "fakestop" -> { fake?.release(); fake = null }
            "ask" -> {
                val category = Category.valueOf(a!!.uppercase())
                val sharing = (context.applicationContext as LibrePodsApplication).garden.services.sharing
                if (b != null) pages.asker.ask(category, b, sharing.waiting(category)) else pages.asker.ask(category)
            }
            "sharing" -> {
                val garden = (context.applicationContext as LibrePodsApplication).garden
                val sharing = garden.services.sharing
                for (category in Category.entries) {
                    val state = when {
                        category !in sharing.offerable -> "not offered"
                        sharing.waiting(category) -> "waiting"
                        sharing.shared(category) -> "shared"
                        else -> "off"
                    }
                    say("sharing: ${category.name.lowercase()} $state ready=${pages.asker.ready(category)}")
                }
                for (kind in dev.opengarden.core.live.Kind.entries) say("sharing: live ${kind.name.lowercase()} ${if (garden.live.sharing(kind)) "on" else "off"}")
                say("sharing: keep where photos were taken=${pages.photos.keepPlaces}")
            }
            "disclose" -> context.startActivity(
                Intent(context, PermissionActivity::class.java)
                    .putExtra(PermissionActivity.DISCLOSURE, (a ?: "TEXTS").uppercase())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            "startoff" -> {
                // As a new install starts, without leaving the garden: the switches go, the new
                // install's are written, and the app starts again to read them.
                val folder = context.noBackupFilesDir
                java.io.File(folder, "pages/sharing.json").delete()
                java.io.File(folder, "live/switches.json").delete()
                dev.opengarden.core.pages.DeviceServices.startOff(java.io.File(folder, "pages"), dev.opengarden.app.consent.FirstShares.CATEGORIES)
                dev.opengarden.core.live.LiveService.startOff(java.io.File(folder, "live"), dev.opengarden.app.consent.FirstShares.KINDS)
                say("startoff: written; restarting")
                android.os.Process.killProcess(android.os.Process.myPid())
            }
            "senders" -> {
                val app = context.applicationContext as LibrePodsApplication
                for (device in app.garden.state.value.devices) {
                    say("senders: ${device.id.take(8)} ${device.kind} ${shown(device.name)} ${when (pages.messages.senders.allowed(device.id)) { true -> "allowed"; false -> "refused"; null -> "not asked" }}")
                }
            }
            "textask" -> {
                // Only the asking: the check a text from that device would make, and how it ends. Nothing is sent.
                // It waits for the answer, so on a thread of its own: the outcome is logged when it comes.
                val device = a ?: "probe0000000000000000000000000000"
                Thread {
                    try {
                        pages.messages.senders.check(device, b ?: "Jeff’s MacBook Pro", pages.name())
                        say("textask: may send")
                    } catch (e: ServiceError) {
                        say("textask: refused: ${e.words}")
                    }
                }.start()
            }
            "sender" -> {
                val allowed = when (b) { "allow" -> true; "deny" -> false; else -> null }
                pages.messages.senders.set(a!!, allowed)
                say("sender: ${a.take(8)} ${b ?: "forget"}")
            }
            "places" -> {
                if (a != null) pages.photos.keepPlaces = a == "on"
                say("places: keep where photos were taken=${pages.photos.keepPlaces}")
            }
            "photogps" -> {
                // What an original sent now says: read as the device pages read it, then its Exif looked at.
                val id = a ?: pages.photos.list(null, null, 50).items.firstOrNull { !it.video }?.id ?: return say("photogps: no photo")
                val head = pages.photos.read(id, 0).use { input ->
                    val bytes = ByteArray(PhotoPlaces.HEAD)
                    var got = 0
                    while (got < bytes.size) {
                        val n = input.read(bytes, got, bytes.size - got)
                        if (n < 0) break
                        got += n
                    }
                    bytes.copyOf(got)
                }
                val ranges = PhotoPlaces.ranges(head)
                val block = ranges.lastOrNull()
                say(
                    "photogps: $id keep=${pages.photos.keepPlaces} " + when {
                        block == null -> "no GPS block (not a JPEG, or it never said)"
                        (block.first until block.first + 2).all { head[it.toInt()] == 0.toByte() } -> "GPS block empty: where it was taken is left out"
                        else -> "GPS block with entries: it says where it was taken"
                    },
                )
            }
            "folders" -> {
                val folders = pages.files.folders
                if (folders == null) say("folders: none to choose in this build") else say("folders: ${folders.names.size}: ${folders.names.joinToString { shown(it) }}")
            }
            "addfolder" -> pages.files.folders?.add() ?: say("addfolder: none to choose in this build")
            "removefolder" -> pages.files.folders?.remove(a!!) ?: say("removefolder: none to choose in this build")
            "rawdownload" -> {
                // As the core's transfer engine would: a hidden partial file in Download, renamed into place.
                val folder = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                val partial = File(folder, ".probe.partial")
                val written = runCatching { partial.writeText("made up"); true }.getOrElse { say("rawdownload: can't write: ${it.message}"); false }
                if (written) {
                    val target = File(folder, a ?: "raw-probe.txt")
                    say("rawdownload: renamed=${partial.renameTo(target)} exists=${target.exists()} size=${target.length()}")
                }
            }
            "remotelist", "remoteopen" -> {
                // Another device's pages, as this phone's pages would ask them: --es a <the device's
                // name or the start of its id> --es b <a path there>. remotelist lists the folder;
                // remoteopen fetches the file by that path alone, as a device that made the path up
                // would, and logs only its size and SHA-256.
                val app = context.applicationContext as LibrePodsApplication
                val device = app.garden.state.value.devices.firstOrNull { a != null && (it.name.equals(a, ignoreCase = true) || it.id.startsWith(a)) }
                    ?: return say("$what: no device called '$a'")
                val remote = app.garden.services.pages
                if (b == "photos") {
                    // --es b photos: the device's newest photos, and a preview of the first, as its Photos tab shows them.
                    val page = remote.photos(device.id).get(30, java.util.concurrent.TimeUnit.SECONDS)
                    say("$what: ${page.items.size} photos${if (page.next != null) " (more)" else ""}")
                    val first = page.items.firstOrNull { !it.video } ?: return say("$what: no photo to open")
                    image("remote-photo", remote.preview(device.id, first, 1600).get(60, java.util.concurrent.TimeUnit.SECONDS))
                    return
                }
                val path = b ?: run {
                    // No path: the device's top folders, with the paths to give back.
                    for (root in remote.roots(device.id).get(30, java.util.concurrent.TimeUnit.SECONDS)) say("$what: root $root")
                    return
                }
                if (what == "remotelist") {
                    val page = remote.list(device.id, path).get(30, java.util.concurrent.TimeUnit.SECONDS)
                    say("$what: ${page.items.size} entries${if (page.next != null) " (more)" else ""}")
                    for (entry in page.items) say("$what: ${if (entry.folder) "folder" else "file"} ${entry.name} ${entry.size}")
                } else {
                    val name = path.substringAfterLast('\\').substringAfterLast('/')
                    val file = remote.open(device.id, dev.opengarden.core.pages.FileEntry(path = path, name = name)).get(60, java.util.concurrent.TimeUnit.SECONDS)
                    val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                    say("$what: ${file.length()} bytes, sha256 ${digest.joinToString("") { "%02x".format(it) }}")
                    file.delete()
                }
            }
            "restricted" -> {
                val info = context.packageManager.getInstallSourceInfo(context.packageName)
                say("restricted: installed from a file=${pages.installedFromFile()} source=${info.packageSource} installer=${info.installingPackageName}")
            }
            else -> say("unknown: $what")
        }
    }

    /** Set with --es folder: the folder a FOLDER write goes into. */
    private var folder: String? = null

    private fun state(session: android.media.session.MediaSession, playing: Boolean) {
        session.setPlaybackState(
            android.media.session.PlaybackState.Builder()
                .setActions(android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE or android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT)
                .setState(if (playing) android.media.session.PlaybackState.STATE_PLAYING else android.media.session.PlaybackState.STATE_PAUSED, 0, 1f)
                .build(),
        )
    }

    private fun requireEmulator() {
        if (!emulator) throw IllegalStateException("only on the emulator")
    }

    /** Logs every change the sources tell, as the device services would hear it. */
    private inner class Tap : Changes {
        override fun catalogueChanged() = say("change: catalogue")
        override fun overviewChanged(overview: Overview) = say("change: overview battery=${overview.battery} charging=${overview.charging} ringer=${overview.ringer} network=${overview.network} playing=${overview.playing?.let { "${shown(it.title)} ${it.app} on ${shown(it.output)} playing=${it.playing}" }}")
        override fun notePosted(note: Note) = say("change: note posted ${note.app} ${shown(note.title)} ${shown(note.text)} actions=${note.actions.size}")
        override fun noteRemoved(key: String) = say("change: note removed")
        override fun messageChanged(message: Message) = say("change: message ${message.id} in ${message.conversation} ${shown(message.text)} from=${shown(message.from?.address)} delivery=${message.delivery}")
        override fun conversationChanged(conversation: Conversation) = say("change: conversation ${conversation.id} ${shown(conversation.title)} unread=${conversation.unread} ${shown(conversation.snippet)}")
        override fun photosChanged() = say("change: photos")
        override fun folderChanged(path: String) = say("change: folder")
    }

    private companion object {
        const val TAG = "PagesProbe"
        /** The made-up player, kept while the app runs. */
        var fake: android.media.session.MediaSession? = null
    }
}
