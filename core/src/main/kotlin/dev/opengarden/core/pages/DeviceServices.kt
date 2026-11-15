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

import dev.opengarden.core.Member
import java.io.Closeable
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * Device pages on the garden's links, channel [CHANNEL]: this device serves what its [sources]
 * hold to the other members, and [pages] is how this device looks at theirs. One of these per app,
 * added to its [Member] like any other feature:
 *
 * ```
 * val services = DeviceServices(member, sources, File(folder, "pages"))
 * member.add(services)
 * mySources.changes = services.changes
 * ```
 *
 * [folder] holds what is kept between runs: the transfer queue, the lists and thumbnails kept of
 * other devices, this device's sharing switches and who looked.
 *
 * THE CONTRACT: this class's public shape is what the platforms and screens are written against.
 * Its workings (the messages on the channel, paging, the cache, the transfer engine) are filled in
 * by the core work; until then it answers every request with "not built yet".
 */
class DeviceServices(
    private val member: Member,
    val sources: Sources,
    private val folder: File,
) : Member.Feature, Closeable {

    override val channel: Int get() = CHANNEL

    /** The viewing side: what this device's screens use to look at the others. */
    val pages: DevicePages = NotBuilt

    /** This device's own switches. */
    val sharing: Sharing = object : Sharing {
        private val off = java.util.concurrent.ConcurrentHashMap.newKeySet<Category>()
        override val offerable: Set<Category> get() = Category.entries.filter { sources.of(it) != null }.toSet()
        override fun shared(category: Category) = category in offerable && category !in off
        override fun setShared(category: Category, on: Boolean) { if (on) off -= category else off += category }
        override fun recent(): List<Access> = emptyList()
        override fun clearKept() {}
    }

    /** Where this device's sources say what changed. */
    val changes: Changes = object : Changes {
        override fun catalogueChanged() {}
        override fun overviewChanged(overview: Overview) {}
    }

    /** What this device offers now, made from its sources and switches. */
    fun catalogue(): Catalogue = Catalogue(
        offers = Category.entries.mapNotNull { category ->
            val source = sources.of(category) ?: return@mapNotNull null
            if (!sharing.shared(category)) return@mapNotNull null
            val (readiness, needs) = source.readiness()
            Offer(category, readiness, needs, source.abilities())
        },
    )

    override fun received(member: String, body: ByteArray) {}

    override fun close() {}

    private object NotBuilt : DevicePages {
        private fun <T> no(): CompletableFuture<T> = CompletableFuture.failedFuture(ServiceError(ServiceError.Code.FAILED, "Not built yet."))
        override fun catalogue(device: String): Catalogue? = null
        override fun overview(device: String): Overview? = null
        override fun listen(listener: PageListener) = Closeable {}
        override fun watch(device: String, category: Category) = Closeable {}
        override fun ring(device: String) = no<Unit>()
        override fun media(device: String, action: MediaAction) = no<Unit>()
        override fun askPermission(device: String, category: Category) = no<Unit>()
        override fun roots(device: String) = no<List<Root>>()
        override fun list(device: String, path: String, sort: Sort, cursor: String?) = no<Page<FileEntry>>()
        override fun search(device: String, query: String, cursor: String?) = no<Page<FileEntry>>()
        override fun fileThumbnail(device: String, entry: FileEntry, size: Int) = no<ByteArray?>()
        override fun open(device: String, entry: FileEntry) = no<File>()
        override fun albums(device: String) = no<List<Album>>()
        override fun photos(device: String, album: String?, cursor: String?) = no<Page<Photo>>()
        override fun photoThumbnail(device: String, photo: Photo, size: Int) = no<ByteArray?>()
        override fun preview(device: String, photo: Photo, maxSide: Int) = no<ByteArray>()
        override fun contacts(device: String, query: String?, cursor: String?) = no<Page<Contact>>()
        override fun contactPhoto(device: String, contact: Contact, size: Int) = no<ByteArray?>()
        override fun notifications(device: String) = no<List<Note>>()
        override fun appIcon(device: String, app: String) = no<ByteArray?>()
        override fun dismiss(device: String, key: String) = no<Unit>()
        override fun reply(device: String, key: String, action: Int, text: String) = no<Unit>()
        override fun action(device: String, key: String, action: Int) = no<Unit>()
        override fun conversations(device: String, cursor: String?) = no<Page<Conversation>>()
        override fun thread(device: String, conversation: String, before: String?) = no<Page<Message>>()
        override fun send(device: String, conversation: String?, to: List<String>, text: String?, attachments: List<File>) = no<Message>()
        override fun markRead(device: String, conversation: String) = no<Unit>()
        override fun attachmentThumbnail(device: String, attachment: Attachment, size: Int) = no<ByteArray?>()
        override fun rcs(device: String) = no<RcsPairing?>()
        override fun setRcs(device: String, on: Boolean) = no<RcsPairing?>()
        override val transfers: Transfers = object : Transfers {
            override val all: List<Transfer> = emptyList()
            override fun send(device: String, files: List<File>, to: Destination, folder: String?): List<Transfer> = emptyList()
            override fun fetch(device: String, what: Remote, name: String, size: Long, into: File?) = Transfer("", device, false, name, size, state = Transfer.State.FAILED, problem = "Not built yet.")
            override fun copy(from: String, what: Remote, name: String, size: Long, to: String, destination: Destination, folder: String?) =
                Transfer("", to, true, name, size, state = Transfer.State.FAILED, problem = "Not built yet.", from = from)
            override fun pause(id: String) {}
            override fun resume(id: String) {}
            override fun cancel(id: String) {}
            override fun retry(id: String) {}
            override fun clearFinished() {}
        }
    }

    companion object {
        const val CHANNEL = 16
    }
}
