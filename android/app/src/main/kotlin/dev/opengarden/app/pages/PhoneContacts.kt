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

import android.Manifest
import android.content.ContentUris
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.LruCache
import dev.opengarden.core.pages.Addresses
import dev.opengarden.core.pages.Contact
import dev.opengarden.core.pages.ContactsSource
import dev.opengarden.core.pages.Labeled
import dev.opengarden.core.pages.Page
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError

/**
 * The phone's contacts, from ContactsContract: A to Z as the phone sorts them, with their numbers
 * and addresses, and their pictures asked for one at a time as they scroll in. Read only.
 *
 * Also the names behind numbers, for the Messages tab of the same phone.
 */
class PhoneContacts(private val phone: PhoneSources) : ContactsSource {

    private val resolver = phone.context.contentResolver

    fun allowed() = phone.granted(Manifest.permission.READ_CONTACTS)

    override fun readiness(): Pair<Readiness, String?> =
        if (allowed()) Readiness.READY to null
        else Readiness.NEEDS_PERMISSION to "Contacts need a permission on ${phone.name()}"

    private class Listing(val at: Long, val ids: List<Long>, val names: Map<Long, Pair<String, Boolean>>)

    /** The last listing, so its pages don't each read every contact again. */
    @Volatile private var kept: Pair<String, Listing>? = null

    override fun list(query: String?, cursor: String?, limit: Int): Page<Contact> {
        phone.need(this)
        val words = query?.trim().orEmpty()
        val listing = listing(words)
        val from = (cursor?.toIntOrNull() ?: 0).coerceIn(0, listing.ids.size)
        val to = minOf(listing.ids.size, from + limit.coerceAtLeast(1))
        val ids = listing.ids.subList(from, to)
        val (phones, emails) = details(ids)
        val contacts = ids.map { id ->
            val (name, photo) = listing.names.getValue(id)
            Contact(id.toString(), name, phones[id].orEmpty(), emails[id].orEmpty(), photo)
        }
        return Page(contacts, next = if (to < listing.ids.size) to.toString() else null, total = listing.ids.size)
    }

    /** Every contact's id, name and whether it has a picture, A to Z; [words] narrow it. */
    private fun listing(words: String): Listing {
        val now = SystemClock.elapsedRealtime()
        kept?.let { (was, listing) -> if (was == words && now - listing.at < KEPT_MS) return listing }
        val only: Set<Long>? = if (words.isEmpty()) null else matching(words)
        val ids = mutableListOf<Long>()
        val names = HashMap<Long, Pair<String, Boolean>>()
        val projection = arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY, ContactsContract.Contacts.PHOTO_THUMBNAIL_URI)
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            projection,
            "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} IS NOT NULL",
            null,
            "${ContactsContract.Contacts.SORT_KEY_PRIMARY} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (only != null && id !in only) continue
                val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                ids += id
                names[id] = name to (c.getString(2) != null)
            }
        }
        return Listing(now, ids, names).also { kept = words to it }
    }

    /**
     * The contacts whose name matches as the phone's own search finds them (by the start of any
     * word), or whose number or address holds what was typed anywhere in it.
     */
    private fun matching(words: String): Set<Long> {
        val found = HashSet<Long>()
        fun take(c: android.database.Cursor?) = c?.use { while (it.moveToNext()) found += it.getLong(0) }
        take(resolver.query(Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(words)), arrayOf(ContactsContract.Contacts._ID), null, null, null))
        val digits = words.filter { it.isDigit() }
        val like = "%" + words.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val (selection, args) = if (digits.length >= 3 && digits.length >= words.count { !it.isWhitespace() } - 2) {
            // A number, however it is written: "555 123", "+1555123".
            "${ContactsContract.Data.MIMETYPE} = ? AND (${Phone.NORMALIZED_NUMBER} LIKE ? OR replace(replace(replace(${Phone.NUMBER}, ' ', ''), '-', ''), '(', '') LIKE ?)" to
                arrayOf(Phone.CONTENT_ITEM_TYPE, "%$digits%", "%$digits%")
        } else {
            "${ContactsContract.Data.MIMETYPE} = ? AND ${Email.ADDRESS} LIKE ? ESCAPE '\\'" to arrayOf(Email.CONTENT_ITEM_TYPE, like)
        }
        take(resolver.query(ContactsContract.Data.CONTENT_URI, arrayOf(ContactsContract.Data.CONTACT_ID), selection, args, null))
        return found
    }

    /** The numbers and addresses of [ids], with their labels ("Mobile", "Work"), each once. */
    private fun details(ids: List<Long>): Pair<Map<Long, List<Labeled>>, Map<Long, List<Labeled>>> {
        if (ids.isEmpty()) return emptyMap<Long, List<Labeled>>() to emptyMap()
        val phones = HashMap<Long, MutableList<Labeled>>()
        val emails = HashMap<Long, MutableList<Labeled>>()
        val seen = HashSet<String>()
        val res = phone.context.resources
        val projection = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.Data.MIMETYPE,
            ContactsContract.Data.DATA1,
            ContactsContract.Data.DATA2,
            ContactsContract.Data.DATA3,
            Phone.NORMALIZED_NUMBER,
        )
        val selection = "${ContactsContract.Data.CONTACT_ID} IN (${ids.joinToString(",")}) AND ${ContactsContract.Data.MIMETYPE} IN (?, ?)"
        resolver.query(ContactsContract.Data.CONTENT_URI, projection, selection, arrayOf(Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE), "${ContactsContract.Data.IS_SUPER_PRIMARY} DESC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val value = c.getString(2)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val type = c.getInt(3)
                val custom = c.getString(4)
                if (c.getString(1) == Phone.CONTENT_ITEM_TYPE) {
                    // The same number from two accounts is one number.
                    if (!seen.add("$id p ${c.getString(5) ?: value.filter { it.isDigit() || it == '+' }}")) continue
                    phones.getOrPut(id, ::mutableListOf) += Labeled(value, Phone.getTypeLabel(res, type, custom).toString())
                } else {
                    if (!seen.add("$id e ${value.lowercase()}")) continue
                    emails.getOrPut(id, ::mutableListOf) += Labeled(value, Email.getTypeLabel(res, type, custom).toString())
                }
            }
        }
        return phones to emails
    }

    override fun photo(id: String, size: Int): ByteArray? {
        phone.need(this)
        val number = id.toLongOrNull() ?: throw ServiceError(ServiceError.Code.NOT_FOUND, "That contact isn’t on ${phone.name()} any more.")
        val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, number)
        return phone.thumbnail {
            ContactsContract.Contacts.openContactPhotoInputStream(resolver, uri, size > SMALL_PHOTO)?.use { stream ->
                BitmapFactory.decodeStream(stream)?.fit(size)?.jpeg()
            }
        }
    }

    // ---- Names for Messages ----

    private val names = LruCache<String, Pair<Long, String?>>(500)

    /**
     * The contact's name for [address] (a number or an email), if the phone knows it and may say.
     * Android's own lookup first; when it misses, the garden's rule ([Addresses.key]): Android
     * doesn't always match a number written one way in the texts and another in Contacts
     * ("+44 7700 900123" and "07700 900123"), so a saved number would show as a number.
     */
    fun nameOf(address: String): String? {
        if (address.isBlank() || !allowed()) return null
        val now = SystemClock.elapsedRealtime()
        names[address]?.let { (at, name) -> if (now - at < NAMES_KEPT_MS) return name }
        val name = runCatching {
            val uri = if ('@' in address) Uri.withAppendedPath(Email.CONTENT_LOOKUP_URI, Uri.encode(address))
            else Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
            val column = if ('@' in address) Email.DISPLAY_NAME_PRIMARY else ContactsContract.PhoneLookup.DISPLAY_NAME
            resolver.query(uri, arrayOf(column), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: Addresses.key(address)?.let { book()[it] }
        names.put(address, now to name)
        return name
    }

    @Volatile private var keptBook: Pair<Long, Map<String, String>>? = null

    /** Every saved number and address by [Addresses.key], with its contact's name: read again every few minutes. */
    private fun book(): Map<String, String> {
        val now = SystemClock.elapsedRealtime()
        keptBook?.let { (at, book) -> if (now - at < NAMES_KEPT_MS) return book }
        val book = HashMap<String, String>()
        fun read(uri: Uri, value: String, name: String) = runCatching {
            resolver.query(uri, arrayOf(value, name), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0)?.let(Addresses::key) ?: continue
                    val who = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    book.putIfAbsent(key, who)
                }
            }
        }
        read(Phone.CONTENT_URI, Phone.NUMBER, Phone.DISPLAY_NAME_PRIMARY)
        read(Email.CONTENT_URI, Email.ADDRESS, Email.DISPLAY_NAME_PRIMARY)
        keptBook = now to book
        return book
    }

    private companion object {
        const val KEPT_MS = 30_000L
        const val NAMES_KEPT_MS = 5 * 60_000L
        /** Contacts' small pictures are 96 pixels; bigger asks for the full one. */
        const val SMALL_PHOTO = 96
    }
}
