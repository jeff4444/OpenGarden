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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * What a device's page shows of another device, in the shapes every platform answers in: a folder
 * listing is a folder listing, whoever holds it. These travel between devices as JSON on channel
 * 16 (see docs/PROTOCOL.md, "Device pages"), so a field is only ever added, with a default, and
 * one a device doesn't know is ignored.
 */

/** The tabs a device's page can have. A device offers only those it can (a PC has no Messages). */
@Serializable
enum class Category {
    @SerialName("overview") OVERVIEW,
    @SerialName("files") FILES,
    @SerialName("photos") PHOTOS,
    @SerialName("contacts") CONTACTS,
    @SerialName("notifications") NOTIFICATIONS,
    @SerialName("messages") MESSAGES,
}

/** Whether a category can be used right now, on the device that holds it. */
@Serializable
enum class Readiness {
    /** It answers. */
    @SerialName("ready") READY,
    /** It needs a permission on that device first; [Offer.needs] says which, in words. */
    @SerialName("needs-permission") NEEDS_PERMISSION,
}

/** One category a device offers. A category it doesn't offer, or the person switched off there, isn't listed at all. */
@Serializable
data class Offer(
    val category: Category,
    val readiness: Readiness = Readiness.READY,
    /** What it needs, for the page to show as is: "Contacts need a permission on Pixel 10 Pro". */
    val needs: String? = null,
    /** Extra abilities within the category, by name (see [Abilities]). */
    val abilities: Set<String> = emptySet(),
    /**
     * Not shared yet: the person on that device hasn't chosen to share it (a new phone's Photos,
     * say), whatever its system allows. Asking puts that choice to them. Readiness is then
     * [Readiness.NEEDS_PERMISSION], which older apps read as before.
     */
    val waiting: Boolean = false,
)

/** The names [Offer.abilities] uses. */
object Abilities {
    /** Overview: a loud sound to find it ("Ring"). Phones only. */
    const val RING = "ring"
    /** Overview: play, pause, next and previous for what is playing. */
    const val MEDIA = "media"
    /** Files and Photos: things can be sent to it. */
    const val WRITE = "write"
    /** Files: it can search its own index. */
    const val SEARCH = "search"
    /** Notifications: replies and buttons work. */
    const val REPLY = "reply"
    /** Messages: texts (SMS and MMS) through the phone's own store. The default on a phone. */
    const val SMS = "sms"
    /** Messages: RCS, through a paired Messages for web session. Only once the person turned RCS on. */
    const val RCS = "rcs"
    /** Messages: RCS can be turned on (the device is a phone that could pair). */
    const val RCS_AVAILABLE = "rcs-available"
    /** Messages: iMessage, through a Mac's Messages app. */
    const val IMESSAGE = "imessage"
}

/** Everything a device offers: what it sends on every new link, and again whenever it changes. */
@Serializable
data class Catalogue(
    /** Which version of these shapes the device speaks. */
    val version: Int = VERSION,
    val offers: List<Offer> = emptyList(),
) {
    fun offer(category: Category): Offer? = offers.firstOrNull { it.category == category }

    companion object {
        const val VERSION = 1
    }
}

// ---- Overview ----------------------------------------------------------------------------------

@Serializable
enum class Network { @SerialName("wifi") WIFI, @SerialName("ethernet") ETHERNET, @SerialName("cellular") CELLULAR, @SerialName("none") NONE }

@Serializable
enum class Ringer { @SerialName("ring") RING, @SerialName("vibrate") VIBRATE, @SerialName("silent") SILENT }

/** What is playing on a device. [title] may be null where the system won't say (a Mac since macOS 15.4). */
@Serializable
data class Playing(
    val title: String? = null,
    val artist: String? = null,
    /** The app playing it, as the person knows it: "YouTube Music". */
    val app: String? = null,
    /** Where it is heard: "AirPods Pro", "its speakers". */
    val output: String? = null,
    val playing: Boolean = true,
)

/** The side panel's facts. Each is null where the device doesn't have it (no battery on a desktop PC). */
@Serializable
data class Overview(
    /** 0 to 100. */
    val battery: Int? = null,
    val charging: Boolean? = null,
    val storageFree: Long? = null,
    val storageTotal: Long? = null,
    /** "Android 17", "macOS 27", "Windows 11". */
    val system: String? = null,
    val network: Network? = null,
    val ringer: Ringer? = null,
    val playing: Playing? = null,
    /** When this was true, by the device's clock (so an away device's page can say "as it was at 14:05"). */
    val at: Long = 0,
)

@Serializable
enum class MediaAction { @SerialName("play") PLAY, @SerialName("pause") PAUSE, @SerialName("next") NEXT, @SerialName("previous") PREVIOUS }

// ---- Files ---------------------------------------------------------------------------------------

/**
 * A place a device offers to browse: "Download", "Documents", "Desktop". [asks] when the device's
 * system asks its person before an app may look there (a Mac's Desktop, Documents and Downloads),
 * so nothing opens it until the person picks it.
 */
@Serializable
data class Root(val path: String, val name: String, val asks: Boolean = false)

@Serializable
enum class Sort { @SerialName("name") NAME, @SerialName("modified") MODIFIED, @SerialName("size") SIZE }

/**
 * A file or folder. [path] is the device's own, opaque to everyone else: it is only ever handed
 * back to the device it came from, which checks it lies inside one of its [Root]s.
 */
@Serializable
data class FileEntry(
    val path: String,
    val name: String,
    val folder: Boolean = false,
    val size: Long = 0,
    val modified: Long = 0,
    val mime: String? = null,
    /** For a folder: how many things are in it, where that is cheap to know. */
    val items: Int? = null,
    /** Whether the device can make a thumbnail of it. */
    val thumbnail: Boolean = false,
)

/** One page of a list. [next] is the cursor for the page after it; null at the end. */
@Serializable
data class Page<T>(val items: List<T>, val next: String? = null, val total: Int? = null)

// ---- Photos --------------------------------------------------------------------------------------

@Serializable
data class Album(val id: String, val name: String, val count: Int? = null)

@Serializable
data class Photo(
    val id: String,
    val video: Boolean = false,
    /** When it was taken, else when it was added. */
    val taken: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    /** For a video. */
    val durationMs: Long? = null,
    val name: String? = null,
    val size: Long? = null,
    val mime: String? = null,
    /** Its original is only in iCloud (a Mac's Photos library): opening it full size fetches it first. */
    val inCloud: Boolean = false,
)

// ---- Contacts ------------------------------------------------------------------------------------

@Serializable
data class Labeled(val value: String, val label: String? = null)

@Serializable
data class Contact(
    val id: String,
    val name: String,
    val phones: List<Labeled> = emptyList(),
    val emails: List<Labeled> = emptyList(),
    val photo: Boolean = false,
)

// ---- Notifications -------------------------------------------------------------------------------

@Serializable
data class NoteAction(val index: Int, val title: String, val reply: Boolean = false)

@Serializable
data class Note(
    /** The system's key for it; handed back to dismiss or act on it. */
    val key: String,
    /** The app's package or id, for its icon. */
    val app: String,
    val appName: String,
    val title: String? = null,
    val text: String? = null,
    val posted: Long = 0,
    val actions: List<NoteAction> = emptyList(),
    val dismissable: Boolean = true,
)

// ---- Messages ------------------------------------------------------------------------------------

@Serializable
enum class Service { @SerialName("sms") SMS, @SerialName("rcs") RCS, @SerialName("imessage") IMESSAGE }

/** Someone in a conversation: a phone number or an address, and their name if contacts know it. */
@Serializable
data class Person(val address: String, val name: String? = null)

@Serializable
data class Conversation(
    val id: String,
    /** The name to show: a contact's name, a group's name, else the number. */
    val title: String,
    val people: List<Person> = emptyList(),
    val group: Boolean = false,
    val snippet: String? = null,
    /** Whether the last message was the person's own ("You: …"). */
    val snippetMine: Boolean = false,
    val last: Long = 0,
    val unread: Int = 0,
    val service: Service = Service.SMS,
)

@Serializable
data class Attachment(val id: String, val mime: String, val name: String? = null, val size: Long? = null, val width: Int? = null, val height: Int? = null)

@Serializable
enum class Delivery { @SerialName("sending") SENDING, @SerialName("sent") SENT, @SerialName("delivered") DELIVERED, @SerialName("read") READ, @SerialName("failed") FAILED }

@Serializable
data class Message(
    val id: String,
    val conversation: String,
    /** Who sent it; null when it was the person themself. */
    val from: Person? = null,
    val text: String? = null,
    val at: Long = 0,
    val attachments: List<Attachment> = emptyList(),
    /** For the person's own messages. */
    val delivery: Delivery? = null,
    val service: Service = Service.SMS,
    /**
     * The stand-in id this message had while it was being sent (a phone says `pending:…` until
     * Android files the text): a page showing that one shows this in its place.
     */
    val replaces: String? = null,
)

/** Where RCS stands on a phone. */
@Serializable
enum class RcsState {
    /** Not turned on: Messages show texts only. */
    @SerialName("off") OFF,
    /** Turned on and waiting for Google Messages to scan [RcsPairing.code]. */
    @SerialName("pairing") PAIRING,
    @SerialName("on") ON,
    /** It was on and the session ended (signed out by Google, unpaired in Google Messages). */
    @SerialName("lost") LOST,
}

/** What a screen shows while RCS is being paired: the code for Google Messages to scan, as text a QR encodes. */
@Serializable
data class RcsPairing(val state: RcsState, val code: String? = null, val expires: Long? = null)

// ---- Who looked ----------------------------------------------------------------------------------

/** One use of this device by another, for its own page ("Jeff's MacBook Pro opened Photos, 14:02"). */
@Serializable
data class Access(val device: String, val category: Category, val at: Long)
