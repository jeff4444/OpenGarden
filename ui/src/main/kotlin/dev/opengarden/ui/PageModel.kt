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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import dev.opengarden.core.pages.Abilities
import dev.opengarden.core.pages.Album
import dev.opengarden.core.pages.Catalogue
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Contact
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.FileEntry
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.Note
import dev.opengarden.core.pages.Offer
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.PageListener
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.RcsPairing
import dev.opengarden.core.pages.RcsState
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sort
import dev.opengarden.core.pages.Transfer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

/** Which device a page is about, as the garden knows it. */
data class PageDevice(
    val id: String,
    val name: String,
    val kind: DeviceKind,
    val picture: PictureOf,
    /** Linked now. */
    val here: Boolean,
    /** When it was last linked, for "Away since 14:05". */
    val lastHere: Long? = null,
    /** Its system as its record says ("Android 17"), until an overview says more. */
    val system: String = "",
    /** The line under an overview's title: "ROG Zephyrus G14 · Joined 3 Nov". */
    val about: String? = null,
    /** This device itself: its own page has its switches, not its files. */
    val own: Boolean = false,
    /** The garden's other phones and computers, for Send to…. */
    val others: List<SendTarget> = emptyList(),
)

/** Somewhere a copy can be sent from a page. */
data class SendTarget(val id: String, val name: String, val picture: PictureOf, val here: Boolean)

/** What a page knows of one thing it asked for. */
sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
    /**
     * [words] are the device's own, shown as they are; [away] when it couldn't be reached;
     * [needs] when this one thing needs a permission there (a Mac's Desktop folder).
     */
    data class Failed(val words: String, val away: Boolean = false, val needs: Boolean = false) : Load<Nothing>
}

/** The words a failed request carries, for the page to show as they are. */
internal fun failure(error: Throwable, device: String): Load.Failed {
    var cause: Throwable = error
    while ((cause is CompletionException || cause is ExecutionException) && cause.cause != null) cause = cause.cause!!
    return when (cause) {
        is ServiceError -> Load.Failed(cause.words, away = cause.code == ServiceError.Code.AWAY, needs = cause.code == ServiceError.Code.NEEDS_PERMISSION)
        else -> Load.Failed("Couldn’t get that from $device. Try again in a moment.")
    }
}

/**
 * What this device kept of another's lists, so a page draws at once and still shows something
 * while that device is away. The core's contract grows `DevicePages.keptRoots`, `keptPhotos` and
 * the rest (pages-core, contract-changes.md); until that is merged each answers null, and a page
 * waits for the device. THE MERGE: make each return `pages.keptX(...)?.value`, as named below.
 */
internal object Kept {
    /** `pages.keptRoots(device)?.value` */
    fun roots(pages: DevicePages, device: String): List<Root>? = null
    /** `pages.keptList(device, path, sort)?.value` */
    fun list(pages: DevicePages, device: String, path: String, sort: Sort): Page<FileEntry>? = null
    /** `pages.keptAlbums(device)?.value` */
    fun albums(pages: DevicePages, device: String): List<Album>? = null
    /** `pages.keptPhotos(device, album)?.value` */
    fun photos(pages: DevicePages, device: String, album: String?): Page<Photo>? = null
    /** `pages.keptContacts(device)?.value` */
    fun contacts(pages: DevicePages, device: String): Page<Contact>? = null
    /** `pages.keptConversations(device)?.value` */
    fun conversations(pages: DevicePages, device: String): Page<Conversation>? = null
    /** `pages.keptNotifications(device)?.value` */
    fun notes(pages: DevicePages, device: String): List<Note>? = null
}

/**
 * A list that comes a page at a time ([Page.next]), and asks for the next page when the screen
 * reaches its end. [kept] is what this device kept of the first page: shown at once, and kept on
 * screen if the device turns out to be away.
 */
@Stable
class Paged<T>(
    private val scope: CoroutineScope,
    private val device: String,
    private val kept: () -> Page<T>? = { null },
    private val fetch: (cursor: String?) -> CompletableFuture<Page<T>>,
) {
    var items by mutableStateOf<List<T>>(emptyList())
        private set
    var total by mutableStateOf<Int?>(null)
        private set
    /** The first page. */
    var state by mutableStateOf<Load<Unit>>(Load.Loading)
        private set
    /** The next page: null when there is none or it isn't being asked for. */
    var more by mutableStateOf<Load<Unit>?>(null)
        private set
    private var next: String? = null
    private var asked = 0

    init {
        reload()
    }

    fun reload() {
        val ask = ++asked
        if (items.isEmpty()) {
            val held = runCatching { kept() }.getOrNull()
            if (held != null) {
                items = held.items
                total = held.total
                state = Load.Ready(Unit)
            } else {
                state = Load.Loading
            }
        }
        scope.launch {
            try {
                val page = fetch(null).await()
                if (ask != asked) return@launch
                items = page.items
                total = page.total
                next = page.next
                more = null
                state = Load.Ready(Unit)
            } catch (e: Throwable) {
                if (ask != asked) return@launch
                val failed = failure(e, device)
                // What was kept stays; the rest says it waits for the device.
                if (items.isNotEmpty() && failed.away) more = failed else state = failed
            }
        }
    }

    val hasMore: Boolean get() = next != null

    /** Asks for the next page, once; the screen calls this when its end comes into view. */
    fun loadMore() {
        val cursor = next ?: return
        if (more == Load.Loading) return
        val ask = asked
        more = Load.Loading
        scope.launch {
            try {
                val page = fetch(cursor).await()
                if (ask != asked) return@launch
                items = items + page.items
                next = page.next
                more = null
            } catch (e: Throwable) {
                if (ask != asked) return@launch
                more = failure(e, device)
            }
        }
    }

    /** Changes one item in place, or puts it first when it is new. */
    fun upsert(item: T, same: (T, T) -> Boolean) {
        val at = items.indexOfFirst { same(it, item) }
        items = if (at >= 0) items.toMutableList().also { it[at] = item } else listOf(item) + items
    }

    fun remove(where: (T) -> Boolean) {
        items = items.filterNot(where)
    }

    fun sort(order: Comparator<T>) {
        items = items.sortedWith(order)
    }
}

/** Something asked once, kept in state. */
internal fun <T> CoroutineScope.ask(device: String, fetch: () -> CompletableFuture<T>, into: (Load<T>) -> Unit) {
    launch {
        into(
            try {
                Load.Ready(fetch().await())
            } catch (e: Throwable) {
                failure(e, device)
            },
        )
    }
}

/** Asked once, with what was kept shown first; a device that turns out to be away leaves that on screen. */
internal fun <T> CoroutineScope.askKept(device: String, kept: () -> T?, fetch: () -> CompletableFuture<T>, into: (Load<T>) -> Unit) {
    val held = runCatching { kept() }.getOrNull()
    if (held != null) into(Load.Ready(held))
    ask(device, fetch) { result ->
        if (held == null || result !is Load.Failed || !result.away) into(result)
    }
}

/** Where a page is: its tab, and the places inside a tab. One per device, kept while the app runs. */
@Stable
class PageNavigation(tab: Category = Category.OVERVIEW) {
    var tab by mutableStateOf(tab)
    /** The open conversation. On a computer it sits beside the list; on a phone it has the screen. */
    var conversation by mutableStateOf<String?>(null)
    /** Turning on RCS: the pairing code is showing. */
    var pairing by mutableStateOf(false)
    /** A photo opened full size. */
    var viewing by mutableStateOf<Photo?>(null)
    /** Where Files is, from a root down; empty for the roots themselves. */
    var folder by mutableStateOf<List<Root>>(emptyList())
    /** The album Photos shows; null for all. */
    var album by mutableStateOf<String?>(null)
    /** The contact open beside the list. */
    var contact by mutableStateOf<String?>(null)
    /** Choosing photos or files to save or send. */
    var selecting by mutableStateOf(false)
    val selected = mutableStateListOf<String>()
    /** How many files a drag holds over the page (0 when it can't tell); null with no drag. */
    var hovering by mutableStateOf<Int?>(null)

    /** Whether a phone's Back has somewhere to go inside the page before it leaves it. */
    val canGoBack: Boolean
        get() = viewing != null || selecting || pairing || conversation != null || contact != null || folder.isNotEmpty()

    /** One step back inside the page, as a phone's Back does. False when there is nowhere to go. */
    fun back(): Boolean {
        when {
            viewing != null -> viewing = null
            selecting -> stopSelecting()
            pairing -> pairing = false
            conversation != null -> conversation = null
            contact != null -> contact = null
            folder.isNotEmpty() -> folder = folder.dropLast(1)
            else -> return false
        }
        return true
    }

    fun open(tab: Category) {
        if (tab == this.tab) return
        stopSelecting()
        viewing = null
        pairing = false
        this.tab = tab
    }

    fun stopSelecting() {
        selecting = false
        selected.clear()
    }

    fun toggle(id: String) {
        if (id in selected) selected.remove(id) else selected.add(id)
    }
}

/**
 * Everything a device's page shows of [device], kept up to date while it is open. The tabs read
 * it and ask through it; nothing on screen talks to [pages] directly.
 */
@Stable
class DevicePageModel(val pages: DevicePages, device: PageDevice, internal val scope: CoroutineScope) : Closeable {
    var device by mutableStateOf(device)
        internal set
    var catalogue by mutableStateOf(pages.catalogue(device.id))
        private set
    var overview by mutableStateOf(pages.overview(device.id))
        private set
    var transfers by mutableStateOf(pages.transfers.all)
        private set
    var rcs by mutableStateOf<RcsPairing?>(null)
        internal set
    /** RCS was just paired from this page: Messages says so once. */
    var rcsJustOn by mutableStateOf(false)
        internal set

    val id: String get() = device.id
    val name: String get() = device.name

    /** The tabs this device's page has: Overview, then what its catalogue offers, in the drawings' order. */
    val tabs: List<Category>
        get() {
            if (device.own) return listOf(Category.OVERVIEW)
            val offered = catalogue?.offers?.map { it.category }.orEmpty().toSet()
            return listOf(Category.OVERVIEW) + listOf(Category.FILES, Category.PHOTOS, Category.MESSAGES, Category.CONTACTS, Category.NOTIFICATIONS).filter { it in offered }
        }

    fun offer(category: Category): Offer? = catalogue?.offer(category)

    fun can(category: Category, ability: String): Boolean = offer(category)?.abilities?.contains(ability) == true

    fun ready(category: Category): Boolean = offer(category)?.readiness == Readiness.READY

    // Each tab's lists, made the first time the tab is opened, and kept while the page is.
    private var filesModel: FilesModel? = null
    private var photosModel: PhotosModel? = null
    private var messagesModel: MessagesModel? = null
    private var contactsModel: ContactsModel? = null
    private var notesModel: NotesModel? = null

    val files: FilesModel get() = filesModel ?: FilesModel(this).also { filesModel = it }
    val photos: PhotosModel get() = photosModel ?: PhotosModel(this).also { photosModel = it }
    val messages: MessagesModel get() = messagesModel ?: MessagesModel(this).also { messagesModel = it }
    val contacts: ContactsModel get() = contactsModel ?: ContactsModel(this).also { contactsModel = it }
    val notes: NotesModel get() = notesModel ?: NotesModel(this).also { notesModel = it }

    /** Unread conversations' messages, for the badge on Messages; null until asked. */
    val unread: Int? get() = messagesModel?.conversations?.items?.sumOf { it.unread }
    /** Notifications showing on the device, for the badge on Notifications. */
    val noteCount: Int? get() = (notesModel?.notes as? Load.Ready)?.value?.size

    private val listening: Closeable = pages.listen(object : PageListener {
        override fun catalogueChanged(device: String, catalogue: Catalogue?) = on(device) { this@DevicePageModel.catalogue = catalogue }
        override fun overviewChanged(device: String, overview: Overview) = on(device) { this@DevicePageModel.overview = overview }
        override fun notePosted(device: String, note: Note) = on(device) { notesModel?.posted(note) }
        override fun noteRemoved(device: String, key: String) = on(device) { notesModel?.removed(key) }
        override fun messageChanged(device: String, message: Message) = on(device) { messagesModel?.changed(message) }
        override fun conversationChanged(device: String, conversation: Conversation) = on(device) { messagesModel?.changed(conversation) }
        override fun photosChanged(device: String) = on(device) { photosModel?.reload() }
        override fun folderChanged(device: String, path: String) = on(device) { filesModel?.changed(path) }
        override fun rcsChanged(device: String, pairing: RcsPairing) = on(device) {
            if (rcs?.state == RcsState.PAIRING && pairing.state == RcsState.ON) {
                rcsJustOn = true
                // Chats that use RCS come in now.
                messagesModel?.conversations?.reload()
            }
            rcs = pairing
        }
        override fun transfersChanged(transfers: List<Transfer>) {
            scope.launch { this@DevicePageModel.transfers = transfers }
        }
    })

    private fun on(device: String, then: () -> Unit) {
        if (device == id) scope.launch { then() }
    }

    init {
        // The badges on Messages and Notifications want their lists from the start.
        if (!device.own) {
            if (ready(Category.MESSAGES)) messages
            if (ready(Category.NOTIFICATIONS)) notes
        }
        if (offer(Category.MESSAGES) != null) scope.ask(id, { pages.rcs(id) }) { (it as? Load.Ready)?.value?.let { pairing -> rcs = pairing } }
    }

    /** Copies sent to or fetched from this device, newest first. */
    val mine: List<Transfer> get() = transfers.filter { it.device == id || it.from == id }

    fun send(files: List<java.io.File>, folder: String? = null) {
        if (files.isEmpty()) return
        val to = if (folder != null) dev.opengarden.core.pages.Destination.FOLDER
        else if (files.all { PageWords.isPicture(it.name) }) dev.opengarden.core.pages.Destination.GALLERY
        else dev.opengarden.core.pages.Destination.DOWNLOADS
        pages.transfers.send(id, files, to, folder)
        transfers = pages.transfers.all
    }

    fun refreshTransfers() {
        transfers = pages.transfers.all
    }

    override fun close() {
        listening.close()
    }
}

/** The page model for [device], kept as long as the screen showing it. */
@Composable
fun rememberDevicePage(pages: DevicePages, device: PageDevice): DevicePageModel {
    val scope = rememberCoroutineScope()
    val model = remember(pages, device.id) { DevicePageModel(pages, device, scope) }
    model.device = device
    DisposableEffect(model) { onDispose { model.close() } }
    return model
}

/** While a tab shows, its device sends what changes in it. */
@Composable
internal fun Watching(model: DevicePageModel, category: Category) {
    DisposableEffect(model.id, category, model.device.here) {
        val watch = if (model.device.here) runCatching { model.pages.watch(model.id, category) }.getOrNull() else null
        onDispose { watch?.close() }
    }
}

@Stable
class FilesModel internal constructor(private val page: DevicePageModel) {
    var roots by mutableStateOf<Load<List<Root>>>(Load.Loading)
        private set
    private val listings = HashMap<String, Paged<FileEntry>>()
    var sort by mutableStateOf(Sort.NAME)
    /** The newest files across the roots, for a phone's first Files screen. */
    var recent by mutableStateOf<List<Pair<FileEntry, Root>>>(emptyList())
        private set
    var query by mutableStateOf("")
    var found by mutableStateOf<Paged<FileEntry>?>(null)
        private set

    init {
        reloadRoots()
    }

    fun reloadRoots() {
        roots = Load.Loading
        page.scope.askKept(page.id, { Kept.roots(page.pages, page.id) }, { page.pages.roots(page.id) }) { roots = it }
    }

    fun listing(path: String): Paged<FileEntry> = listings.getOrPut("$path\u0000$sort") { Paged(page.scope, page.name, { Kept.list(page.pages, page.id, path, sort) }) { page.pages.list(page.id, path, sort, it) } }

    internal fun changed(path: String) {
        listings.filterKeys { it.startsWith("$path\u0000") }.values.forEach { it.reload() }
    }

    /** Fills [recent] from the first page of each root, newest first. */
    fun findRecent(roots: List<Root>) {
        if (recent.isNotEmpty()) return
        page.scope.launch {
            val all = roots.flatMap { root ->
                runCatching { page.pages.list(page.id, root.path, Sort.MODIFIED).await().items.filter { !it.folder }.take(3).map { it to root } }.getOrDefault(emptyList())
            }
            recent = all.sortedByDescending { it.first.modified }.take(3)
        }
    }

    fun search(text: String) {
        query = text
        found = if (text.isBlank()) null else Paged(page.scope, page.name) { page.pages.search(page.id, text, it) }
    }
}

@Stable
class PhotosModel internal constructor(private val page: DevicePageModel) {
    var albums by mutableStateOf<Load<List<Album>>>(Load.Loading)
        private set
    private val lists = HashMap<String?, Paged<Photo>>()

    init {
        page.scope.askKept(page.id, { Kept.albums(page.pages, page.id) }, { page.pages.albums(page.id) }) { albums = it }
    }

    fun photos(album: String?): Paged<Photo> = lists.getOrPut(album) { Paged(page.scope, page.name, { Kept.photos(page.pages, page.id, album) }) { page.pages.photos(page.id, album, it) } }

    internal fun reload() {
        lists.values.forEach { it.reload() }
    }
}

@Stable
class MessagesModel internal constructor(private val page: DevicePageModel) {
    val conversations = Paged(page.scope, page.name, { Kept.conversations(page.pages, page.id) }) { page.pages.conversations(page.id, it) }
    private val threads = HashMap<String, Paged<Message>>()
    /** What is being typed in each conversation, kept while the page is open (in memory only). */
    val drafts = androidx.compose.runtime.mutableStateMapOf<String, String>()
    var query by mutableStateOf("")

    fun thread(conversation: String): Paged<Message> = threads.getOrPut(conversation) { Paged(page.scope, page.name) { page.pages.thread(page.id, conversation, it) } }

    internal fun changed(message: Message) {
        threads[message.conversation]?.upsert(message) { a, b -> a.id == b.id }
    }

    internal fun changed(conversation: Conversation) {
        conversations.upsert(conversation) { a, b -> a.id == b.id }
        conversations.sort(compareByDescending { it.last })
    }

    fun markRead(conversation: String) {
        val known = conversations.items.firstOrNull { it.id == conversation } ?: return
        if (known.unread == 0) return
        conversations.upsert(known.copy(unread = 0)) { a, b -> a.id == b.id }
        page.pages.markRead(page.id, conversation)
    }

    /** Sends what was typed; it shows at once as sending, and the device's answer replaces it. */
    fun send(conversation: Conversation, text: String, attachments: List<java.io.File> = emptyList()) {
        if (text.isBlank() && attachments.isEmpty()) return
        drafts.remove(conversation.id)
        val thread = thread(conversation.id)
        val pending = Message("sending-${System.nanoTime()}", conversation.id, text = text, at = System.currentTimeMillis(), delivery = dev.opengarden.core.pages.Delivery.SENDING, service = conversation.service)
        thread.upsert(pending) { a, b -> a.id == b.id }
        page.scope.launch {
            val sent = runCatching { page.pages.send(page.id, conversation.id, emptyList(), text, attachments).await() }
            thread.remove { it.id == pending.id }
            thread.upsert(sent.getOrElse { pending.copy(delivery = dev.opengarden.core.pages.Delivery.FAILED) }) { a, b -> a.id == b.id }
        }
    }

    /** Turns RCS on or off on the phone; on gives a code to show. */
    fun setRcs(on: Boolean, then: (Load<RcsPairing?>) -> Unit = {}) {
        page.scope.ask(page.id, { page.pages.setRcs(page.id, on) }) { then(it) }
    }
}

@Stable
class ContactsModel internal constructor(private val page: DevicePageModel) {
    var query by mutableStateOf("")
        private set
    var list by mutableStateOf(Paged(page.scope, page.name, { Kept.contacts(page.pages, page.id) }) { page.pages.contacts(page.id, null, it) })
        private set

    fun search(text: String) {
        query = text
        list = Paged(page.scope, page.name) { page.pages.contacts(page.id, text.takeIf { it.isNotBlank() }, it) }
    }
}

@Stable
class NotesModel internal constructor(private val page: DevicePageModel) {
    var notes by mutableStateOf<Load<List<Note>>>(Load.Loading)
        private set
    /** The note whose reply box is open, and what is typed in it. */
    var replying by mutableStateOf<Pair<String, Int>?>(null)
    var reply by mutableStateOf("")

    init {
        reload()
    }

    fun reload() {
        page.scope.askKept(page.id, { Kept.notes(page.pages, page.id) }, { page.pages.notifications(page.id) }) { notes = it }
    }

    internal fun posted(note: Note) {
        val now = (notes as? Load.Ready)?.value ?: return
        notes = Load.Ready(listOf(note) + now.filterNot { it.key == note.key })
    }

    internal fun removed(key: String) {
        val now = (notes as? Load.Ready)?.value ?: return
        notes = Load.Ready(now.filterNot { it.key == key })
    }

    fun dismiss(note: Note) {
        removed(note.key)
        page.pages.dismiss(page.id, note.key)
    }

    fun act(note: Note, action: Int) {
        page.pages.action(page.id, note.key, action)
    }

    fun sendReply(note: Note, action: Int) {
        val text = reply.trim()
        if (text.isEmpty()) return
        page.pages.reply(page.id, note.key, action, text)
        reply = ""
        replying = null
    }
}

/** The garden's view of one of its phones and computers, for its page. */
fun Lines.pageDevice(record: DeviceRecord, state: Member.State): PageDevice {
    val others = members(state).filter { it.id != record.id && it.id != state.selfId }
        .map { SendTarget(it.id, it.name, PictureOf(it), it.id in state.linked) }
    val model = record.model.takeIf { ' ' in it }
    return PageDevice(
        id = record.id,
        name = record.name,
        kind = record.kind,
        picture = PictureOf(record),
        here = record.id in state.linked,
        lastHere = state.lastHere[record.id],
        system = record.system,
        about = listOfNotNull(model ?: record.system.takeIf { it.isNotEmpty() }, record.details["joined"]?.toLongOrNull()?.let { PageWords.joined(it) })
            .joinToString(" · ").takeIf { it.isNotEmpty() },
        own = record.id == state.selfId,
        others = others,
    )
}

/** Whether RCS can be offered from this device's Messages, and where it stands. */
internal val DevicePageModel.rcsState: RcsState?
    get() = when {
        can(Category.MESSAGES, Abilities.RCS) -> rcs?.state ?: RcsState.ON
        rcs?.state == RcsState.LOST -> RcsState.LOST
        can(Category.MESSAGES, Abilities.RCS_AVAILABLE) -> rcs?.state ?: RcsState.OFF
        else -> null
    }
