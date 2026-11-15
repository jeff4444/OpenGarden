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

package dev.opengarden.mac.pages

import dev.opengarden.core.pages.Addresses
import dev.opengarden.core.pages.Contact
import dev.opengarden.core.pages.ContactsSource
import dev.opengarden.core.pages.Labeled
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.thread

/**
 * The Contacts app's people, read only, in the order the person sorts them there. The whole list
 * is read once and kept until Contacts says something changed; pages and searches are cut from it.
 * It also gives the Messages tab its names, so a conversation says "Sam", not a number.
 */
class MacContacts(private val layer: Layer, private val pages: MacPages) : ContactsSource {
    @Volatile private var kept: List<Contact>? = null
    @Volatile private var names: Map<String, String>? = null

    init {
        layer.on("contacts.changed") {
            kept = null
            names = null
        }
        thread(name = "pages-contacts", isDaemon = true) { if (status() == "allowed") watch() }
    }

    @Volatile private var lastStatus: String? = null

    /** What Contacts says; when the layer is too slow to say, what it said last (see MacPhotos.status). */
    private fun status(): String = layer.ask("contacts.status", 10)?.str("status")?.also { lastStatus = it } ?: lastStatus ?: "unknown"

    override fun readiness(): Pair<Readiness, String?> = when (status()) {
        "allowed" -> Readiness.READY to null
        "denied", "restricted" -> Readiness.NEEDS_PERMISSION to pages.words.allowIn("Contacts", "Contacts")
        else -> Readiness.NEEDS_PERMISSION to pages.words.needs("Contacts")
    }

    /** macOS's own question the first time; after a no, Contacts in System Settings. */
    internal fun ask() {
        when (status()) {
            "allowed" -> pages.changes.catalogueChanged()
            "unasked" -> {
                layer.ask("contacts.ask", 600)
                if (status() == "allowed") watch()
                pages.changes.catalogueChanged()
            }
            else -> {
                pages.openSettings("Privacy_Contacts")
                pages.watchUntilReady(this)
            }
        }
    }

    override fun list(query: String?, cursor: String?, limit: Int): Page<Contact> {
        val wanted = query?.trim().orEmpty()
        val all = everyone().let { people -> if (wanted.isEmpty()) people else people.filter { matches(it, wanted) } }
        val from = cursor?.toIntOrNull()?.coerceIn(0, all.size) ?: 0
        val take = limit.coerceIn(1, 500)
        return Page(all.subList(from, minOf(all.size, from + take)), (from + take).takeIf { it < all.size }?.toString(), all.size)
    }

    override fun photo(id: String, size: Int): ByteArray? {
        val answer = layer.ask("contacts.photo", 15) {
            put("item", id)
            put("size", size)
        } ?: throw failed(pages.words.noNative(), ServiceError.Code.BUSY)
        return when (answer.error) {
            null -> answer.bytes("data")
            "denied" -> throw failed(readiness().second ?: pages.words.needs("Contacts"), ServiceError.Code.NEEDS_PERMISSION)
            "missing" -> throw failed(pages.words.gone("contact"), ServiceError.Code.NOT_FOUND)
            else -> null
        }
    }

    /** The name Contacts has for a phone number or an address; null if none, or if Contacts may not be read. */
    fun nameFor(address: String): String? {
        var index = names
        // Without leave to read Contacts there are no names; it is looked at again a minute later.
        if (index == null || (index.isEmpty() && System.currentTimeMillis() - namesAt > 60_000)) {
            val status = status()
            val people = if (status == "allowed") runCatching { everyone() }.getOrNull() else null
            index = people?.let(::index) ?: emptyMap()
            names = index
            namesAt = System.currentTimeMillis()
            pages.note(
                if (people == null) "names for Messages: none (Contacts $status)"
                else "names for Messages: ${people.size} people, ${people.count { it.phones.isNotEmpty() }} with a number, ${index.size} numbers and addresses",
            )
        }
        return index[key(address) ?: return null]
    }

    @Volatile private var namesAt = 0L

    /**
     * Of [addresses] Contacts has no name for, how many would match a number there on fewer
     * digits (the last seven). For pages.log: a count, when names are missing.
     */
    internal fun nearMisses(addresses: List<String>): Int {
        val index = names ?: return 0
        val short = index.keys.filter { '@' !in it && it.length >= 7 }.map { it.takeLast(7) }.toHashSet()
        return addresses.count { address -> key(address)?.takeIf { '@' !in it && it.length >= 7 }?.takeLast(7) in short }
    }

    private fun everyone(): List<Contact> = kept ?: load().also { kept = it }

    private fun load(): List<Contact> {
        val answer = layer.ask("contacts.all", 60) ?: throw failed(pages.words.noNative(), ServiceError.Code.BUSY)
        when (answer.error) {
            null -> watch()
            "denied" -> throw failed(readiness().second ?: pages.words.needs("Contacts"), ServiceError.Code.NEEDS_PERMISSION)
            else -> throw failed(pages.words.wrong())
        }
        return answer.list("people").mapNotNull { (it as? JsonObject)?.let(::contact) }
    }

    @Volatile private var watching = false

    /** Hears Contacts change, once it may be read (it may have been allowed in System Settings since). */
    private fun watch() {
        if (!watching) watching = layer.ask("contacts.watch")?.bool("watching") == true
    }

    companion object {
        internal fun contact(found: JsonObject): Contact? {
            val phones = found.list("phones").mapNotNull { labeled(it as? JsonObject) }
            val emails = found.list("emails").mapNotNull { labeled(it as? JsonObject) }
            val name = found.str("name").orEmpty().ifBlank { found.str("organization").orEmpty() }.ifBlank {
                emails.firstOrNull()?.value ?: phones.firstOrNull()?.value ?: "No name"
            }
            return Contact(id = found.str("id") ?: return null, name = name.trim(), phones = phones, emails = emails, photo = found.bool("photo") == true)
        }

        private fun labeled(found: JsonObject?): Labeled? {
            val value = found?.str("value")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return Labeled(value, found.str("label"))
        }

        internal fun matches(contact: Contact, query: String): Boolean {
            if (contact.name.contains(query, ignoreCase = true)) return true
            if (contact.emails.any { it.value.contains(query, ignoreCase = true) }) return true
            // A whole number is matched by its last nine digits, so a country code or a leading 0 doesn't matter.
            val digits = query.filter(Char::isDigit).let { if (it.length > 9) it.takeLast(9) else it }
            return digits.length >= 3 && contact.phones.any { it.value.filter(Char::isDigit).contains(digits) }
        }

        /** How an address is matched across Contacts and Messages: the garden's rule ([Addresses.key]). */
        internal fun key(address: String): String? = Addresses.key(address)

        internal fun index(people: List<Contact>): Map<String, String> = Addresses.book(people)
    }
}
