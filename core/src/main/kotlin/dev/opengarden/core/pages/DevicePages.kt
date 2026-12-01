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

import java.io.Closeable
import java.io.File
import java.util.concurrent.CompletableFuture

/*
 * The viewing side: what the screens of one device use to look at every other device. The
 * screens never talk to another device directly; they ask this, which keeps what it learned (lists
 * and thumbnails on disk, message text in memory only) and runs every copy in both directions.
 *
 * Every request returns a future. One that can't be answered completes exceptionally with a
 * [ServiceError] (AWAY when the device isn't reachable), whose words the page shows as they are.
 */

/** What a page hears while it is open. Called on a thread of the client's; post to the UI from there. */
interface PageListener {
    fun catalogueChanged(device: String, catalogue: Catalogue?) {}
    fun overviewChanged(device: String, overview: Overview) {}
    fun notePosted(device: String, note: Note) {}
    fun noteRemoved(device: String, key: String) {}
    fun messageChanged(device: String, message: Message) {}
    fun conversationChanged(device: String, conversation: Conversation) {}
    fun photosChanged(device: String) {}
    fun folderChanged(device: String, path: String) {}
    fun rcsChanged(device: String, pairing: RcsPairing) {}
    fun transfersChanged(transfers: List<Transfer>) {}
}

/** What to fetch from another device. */
sealed interface Remote {
    data class FileAt(val path: String) : Remote
    data class PhotoOf(val id: String) : Remote
    data class AttachmentOf(val id: String) : Remote
}

data class Transfer(
    val id: String,
    /** The other device: where it goes, or where it comes from. */
    val device: String,
    val outgoing: Boolean,
    val name: String,
    val size: Long,
    val done: Long = 0,
    val state: State = State.QUEUED,
    /** For one that failed: what happened and what to do, in words. */
    val problem: String? = null,
    /** Where a finished incoming copy is on this device. */
    val local: File? = null,
    /** For a copy between two other devices ([Transfers.copy]): where it comes from. */
    val from: String? = null,
) {
    enum class State {
        QUEUED,
        /** The device is away; it goes when it's back. */
        WAITING_FOR_DEVICE,
        RUNNING,
        PAUSED,
        DONE,
        FAILED,
        CANCELLED,
    }
}

/** Every copy, in both directions, kept on disk until done so it survives the app closing and links dropping. */
interface Transfers {
    val all: List<Transfer>

    /** Sends files from this device to [device]. */
    fun send(device: String, files: List<File>, to: Destination = Destination.DOWNLOADS, folder: String? = null): List<Transfer>

    /** Copies [what] from [device] into [into] (a folder on this device: Downloads unless said). */
    fun fetch(device: String, what: Remote, name: String, size: Long, into: File? = null): Transfer

    /** Asks [from] to send [what] straight to [to]; this device isn't in the path. */
    fun copy(from: String, what: Remote, name: String, size: Long, to: String, destination: Destination = Destination.DOWNLOADS, folder: String? = null): Transfer

    fun pause(id: String)
    fun resume(id: String)
    fun cancel(id: String)
    fun retry(id: String)

    /** Forgets finished, failed and cancelled ones. */
    fun clearFinished()
}

/**
 * Looking at other devices. Lists come a page at a time ([Page.next]); thumbnails are kept on
 * disk and handed back at once when held.
 */
interface DevicePages {
    /** What [device] offers, as last heard; null if nothing has been heard from it yet. */
    fun catalogue(device: String): Catalogue?

    /** Its overview, as last heard (an away device keeps its last one, with [Overview.at]). */
    fun overview(device: String): Overview?

    /** Hears changes. Close what it returns to stop. */
    fun listen(listener: PageListener): Closeable

    /**
     * While a page of [device] is open on [category]: asks the device to send its changes for it
     * (posted notifications, new messages, a folder that changed). Close to stop.
     */
    fun watch(device: String, category: Category): Closeable

    // Overview
    fun ring(device: String): CompletableFuture<Unit>
    fun media(device: String, action: MediaAction): CompletableFuture<Unit>

    /** Asks the person on [device] for what [category] needs there (a notification that opens the setting). */
    fun askPermission(device: String, category: Category): CompletableFuture<Unit>

    // Files
    fun roots(device: String): CompletableFuture<List<Root>>
    fun list(device: String, path: String, sort: Sort = Sort.NAME, cursor: String? = null): CompletableFuture<Page<FileEntry>>
    fun search(device: String, query: String, cursor: String? = null): CompletableFuture<Page<FileEntry>>
    fun fileThumbnail(device: String, entry: FileEntry, size: Int): CompletableFuture<ByteArray?>

    /** Fetches a file to a temporary copy on this device, to open it with the app that would open it here. */
    fun open(device: String, entry: FileEntry): CompletableFuture<File>

    // Photos
    fun albums(device: String): CompletableFuture<List<Album>>
    fun photos(device: String, album: String? = null, cursor: String? = null): CompletableFuture<Page<Photo>>
    fun photoThumbnail(device: String, photo: Photo, size: Int): CompletableFuture<ByteArray?>
    fun preview(device: String, photo: Photo, maxSide: Int): CompletableFuture<ByteArray>

    // Contacts
    fun contacts(device: String, query: String? = null, cursor: String? = null): CompletableFuture<Page<Contact>>
    fun contactPhoto(device: String, contact: Contact, size: Int): CompletableFuture<ByteArray?>

    // Notifications
    fun notifications(device: String): CompletableFuture<List<Note>>
    fun appIcon(device: String, app: String): CompletableFuture<ByteArray?>
    fun dismiss(device: String, key: String): CompletableFuture<Unit>
    fun reply(device: String, key: String, action: Int, text: String): CompletableFuture<Unit>
    fun action(device: String, key: String, action: Int): CompletableFuture<Unit>

    // Messages
    fun conversations(device: String, cursor: String? = null): CompletableFuture<Page<Conversation>>
    fun thread(device: String, conversation: String, before: String? = null): CompletableFuture<Page<Message>>
    fun send(device: String, conversation: String?, to: List<String> = emptyList(), text: String?, attachments: List<File> = emptyList()): CompletableFuture<Message>
    fun markRead(device: String, conversation: String): CompletableFuture<Unit>
    fun attachmentThumbnail(device: String, attachment: Attachment, size: Int): CompletableFuture<ByteArray?>
    fun rcs(device: String): CompletableFuture<RcsPairing?>
    fun setRcs(device: String, on: Boolean): CompletableFuture<RcsPairing?>

    val transfers: Transfers

    // What was last heard, for a page to draw at once and while the device is away ("as it was at
    // 14:05"). Only first pages are kept. Lists of files, photos and contacts are kept on disk;
    // conversations and notifications in memory only. Null when nothing is kept.
    fun keptRoots(device: String): Kept<List<Root>>? = null
    fun keptList(device: String, path: String, sort: Sort = Sort.NAME): Kept<Page<FileEntry>>? = null
    fun keptAlbums(device: String): Kept<List<Album>>? = null
    fun keptPhotos(device: String, album: String? = null): Kept<Page<Photo>>? = null
    fun keptContacts(device: String): Kept<Page<Contact>>? = null
    fun keptConversations(device: String): Kept<Page<Conversation>>? = null
    fun keptNotifications(device: String): Kept<List<Note>>? = null
}

/** Something kept from an earlier look at a device, and when it was heard, by this device's clock. */
data class Kept<T>(val value: T, val at: Long)

/**
 * This device's own switches: what it shares with the rest of the garden, and who has looked.
 * Its own page shows these under "Shared with your garden".
 */
interface Sharing {
    /** The categories this device can offer at all (it has a source for them). */
    val offerable: Set<Category>

    fun shared(category: Category): Boolean

    /**
     * Not shared yet because nobody here has chosen: a new phone starts its private categories
     * so (see [DeviceServices.startOff]). The other devices may ask for it, and the person
     * here then says whether to share it. Turning it on or off is a choice, and ends this.
     */
    fun waiting(category: Category): Boolean = false

    fun setShared(category: Category, on: Boolean)

    /** Recent uses by other devices, newest first. */
    fun recent(): List<Access>

    /** Forgets everything this device kept of other devices (lists and thumbnails). */
    fun clearKept()
}
