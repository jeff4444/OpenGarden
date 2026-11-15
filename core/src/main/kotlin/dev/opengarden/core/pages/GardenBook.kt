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

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Names for numbers from all the garden's Contacts: this device's own, and each linked device that
 * shares its Contacts. A device's Messages names whoever its own Contacts know; a page showing
 * them names the rest from here, so a Mac's iMessage chat with "+44 7700 900123" shows the name
 * the phone keeps. Lives in memory only, and is read again every few minutes while pages ask.
 */
internal class GardenBook(
    /** This device's own Contacts, if it has any. */
    private val own: () -> ContactsSource?,
    /** The linked devices that share their Contacts now. */
    private val sharing: () -> List<String>,
    /** A page of a device's Contacts. */
    private val contactsOf: (device: String, cursor: String?) -> CompletableFuture<Page<Contact>>,
    private val timer: ScheduledExecutorService,
) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "pages-names").apply { isDaemon = true } }

    @Volatile private var book: Map<String, String> = emptyMap()
    @Volatile private var madeAt = 0L
    /** Whose Contacts the book was made from ("" for this device's own). */
    @Volatile private var from: Set<String> = emptySet()
    private var making: CompletableFuture<Unit>? = null

    /** The name the garden has for [address], if any; never waits. */
    fun nameFor(address: String): String? = Addresses.key(address)?.let(book::get)

    /**
     * Completes once the book is up to date (made again if it is a few minutes old, or the devices
     * sharing Contacts changed), or after [waitMs] with what there is: a list is never held up
     * long for names.
     */
    fun fresh(waitMs: Long): CompletableFuture<Unit> {
        val wanted = whose()
        if (wanted == from && System.currentTimeMillis() - madeAt < KEEP_MS) return CompletableFuture.completedFuture(Unit)
        val job = synchronized(this) {
            making ?: CompletableFuture.supplyAsync({ make(wanted) }, worker).also { making = it }
        }
        val out = CompletableFuture<Unit>()
        job.whenComplete { _, _ -> out.complete(Unit) }
        timer.schedule({ out.complete(Unit) }, waitMs, TimeUnit.MILLISECONDS)
        return out
    }

    private fun whose(): Set<String> = buildSet {
        if (runCatching { own()?.readiness()?.first }.getOrNull() == Readiness.READY) add("")
        addAll(sharing())
    }

    private fun make(wanted: Set<String>) {
        try {
            val people = ArrayList<Contact>()
            // This device's own first: its names win over another's for the same number.
            if ("" in wanted) runCatching {
                val source = own() ?: return@runCatching
                var cursor: String? = null
                do {
                    val page = source.list(null, cursor, 500)
                    people += page.items
                    cursor = page.next
                } while (cursor != null && people.size < MOST)
            }
            for (device in wanted - "") runCatching {
                val start = people.size
                var cursor: String? = null
                do {
                    val page = contactsOf(device, cursor).get(PAGE_WAIT_S, TimeUnit.SECONDS)
                    people += page.items
                    cursor = page.next
                } while (cursor != null && people.size - start < MOST)
            }
            book = Addresses.book(people)
            from = wanted
            madeAt = System.currentTimeMillis()
        } finally {
            synchronized(this) { making = null }
        }
    }

    private companion object {
        const val KEEP_MS = 10 * 60_000L
        /** Contacts read from one device at most. */
        const val MOST = 5_000
        const val PAGE_WAIT_S = 20L
    }
}
