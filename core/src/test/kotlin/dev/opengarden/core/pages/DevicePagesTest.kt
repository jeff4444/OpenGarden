package dev.opengarden.core.pages

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Invite
import dev.opengarden.core.Member
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Device pages between real members on this machine's loopback: a Mac looking at a phone, a PC
 * as the third device. The sources are made up (Fakes.kt); everything between them is the real
 * thing, links and encryption included.
 */
class DevicePagesTest {
    private val devices = ArrayList<TestDevice>()
    private val proxies = ArrayList<Proxy>()
    private val asked = CopyOnWriteArrayList<Category>()
    /** Each ask with who pressed it, and whether the category was still waiting. */
    private val askedBy = CopyOnWriteArrayList<Triple<Category, String, Boolean>>()

    @AfterTest
    fun stop() {
        proxies.forEach { it.close() }
        devices.forEach { it.close() }
        devices.forEach { it.home.deleteRecursively() }
    }

    private fun phoneSources(home: File) = Sources(
        overview = FakeOverview(),
        files = FakeFiles(File(home, "storage")),
        photos = FakePhotos(),
        contacts = FakeContacts(450),
        notifications = FakeNotifications(),
        messages = FakeMessages(),
        asker = object : PermissionAsker {
            override fun ask(category: Category) { asked += category }
            override fun ask(category: Category, name: String, waiting: Boolean) {
                askedBy += Triple(category, name, waiting)
                ask(category)
            }
        },
    )

    /** The private categories a new phone keeps waiting until the person chooses. */
    private val personal = setOf(Category.FILES, Category.PHOTOS, Category.CONTACTS, Category.NOTIFICATIONS, Category.MESSAGES)

    /** A phone installed afresh: its private categories wait. */
    private fun newPhone(): TestDevice {
        val phone = TestDevice("Pixel 10 Pro", DeviceKind.PHONE, makeSources = ::phoneSources).also { devices += it }
        DeviceServices.startOff(File(phone.home, "pages"), personal)
        return phone.open()
    }

    private fun computerSources(home: File) = Sources(overview = FakeOverview(Overview(system = "macOS 27")), files = FakeFiles(File(home, "home")))

    private fun device(name: String, kind: DeviceKind, sources: (File) -> Sources = { Sources.NONE }) =
        TestDevice(name, kind, makeSources = sources).also { devices += it }.open()

    private fun mac(sources: (File) -> Sources = { Sources.NONE }) = device("Jeff's MacBook Pro", DeviceKind.MAC, sources).also { it.member.start() }
    private fun phone() = device("Pixel 10 Pro", DeviceKind.PHONE, ::phoneSources)

    /** [joiner] joins [first]'s garden and links to it, through a proxy that can cut the link if asked. */
    private fun join(joiner: TestDevice, first: TestDevice, proxied: Boolean = false, bytesPerSecond: Long = 0): Proxy? {
        joiner.member.join(Invite.decode(first.member.invite()!!)!!)
        eventually("${joiner.name} is linked to ${first.name}") { first.id in joiner.member.state.linked && joiner.id in first.member.state.linked }
        // From here on the joiner reaches the first only through a proxy in front of its node.
        val proxy = if (proxied) Proxy(first.port, bytesPerSecond).also { proxies += it } else null
        if (proxy != null) {
            joiner.close()
            eventually("${first.name} sees ${joiner.name} go") { joiner.id !in first.member.state.linked }
            joiner.open()
            joiner.reach(first, proxy.port)
            eventually("${joiner.name} is linked to ${first.name} through the proxy") { first.id in joiner.member.state.linked && joiner.id in first.member.state.linked }
        }
        eventually("${first.name} hears what ${joiner.name} offers") { first.pages.catalogue(joiner.id) != null && joiner.pages.catalogue(first.id) != null }
        return proxy
    }

    private fun link(a: TestDevice, b: TestDevice) {
        a.reach(b)
        eventually("${a.name} and ${b.name} are linked") { b.id in a.member.state.linked && a.id in b.member.state.linked }
        eventually("they hear each other's catalogue") { a.pages.catalogue(b.id) != null && b.pages.catalogue(a.id) != null }
    }

    private fun files(device: TestDevice) = device.sources.files as FakeFiles
    private fun transfer(device: TestDevice, id: String) = device.pages.transfers.all.single { it.id == id }

    // ---- The catalogue --------------------------------------------------------------------------

    @Test
    fun `a device hears what another offers as they link, and its overview`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val catalogue = mac.pages.catalogue(phone.id)!!
        assertEquals(Category.entries.toList(), catalogue.offers.map { it.category })
        assertEquals(setOf(Abilities.RING), catalogue.offer(Category.OVERVIEW)!!.abilities)
        assertEquals(Catalogue.VERSION, catalogue.version)
        eventually("the Mac has the phone's overview") { mac.pages.overview(phone.id)?.battery == 78 }
        assertTrue(mac.pages.overview(phone.id)!!.at > 0)
        // A Mac with no sources offers nothing, and the phone hears so.
        assertEquals(emptyList(), phone.pages.catalogue(mac.id)!!.offers)
        mac.pages.ring(phone.id).await()
        assertEquals(1, (phone.sources.overview as FakeOverview).rings.get())
    }

    @Test
    fun `switching a category off hides it from the others, and stays off`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val heard = CopyOnWriteArrayList<Catalogue?>()
        mac.pages.listen(object : PageListener {
            override fun catalogueChanged(device: String, catalogue: Catalogue?) { heard += catalogue }
        })
        phone.services.sharing.setShared(Category.PHOTOS, false)
        eventually("the Mac no longer sees Photos") { mac.pages.catalogue(phone.id)!!.offer(Category.PHOTOS) == null }
        eventually("and its page heard so") { heard.any { it?.offer(Category.PHOTOS) == null } }
        val error = mac.pages.photos(phone.id).failure()
        assertEquals(ServiceError.Code.SWITCHED_OFF, error.code)
        assertEquals("Photos are switched off on Pixel 10 Pro.", error.words)
        // Sending a photo to its gallery is switched off with it; Files still takes files.
        assertEquals(setOf(Category.OVERVIEW, Category.FILES, Category.CONTACTS, Category.NOTIFICATIONS, Category.MESSAGES), mac.pages.catalogue(phone.id)!!.offers.map { it.category }.toSet())

        phone.close()
        phone.open()
        assertFalse(phone.services.sharing.shared(Category.PHOTOS))
        assertTrue(phone.services.sharing.shared(Category.FILES))
        assertEquals(Category.entries.toSet(), phone.services.sharing.offerable)
    }

    @Test
    fun `a new phone's private categories wait to be asked for, and still take what is sent`() {
        val mac = mac()
        val phone = newPhone()
        join(phone, mac)
        val sharing = phone.services.sharing
        for (category in personal) {
            assertTrue(sharing.waiting(category), "$category waits")
            assertFalse(sharing.shared(category), "$category isn't shared")
        }
        assertTrue(sharing.shared(Category.OVERVIEW))
        val catalogue = mac.pages.catalogue(phone.id)!!
        assertEquals(Category.entries.toSet(), catalogue.offers.map { it.category }.toSet())
        assertEquals(Readiness.READY, catalogue.offer(Category.OVERVIEW)!!.readiness)
        val photos = catalogue.offer(Category.PHOTOS)!!
        assertEquals(Readiness.NEEDS_PERMISSION, photos.readiness)
        assertEquals("Photos aren't shared from Pixel 10 Pro yet", photos.needs)
        // Said as not shared yet, not as a permission the phone lacks.
        assertTrue(photos.waiting)
        assertFalse(catalogue.offer(Category.OVERVIEW)!!.waiting)
        // What it takes from the others it says it takes; what it shows waits.
        assertEquals(setOf(Abilities.WRITE), photos.abilities)
        assertEquals(setOf(Abilities.WRITE), catalogue.offer(Category.FILES)!!.abilities)
        assertEquals(emptySet(), catalogue.offer(Category.CONTACTS)!!.abilities)
        val error = mac.pages.photos(phone.id).failure()
        assertEquals(ServiceError.Code.NEEDS_PERMISSION, error.code)
        assertEquals("Photos aren't shared from Pixel 10 Pro yet", error.words)

        // Asked for from the Mac: the phone hears who asked, and that it waits.
        mac.pages.askPermission(phone.id, Category.PHOTOS).await()
        assertEquals(listOf(Triple(Category.PHOTOS, "Jeff's MacBook Pro", true)), askedBy.toList())

        // A file sent to it still arrives, in Download.
        val file = File(mac.home, "notes.txt").apply { writeText("for the phone") }
        mac.pages.transfers.send(phone.id, listOf(file))
        eventually("it arrives", seconds = 20) { mac.pages.transfers.all.all { it.state == Transfer.State.DONE } }
        assertEquals("for the phone", File(files(phone).download, "notes.txt").readText())

        // The person shares Photos and switches Contacts off: each is a choice, and no longer waits.
        sharing.setShared(Category.PHOTOS, true)
        sharing.setShared(Category.CONTACTS, false)
        eventually("the Mac sees Photos ready") { mac.pages.catalogue(phone.id)!!.offer(Category.PHOTOS)?.readiness == Readiness.READY }
        eventually("and Contacts gone") { mac.pages.catalogue(phone.id)!!.offer(Category.CONTACTS) == null }
        assertFalse(sharing.waiting(Category.PHOTOS))
        assertFalse(sharing.waiting(Category.CONTACTS))
        assertEquals(ServiceError.Code.SWITCHED_OFF, mac.pages.askPermission(phone.id, Category.CONTACTS).failure().code)
        assertEquals(1, askedBy.size)

        // Kept between runs, and a startOff on an install that has switches changes nothing.
        phone.close()
        DeviceServices.startOff(File(phone.home, "pages"), personal)
        phone.open()
        assertTrue(phone.services.sharing.shared(Category.PHOTOS))
        assertFalse(phone.services.sharing.shared(Category.CONTACTS))
        assertFalse(phone.services.sharing.waiting(Category.CONTACTS))
        assertTrue(phone.services.sharing.waiting(Category.MESSAGES))
    }

    @Test
    fun `an install from before keeps what it shares, and switches written by it still read`() {
        // Its switches as an older version wrote them: Photos switched off, the rest shared.
        val phone = TestDevice("Pixel 10 Pro", DeviceKind.PHONE, makeSources = ::phoneSources).also { devices += it }
        File(phone.home, "pages").mkdirs()
        File(phone.home, "pages/sharing.json").writeText("""{"off":["photos"]}""")
        DeviceServices.startOff(File(phone.home, "pages"), personal)
        phone.open()
        val sharing = phone.services.sharing
        assertFalse(sharing.shared(Category.PHOTOS))
        assertFalse(sharing.waiting(Category.PHOTOS))
        for (category in personal - Category.PHOTOS) assertTrue(sharing.shared(category), "$category stays shared")
        assertTrue(Category.entries.none(sharing::waiting))
    }

    @Test
    fun `a text is sent for the device that asked, and the text store is watched only while a page is open`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val messages = phone.sources.messages as FakeMessages
        mac.pages.send(phone.id, "t1", text = "On my way").await()
        assertEquals(listOf(mac.id to "Jeff's MacBook Pro"), messages.senders.toList())

        assertEquals(emptyList(), messages.watched.toList())
        val watching = mac.pages.watch(phone.id, Category.MESSAGES)
        eventually("the source hears it is watched") { messages.watched.toList() == listOf(true) }
        watching.close()
        eventually("and that it isn't") { messages.watched.toList() == listOf(true, false) }
        // Watched again, then switched off on the phone: the watching ends there and then.
        val again = mac.pages.watch(phone.id, Category.MESSAGES)
        eventually("watched again") { messages.watched.toList() == listOf(true, false, true) }
        phone.services.sharing.setShared(Category.MESSAGES, false)
        eventually("switched off, not watched") { messages.watched.toList() == listOf(true, false, true, false) }
        again.close()
        // A page that opens while it is off isn't a watcher.
        val off = mac.pages.watch(phone.id, Category.MESSAGES)
        Thread.sleep(300)
        assertEquals(4, messages.watched.size)
        off.close()
        // Shared again and watched; then the Mac goes: not watched.
        phone.services.sharing.setShared(Category.MESSAGES, true)
        mac.pages.watch(phone.id, Category.MESSAGES)
        eventually("watched once more") { messages.watched.lastOrNull() == true }
        mac.close()
        eventually("the Mac gone, not watched") { messages.watched.lastOrNull() == false }
    }

    @Test
    fun `a category that needs a permission says so, can be asked for, and fills in once allowed`() {
        val mac = mac()
        val phone = phone()
        val contacts = { phone.sources.contacts as FakeContacts }
        join(phone, mac)
        contacts().ready = false
        phone.services.changes.catalogueChanged()
        eventually("the Mac sees Contacts need a permission") { mac.pages.catalogue(phone.id)!!.offer(Category.CONTACTS)!!.readiness == Readiness.NEEDS_PERMISSION }
        assertEquals("Contacts need a permission on the phone", mac.pages.catalogue(phone.id)!!.offer(Category.CONTACTS)!!.needs)
        val error = mac.pages.contacts(phone.id).failure()
        assertEquals(ServiceError.Code.NEEDS_PERMISSION, error.code)
        assertEquals("Contacts need a permission on the phone", error.words)

        mac.pages.askPermission(phone.id, Category.CONTACTS).await()
        assertEquals(listOf(Category.CONTACTS), asked.toList())

        // Allowed on the phone: the source says so, and the page fills in.
        contacts().ready = true
        phone.services.changes.catalogueChanged()
        eventually("the Mac sees Contacts ready") { mac.pages.catalogue(phone.id)!!.offer(Category.CONTACTS)!!.readiness == Readiness.READY }
        assertEquals(200, mac.pages.contacts(phone.id).await().items.size)
    }

    // ---- Asking -------------------------------------------------------------------------------

    @Test
    fun `lists come 200 at a time and the first page is kept`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val first = mac.pages.contacts(phone.id).await()
        assertEquals(200, first.items.size)
        assertEquals(450, first.total)
        val second = mac.pages.contacts(phone.id, cursor = first.next).await()
        val third = mac.pages.contacts(phone.id, cursor = second.next).await()
        assertEquals(200, second.items.size)
        assertEquals(50, third.items.size)
        assertNull(third.next)
        assertEquals("Person 0001", first.items.first().name)
        assertEquals("Person 0450", third.items.last().name)
        eventually("the first page is kept") { mac.pages.keptContacts(phone.id)?.value == first }
    }

    @Test
    fun `thumbnails are made once and kept, even for a device that is away`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        File(storage.download, "beach.jpg").writeBytes(ByteArray(1000) { it.toByte() })
        val entry = mac.pages.list(phone.id, storage.download.path).await().items.single { it.name == "beach.jpg" }
        assertEquals("thumb of beach.jpg at 256", String(mac.pages.fileThumbnail(phone.id, entry, 256).await()!!))
        assertEquals("thumb of beach.jpg at 256", String(mac.pages.fileThumbnail(phone.id, entry, 256).await()!!))
        assertEquals(1, storage.thumbnails.get())
        // Another size is another thumbnail.
        mac.pages.fileThumbnail(phone.id, entry, 512).await()
        assertEquals(2, storage.thumbnails.get())

        // The phone goes away: what was kept still shows, and asking anew is AWAY at once.
        phone.close()
        eventually("the Mac sees it away") { phone.id !in mac.member.state.linked }
        assertEquals("thumb of beach.jpg at 256", String(mac.pages.fileThumbnail(phone.id, entry, 256).await()!!))
        val started = System.currentTimeMillis()
        val away = mac.pages.list(phone.id, storage.download.path).failure()
        assertTrue(System.currentTimeMillis() - started < 500)
        assertEquals(ServiceError.Code.AWAY, away.code)
        assertEquals("Pixel 10 Pro is away.", away.words)
        eventually("the folder's first page was kept") { mac.pages.keptList(phone.id, storage.download.path) != null }
        assertEquals(listOf("beach.jpg"), mac.pages.keptList(phone.id, storage.download.path)!!.value.items.map { it.name })

        // And all of it is still there after the Mac restarts.
        mac.close()
        mac.open()
        assertNotNull(mac.pages.catalogue(phone.id))
        assertEquals(78, mac.pages.overview(phone.id)?.battery)
        assertNotNull(mac.pages.keptList(phone.id, storage.download.path))
        assertEquals("thumb of beach.jpg at 256", String(mac.pages.fileThumbnail(phone.id, entry, 256).await()!!))
    }

    @Test
    fun `errors carry their words, and nothing outside the roots is handed out`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        storage.failNext = ServiceError(ServiceError.Code.NOT_FOUND, "That folder went.")
        mac.pages.list(phone.id, storage.download.path).failure().let {
            assertEquals(ServiceError.Code.NOT_FOUND, it.code)
            assertEquals("That folder went.", it.words)
        }
        storage.failNext = IllegalStateException("disk trouble at /private/secret")
        mac.pages.list(phone.id, storage.download.path).failure().let {
            assertEquals(ServiceError.Code.FAILED, it.code)
            assertEquals("Something went wrong on Pixel 10 Pro. Try again.", it.words)
        }
        for (outside in listOf(storage.root.path, storage.download.path + "/../..", "/etc", storage.download.path + "x")) {
            mac.pages.list(phone.id, outside).failure().let {
                assertEquals(ServiceError.Code.NOT_FOUND, it.code, outside)
                assertEquals("That isn't shared from Pixel 10 Pro.", it.words)
            }
        }
        // A link inside a root that leads out of it doesn't count. (Windows lets only an
        // administrator, or Developer Mode, make one; without that, this part is left out.)
        val secret = File(storage.root, "secret").apply { mkdirs(); File(this, "key").writeText("k") }
        if (runCatching { java.nio.file.Files.createSymbolicLink(File(storage.download, "sneaky").toPath(), secret.toPath()) }.isSuccess) {
            assertEquals(ServiceError.Code.NOT_FOUND, mac.pages.list(phone.id, File(storage.download, "sneaky").path).failure().code)
        }

        assertEquals("Jeff's MacBook Pro doesn't offer files.", phone.pages.roots(mac.id).failure().words)
        // An operation a device doesn't know is answered not-offered.
        val unknown = (mac.pages as Client).ask(phone.id, "files.teleport").failure()
        assertEquals(ServiceError.Code.NOT_OFFERED, unknown.code)

        // One that takes too long to answer is BUSY, in words.
        storage.listDelayMs = 2_000
        val slow = (mac.pages as Client).ask(phone.id, "files.list", Wire.header("path" to storage.download.path), timeoutMs = 300).failure()
        assertEquals(ServiceError.Code.BUSY, slow.code)
        assertEquals("Pixel 10 Pro didn't answer. Try again in a moment.", slow.words)
    }

    @Test
    fun `changes go only to pages that watch, and the overview to everyone but not too often`() {
        val mac = mac()
        val phone = phone()
        val pc = device("Desktop", DeviceKind.PC)
        join(phone, mac)
        join(pc, mac)
        link(pc, phone)
        val macNotes = CopyOnWriteArrayList<Note>()
        val pcNotes = CopyOnWriteArrayList<Note>()
        val macBattery = CopyOnWriteArrayList<Int?>()
        mac.pages.listen(object : PageListener {
            override fun notePosted(device: String, note: Note) { macNotes += note }
            override fun overviewChanged(device: String, overview: Overview) { if (device == phone.id) macBattery += overview.battery }
        })
        pc.pages.listen(object : PageListener {
            override fun notePosted(device: String, note: Note) { pcNotes += note }
        })
        val watching = mac.pages.watch(phone.id, Category.NOTIFICATIONS)
        Thread.sleep(200)
        phone.services.changes.notePosted(Note("k1", "com.example", "Example", title = "Hello"))
        eventually("the watching Mac hears it") { macNotes.size == 1 }
        Thread.sleep(300)
        assertEquals(0, pcNotes.size)
        watching.close()
        Thread.sleep(200)
        phone.services.changes.notePosted(Note("k2", "com.example", "Example", title = "Again"))
        Thread.sleep(300)
        assertEquals(1, macNotes.size)

        Thread.sleep(Server.OVERVIEW_EVERY_MS)
        macBattery.clear()
        for (level in 10..20) phone.services.changes.overviewChanged(Overview(battery = level))
        eventually("the last word arrives") { macBattery.lastOrNull() == 20 }
        assertTrue(macBattery.size <= 2, "heard ${macBattery.size} times")
        eventually("the PC hears it too") { pc.pages.overview(phone.id)?.battery == 20 }
    }

    @Test
    fun `a number another device can't name is named from the garden's Contacts`() {
        // Made-up people. The Mac's Contacts don't know the number; the phone's do, written another way.
        val sam = "+447700900123"
        val chats = object : MessagesSource {
            override fun conversations(cursor: String?, limit: Int) = Page(
                listOf(
                    Conversation("c1", sam, people = listOf(Person(sam)), service = Service.IMESSAGE, last = 2),
                    Conversation("c2", "Climbing", people = listOf(Person(sam), Person("+15550001111")), group = true, service = Service.IMESSAGE, last = 1),
                ),
            )
            override fun thread(conversation: String, before: String?, limit: Int) = Page(listOf(Message("m1", conversation, from = Person(sam), text = "On my way")))
            override fun send(conversation: String?, to: List<String>, text: String?, attachments: List<File>) = Message("m2", conversation ?: "new", text = text)
            override fun markRead(conversation: String) {}
            override fun attachment(id: String, offset: Long): java.io.InputStream = ByteArray(0).inputStream()
        }
        val people = object : ContactsSource {
            override fun readiness() = Readiness.READY to null
            override fun list(query: String?, cursor: String?, limit: Int) = Page(listOf(Contact("p1", "Sam Rivers", phones = listOf(Labeled("07700 900123")))))
            override fun photo(id: String, size: Int): ByteArray? = null
        }
        val mac = mac { Sources(overview = FakeOverview(Overview(system = "macOS 27")), messages = chats) }
        val phone = device("Pixel 10 Pro", DeviceKind.PHONE) { Sources(overview = FakeOverview(), contacts = people) }
        val pc = device("Desktop", DeviceKind.PC)
        join(phone, mac)
        join(pc, mac)
        link(pc, phone)

        // The phone names it from its own Contacts; the PC, which has none, from the phone's.
        for (viewer in listOf(phone, pc)) {
            val chatsSeen = viewer.pages.conversations(mac.id).await().items
            assertEquals(listOf("Sam Rivers", "Climbing"), chatsSeen.map { it.title }, "on ${viewer.name}")
            assertEquals(listOf("Sam Rivers", null), chatsSeen[1].people.map { it.name })
            assertEquals("Sam Rivers", viewer.pages.thread(mac.id, "c2").await().items.single().from?.name)
            assertEquals("Sam Rivers", viewer.pages.keptConversations(mac.id)!!.value.items.first().title)
        }
        // The Mac's own page of the phone is untouched by this: it shows what the phone sent.
        assertEquals(emptyList(), mac.pages.catalogue(phone.id)!!.offers.filter { it.category == Category.MESSAGES })
    }

    @Test
    fun `message and notification text is held in memory only`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        (phone.sources.notifications as FakeNotifications).notes += Note("k", "com.bank", "Bank", title = "Your code", text = "kumquat-orchard")
        assertEquals("Mum", mac.pages.conversations(phone.id).await().items.single().title)
        assertEquals("Made your favourite", mac.pages.thread(phone.id, "t1").await().items.single().text)
        assertEquals("kumquat-orchard", mac.pages.notifications(phone.id).await().single().text)
        assertNotNull(mac.pages.keptConversations(phone.id))
        assertNotNull(mac.pages.keptNotifications(phone.id))
        Thread.sleep(300)
        for (file in mac.home.walk().filter { it.isFile }) {
            val text = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse("Made your favourite" in text || "kumquat-orchard" in text, "found in ${file.name}")
        }
    }

    @Test
    fun `each device keeps who looked at what`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        mac.pages.photos(phone.id).await()
        mac.pages.contacts(phone.id).await()
        val next = mac.pages.contacts(phone.id).await().next
        mac.pages.contacts(phone.id, cursor = next).await()
        val recent = phone.services.sharing.recent()
        assertEquals(listOf(Category.CONTACTS, Category.PHOTOS), recent.map { it.category })
        assertTrue(recent.all { it.device == mac.id })
        phone.close()
        phone.open()
        assertEquals(recent, phone.services.sharing.recent())
    }

    @Test
    fun `what is kept of a device goes when it is taken out of the garden`() {
        val mac = mac()
        val phone = phone()
        val pc = device("Desktop", DeviceKind.PC)
        join(phone, mac)
        join(pc, mac)
        val storage = files(phone)
        // The phone forgets its own id once it is out, so it is noted here.
        val phoneId = phone.id
        File(storage.download, "beach.jpg").writeBytes(ByteArray(10))
        val entry = mac.pages.list(phoneId, storage.download.path).await().items.single()
        mac.pages.fileThumbnail(phoneId, entry, 256).await()
        mac.pages.contacts(phoneId).await()
        val kept = File(mac.home, "pages/kept/$phoneId")
        eventually("the Mac keeps the phone's catalogue and lists") { File(kept, "catalogue.json").exists() && File(kept, "cache").listFiles().orEmpty().size >= 3 }
        assertTrue(phone.services.sharing.recent().isNotEmpty())

        pc.member.remove(phoneId)
        eventually("the phone is out and gone from the Mac's links") { phone.member.state.inGarden == false && phoneId !in mac.member.state.linked }
        eventually("the Mac forgets everything of the phone") { !kept.exists() && mac.pages.catalogue(phoneId) == null && mac.pages.overview(phoneId) == null }
        assertNull(mac.pages.keptList(phoneId, storage.download.path))
        assertNull(mac.pages.keptContacts(phoneId))
    }

    @Test
    fun `the cache of lists and thumbnails stays under its cap, the least lately used going first`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        mac.services.keptCap = 64 * 1024
        val photos = phone.sources.photos as FakePhotos
        for (i in 0 until 40) photos.bytes["p$i"] = ByteArray(4096) { (it + i).toByte() }
        val all = mac.pages.photos(phone.id).await().items
        for (photo in all) mac.pages.preview(phone.id, photo, 1024).await()
        eventually("the cache trimmed itself") { mac.services.keptHeld() in 1..64 * 1024 }
        // The last one asked for is still there.
        assertContentEquals(photos.bytes[all.last().id], mac.pages.preview(phone.id, all.last(), 1024).await())
    }

    @Test
    fun `a file opens from a temporary copy, and a message goes with its picture`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        val bytes = Random(3).nextBytes(700_000)
        File(storage.documents, "lease.pdf").writeBytes(bytes)
        val entry = mac.pages.list(phone.id, storage.documents.path).await().items.single()
        // Both ends hear when a file is on its way, to keep the device awake for that long only.
        val macBusy = CopyOnWriteArrayList<Boolean>()
        val phoneBusy = CopyOnWriteArrayList<Boolean>()
        mac.services.onTransferring = { macBusy += it }
        phone.services.onTransferring = { phoneBusy += it }
        val copy = mac.pages.open(phone.id, entry).await()
        assertContentEquals(bytes, copy.readBytes())
        assertEquals("lease.pdf", copy.name)
        assertTrue(copy.path.startsWith(File(mac.home, "pages/opened").path))
        eventually("both heard it start and end") { macBusy == listOf(true, false) && phoneBusy == listOf(true, false) }

        val picture = File(mac.home, "look.jpg").apply { writeBytes(Random(4).nextBytes(300_000)) }
        val sent = mac.pages.send(phone.id, "t1", text = "Look", attachments = listOf(picture)).await()
        assertEquals(Delivery.SENDING, sent.delivery)
        val messages = phone.sources.messages as FakeMessages
        assertEquals("Look", messages.sent.single().first)
        assertContentEquals(picture.readBytes(), messages.sent.single().second.single())
        assertTrue(File(phone.home, "pages/spool").walk().none { it.isFile }, "the spooled picture is gone once sent")
    }

    @Test
    fun `a file opened twice at once comes whole to both`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        val bytes = Random(5).nextBytes(3 * 1024 * 1024)
        File(storage.documents, "plans.pdf").writeBytes(bytes)
        storage.slowMs = 5
        val entry = mac.pages.list(phone.id, storage.documents.path).await().items.single()
        // A double-click: the second open comes while the first is still on its way.
        val first = mac.pages.open(phone.id, entry)
        val second = mac.pages.open(phone.id, entry)
        assertContentEquals(bytes, first.await().readBytes())
        assertContentEquals(bytes, second.await().readBytes())
        assertEquals(first.await(), second.await())
        // Once it is here, the copy is used again.
        assertEquals(first.await(), mac.pages.open(phone.id, entry).await())
    }

    @Test
    fun `places kept before they said whether they ask are left unread`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        // Kept by an older OpenGarden, whose places didn't say whether they ask: read now, a Mac's
        // Desktop would seem not to ask, and a computer would open it at once.
        val old = kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(storage.documents.path)); put("name", kotlinx.serialization.json.JsonPrimitive("Documents")) })
        }
        KeptStore(File(mac.home, "pages/kept")).put(phone.id, "kept|roots", old.toString().toByteArray())
        assertEquals(null, mac.pages.keptRoots(phone.id))
        // Asked afresh, they are kept again, and read back.
        val roots = mac.pages.roots(phone.id).await()
        eventually("they are kept") { mac.pages.keptRoots(phone.id)?.value == roots }
    }

    @Test
    fun `a look lost on the way is asked again`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        File(storage.documents, "plans.pdf").writeText("plans")
        val lost = java.util.concurrent.atomic.AtomicInteger()
        phone.services.lose = { frame -> frame.string("op") == "files.list" && lost.getAndIncrement() == 0 }
        val started = System.currentTimeMillis()
        val page = mac.pages.list(phone.id, storage.documents.path).get(15, TimeUnit.SECONDS)
        assertEquals("plans.pdf", page.items.single().name)
        assertTrue(System.currentTimeMillis() - started < 12_000, "well before the ask's time is up")
        assertEquals(2, lost.get())
    }

    @Test
    fun `a slow look asked again is worked on once`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        File(storage.documents, "plans.pdf").writeText("plans")
        storage.listDelayMs = 9_000
        val page = mac.pages.list(phone.id, storage.documents.path).get(20, TimeUnit.SECONDS)
        assertEquals("plans.pdf", page.items.single().name)
        assertEquals(1, storage.lists.get())
    }

    @Test
    fun `a file sent still arrives while looks there hang`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        // macOS holding folders until someone answers: every look there hangs, and more queue up.
        storage.listDelayMs = 60_000
        val hung = (1..8).map { mac.pages.list(phone.id, storage.documents.path) }
        Thread.sleep(300)
        val file = File(mac.home, "notes.txt").apply { writeText("for the phone") }
        mac.pages.transfers.send(phone.id, listOf(file))
        eventually("it arrives", seconds = 15) { mac.pages.transfers.all.all { it.state == Transfer.State.DONE } }
        assertEquals("for the phone", File(storage.download, "notes.txt").readText())
        assertTrue(hung.none { it.isDone }, "the looks are still waiting")
        hung.forEach { it.cancel(true) }
    }

    // ---- Transfers ----------------------------------------------------------------------------

    @Test
    fun `a fetch carries on from where it got to after the link drops`() {
        val mac = mac()
        val phone = phone()
        val proxy = join(phone, mac, proxied = true)!!
        val storage = files(phone)
        val big = Random(1).nextBytes(6 * 1024 * 1024)
        File(storage.download, "video.mp4").writeBytes(big)
        storage.slowMs = 12
        val entry = mac.pages.list(phone.id, storage.download.path).await().items.single()
        val seen = CopyOnWriteArrayList<Long>()
        mac.pages.listen(object : PageListener {
            override fun transfersChanged(transfers: List<Transfer>) { transfers.firstOrNull()?.let { seen += it.done } }
        })
        val started = mac.pages.transfers.fetch(phone.id, Remote.FileAt(entry.path), entry.name, entry.size)
        eventually("a quarter is in") { transfer(mac, started.id).done > big.size / 4 }
        // While it runs it is written beside where it lands, hidden.
        assertTrue(mac.services.downloads.listFiles().orEmpty().any { it.name.startsWith(".video.mp4.") && it.name.endsWith(".part") })

        proxy.cut()
        eventually("it waits for the phone") { transfer(mac, started.id).state == Transfer.State.WAITING_FOR_DEVICE }
        val atCut = transfer(mac, started.id).done
        seen.clear()
        phone.reach(mac, proxy.port)
        eventually("it is done", seconds = 30) { transfer(mac, started.id).state == Transfer.State.DONE }
        val done = transfer(mac, started.id)
        assertEquals("video.mp4", done.local!!.name)
        assertContentEquals(big, done.local!!.readBytes())
        assertEquals(big.size.toLong(), done.done)
        // It carried on: never back to the start.
        assertTrue(seen.all { it >= atCut }, "went back from $atCut to ${seen.minOrNull()}")
        assertTrue(mac.services.downloads.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun `a send carries on from where it got to after the link drops`() {
        val mac = mac(::computerSources)
        val phone = phone()
        val proxy = join(phone, mac, proxied = true)!!
        val storage = files(phone)
        storage.slowWriteMs = 60
        val big = File(mac.home, "holiday.mov").apply { writeBytes(Random(2).nextBytes(8 * 1024 * 1024)) }
        val started = mac.pages.transfers.send(phone.id, listOf(big)).single()
        assertTrue(started.outgoing)
        eventually("a quarter is written on the phone") { storage.bytesWritten.get() > big.length() / 4 }
        proxy.cut()
        eventually("it waits for the phone") { transfer(mac, started.id).state == Transfer.State.WAITING_FOR_DEVICE }
        assertTrue(storage.bytesWritten.get() < big.length())
        storage.slowWriteMs = 0
        phone.reach(mac, proxy.port)
        eventually("it is done", seconds = 30) { transfer(mac, started.id).state == Transfer.State.DONE }
        assertContentEquals(big.readBytes(), File(storage.download, "holiday.mov").readBytes())
        // Every byte was written on the phone once: it carried on, it didn't start again.
        assertEquals(big.length(), storage.bytesWritten.get())

        // Had the link gone between the phone putting it in place and the Mac hearing so, asking
        // again is answered at once, with nothing sent twice and no "holiday (2).mov".
        val again = (mac.pages as Client).push(phone.id, big, Wire.header("transfer" to started.id, "name" to big.name, "size" to big.length()), restart = false) {}
        assertEquals("holiday.mov", again.name)
        assertEquals(big.length(), storage.bytesWritten.get())
        assertEquals(listOf("holiday.mov"), storage.committed.toList())
    }

    @Test
    fun `files sent to a device that is away wait for it, through a restart, and go when it links`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        phone.close()
        eventually("the Mac sees it away") { phone.id !in mac.member.state.linked }
        val sizes = listOf(5 * 1024 * 1024, 1024, 2 * 1024 * 1024, 10 * 1024)
        val files = sizes.mapIndexed { i, size -> File(mac.home, "file$i.bin").apply { writeBytes(Random(i).nextBytes(size)) } }
        val queued = mac.pages.transfers.send(phone.id, files)
        eventually("they wait for it") { mac.pages.transfers.all.all { it.state == Transfer.State.WAITING_FOR_DEVICE } }

        // The Mac restarts while they wait: the queue is kept.
        mac.close()
        mac.open()
        assertEquals(queued.map { it.id }.toSet(), mac.pages.transfers.all.map { it.id }.toSet())
        eventually("still waiting") { mac.pages.transfers.all.all { it.state == Transfer.State.WAITING_FOR_DEVICE } }

        phone.open()
        val storage = files(phone)
        val running = CopyOnWriteArrayList<Int>()
        mac.pages.listen(object : PageListener {
            override fun transfersChanged(transfers: List<Transfer>) { running += transfers.count { it.state == Transfer.State.RUNNING } }
        })
        phone.reach(mac)
        eventually("all are there", seconds = 30) { mac.pages.transfers.all.all { it.state == Transfer.State.DONE } }
        for ((i, file) in files.withIndex()) assertContentEquals(file.readBytes(), File(storage.download, "file$i.bin").readBytes())
        // Two at a time, the smaller first.
        assertTrue(running.all { it <= 2 })
        assertEquals(setOf("file1.bin", "file3.bin"), storage.committed.take(2).toSet())

        mac.pages.transfers.clearFinished()
        assertEquals(emptyList(), mac.pages.transfers.all)
    }

    @Test
    fun `a copy between two other devices goes straight between them`() {
        val mac = mac()
        val phone = phone()
        val pc = device("Desktop", DeviceKind.PC, ::computerSources)
        join(phone, mac)
        join(pc, mac)
        link(phone, pc)
        val storage = files(phone)
        val bytes = Random(5).nextBytes(900_000)
        File(storage.download, "report.pdf").writeBytes(bytes)
        val entry = mac.pages.list(phone.id, storage.download.path).await().items.single()
        val started = mac.pages.transfers.copy(phone.id, Remote.FileAt(entry.path), entry.name, entry.size, pc.id)
        assertEquals(phone.id, started.from)
        assertEquals(pc.id, started.device)
        eventually("it is done", seconds = 20) { transfer(mac, started.id).state == Transfer.State.DONE }
        assertContentEquals(bytes, File(files(pc).download, "report.pdf").readBytes())
        // None of it came through the Mac, and the phone's own tray doesn't show it.
        assertEquals(0, mac.services.piecesHeard.get())
        assertEquals(emptyList(), phone.pages.transfers.all)
        assertEquals(bytes.size.toLong(), transfer(mac, started.id).done)
    }

    @Test
    fun `a name that is taken gets a number, and a name from another device stays in its folder`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        File(storage.download, "notes.txt").writeText("first")
        val entry = mac.pages.list(phone.id, storage.download.path).await().items.single()
        val one = mac.pages.transfers.fetch(phone.id, Remote.FileAt(entry.path), entry.name, entry.size)
        eventually("the first is done") { transfer(mac, one.id).state == Transfer.State.DONE }
        val two = mac.pages.transfers.fetch(phone.id, Remote.FileAt(entry.path), entry.name, entry.size)
        eventually("the second is done") { transfer(mac, two.id).state == Transfer.State.DONE }
        assertEquals("notes.txt", transfer(mac, one.id).local!!.name)
        assertEquals("notes (2).txt", transfer(mac, two.id).local!!.name)
        assertEquals("first", transfer(mac, two.id).local!!.readText())

        // A name with a path in it lands in the folder all the same.
        val sneaky = mac.pages.transfers.fetch(phone.id, Remote.FileAt(entry.path), "../../escaped.txt", entry.size)
        eventually("that one is done") { transfer(mac, sneaky.id).state == Transfer.State.DONE }
        assertEquals(mac.services.downloads, transfer(mac, sneaky.id).local!!.parentFile)

        assertEquals("passwd", Names.safe("../../etc/passwd"))
        assertEquals("file", Names.safe(".."))
        assertEquals("a.tar (2).gz", Names.free(File(mac.home, "x").apply { mkdirs(); File(this, "a.tar.gz").writeText("") }, "a.tar.gz").name)
    }

    @Test
    fun `a fetch of something gone fails with words, and can be cancelled or retried`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        val gone = mac.pages.transfers.fetch(phone.id, Remote.FileAt(File(storage.download, "nothing.txt").path), "nothing.txt", 10)
        eventually("it fails") { transfer(mac, gone.id).state == Transfer.State.FAILED }
        assertEquals("It isn't there any more.", transfer(mac, gone.id).problem)

        File(storage.download, "nothing.txt").writeText("now it is")
        mac.pages.transfers.retry(gone.id)
        eventually("the retry is done") { transfer(mac, gone.id).state == Transfer.State.DONE }

        storage.slowMs = 50
        File(storage.download, "slow.bin").writeBytes(ByteArray(4 * 1024 * 1024))
        val slow = mac.pages.transfers.fetch(phone.id, Remote.FileAt(File(storage.download, "slow.bin").path), "slow.bin", 4L * 1024 * 1024)
        eventually("it runs") { transfer(mac, slow.id).done > 0 }
        mac.pages.transfers.pause(slow.id)
        assertEquals(Transfer.State.PAUSED, transfer(mac, slow.id).state)
        Thread.sleep(300)
        val paused = transfer(mac, slow.id).done
        Thread.sleep(500)
        assertEquals(paused, transfer(mac, slow.id).done)
        mac.pages.transfers.cancel(slow.id)
        assertEquals(Transfer.State.CANCELLED, transfer(mac, slow.id).state)
        eventually("its partial file goes") { mac.services.downloads.listFiles().orEmpty().none { it.name.endsWith(".part") } }
    }

    // ---- Sharing the link ---------------------------------------------------------------------

    @Test
    fun `a big copy goes quickly on a quick link`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val storage = files(phone)
        val size = 128L * 1024 * 1024
        File(storage.download, "big.bin").outputStream().use { out -> val block = Random(9).nextBytes(1024 * 1024); repeat((size / block.size).toInt()) { out.write(block) } }
        val entry = mac.pages.list(phone.id, storage.download.path).await().items.single()
        val started = System.nanoTime()
        val t = mac.pages.transfers.fetch(phone.id, Remote.FileAt(entry.path), entry.name, entry.size)
        eventually("it is done", seconds = 60) { transfer(mac, t.id).state == Transfer.State.DONE }
        val seconds = (System.nanoTime() - started) / 1e9
        println("128 MB on loopback in %.2f s: %.0f MB/s".format(seconds, size / 1e6 / seconds))
        assertEquals(size, transfer(mac, t.id).local!!.length())
        // The plan's target is 1 GB in under a minute on Wi-Fi, about 17 MB/s; loopback is far quicker.
        assertTrue(size / 1e6 / seconds > 17, "only ${size / 1e6 / seconds} MB/s")
    }

    @Test
    fun `the clipboard and hand-off stay quick while a big transfer runs`() {
        val mac = mac()
        val phone = phone()
        // A link of about 20 MB/s, like a busy Wi-Fi, so the pieces queue up on it.
        join(phone, mac, proxied = true, bytesPerSecond = 20L * 1024 * 1024)
        val latencies = CopyOnWriteArrayList<Long>()
        mac.member.add(object : Member.Feature {
            override val channel = 3
            override fun received(member: String, body: ByteArray) {
                latencies += (System.nanoTime() - java.nio.ByteBuffer.wrap(body).long) / 1_000_000
            }
        })
        val storage = files(phone)
        File(storage.download, "film.mkv").writeBytes(ByteArray(40 * 1024 * 1024))
        val entry = mac.pages.list(phone.id, storage.download.path).await().items.single()
        val started = mac.pages.transfers.fetch(phone.id, Remote.FileAt(entry.path), entry.name, entry.size)
        eventually("it is under way") { transfer(mac, started.id).done > 4L * 1024 * 1024 }
        repeat(20) {
            phone.member.send(mac.id, 3, java.nio.ByteBuffer.allocate(8).putLong(System.nanoTime()).array())
            Thread.sleep(25)
        }
        eventually("every small frame arrived") { latencies.size == 20 }
        assertTrue(transfer(mac, started.id).state == Transfer.State.RUNNING, "the transfer was still going")
        println("Small frames during a 20 MB/s transfer: median ${latencies.sorted()[latencies.size / 2]} ms, most ${latencies.max()} ms")
        assertTrue(latencies.max() < 600, "small frames waited up to ${latencies.max()} ms")
    }
}
