package dev.opengarden.core.pages

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Names for numbers, matched the same way on every device (made-up people and numbers). */
class AddressesTest {
    private val book = Addresses.book(
        listOf(
            Contact("1", "Sam Rivers", phones = listOf(Labeled("07700 900123"))),
            Contact("2", "Ada Stone", phones = listOf(Labeled("(415) 555-0100")), emails = listOf(Labeled("Ada@Example.com"))),
        ),
    )
    private val nameOf = { address: String -> Addresses.key(address)?.let(book::get) }

    private fun chat(title: String, vararg people: Person, group: Boolean = people.size > 1) =
        Conversation(id = "c", title = title, people = people.toList(), group = group, last = 0)

    @Test
    fun aNumberMatchesHoweverItIsWritten() {
        assertEquals(Addresses.key("+44 7700 900123"), Addresses.key("07700 900123"))
        assertEquals(Addresses.key("+1 415-555-0100"), Addresses.key("(415) 555-0100"))
        assertEquals("ada@example.com", Addresses.key(" Ada@Example.com "))
        assertEquals("72975", Addresses.key("72975"))
        assertEquals(null, Addresses.key("  "))
    }

    @Test
    fun aChatTitledByItsNumberIsTitledByTheName() {
        val named = Addresses.named(chat("+447700900123", Person("+447700900123")), nameOf)
        assertEquals("Sam Rivers", named.title)
        assertEquals("Sam Rivers", named.people.single().name)
    }

    @Test
    fun aGroupKeepsItsOwnNameAndItsPeopleGetTheirs() {
        val named = Addresses.named(chat("Climbing", Person("+447700900123"), Person("+14155550100")), nameOf)
        assertEquals("Climbing", named.title)
        assertEquals(listOf("Sam Rivers", "Ada Stone"), named.people.map { it.name })
    }

    @Test
    fun aGroupTitledByNumbersIsTitledByNames() {
        val named = Addresses.named(chat("+447700900123, +15550001111", Person("+447700900123"), Person("+15550001111")), nameOf)
        assertEquals("Sam Rivers, +15550001111", named.title)
    }

    @Test
    fun aChatWithNobodyListedIsNamedOnlyByAnAddress() {
        assertEquals("Ada Stone", Addresses.named(chat("ada@example.com"), nameOf).title)
        val family = chat("Family")
        assertSame(family, Addresses.named(family, nameOf))
    }

    @Test
    fun aNameTheDeviceHadIsKept() {
        val known = chat("Sammy", Person("+447700900123", "Sammy"))
        assertSame(known, Addresses.named(known, nameOf))
        val unknown = chat("+15550001111", Person("+15550001111"))
        assertSame(unknown, Addresses.named(unknown, nameOf))
    }

    @Test
    fun aSenderGetsTheirName() {
        val message = Message(id = "m", conversation = "c", from = Person("+14155550100"), text = "hi", at = 0)
        assertEquals("Ada Stone", Addresses.named(message, nameOf).from?.name)
    }
}
