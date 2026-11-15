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

import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.Remote
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Transfer
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Looks at another device's pages the way a page would, once each: its overview, files, photos,
 * contacts, notifications and texts, and fetches its smallest file. It prints only counts, sizes
 * and how long each took, never what anything says, so it can be pointed at a real phone.
 */
fun look(pages: DevicePages, device: String, name: String, into: File) {
    val catalogue = pages.catalogue(device) ?: run {
        println("LOOK $name: no catalogue heard yet.")
        return
    }
    println("LOOK $name offers ${catalogue.offers.size}: ${catalogue.offers.joinToString { "${it.category.name.lowercase()} ${it.readiness.name.lowercase()}" }}")
    fun <T> timed(what: String, future: () -> CompletableFuture<T>, say: (T) -> String): T? {
        val started = System.nanoTime()
        return try {
            val value = future().get(60, TimeUnit.SECONDS)
            println("LOOK $what: ${say(value)} (${(System.nanoTime() - started) / 1_000_000} ms)")
            value
        } catch (e: ExecutionException) {
            val error = e.cause as? ServiceError
            println("LOOK $what: ${error?.code ?: e.cause?.javaClass?.simpleName} (${(System.nanoTime() - started) / 1_000_000} ms)")
            null
        }
    }
    fun ready(category: Category) = catalogue.offer(category)?.readiness?.name == "READY"

    if (catalogue.offer(Category.OVERVIEW) != null) {
        val overview = pages.overview(device)
        println("LOOK overview has: ${listOfNotNull(overview?.battery?.let { "battery" }, overview?.charging?.let { "charging" }, overview?.storageTotal?.let { "storage" }, overview?.system?.let { "system" }, overview?.network?.let { "network" }, overview?.ringer?.let { "ringer" }, overview?.playing?.let { "playing" }).joinToString()}")
    }
    if (ready(Category.FILES)) {
        val roots = timed("files.roots", { pages.roots(device) }) { "${it.size} roots" }.orEmpty()
        var smallest: dev.opengarden.core.pages.FileEntry? = null
        for (root in roots.take(3)) {
            val page = timed("files.list (a root)", { pages.list(device, root.path) }) { "${it.items.size} items of ${it.total ?: "?"}, ${it.items.count { e -> e.folder }} folders, ${it.items.count { e -> e.thumbnail }} with thumbnails" } ?: continue
            page.items.firstOrNull { it.thumbnail }?.let { entry -> timed("files.thumb", { pages.fileThumbnail(device, entry, 256) }) { "${it?.size ?: 0} bytes" } }
            page.items.filter { !it.folder && it.size > 0 }.minByOrNull { it.size }?.let { if (smallest == null || it.size < smallest!!.size) smallest = it }
        }
        smallest?.let { entry ->
            val started = System.nanoTime()
            val transfer = pages.transfers.fetch(device, Remote.FileAt(entry.path), "looked-at", entry.size, into.apply { mkdirs() })
            val until = System.currentTimeMillis() + 60_000
            var now: Transfer? = transfer
            while (System.currentTimeMillis() < until) {
                now = pages.transfers.all.firstOrNull { it.id == transfer.id }
                if (now == null || now.state == Transfer.State.DONE || now.state == Transfer.State.FAILED) break
                Thread.sleep(50)
            }
            println("LOOK fetch the smallest file: ${now?.state?.name?.lowercase()}, ${now?.local?.length() ?: 0} of ${entry.size} bytes (${(System.nanoTime() - started) / 1_000_000} ms)")
            now?.local?.delete()
        }
    }
    if (ready(Category.PHOTOS)) {
        timed("photos.albums", { pages.albums(device) }) { "${it.size} albums" }
        val page = timed("photos.list", { pages.photos(device) }) { "${it.items.size} of ${it.total ?: "?"}, ${it.items.count { p -> p.video }} videos, next page ${if (it.next != null) "yes" else "no"}" }
        page?.items?.firstOrNull()?.let { photo ->
            timed("photos.thumb", { pages.photoThumbnail(device, photo, 256) }) { "${it?.size ?: 0} bytes" }
            timed("photos.thumb again (kept)", { pages.photoThumbnail(device, photo, 256) }) { "${it?.size ?: 0} bytes" }
            timed("photos.preview", { pages.preview(device, photo, 2048) }) { "${it.size} bytes" }
        }
    }
    if (ready(Category.CONTACTS)) {
        timed("contacts.list", { pages.contacts(device) }) { "${it.items.size} of ${it.total ?: "?"}, ${it.items.count { c -> c.photo }} with photos" }
    }
    if (ready(Category.NOTIFICATIONS)) {
        timed("notifications.list", { pages.notifications(device) }) { "${it.size} showing, ${it.count { n -> n.actions.any { a -> a.reply } }} with reply" }
    }
    if (ready(Category.MESSAGES)) {
        val page = timed("messages.conversations", { pages.conversations(device) }) { "${it.items.size}, ${it.items.count { c -> c.group }} groups, ${it.items.sumOf { c -> c.unread }} unread" }
        page?.items?.firstOrNull()?.let { conversation ->
            timed("messages.thread", { pages.thread(device, conversation.id) }) { "${it.items.size} messages" }
        }
    }
}
