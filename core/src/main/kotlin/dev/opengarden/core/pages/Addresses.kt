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

/**
 * Who a phone number or an email address is, across the garden: the same rule on every device, so
 * a Mac's iMessage chat with "+44 7700 900123" finds the name a phone keeps for "07700 900123".
 */
object Addresses {
    /**
     * How an address is matched: an email in lower case; a number by its last nine digits, so a
     * country code, a leading 0, spaces and dashes don't matter. A short number (a business's
     * five-digit code) by all its digits. Null for something blank.
     */
    fun key(address: String): String? {
        val trimmed = address.trim()
        if (trimmed.isEmpty()) return null
        if ('@' in trimmed) return trimmed.lowercase()
        val digits = trimmed.filter { it in '0'..'9' }
        return if (digits.length >= 5) digits.takeLast(9) else trimmed.lowercase()
    }

    /** Names by [key], from [people]: the first name found for a key is kept. */
    fun book(people: Iterable<Contact>): Map<String, String> = buildMap {
        for (person in people) {
            if (person.name.isBlank()) continue
            for (phone in person.phones) key(phone.value)?.let { putIfAbsent(it, person.name) }
            for (email in person.emails) key(email.value)?.let { putIfAbsent(it, person.name) }
        }
    }

    /**
     * [conversation] with a name for each person its own device had none for, from [nameOf]. Its
     * title follows, unless it has one of its own (a group's name): a conversation titled only by
     * its people's numbers is titled by their names.
     */
    fun named(conversation: Conversation, nameOf: (String) -> String?): Conversation {
        val people = conversation.people
        if (people.isEmpty()) {
            // A Mac's chat with nobody listed is titled by the address it is with (and a name is never an address).
            if (!looksLikeAddress(conversation.title)) return conversation
            return nameOf(conversation.title)?.let { conversation.copy(title = it) } ?: conversation
        }
        if (people.all { it.name != null }) return conversation
        val byNumbers = conversation.title == people.joinToString(", ") { it.name ?: it.address }
        val named = people.map { if (it.name == null) it.copy(name = nameOf(it.address)) else it }
        if (named == people) return conversation
        return conversation.copy(
            people = named,
            title = if (byNumbers) named.joinToString(", ") { it.name ?: it.address } else conversation.title,
        )
    }

    /** Whether [text] is a number or an email address rather than a name. */
    fun looksLikeAddress(text: String): Boolean {
        val trimmed = text.trim()
        if ('@' in trimmed && ' ' !in trimmed) return true
        return trimmed.count { it in '0'..'9' } >= 3 && trimmed.all { it in '0'..'9' || it in "+-(). " }
    }

    /** [message] with a name for its sender if its device had none. */
    fun named(message: Message, nameOf: (String) -> String?): Message {
        val from = message.from ?: return message
        if (from.name != null) return message
        val name = nameOf(from.address) ?: return message
        return message.copy(from = from.copy(name = name))
    }
}
