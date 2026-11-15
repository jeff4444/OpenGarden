package dev.opengarden.core.pages

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The shapes every platform answers in, as they travel: these are what the apps must agree on. */
class ContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun shapesTravelAndIgnoreWhatTheyDontKnow() {
        val catalogue = Catalogue(offers = listOf(Offer(Category.MESSAGES, abilities = setOf(Abilities.SMS, Abilities.RCS_AVAILABLE)), Offer(Category.CONTACTS, Readiness.NEEDS_PERMISSION, "Contacts need a permission on Pixel 10 Pro")))
        val text = json.encodeToString(catalogue)
        assertEquals(catalogue, json.decodeFromString<Catalogue>(text))
        // A newer device's field is ignored by an older one.
        val newer = text.replaceFirst("{", "{\"later\":1,")
        assertEquals(catalogue, json.decodeFromString<Catalogue>(newer))
        val page = Page(listOf(FileEntry("/Download/a.pdf", "a.pdf", size = 3)), next = "c2")
        assertEquals(page, json.decodeFromString<Page<FileEntry>>(json.encodeToString(page)))
        assertEquals("\"needs-permission\"", json.encodeToString(Readiness.NEEDS_PERMISSION))
    }

    @Test
    fun catalogueHasOnlyWhatIsHeldAndShared() {
        val contacts = object : ContactsSource {
            override fun readiness() = Readiness.NEEDS_PERMISSION to "Contacts need a permission"
            override fun list(query: String?, cursor: String?, limit: Int) = Page<Contact>(emptyList())
            override fun photo(id: String, size: Int): ByteArray? = null
        }
        val overview = object : OverviewSource {
            override fun abilities() = setOf(Abilities.RING)
            override fun overview() = Overview(battery = 78)
        }
        val services = DeviceServices(dev.opengarden.core.Member(Fake), Sources(overview = overview, contacts = contacts), kotlin.io.path.createTempDirectory().toFile())
        val offers = services.catalogue().offers
        assertEquals(listOf(Category.OVERVIEW, Category.CONTACTS), offers.map { it.category })
        assertEquals(Readiness.NEEDS_PERMISSION, offers[1].readiness)
        services.sharing.setShared(Category.CONTACTS, false)
        assertNull(services.catalogue().offer(Category.CONTACTS))
        assertEquals(setOf(Category.OVERVIEW, Category.CONTACTS), services.sharing.offerable)
    }

    private object Fake : dev.opengarden.core.Member.Platform {
        override val folder = kotlin.io.path.createTempDirectory().toFile()
        override fun describe(id: String, joined: Long) = dev.opengarden.core.DeviceRecord(id, dev.opengarden.core.DeviceKind.PHONE, "Test")
        override fun mayUseNetwork() = false
        override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): dev.opengarden.core.Member.Discovery? = null
    }
}
