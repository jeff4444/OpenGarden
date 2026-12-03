package dev.opengarden.core

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClipboardSyncTest {
    private val members = ArrayList<Member>()
    private val folders = ArrayList<File>()

    @AfterTest
    fun stop() {
        members.forEach { runCatching { it.close() } }
        folders.forEach { it.deleteRecursively() }
    }

    private fun folder() = Files.createTempDirectory("garden").toFile().also { folders += it }

    /** A device in the garden with a pretend clipboard: what was last put on it, and how often. */
    private inner class Device(val name: String) : Member.Platform, ClipboardSync.Local {
        override val folder = folder()
        override fun describe(id: String, joined: Long) = DeviceRecord(id = id, kind = DeviceKind.PHONE, name = name)
        override fun addresses() = listOf("127.0.0.1")
        override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery? = null

        val member = Member(this).also { members += it }
        val clipboard = ClipboardSync(member, this).also(member::add)

        // The pretend clipboard.
        override val clips get() = File(folder, "clips")
        val written = CopyOnWriteArrayList<Pair<Clipboard.Clip, List<ByteArray>>>()
        override fun write(clip: Clipboard.Clip, files: List<File>): Boolean {
            written += clip to files.map { it.readBytes() }
            return true
        }
        val text: String? get() = written.lastOrNull()?.second?.first()?.toString(Charsets.UTF_8)

        fun copy(text: String, sensitive: Boolean = false) = copy(Clipboard.Item(Clipboard.Kind.TEXT, "text/plain"), text.toByteArray(), sensitive)
        fun copy(item: Clipboard.Item, bytes: ByteArray, sensitive: Boolean = false) {
            val file = File(clips, "copied-${Random.nextLong().toULong()}").apply { parentFile.mkdirs(); writeBytes(bytes) }
            clipboard.copied(listOf(item), listOf(file), sensitive)
        }
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < until) {
            if (check()) return
            Thread.sleep(20)
        }
        throw AssertionError("never happened: $what")
    }

    /** A garden of devices that are all linked to each other. */
    private fun garden(vararg names: String): List<Device> {
        val devices = names.map { Device(it) }
        devices[0].member.start()
        for (other in devices.drop(1)) other.member.join(Invite.decode(devices[0].member.invite()!!)!!)
        // Everyone learns of everyone through the first; link the rest to each other directly too.
        eventually("all know all") { devices.all { it.member.state.devices.size == devices.size } }
        for (a in devices.drop(1)) for (b in devices.drop(1)) if (a !== b && a.member.state.selfId < b.member.state.selfId) {
            a.member.join(Invite.decode(b.member.invite()!!)!!) // already in the garden: does nothing
        }
        eventually("all linked to the first") { devices.drop(1).all { devices[0].member.state.selfId in it.member.state.linked } }
        return devices
    }

    @Test
    fun `a copy on one device reaches every other, once each`() {
        val (mac, pixel, sixA) = garden("Mac", "Pixel 10 Pro", "Pixel 6a")
        mac.copy("hello from the Mac")
        eventually("both phones have it") { pixel.text == "hello from the Mac" && sixA.text == "hello from the Mac" }
        Thread.sleep(300)
        assertEquals(1, pixel.written.size)
        assertEquals(1, sixA.written.size)
        assertEquals(0, mac.written.size)

        // And back the other way, through the first device to the third.
        sixA.copy("and from the 6a")
        eventually("the others have the phone's copy") { mac.text == "and from the 6a" && pixel.text == "and from the 6a" }
    }

    @Test
    fun `a large file arrives whole`() {
        val (mac, pixel) = garden("Mac", "Pixel")
        val bytes = Random.nextBytes(3 * 1024 * 1024 + 123)
        mac.copy(Clipboard.Item(Clipboard.Kind.FILE, "image/png", "photo.png"), bytes)
        eventually("the phone has the file") { pixel.written.isNotEmpty() }
        val (clip, data) = pixel.written.single()
        assertEquals("photo.png", clip.items.single().name)
        assertEquals(bytes.size.toLong(), clip.items.single().size)
        assertContentEquals(bytes, data.single())
    }

    @Test
    fun `what the platform reports back after a write is not a new copy`() {
        val (mac, pixel) = garden("Mac", "Pixel")
        mac.copy("only once")
        eventually("the phone has it") { pixel.text == "only once" }
        // The phone's clipboard tells the phone about the write that was just made.
        pixel.copy("only once")
        // And Apple's own clipboard sharing hands the Mac the same thing again.
        mac.copy("only once")
        Thread.sleep(400)
        assertEquals(1, pixel.written.size)
        assertEquals(0, mac.written.size)
    }

    @Test
    fun `the same text put back with fewer of its formats is not a new copy, but one of two files is`() {
        val (pc, pixel) = garden("PC", "Pixel")
        fun copy(device: Device, vararg items: Pair<Clipboard.Item, ByteArray>) {
            val files = items.map { (_, bytes) -> File(device.clips, "copied-${Random.nextLong().toULong()}").apply { parentFile.mkdirs(); writeBytes(bytes) } }
            device.clipboard.copied(items.map { it.first }, files, false)
        }
        val plain = Clipboard.Item(Clipboard.Kind.TEXT, "text/plain") to "hello".toByteArray()
        val rich = Clipboard.Item(Clipboard.Kind.HTML, "text/html") to "<b>hello</b>".toByteArray()
        copy(pc, plain, rich)
        eventually("the phone has it") { pixel.written.size == 1 }
        // Another program empties the PC's clipboard and puts back only the text.
        copy(pc, plain)
        Thread.sleep(400)
        assertEquals(1, pixel.written.size)
        // Other text still goes out.
        pc.copy("hello again")
        eventually("the phone has the new text") { pixel.text == "hello again" }

        val first = Clipboard.Item(Clipboard.Kind.FILE, "text/plain", "a.txt") to "a".toByteArray()
        val second = Clipboard.Item(Clipboard.Kind.FILE, "text/plain", "b.txt") to "b".toByteArray()
        copy(pc, first, second)
        eventually("the phone has both files") { pixel.written.lastOrNull()?.first?.items?.size == 2 }
        copy(pc, first)
        eventually("the phone has the one file") { pixel.written.lastOrNull()?.first?.items?.map { it.name } == listOf("a.txt") }
    }

    @Test
    fun `a device that starts later is not handed what was copied before, only what is copied after`() {
        val (mac, pixel) = garden("Mac", "Pixel")
        mac.copy("copied before the 6a was there")
        eventually("the phone has it") { pixel.text != null }

        // A new device, or an app that has just restarted: old contents are nobody's to hand over.
        val late = Device("Pixel 6a")
        late.member.join(Invite.decode(mac.member.invite()!!)!!)
        eventually("the late one is linked") { late.member.state.linked.isNotEmpty() }
        Thread.sleep(400)
        assertEquals(0, late.written.size)

        mac.copy("copied with the 6a there")
        eventually("the late one has the new copy") { late.text == "copied with the 6a there" }
        assertEquals(1, late.written.size)
    }

    @Test
    fun `two copies at once end with the same one everywhere`() {
        val (mac, pixel, sixA) = garden("Mac", "Pixel", "Pixel 6a")
        val t1 = Thread { mac.copy("from the Mac") }
        val t2 = Thread { pixel.copy("from the Pixel") }
        t1.start(); t2.start(); t1.join(); t2.join()
        eventually("the third device has one of them") { sixA.text != null }
        Thread.sleep(600)
        // The later copy wins on all three; the device that made it wrote nothing.
        val winner = sixA.text
        assertTrue(winner == "from the Mac" || winner == "from the Pixel")
        val loser = if (winner == "from the Mac") pixel else mac
        assertEquals(winner, loser.text)
    }

    @Test
    fun `a sleeping phone is left alone and catches up when it wakes`() {
        val (mac, pixel) = garden("Mac", "Pixel")
        pixel.clipboard.awake = false
        Thread.sleep(200)
        mac.copy("copied while the phone slept")
        Thread.sleep(500)
        assertEquals(0, pixel.written.size)

        pixel.clipboard.awake = true
        eventually("the phone catches up on waking") { pixel.text == "copied while the phone slept" }
    }

    @Test
    fun `a password stays marked, and a device that has sharing off takes no part`() {
        val (mac, pixel, sixA) = garden("Mac", "Pixel", "Pixel 6a")
        sixA.clipboard.enabled = false
        mac.copy("hunter2", sensitive = true)
        eventually("the phone has it") { pixel.text == "hunter2" }
        assertTrue(pixel.written.single().first.sensitive)

        sixA.copy("not shared")
        Thread.sleep(400)
        assertEquals(0, sixA.written.size)
        assertEquals("hunter2", pixel.text)
        assertEquals(0, mac.written.size)
    }

    @Test
    fun `everyone knows who is really sharing, not only who is nearby`() {
        val (mac, pixel, sixA) = garden("Mac", "Pixel", "Pixel 6a")
        val six = sixA.member.state.selfId
        eventually("the Mac counts both phones") { mac.clipboard.sharingWith() == setOf(pixel.member.state.selfId, six) }
        // The 6a hasn't done its one-time step (or its switch is off): still nearby, not sharing.
        sixA.clipboard.enabled = false
        eventually("the Mac no longer counts the 6a") { six !in mac.clipboard.sharingWith() && six in mac.member.state.linked }
        assertTrue(pixel.member.state.selfId in mac.clipboard.sharingWith())
        sixA.clipboard.enabled = true
        eventually("and counts it again once it shares") { six in mac.clipboard.sharingWith() }
    }
}
