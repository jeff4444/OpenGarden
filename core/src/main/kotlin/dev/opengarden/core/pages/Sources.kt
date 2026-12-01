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

import java.io.InputStream
import java.io.OutputStream

/*
 * What each platform fills in: the device's own details, read from its own system. The core's
 * [DeviceServices] calls these when another device asks, each call on a worker thread of its own,
 * so a source may block (read a disk, ask the system) but must be safe to call from several
 * threads at once. A source answers in the shapes of Model.kt, or throws [ServiceError] with words
 * the asking device's page shows as they are.
 *
 * A platform gives only the sources it has: a PC gives no contacts and no messages, and so its
 * page never has those tabs.
 */

/** Why a request couldn't be answered. [words] are shown on the asking device as they are. */
class ServiceError(val code: Code, val words: String, cause: Throwable? = null) : Exception(words, cause) {
    enum class Code {
        /** The device doesn't offer this (an older app, or a PC asked for messages). */
        NOT_OFFERED,
        /** The person switched this category off on that device. */
        SWITCHED_OFF,
        /** It needs a permission on that device first. */
        NEEDS_PERMISSION,
        NOT_FOUND,
        /** The device isn't reachable now (asked of the client only). */
        AWAY,
        TOO_LARGE,
        /** It is doing too much just now; try again shortly. */
        BUSY,
        /** Anything else; [words] say what. */
        FAILED,
    }
}

/** Every source says whether it can answer right now, and if not, what it needs. */
interface Source {
    /**
     * READY, or NEEDS_PERMISSION with the words for it ("Contacts need a permission on Pixel 10
     * Pro"). Called whenever the catalogue is made, so it must be quick.
     */
    fun readiness(): Pair<Readiness, String?> = Readiness.READY to null

    /** The abilities this source has now (see [Abilities]). */
    fun abilities(): Set<String> = emptySet()

    /**
     * Whether any other device has this category's page open now: true when the first one
     * opens it, false when the last one goes. A source that listens to its system for changes
     * (a phone's text store) need only listen while it is watched. Any thread.
     */
    fun watched(watched: Boolean) {}
}

/** Somewhere a file being received is written. [commit] puts it in place; [abort] throws it away. */
interface Incoming {
    val stream: OutputStream

    /** Puts the finished file where it belongs and returns how it is now listed there. */
    fun commit(): FileEntry

    fun abort()
}

/** Where a file sent to a device goes. */
enum class Destination {
    /** A photo or video: the device's gallery or photo library (Pictures/OpenGarden on a phone). */
    GALLERY,
    /** Anything else: the Downloads folder. */
    DOWNLOADS,
    /** The folder named with it, which must be inside one of the device's roots. */
    FOLDER,
}

interface OverviewSource : Source {
    fun overview(): Overview

    /** Makes a loud sound until stopped on the device itself (phones: through silent mode). Needs [Abilities.RING]. */
    fun ring() { throw ServiceError(ServiceError.Code.NOT_OFFERED, "This device can't ring.") }

    /** Needs [Abilities.MEDIA]. */
    fun media(action: MediaAction) { throw ServiceError(ServiceError.Code.NOT_OFFERED, "This device can't be played or paused from here.") }
}

interface FilesSource : Source {
    fun roots(): List<Root>

    /** One page of a folder, folders first. [cursor] is null for the first page. */
    fun list(path: String, sort: Sort, cursor: String?, limit: Int): Page<FileEntry>

    fun stat(path: String): FileEntry

    /** Searches the device's own index, where it has one ([Abilities.SEARCH]). */
    fun search(query: String, cursor: String?, limit: Int): Page<FileEntry> =
        throw ServiceError(ServiceError.Code.NOT_OFFERED, "This device can't search its files from here.")

    /** A JPEG or PNG no wider or taller than [size] pixels; null when there's none. */
    fun thumbnail(path: String, size: Int): ByteArray?

    /** The file's bytes from [offset] on. The caller closes it. */
    fun read(path: String, offset: Long): InputStream

    /** Somewhere to write a file being sent here. [folder] is used when [to] is FOLDER. Needs [Abilities.WRITE]. */
    fun write(name: String, size: Long, mime: String?, to: Destination, folder: String?): Incoming =
        throw ServiceError(ServiceError.Code.NOT_OFFERED, "Files can't be sent to this device.")
}

interface PhotosSource : Source {
    fun albums(): List<Album>

    /** Newest first. [album] null means all photos and videos. */
    fun list(album: String?, cursor: String?, limit: Int): Page<Photo>

    /** A JPEG no wider or taller than [size]. */
    fun thumbnail(id: String, size: Int): ByteArray?

    /** A JPEG the size of a screen ([maxSide] on its longer side), for looking at. */
    fun preview(id: String, maxSide: Int): ByteArray

    /** The original's bytes from [offset] on, and how it is described. */
    fun read(id: String, offset: Long): InputStream

    fun stat(id: String): Photo

    /** A short token for the library as it is now; a page that kept one asks only what changed since. Null if the system can't say. */
    fun generation(): String? = null

    /** Somewhere to write a photo or video sent here, into the gallery. Needs [Abilities.WRITE]. */
    fun write(name: String, size: Long, mime: String?): Incoming =
        throw ServiceError(ServiceError.Code.NOT_OFFERED, "Photos can't be sent to this device.")
}

interface ContactsSource : Source {
    /** A to Z. [query] narrows it to names, numbers and addresses that match. */
    fun list(query: String?, cursor: String?, limit: Int): Page<Contact>

    fun photo(id: String, size: Int): ByteArray?
}

interface NotificationsSource : Source {
    /** What is showing now, newest first. */
    fun list(): List<Note>

    /** A PNG of the app's icon. */
    fun icon(app: String): ByteArray?

    fun dismiss(key: String)

    /** Fills the notification's own reply box with [text] and sends it. Needs [Abilities.REPLY]. */
    fun reply(key: String, action: Int, text: String)

    /** Presses one of its buttons. */
    fun action(key: String, action: Int)
}

interface MessagesSource : Source {
    /** Newest first. */
    fun conversations(cursor: String?, limit: Int): Page<Conversation>

    /** Newest first, older ones as [before] moves back. */
    fun thread(conversation: String, before: String?, limit: Int): Page<Message>

    /**
     * Sends [text] and [attachments] (already received here as files) to [conversation], or to a
     * new one with [to]. Returns the message as it now stands (usually SENDING).
     */
    fun send(conversation: String?, to: List<String>, text: String?, attachments: List<java.io.File>): Message

    /**
     * As [send], asked by [device], called [name] in the garden. A phone asks the person, the
     * first time each device sends a text through it, whether that device may (and may wait a
     * little for the answer); a source that doesn't ask leaves this as it is.
     */
    fun sendFor(device: String, name: String, conversation: String?, to: List<String>, text: String?, attachments: List<java.io.File>): Message =
        send(conversation, to, text, attachments)

    fun markRead(conversation: String)

    /** An attachment's bytes from [offset] on. */
    fun attachment(id: String, offset: Long): InputStream

    /**
     * A JPEG or PNG of an attachment no wider or taller than [size], where the system makes one.
     * Null leaves it to the core, which sends a small picture's own bytes and nothing for the rest.
     */
    fun attachmentThumbnail(id: String, size: Int): ByteArray? = null

    /** Where RCS stands, on a phone; null elsewhere. */
    fun rcs(): RcsPairing? = null

    /** Turns RCS on (starts pairing) or off. Only on a phone with [Abilities.RCS_AVAILABLE]. */
    fun setRcs(on: Boolean) { throw ServiceError(ServiceError.Code.NOT_OFFERED, "RCS isn't available on this device.") }
}

/**
 * Changes a source tells the device's services about, which pass them on to devices whose page is
 * open ([DevicePages.watch]). A platform calls these from any thread.
 */
interface Changes {
    /** A permission was granted or withdrawn, or a source came or went: the catalogue is made again. */
    fun catalogueChanged()

    fun overviewChanged(overview: Overview)

    fun notePosted(note: Note) {}

    fun noteRemoved(key: String) {}

    fun messageChanged(message: Message) {}

    fun conversationChanged(conversation: Conversation) {}

    /** The photo library changed; pages ask what changed. */
    fun photosChanged() {}

    /** A folder's contents changed, where the platform watches it. */
    fun folderChanged(path: String) {}

    fun rcsChanged(pairing: RcsPairing) {}
}

/**
 * Asks the person, on this device, for what a category needs: a notification that opens the
 * exact setting (a phone), or the system's own prompt (a computer). Asked when another device's
 * page presses "Ask on Pixel 10 Pro".
 */
fun interface PermissionAsker {
    fun ask(category: Category)

    /**
     * As [ask], pressed on [name], another device of the garden. [waiting] when the category isn't
     * shared yet because nobody here has chosen (see [Sharing.waiting]): the person is asked to
     * share it as well as for what it needs.
     */
    fun ask(category: Category, name: String, waiting: Boolean) = ask(category)
}

/** Everything a platform gives the device's services. Leave out what it doesn't have. */
class Sources(
    val overview: OverviewSource? = null,
    val files: FilesSource? = null,
    val photos: PhotosSource? = null,
    val contacts: ContactsSource? = null,
    val notifications: NotificationsSource? = null,
    val messages: MessagesSource? = null,
    val asker: PermissionAsker? = null,
) {
    fun of(category: Category): Source? = when (category) {
        Category.OVERVIEW -> overview
        Category.FILES -> files
        Category.PHOTOS -> photos
        Category.CONTACTS -> contacts
        Category.NOTIFICATIONS -> notifications
        Category.MESSAGES -> messages
    }

    companion object {
        /** A device that only looks at others. */
        val NONE = Sources()
    }
}
