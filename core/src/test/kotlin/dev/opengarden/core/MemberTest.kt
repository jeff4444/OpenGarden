package dev.opengarden.core

import dev.opengarden.core.activity.follow
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MemberTest {
    private val members = ArrayList<Member>()
    private val folders = ArrayList<File>()

    @AfterTest
    fun stop() {
        members.forEach { runCatching { it.close() } }
        folders.forEach { it.deleteRecursively() }
    }

    /** A device with a folder of its own and no way to find others: tests tell it where they are. */
    private inner class Device(val name: String, val kind: DeviceKind, override val folder: File = Files.createTempDirectory("garden").toFile().also { folders += it }) : Member.Platform {
        override fun describe(id: String, joined: Long) = DeviceRecord(id = id, kind = kind, name = name, details = mapOf("joined" to joined.toString()))
        override fun addresses() = listOf("127.0.0.1")
        override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery? = null
        fun open() = Member(this).also { members += it }
    }

    /** Waits for [check], as long as a busy machine may need for devices to link and tell each other things. */
    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < until) {
            if (check()) return
            Thread.sleep(20)
        }
        throw AssertionError("never happened: $what")
    }

    @Test
    fun `a phone starts a garden, another joins by its code, and each sees the other`() {
        val first = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        eventually("the first knows it has no garden") { first.state.inGarden == false }
        first.start()
        assertEquals(true, first.state.inGarden)
        first.earbuds(listOf(Member.Earbuds("AA:BB:CC:DD:EE:FF", "AirPods Pro", "AirPods Pro 3")))

        val second = Device("Pixel 6a", DeviceKind.PHONE).open()
        second.join(assertNotNull(Invite.decode(assertNotNull(first.invite()))))

        eventually("both list three devices and are linked") {
            first.state.devices.size == 3 && second.state.devices.size == 3 && first.state.linked.size == 1 && second.state.linked.size == 1
        }
        assertEquals("AirPods Pro 3", second.state.devices.single { it.kind == DeviceKind.EARBUDS }.model)
        assertTrue(second.state.lastHere.containsKey(first.state.selfId))
    }

    @Test
    fun `an invite holds a one-time key, never the garden key, and lets one device in`() {
        val firstDevice = Device("Pixel 10 Pro", DeviceKind.PHONE)
        val first = firstDevice.open()
        eventually("the first knows it has no garden") { first.state.inGarden == false }
        first.start()
        val code = assertNotNull(first.invite())
        assertTrue(code.startsWith(Invite.PREFIX))
        // Asked again while it is shown: the same code.
        assertEquals(code, first.invite())
        val invite = assertNotNull(Invite.decode(code))
        assertTrue(invite.oneTime)
        val gardenKey = Garden.load(File(firstDevice.folder, "garden.json").readText())!!.key.export().toBase64Url()
        assertFalse(gardenKey in code)
        assertTrue(invite.key != gardenKey)

        val second = Device("Pixel 6a", DeviceKind.PHONE).open()
        second.join(invite)
        eventually("the second is in, and linked") { second.state.inGarden == true && first.state.linked.size == 1 }
        // Used: a third device with the same code (a photo of it) gets nothing.
        val third = Device("Someone's phone", DeviceKind.PHONE).open()
        assertFailsWith<java.io.IOException> { third.join(invite) }
        assertEquals(false, third.state.inGarden)
        // The next code is another.
        assertTrue(first.invite() != code)
    }

    @Test
    fun `a code from an older device, with the garden key in it, still joins a garden from before proofs`() {
        // A garden made by an older version: its first key lists nobody, and nobody makes proofs.
        val mac = Device("MacBook Pro", DeviceKind.MAC)
        File(mac.folder, "garden.json").writeText(Garden.open(GardenKey.create(), DeviceRecord(Registry.newDeviceId(), DeviceKind.MAC, "MacBook Pro")).save())
        val first = mac.open()
        eventually("the first opens its garden") { first.state.inGarden == true }
        val old = assertNotNull(Invite.decode(assertNotNull(first.inviteWithKey())))
        assertFalse(old.oneTime)
        val second = Device("Pixel 6a", DeviceKind.PHONE).open()
        second.join(old)
        eventually("both are linked") { first.state.linked.size == 1 && second.state.linked.size == 1 }
    }

    @Test
    fun `an earbuds key once given is kept when they are described again without it`() {
        val phone = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        eventually("it knows it has no garden") { phone.state.inGarden == false }
        phone.start()
        phone.earbuds(listOf(Member.Earbuds("AA:BB:CC:DD:EE:FF", "AirPods Pro", "AirPods Pro 3", mapOf("irk" to "00112233445566778899aabbccddeeff"))))
        eventually("the key is in the garden") { phone.state.devices.any { it.details["irk"] != null } }
        // As the earbuds code describes them before it has read the key back.
        phone.earbuds(listOf(Member.Earbuds("AA:BB:CC:DD:EE:FF", "AirPods Pro", "AirPods Pro 3")))
        phone.earbuds(listOf(Member.Earbuds("AA:BB:CC:DD:EE:FF", "AirPods Pro", "AirPods Pro 3", mapOf("colour" to "6"))))
        eventually("the new detail is in") { phone.state.devices.any { it.details["colour"] == "6" } }
        val buds = phone.state.devices.single { it.kind == DeviceKind.EARBUDS }
        assertEquals("00112233445566778899aabbccddeeff", buds.details["irk"])
    }

    @Test
    fun `a Windows PC joins by showing a code, like a Mac`() {
        val phone = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        eventually("it knows it has no garden") { phone.state.inGarden == false }
        phone.start()
        val pc = Device("Desktop", DeviceKind.PC).open()
        eventually("the PC knows it has no garden") { pc.state.inGarden == false }
        val request = assertNotNull(JoinRequest.decode(pc.request()))
        assertEquals(DeviceKind.PC, request.device.kind)
        assertEquals(DeviceKind.PC, phone.admit(request).kind)
        eventually("each lists the other and they are linked") {
            pc.state.inGarden == true && pc.state.devices.size == 2 && phone.state.linked.size == 1 && pc.state.linked.size == 1
        }
        assertEquals(DeviceKind.PC, phone.state.devices.single { it.id == pc.state.selfId }.kind)
    }

    @Test
    fun `a Mac shows a code, a phone lets it in, and they link`() {
        val phone = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        phone.start()
        val mac = Device("Jeff's MacBook Pro", DeviceKind.MAC).open()
        eventually("the Mac knows it has no garden") { mac.state.inGarden == false }

        val code = mac.request()
        val admitted = phone.admit(assertNotNull(JoinRequest.decode(code)))
        assertEquals(DeviceKind.MAC, admitted.kind)

        eventually("the Mac is in, and both are linked") { mac.state.inGarden == true && mac.state.linked.size == 1 && phone.state.linked.size == 1 }
        assertEquals(setOf("Pixel 10 Pro", "Jeff's MacBook Pro"), mac.state.devices.map { it.name }.toSet())
        assertEquals(admitted.id, mac.state.selfId)
    }

    @Test
    fun `asking for a new code stops the old one working`() {
        val phone = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        phone.start()
        val mac = Device("Mac", DeviceKind.MAC).open()
        val old = mac.request()
        val fresh = mac.request()
        assertTrue(runCatching { phone.admit(JoinRequest.decode(old)!!) }.isFailure)
        phone.admit(JoinRequest.decode(fresh)!!)
        eventually("the Mac is in") { mac.state.inGarden == true }
    }

    @Test
    fun `the garden is still there after the app is closed and opened`() {
        val device = Device("Pixel 10 Pro", DeviceKind.PHONE)
        val before = device.open()
        before.start()
        before.earbuds(listOf(Member.Earbuds("AA:BB:CC:DD:EE:FF", "AirPods Pro", "AirPods Pro 3")))
        eventually("the earbuds are in") { before.state.devices.size == 2 }
        val id = before.state.selfId
        before.close()

        val after = device.open()
        eventually("the saved garden is read") { after.state.inGarden == true }
        assertEquals(id, after.state.selfId)
        assertEquals(2, after.state.devices.size)
    }

    @Test
    fun `a device taken out by another forgets the garden, and so does one that leaves`() {
        val first = Device("Pixel 10 Pro", DeviceKind.PHONE)
        val a = first.open()
        a.start()
        val second = Device("Pixel 6a", DeviceKind.PHONE)
        val b = second.open()
        b.join(Invite.decode(a.invite()!!)!!)
        eventually("linked") { a.state.linked.size == 1 && b.state.linked.size == 1 }

        a.remove(b.state.selfId)
        eventually("the removed phone forgets the garden") { b.state.inGarden == false }
        assertEquals(1, a.state.devices.size)
        assertTrue(second.folder.listFiles().orEmpty().none { it.name.startsWith("garden") })

        a.leave()
        assertEquals(false, a.state.inGarden)
        assertNull(a.invite())
        assertTrue(first.folder.listFiles().orEmpty().none { it.name.startsWith("garden") })
    }

    @Test
    fun `a feature hears members come and go and what they send, on its own channel`() {
        class Chat(val heard: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()) : Member.Feature {
            override val channel = 16
            override fun linked(member: String) { heard += "linked" }
            override fun unlinked(member: String) { heard += "unlinked" }
            override fun received(member: String, body: ByteArray) { heard += body.toString(Charsets.UTF_8) }
        }
        val a = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        a.start()
        val chatA = Chat().also(a::add)
        val b = Device("Mac", DeviceKind.MAC).open()
        val chatB = Chat().also(b::add)
        b.join(Invite.decode(a.invite()!!)!!)
        eventually("each feature hears of the link") { chatA.heard == listOf("linked") && chatB.heard == listOf("linked") }

        assertTrue(a.send(b.state.selfId, 16, "one".toByteArray()))
        assertEquals(setOf(a.state.selfId), b.sendAll(16, "two".toByteArray()))
        // Another feature's channel is not this one's business.
        a.send(b.state.selfId, 17, "elsewhere".toByteArray())
        eventually("each hears the other, and only on its channel") { chatB.heard == listOf("linked", "one") && chatA.heard == listOf("linked", "two") }

        // A feature added late (here, in place of the first) is told who is already here.
        val late = Chat().also(a::add)
        eventually("the late feature hears of the member already linked") { late.heard == listOf("linked") }

        b.close()
        eventually("and of its going") { late.heard.last() == "unlinked" }
        assertEquals(false, a.send(b.state.selfId, 16, "nobody".toByteArray()))
    }

    @Test
    fun `a feature hears of a device this one takes out, and that its link ended`() {
        class Watch : Member.Feature {
            override val channel = 17
            val heard: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
            val changes = java.util.concurrent.atomic.AtomicInteger()
            override fun linked(member: String) { heard += "linked" }
            override fun unlinked(member: String) { heard += "unlinked" }
            override fun devicesChanged() { changes.incrementAndGet() }
            override fun received(member: String, body: ByteArray) {}
        }
        val a = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        a.start()
        val watch = Watch().also(a::add)
        val b = Device("Pixel 6a", DeviceKind.PHONE).open()
        b.join(Invite.decode(a.invite()!!)!!)
        eventually("linked") { watch.heard == listOf("linked") && a.state.devices.size == 2 }
        val before = watch.changes.get()
        a.remove(b.state.selfId)
        eventually("the feature hears the list changed, and the link ended") { watch.changes.get() > before && watch.heard == listOf("linked", "unlinked") }
    }

    @Test
    fun `a Mac's picture of itself reaches the phones, and through them a device the Mac isn't linked to`() {
        // A PNG's signature and header (112 by 112), then made-up bytes.
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            java.nio.ByteBuffer.allocate(16).putInt(13).put("IHDR".toByteArray()).putInt(112).putInt(112).array() + ByteArray(2_000) { it.toByte() }
        fun pictures(device: Device, member: Member) = PictureShare(member, File(device.folder, "pictures")).also(member::add)

        val macDevice = Device("Mac", DeviceKind.MAC)
        val mac = macDevice.open()
        mac.start()
        val macPictures = pictures(macDevice, mac)
        macPictures.own(png)

        val phoneDevice = Device("Pixel 10 Pro", DeviceKind.PHONE)
        val phone = phoneDevice.open()
        val phonePictures = pictures(phoneDevice, phone)
        phone.join(Invite.decode(mac.invite()!!)!!)
        eventually("the phone has the Mac's picture") { phonePictures.file(mac.state.selfId)?.readBytes()?.contentEquals(png) == true }

        // A second phone that joins through the first, and is never linked to the Mac.
        mac.close()
        val lateDevice = Device("Pixel 6a", DeviceKind.PHONE)
        val late = lateDevice.open()
        val latePictures = pictures(lateDevice, late)
        late.join(Invite.decode(phone.invite()!!)!!)
        eventually("the late phone has it too") { latePictures.file(mac.state.selfId)?.readBytes()?.contentEquals(png) == true }

        // Something that isn't a picture, or is for a device nobody knows, is not kept.
        assertNull(latePictures.file("0000"))
    }

    @Test
    fun `a device that joined through another member is on the next key, whoever makes it`() {
        val aDevice = Device("Pixel 10 Pro", DeviceKind.PHONE)
        val a = aDevice.open()
        eventually("it knows it has no garden") { a.state.inGarden == false }
        a.start()
        val b = Device("MacBook Pro", DeviceKind.MAC).open()
        b.join(Invite.decode(a.invite()!!)!!)
        val d = Device("Pixel 6a", DeviceKind.PHONE).open()
        d.join(Invite.decode(a.invite()!!)!!)
        eventually("the Mac and the 6a are linked to the first") { a.state.linked.size == 2 }
        // A tablet scans the Mac's code: the first knows it by the Mac's proof.
        val c = Device("Pixel Tablet", DeviceKind.PHONE).open()
        c.join(Invite.decode(b.invite()!!)!!)
        val cId = c.state.selfId
        eventually("the first knows the tablet") { a.state.devices.any { it.id == cId } }
        val known = Garden.load(File(aDevice.folder, "garden.json").readText())!!
        assertEquals(b.state.selfId, known.keys.proofs().admissions.single { it.device == cId }.by)
        val before = a.state.keyId
        a.remove(d.state.selfId)
        eventually("the first makes a new key, and the tablet has it") { a.state.keyId != before && c.state.keyId == a.state.keyId }
        val made = Garden.load(File(aDevice.folder, "garden.json").readText())!!.keys.current
        assertTrue(cId in made.members!!)
    }

    @Test
    fun `members that never found each other link anyway - each says where it and the members it is linked to are`() {
        val a = Device("Pixel 10 Pro", DeviceKind.PHONE).open()
        eventually("it knows it has no garden") { a.state.inGarden == false }
        a.start()
        // These devices find nobody by themselves: each joins through the first, and links to it.
        val b = Device("MacBook Pro", DeviceKind.MAC).open()
        b.join(Invite.decode(a.invite()!!)!!)
        val c = Device("Desktop", DeviceKind.PC).open()
        c.join(Invite.decode(a.invite()!!)!!)
        eventually("each is linked to the two others") { listOf(a, b, c).all { it.state.linked.size == 2 } }
        assertEquals(LinkHealth.State.LINKED, b.state.health[c.state.selfId]?.state)
    }

    @Test
    fun `the garden says why a member isn't connected`() {
        val a = Device("Pixel 10 Pro", DeviceKind.PHONE).open().also { it.retryEveryMs = 200 }
        eventually("it knows it has no garden") { a.state.inGarden == false }
        a.start()
        val macDevice = Device("MacBook Pro", DeviceKind.MAC)
        val b = macDevice.open()
        b.join(Invite.decode(a.invite()!!)!!)
        eventually("linked") { a.state.linked.size == 1 }
        val bId = b.state.selfId
        assertEquals(LinkHealth.State.LINKED, a.state.health[bId]?.state)
        // The Mac goes away: called where it was, it doesn't answer.
        b.close()
        eventually("the phone can't reach it") { a.state.health[bId]?.state == LinkHealth.State.UNREACHABLE }
    }

    @Test
    fun `every other member says a device joined, and who let it in, and Remove takes it out`() {
        val a = Device("Jeff's MacBook Pro", DeviceKind.MAC).open()
        eventually("it knows it has no garden") { a.state.inGarden == false }
        a.start()
        val b = Device("Desktop", DeviceKind.PC).open()
        val heardB = dev.opengarden.core.activity.Activities().also { it.follow(b) }
        val heardA = dev.opengarden.core.activity.Activities().also { it.follow(a) }
        b.join(Invite.decode(a.invite()!!)!!)
        eventually("linked") { a.state.linked.size == 1 && b.state.linked.size == 1 }
        // The 6a joins through the Mac; the PC says so.
        val c = Device("Jeff's Pixel 6a", DeviceKind.PHONE).open()
        val heardC = dev.opengarden.core.activity.Activities().also { it.follow(c) }
        c.join(Invite.decode(a.invite()!!)!!)
        val cId = c.state.selfId
        eventually("the PC says the 6a joined") { heardB.current.any { it.key == "joined:$cId" } }
        val notice = heardB.current.single { it.key == "joined:$cId" }
        assertEquals("Jeff's Pixel 6a joined your garden", notice.title)
        assertEquals("Added by Jeff's MacBook Pro", notice.text)
        // Not the Mac, which let it in, and not the 6a, of the devices there before it.
        Thread.sleep(300)
        assertTrue(heardA.current.none { it.doing == dev.opengarden.core.activity.Doing.JOINED })
        assertTrue(heardC.current.none { it.doing == dev.opengarden.core.activity.Doing.JOINED })
        // Remove, on the PC: the 6a is out everywhere.
        heardB.stop("joined:$cId")
        eventually("the 6a has left the garden") { c.state.inGarden == false && a.state.devices.none { it.id == cId } }
    }

    @Test
    fun `a device first heard of as joined since is told of as let in by the member that did, once its proof arrives`() {
        val macDevice = Device("Jeff's MacBook Pro", DeviceKind.MAC)
        val mac = macDevice.open()
        eventually("it knows it has no garden") { mac.state.inGarden == false }
        mac.start()
        val pc = Device("Desktop", DeviceKind.PC).open()
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val feed = dev.opengarden.core.activity.Activities().also { feed ->
            feed.follow(pc)
            feed.listen { _, activity -> activity?.let { said += "${it.title} / ${it.text}" } }
        }
        pc.join(Invite.decode(mac.invite()!!)!!)
        val tabletDevice = Device("Pixel Tablet", DeviceKind.PHONE)
        val tablet = tabletDevice.open()
        tablet.join(Invite.decode(mac.invite()!!)!!)
        val tabletId = tablet.state.selfId
        eventually("the PC is linked to both") { pc.state.linked.size == 2 }
        // The tablet plays a member that took a new phone by its key (the older rule) before it saw
        // the phone's proof: its app is closed and its garden run by hand.
        tablet.close()
        eventually("the tablet is away") { tabletId !in pc.state.linked }
        val t = Garden.load(File(tabletDevice.folder, "garden.json").readText())!!
        val macCopy = Garden.load(File(macDevice.folder, "garden.json").readText())!!
        val phone = DeviceRecord(Registry.newDeviceId(), DeviceKind.PHONE, "Jeff's Pixel 10 Pro")
        val phoneIdentity = Identity.create()
        // The Mac let the phone in, by a code.
        val real = macCopy.keys.letIn(phone.id, phoneIdentity.publicKey, AdmissionProof.inviteId(Crypto.randomBytes(GardenKey.SIZE)))
        val now = t.keys.current
        val phoneGarden = Garden.welcomed(phone, t.registry.snapshot(), KeyEntry(now.generation, now.key, now.creator, now.members, now.signature, sealed = now.sealed), t.id, phoneIdentity, real)
        t.keys.vouch(phone.id, phoneIdentity.publicKey)
        t.registry.merge(phoneGarden.registry.snapshot())
        val node = Node(t).also { it.start() }
        try {
            assertTrue(node.connect(listOf("127.0.0.1"), pc.nodePort))
            eventually("the PC knows the phone, by the tablet's word") { pc.state.devices.any { it.id == phone.id } }
            Thread.sleep(500)
            // Then the Mac's proof reaches the tablet, and the PC.
            t.keys.learn(emptyList(), listOf(real))
            node.announceProofs()
            eventually("the PC says the phone joined, added by the Mac") {
                feed.current.any { it.key == "joined:${phone.id}" && it.text == "Added by Jeff's MacBook Pro" }
            }
            assertTrue(said.none { "older version" in it }, said.toString())
        } finally {
            node.close()
        }
    }
}
