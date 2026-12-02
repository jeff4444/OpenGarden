package dev.opengarden.core

import dev.opengarden.core.activity.follow
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Taking a device out for good: the garden moves to a new key, the removed device can't link
 * again or read the others' beacons, a member that was away comes back without scanning, and
 * a garden made by an older version moves over without anyone scanning again.
 */
class RekeyTest {
    private val members = CopyOnWriteArrayList<Member>()
    private val folders = CopyOnWriteArrayList<File>()
    private val closeables = CopyOnWriteArrayList<AutoCloseable>()
    private val here = listOf("127.0.0.1")
    private val lan = Lan()

    @AfterTest
    fun cleanUp() {
        members.forEach { runCatching { it.close() } }
        closeables.forEach { runCatching { it.close() } }
        folders.forEach { it.deleteRecursively() }
    }

    /**
     * A local network where devices find each other by the garden's name, as Bonjour does: each
     * that starts looking hears of those already there, and they of it.
     */
    private class Lan {
        private class Seen(val garden: String, val port: Int, val found: (String, List<String>, Int) -> Unit)
        private val devices = HashMap<String, Seen>()
        val names = CopyOnWriteArrayList<String>()

        @Synchronized
        fun look(garden: String, self: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery {
            names += garden
            val others = devices.filter { it.key != self && it.value.garden == garden }
            devices[self] = Seen(garden, port, found)
            for ((id, seen) in others) {
                found(id, listOf("127.0.0.1"), seen.port)
                seen.found(self, listOf("127.0.0.1"), port)
            }
            val lan = this
            return object : Member.Discovery {
                override fun known(): Map<String, Pair<List<String>, Int>> = synchronized(lan) {
                    devices.filter { it.key != self && it.value.garden == garden }.mapValues { listOf("127.0.0.1") to it.value.port }
                }
                override fun close() = synchronized(lan) { if (devices[self]?.port == port) devices.remove(self); Unit }
            }
        }
    }

    private inner class Device(val name: String, val kind: DeviceKind = DeviceKind.PHONE, val onLan: Boolean = true) : Member.Platform {
        override val folder: File = Files.createTempDirectory("garden").toFile().also { folders += it }
        override fun describe(id: String, joined: Long) = DeviceRecord(id = id, kind = kind, name = name, details = mapOf("joined" to joined.toString()))
        override fun addresses() = here
        override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery? =
            if (onLan) lan.look(gardenId, selfId, port, found) else null
        val file get() = File(folder, "garden.json")
        fun open() = Member(this).also {
            it.rekeyAfterMs = 100
            it.probationMs = 300
            // Quick, but not so quick that a busy machine's record outruns its proof.
            it.unprovenAfterMs = 2_000
            it.retryEveryMs = 300
            members += it
        }
    }

    /**
     * Waits for [check], for as long as a busy machine may need: several devices finding, linking,
     * proving and handing keys on, each step on threads of their own. [state] says how things stood
     * if it never happens.
     */
    private fun eventually(what: String, state: () -> String = { "" }, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < until) {
            if (check()) return
            Thread.sleep(20)
        }
        throw AssertionError("never happened: $what${state().let { if (it.isEmpty()) "" else "\n$it" }}")
    }

    /** How each of [members] stands, for a test that fails: its garden, key, links and why not. */
    private fun standing(vararg members: Member): String = members.joinToString("\n") { m ->
        val s = m.state
        "${s.self?.name}: garden ${m.gardenId}, key ${s.keyId}, linked ${s.linked.map { id -> s.devices.firstOrNull { it.id == id }?.name ?: id }}, " +
            "not linked ${s.health.filterValues { it.state != LinkHealth.State.LINKED }.map { (id, h) -> "${s.devices.firstOrNull { it.id == id }?.name ?: id} ${h.state} ${h.why ?: ""}".trim() }}"
    }

    private fun Member.port() = nodePort.also { check(it != 0) }

    /** A node run straight from a garden file, as a removed device that kept it could. */
    private fun keptNode(garden: Garden) = Node(garden).also { it.start(); closeables += it }

    /**
     * Whether [node] gets a link to the member at [port] that lasts. Its own end may think it is
     * linked for a moment: the member hears who it is only then, and closes the link if it refuses,
     * at once or after the probation a device it doesn't know has to show it was let in.
     */
    private fun lasts(node: Node, port: Int): Boolean {
        node.connect(here, port)
        // A device the member doesn't know is on probation (300 ms here) before it is turned away.
        Thread.sleep(800)
        return node.linked().isNotEmpty()
    }

    /** A phone that starts the garden, a Mac, and a phone that will be lost, all linked to each other. */
    private inner class Three {
        val phone = Device("Pixel 10 Pro")
        val mac = Device("MacBook Pro", DeviceKind.MAC)
        val lost = Device("Pixel 6a")
        val a = phone.open()
        val b: Member
        val r: Member

        init {
            eventually("the phone knows it has no garden") { a.state.inGarden == false }
            a.start()
            b = mac.open()
            b.join(Invite.decode(a.invite()!!)!!)
            r = lost.open()
            r.join(Invite.decode(a.invite()!!)!!)
            eventually("all three are linked to each other") { listOf(a, b, r).all { it.state.linked.size == 2 && it.state.devices.size == 3 } }
            eventually("each knows the others' identities") {
                listOf(a, b, r).all { m -> m.state.devices.all { it.details[Identity.DETAIL] != null } }
            }
        }
    }

    @Test
    fun `a removed device that kept the key can't link to anyone again`() {
        val g = Three()
        val before = g.a.state.keyId
        // The lost phone's garden as it stood: a thief could keep this and run it.
        val kept = assertNotNull(Garden.load(g.lost.file.readWhenFree()))
        val lostId = g.r.state.selfId

        g.a.remove(lostId)
        eventually("the lost phone, hearing of it, forgets the garden") { g.r.state.inGarden == false }
        eventually("the phone and the Mac are on a new key, still linked") {
            g.a.state.keyId != before && g.b.state.keyId == g.a.state.keyId && g.a.state.linked == setOf(g.b.state.selfId)
        }

        val thief = keptNode(kept)
        assertFalse(lasts(thief, g.a.port()))
        assertFalse(lasts(thief, g.b.port()))
        assertFalse(lostId in g.a.state.linked || lostId in g.b.state.linked)
        // Not as some new device on the old key either.
        val stranger = keptNode(Garden.open(kept.key, DeviceRecord(Registry.newDeviceId(), DeviceKind.PHONE, "New phone")))
        assertFalse(lasts(stranger, g.a.port()))
        assertEquals(2, g.a.state.devices.size)
    }

    @Test
    fun `after a removal the others' beacons can't be read with the old key`() {
        val g = Three()
        val buds = "AA:BB:CC:DD:EE:FF"
        val kept = assertNotNull(Garden.load(g.lost.file.readWhenFree()))
        val aId = g.a.state.selfId
        val busy = g.a.beacon(buds, Beacon.State.BUSY)!!
        assertEquals(aId to Beacon.State.BUSY, Beacon.table(kept.key, listOf(aId), buds)[busy])

        g.a.remove(g.r.state.selfId)
        eventually("the Mac has the new key") { g.b.state.keyId == g.a.state.keyId }
        val now = g.a.beacon(buds, Beacon.State.BUSY)!!
        assertNotEquals(busy, now)
        // The Mac hears the phone's new beacon; with the key it kept, the lost phone hears nothing it knows.
        assertEquals(aId to Beacon.State.BUSY, g.b.beacons(buds)[now])
        assertNull(Beacon.table(kept.key, listOf(aId), buds)[now])
        assertTrue(Beacon.State.entries.none { Beacon.table(kept.key, listOf(aId), buds).containsKey(g.a.beacon(buds, it)) })
    }

    @Test
    fun `a member that was away when a device was removed comes back without scanning`() {
        val g = Three()
        val before = g.a.state.keyId
        val macId = g.b.state.selfId
        g.b.close()
        eventually("the Mac is away") { g.a.state.linked == setOf(g.r.state.selfId) }

        g.a.remove(g.r.state.selfId)
        eventually("the phone is on a new key") { g.a.state.keyId != before }

        // The Mac wakes, still on the old key, and finds the phone on the network.
        val b = g.mac.open()
        eventually("the Mac links on the old key and is handed the new one") {
            b.state.linked == setOf(g.a.state.selfId) && b.state.keyId == g.a.state.keyId
        }
        assertEquals(macId, b.state.selfId)
        assertEquals(2, b.state.devices.size)
        // And it keeps the new key across a restart.
        b.close()
        val again = g.mac.open()
        eventually("it links again, on the new key") { again.state.linked == setOf(g.a.state.selfId) && again.state.keyId == g.a.state.keyId }
    }

    @Test
    fun `a removed device can't pass itself off as the member that was away`() {
        val g = Three()
        val macId = g.b.state.selfId
        val kept = assertNotNull(Garden.load(g.lost.file.readWhenFree()))
        g.b.close()
        g.a.remove(g.r.state.selfId)
        eventually("the phone is on a new key, alone") { g.a.state.linked.isEmpty() && g.a.state.keyId != kept.keys.current.id }

        // The thief says it is the Mac, which it knows is away: with the old key, but not the Mac's identity.
        val asMac = keptNode(Garden.open(kept.key, DeviceRecord(macId, DeviceKind.MAC, "MacBook Pro"), kept.registry.snapshot()))
        assertFalse(lasts(asMac, g.a.port()))

        // Nor as an older app, which proves no identity at all.
        val socket = Socket("127.0.0.1", g.a.port()).also { closeables += it }
        val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), kept.key, macId, initiator = true)
        channel.send(DeviceListSync.CHANNEL, DeviceListSync(kept.registry).hello())
        socket.soTimeout = 3_000
        assertTrue(runCatching { while (true) channel.receive() }.isFailure)
        assertTrue(g.a.state.linked.isEmpty())

        // The Mac itself still gets in.
        val b = g.mac.open()
        eventually("the real Mac links and has the new key") { b.state.keyId == g.a.state.keyId && g.a.state.linked == setOf(macId) }
    }

    @Test
    fun `devices join after a garden has moved to a new key, both ways, and link to everyone`() {
        val g = Three()
        g.a.remove(g.r.state.selfId)
        eventually("the phone and the Mac are on the new key") { g.b.state.keyId == g.a.state.keyId && g.a.state.keyId.isNotEmpty() }
        val gardenName = lan.names.first()

        // A phone scans the Mac's invite.
        val tabletDevice = Device("Pixel Tablet")
        val tablet = tabletDevice.open()
        tablet.join(Invite.decode(g.b.invite()!!)!!)
        eventually("the tablet is linked to both, on the garden's key") {
            tablet.state.linked == setOf(g.a.state.selfId, g.b.state.selfId) && tablet.state.keyId == g.a.state.keyId
        }
        assertEquals(gardenName, lan.names.last())

        // A PC shows a code, and the phone lets it in.
        val pc = Device("Desktop", DeviceKind.PC).open()
        eventually("the PC knows it has no garden") { pc.state.inGarden == false }
        g.a.admit(assertNotNull(JoinRequest.decode(pc.request())))
        eventually("the PC is linked to all three") {
            pc.state.linked == setOf(g.a.state.selfId, g.b.state.selfId, tablet.state.selfId) && pc.state.keyId == g.a.state.keyId
        }
        assertEquals(4, pc.state.devices.size)

        // Both are members of the new key: when the Mac removes the tablet, the PC follows the next key.
        val tabletKept = assertNotNull(Garden.load(tabletDevice.file.readWhenFree()))
        g.b.remove(tablet.state.selfId)
        eventually("the phone, the Mac and the PC are on a newer key") {
            setOf(g.a.state.keyId, g.b.state.keyId, pc.state.keyId).size == 1 && pc.state.keyId != tabletKept.keys.current.id
        }
        assertFalse(lasts(keptNode(tabletKept), pc.port()))
    }

    @Test
    fun `the 17 November garden converges by itself - one key, every pair linked, the PC with the new 6a`() {
        val g = Incident()
        val devices = listOf(
            g.pc to Device("Desktop", DeviceKind.PC), g.mac to Device("MacBook Pro", DeviceKind.MAC),
            g.tablet to Device("Pixel Tablet"), g.new10 to Device("Pixel 10 Pro"), g.new6a to Device("Pixel 6a"),
        )
        for ((garden, device) in devices) device.file.writeText(garden.save())
        val opened = devices.map { it.second.open() }
        val pc = opened[0]
        val new6a = g.new6a.selfId
        eventually("every device is on the garden's newest key and linked to the four others") {
            opened.all { it.state.keyId == g.gen4.id && it.state.linked.size == 4 }
        }
        assertTrue(new6a in pc.state.linked)
        // Nobody made another key to get there, and the PC keeps what it learnt.
        Thread.sleep(500)
        assertTrue(opened.all { it.state.keyId == g.gen4.id })
        val saved = Garden.load(devices[0].second.file.readWhenFree())!!
        assertEquals(g.gen4.id, saved.keys.current.id)
        assertEquals(g.members.map { it.selfId }.toSet(), saved.keys.members().keys)
    }

    /** [this] key, as a device handed it would hold it. */
    private fun KeyEntry.copy() = KeyEntry(generation, key, creator, members, signature, sealed = sealed)

    /** Whether every one of [devices]' saved gardens has [id] taken out. */
    private fun removedEverywhere(id: String, vararg devices: Device) =
        devices.all { d -> runCatching { Garden.load(d.file.readWhenFree())!!.registry.removed(id) }.getOrDefault(false) }

    @Test
    fun `a device that shows a forged proof of admission is turned away, and taken out on every member`() {
        val g = Three()
        val before = g.a.state.keyId
        val a = Garden.load(g.phone.file.readWhenFree())!!
        // A stranger that got hold of the garden's key (from a member that leaked it, say) says A
        // let it in, signing that itself.
        val strangerId = Registry.newDeviceId()
        val identity = Identity.create()
        val forged = AdmissionProof(a.id, strangerId, identity.publicKey, "made up", System.currentTimeMillis(), a.selfId).signed(identity)
        val stranger = Garden.welcomed(DeviceRecord(strangerId, DeviceKind.PHONE, "Stranger"), a.registry.snapshot(), a.keys.current.copy(), a.id, identity, forged)
        assertFalse(lasts(keptNode(stranger), g.a.port()))
        assertFalse(strangerId in g.a.state.linked)
        eventually("every member has taken it out") { removedEverywhere(strangerId, g.phone, g.mac, g.lost) }
        eventually("and the garden moves to a key it never held") { g.a.state.keyId != before && g.b.state.keyId == g.a.state.keyId }
    }

    @Test
    fun `a device that got in through one member without a proof is taken out on every member, that one included`() {
        val g = Three()
        val before = g.a.state.keyId
        // The lost phone plays a member that let a device in as 1.0.0-beta.3 did, without a proof:
        // its app is closed, and its garden run by hand.
        val rId = g.r.state.selfId
        g.r.close()
        eventually("the lost phone is away") { rId !in g.a.state.linked && rId !in g.b.state.linked }
        val r = Garden.load(g.lost.file.readWhenFree())!!
        val rNode = keptNode(r)
        val sneakId = Registry.newDeviceId()
        val identity = Identity.create()
        val sneak = Garden.welcomed(DeviceRecord(sneakId, DeviceKind.PHONE, "Sneaky phone"), r.registry.snapshot(), r.keys.current.copy(), r.id, identity)
        r.keys.takeAsJoined(sneakId, identity.publicKey)
        val sneakNode = keptNode(sneak)
        assertTrue(sneakNode.connect(here, rNode.port))
        eventually("the lost phone has its record") { r.registry.find(sneakId) != null }
        // The lost phone links to the others again, and passes the record on.
        assertTrue(rNode.connect(here, g.a.port()))
        assertTrue(rNode.connect(here, g.b.port()))
        eventually("every member takes it out, the one it reached too") { removedEverywhere(sneakId, g.phone, g.mac) && r.registry.removed(sneakId) }
        eventually("that one ends its link") { sneakId !in rNode.linked() }
        eventually("the garden moves to a key it never held") { g.a.state.keyId != before && g.b.state.keyId == g.a.state.keyId }
        assertTrue(sneakId !in g.a.state.devices.map { it.id })
    }

    /** Two gardens on one network: a phone that starts one with earbuds, a Mac and a PC; and a phone that starts another, and a tablet. */
    private inner class TwoGardens {
        val pcDevice = Device("Desktop", DeviceKind.PC)
        val macDevice = Device("MacBook Pro", DeviceKind.MAC)
        val p1 = Device("Pixel 10 Pro").open()
        val mac = macDevice.open()
        val pc = pcDevice.open()
        val p2 = Device("Pixel 6a").open()
        val tablet = Device("Pixel Tablet").open()

        init {
            eventually("the phones know they have no garden") { p1.state.inGarden == false && p2.state.inGarden == false }
            p1.start()
            p1.earbuds(listOf(Member.Earbuds("AA:BB:CC:DD:EE:FF", "AirPods Pro", "AirPods Pro 3")))
            mac.join(Invite.decode(p1.invite()!!)!!)
            pc.join(Invite.decode(p1.invite()!!)!!)
            p2.start()
            tablet.join(Invite.decode(p2.invite()!!)!!)
            eventually("each garden is linked within itself") {
                listOf(p1, mac, pc).all { it.state.linked.size == 2 } && p2.state.linked.size == 1 && tablet.state.linked.size == 1
            }
        }
    }

    @Test
    fun `two gardens on one network stay apart, and a look at the other's devices changes nothing`() {
        val g = TwoGardens()
        Thread.sleep(800)
        assertTrue(listOf(g.p1, g.mac, g.pc).all { it.state.linked.none { id -> id == g.p2.state.selfId || id == g.tablet.state.selfId } })
        assertEquals(2, g.p2.state.devices.size)
        assertNotEquals(g.p1.gardenId, g.p2.gardenId)
        // The Pixel 10 Pro scans the 6a's code: it sees the other garden's devices, and that's all.
        val code = Invite.decode(g.p2.invite()!!)!!
        val preview = g.p1.peek(code)
        assertEquals(setOf("Pixel 6a", "Pixel Tablet"), preview.devices.map { it.name }.toSet())
        assertEquals(g.p2.gardenId, preview.gardenId)
        Thread.sleep(500)
        assertEquals(2, g.p2.state.devices.size)
        assertEquals(4, g.p1.state.devices.size)
        assertNotEquals(g.p1.gardenId, g.p2.gardenId)
        // And the code is still good: the person may say yes after looking.
        g.p1.merge(code)
        eventually("the two gardens are one") { g.p2.state.devices.size == 6 }
    }

    @Test
    fun `two gardens merge with the person's consent - every device in one garden, the earbuds too, and one that was away follows when back`() {
        val g = TwoGardens()
        val old = g.p1.gardenId
        val pcId = g.pc.state.selfId
        // The PC is away while it happens.
        g.pc.close()
        eventually("the PC is away") { pcId !in g.p1.state.linked && pcId !in g.mac.state.linked }
        g.p1.merge(Invite.decode(g.p2.invite()!!)!!)
        val four = listOf(g.p1, g.mac, g.p2, g.tablet)
        eventually("the phone and the Mac are in the 6a's garden, all four linked, on one key", { standing(*four.toTypedArray()) }) {
            four.all { it.gardenId == g.p2.gardenId && it.state.linked.size == 3 } && four.map { it.state.keyId }.toSet().size == 1
        }
        eventually("the earbuds came along", { standing(g.p2) }) { g.p2.state.devices.any { it.kind == DeviceKind.EARBUDS && it.name == "AirPods Pro" } }
        // Everyone keeps its id: the 6a's garden lists the PC too, waiting for it.
        assertTrue(g.p2.state.devices.any { it.id == pcId })
        // The PC comes back, still in the old garden, and follows, saying so.
        val pc = g.pcDevice.open()
        val said = dev.opengarden.core.activity.Activities()
        said.follow(pc)
        eventually("the PC follows, and links to everyone", { standing(pc, *four.toTypedArray()) }) { pc.gardenId == g.p2.gardenId && pc.state.linked.size == 4 }
        eventually("the PC says its garden was merged, by whom, and with what", { said.current.map { "${it.title} / ${it.text}" }.toString() }) {
            said.current.any { it.doing == dev.opengarden.core.activity.Doing.MERGED && it.title.endsWith("by Pixel 10 Pro") && it.text == "It now has Pixel 6a and Pixel Tablet too" }
        }
        // Nobody is left in the old garden.
        assertTrue((four + pc).none { it.gardenId == old })
        // The PC saves its garden a moment after it follows: read until the old key shows as retired
        // (a PC under load, 2 Dec: read too soon, it held no retired key yet, twice in three runs).
        val retired = { runCatching { Garden.load(g.pcDevice.file.readWhenFree())!!.keys.retired() }.getOrDefault(emptySet()) }
        eventually("the PC's saved garden keeps the old key as retired", { "saved: ${retired()}" }) { retired() == setOf(old) }
    }

    @Test
    fun `a computer already in a garden merges it into another by showing a code`() {
        val g = TwoGardens()
        val old = g.mac.gardenId
        val code = g.mac.requestMerge()
        g.p2.admit(assertNotNull(JoinRequest.decode(code)))
        val all = listOf(g.p1, g.mac, g.pc, g.p2, g.tablet)
        eventually("every device is in the 6a's garden, all linked") { all.all { it.gardenId == g.p2.gardenId && it.state.linked.size == 4 } }
        assertTrue(all.none { it.gardenId == old })
    }

    /** Jeff's garden of the evening of 17 November: the 6a, the Mac and the PC; and a lone Test Garden Mac's garden. */
    private inner class Evening {
        val sixADevice = Device("Jeff's Pixel 6a")
        val macDevice = Device("MacBook Pro", DeviceKind.MAC)
        val pcDevice = Device("Desktop", DeviceKind.PC)
        val testMac = Device("Test Garden Mac", DeviceKind.MAC).open()
        val sixA = sixADevice.open()
        var mac = macDevice.open()
        var pc = pcDevice.open()

        init {
            eventually("they know they have no garden") { testMac.state.inGarden == false && sixA.state.inGarden == false }
            testMac.start()
            sixA.start()
            mac.join(Invite.decode(sixA.invite()!!)!!)
            pc.join(Invite.decode(sixA.invite()!!)!!)
            eventually("Jeff's garden is linked") { listOf(sixA, mac, pc).all { it.state.linked.size == 2 } }
            // The 6a scans the Test Garden Mac's code, and Jeff says yes: his garden goes into it.
            sixA.merge(Invite.decode(testMac.invite()!!)!!)
            val all = listOf(testMac, sixA, mac, pc)
            eventually("all four are in the Test Garden Mac's garden, linked", { standing(*all.toTypedArray()) }) {
                all.all { it.gardenId == testMac.gardenId && it.state.linked.size == 3 }
            }
        }

        val jeffs get() = listOf(sixA, mac, pc)
        val ids get() = jeffs.map { it.state.selfId }.toSet()
    }

    @Test
    fun `a garden merged into a lone Mac's, then that Mac removed - one key listing everyone, and nobody taken out`() {
        val g = Evening()
        val testMacId = g.testMac.state.selfId
        val ids = g.ids
        g.sixA.remove(testMacId)
        eventually("the three are on one key that lists them all, linked to each other", { standing(*g.jeffs.toTypedArray()) }) {
            g.jeffs.all { it.state.linked == ids - it.state.selfId } && g.jeffs.map { it.state.keyId }.toSet().size == 1 &&
                listOf(g.sixADevice, g.macDevice, g.pcDevice).all { d -> Garden.load(d.file.readWhenFree())!!.keys.current.members!!.keys == ids }
        }
        // Longer than a device waits before taking out one nobody can show was let in.
        Thread.sleep(3_000)
        for (d in listOf(g.sixADevice, g.macDevice, g.pcDevice)) {
            val saved = Garden.load(d.file.readWhenFree())!!
            assertEquals(ids, saved.registry.devices().filter { it.kind != DeviceKind.EARBUDS }.map { it.id }.toSet())
            assertTrue(ids.none { saved.registry.removed(it) })
        }
        assertEquals(1, g.jeffs.map { it.state.keyId }.toSet().size)
    }

    @Test
    fun `the computers that took everyone out for want of proof heal, with this build, from what they hold`() {
        val g = Evening()
        val testMacId = g.testMac.state.selfId
        val ids = g.ids
        val sixAId = g.sixA.state.selfId
        // The computers are closed; the 6a removes the Test Garden Mac.
        g.mac.close()
        g.pc.close()
        g.sixA.remove(testMacId)
        eventually("the 6a has moved to a new key") { Garden.load(g.sixADevice.file.readWhenFree())!!.keys.current.creator == sixAId }
        g.testMac.close()
        // As the computers' files were left by the build before this fix: each heard of the removal,
        // made a key of its own that lists only itself, took every other member out for want of
        // proof, and saved without the proofs of the devices it took out.
        val removal = Garden.load(g.sixADevice.file.readWhenFree())!!.registry.snapshot().single { it.id == testMacId }
        for (d in listOf(g.macDevice, g.pcDevice)) {
            val garden = Garden.load(d.file.readWhenFree())!!
            garden.registry.restore(listOf(removal))
            val alone = KeyEntry(garden.keys.current.generation + 1, GardenKey.create(), garden.selfId, sortedMapOf(garden.selfId to garden.identity.publicKey), null)
            val signed = KeyEntry(alone.generation, alone.key, alone.creator, alone.members, garden.identity.sign(GardenKeys.signed(garden.id, alone.public(garden.id))).toBase64Url())
            assertTrue(garden.keys.offer(garden.keys.gift().copy(chain = listOf(signed.saved()))))
            for (record in garden.registry.devices().filter { it.kind != DeviceKind.EARBUDS && it.id != garden.selfId }) {
                garden.registry.refuse(record.id, record.kind, record.name, mapOf(Removal.UP_TO to "1", Removal.WHY to Removal.UNPROVEN))
            }
            d.file.writeText(asBefore(garden.save()))
            java.io.File(d.folder, "garden-keys.json").delete()
            assertTrue((ids - garden.selfId).all { Garden.load(asBefore(garden.save()))!!.registry.removed(it) || it in Garden.load(asBefore(garden.save()))!!.keys.members() })
        }
        // Started again on this build, the 6a first: the computers drop the removals they can see
        // were wrong, know everyone again by the merge's consent, and end on one key listing all three.
        g.mac = g.macDevice.open()
        g.pc = g.pcDevice.open()
        eventually("the three are linked again, on one key that lists them all", { standing(*g.jeffs.toTypedArray()) }) {
            g.jeffs.all { it.state.linked == ids - it.state.selfId } && g.jeffs.map { it.state.keyId }.toSet().size == 1 &&
                listOf(g.sixADevice, g.macDevice, g.pcDevice).all { d -> Garden.load(d.file.readWhenFree())!!.keys.current.members!!.keys == ids }
        }
        Thread.sleep(3_000)
        for (d in listOf(g.sixADevice, g.macDevice, g.pcDevice)) {
            val saved = Garden.load(d.file.readWhenFree())!!
            assertTrue(ids.none { saved.registry.removed(it) }, "${d.name} holds a removal of a member")
        }
    }

    /** A garden file as the build before the fix wrote it: no proofs of devices taken out, no notes of who signed a merge. */
    private fun asBefore(text: String): String {
        val json = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject.toMutableMap()
        val proofs = json["proofs"]!!.jsonObject.toMutableMap()
        proofs["admissions"] = kotlinx.serialization.json.JsonArray(emptyList())
        proofs.remove("once")
        proofs["retired"] = kotlinx.serialization.json.JsonArray(proofs["retired"]!!.jsonArray.map { r -> kotlinx.serialization.json.JsonObject(r.jsonObject - "byKey") })
        json["proofs"] = kotlinx.serialization.json.JsonObject(proofs)
        return kotlinx.serialization.json.JsonObject(json).toString()
    }

    @Test
    fun `a device that leaves is shut out too, by whoever is left`() {
        val g = Three()
        val before = g.a.state.keyId
        val kept = assertNotNull(Garden.load(g.lost.file.readWhenFree()))
        g.r.leave()
        eventually("the phone and the Mac move to a new key") { g.a.state.keyId != before && g.a.state.keyId == g.b.state.keyId }
        assertFalse(lasts(keptNode(kept), g.a.port()))
    }

    /**
     * An older app, as it behaves on the wire: the version-1 opening with no identity, then the
     * device list on channel 1, and nothing else.
     */
    private inner class OlderApp(val key: GardenKey, val id: String = Registry.newDeviceId()) {
        val registry = Registry(id).also { it.put(DeviceRecord(id, DeviceKind.PHONE, "Old phone")) }
        private val sync = DeviceListSync(registry)
        private val server = Listening.on().also { closeables += it }
        val port get() = server.localPort
        val heard = CopyOnWriteArrayList<Int>()

        fun listen() = thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { serve(socket, initiator = false) }
            }
        }

        fun dial(port: Int) = thread(isDaemon = true) { serve(Socket("127.0.0.1", port).also { closeables += it }, initiator = true) }

        private fun serve(socket: Socket, initiator: Boolean) {
            runCatching {
                val channel = SecureChannel.open(socket.getInputStream(), socket.getOutputStream(), key, id, initiator)
                channel.send(DeviceListSync.CHANNEL, sync.hello())
                while (true) {
                    val frame = channel.receive()
                    heard += frame.channel
                    if (frame.channel == DeviceListSync.CHANNEL) sync.received(frame.body).reply?.let { channel.send(DeviceListSync.CHANNEL, it) }
                }
            }
            runCatching { socket.close() }
        }
    }

    /** What an older version wrote: no identity, no list of keys. */
    private fun oldFile(key: GardenKey, selfId: String, registry: Registry) =
        """{"v":1,"key":"${key.export().toBase64Url()}","selfId":"$selfId","records":${registry.encode()}}"""

    @Test
    fun `a garden saved by an older version opens, makes its identity, and keeps its name`() {
        val key = GardenKey.create()
        val id = Registry.newDeviceId()
        val registry = Registry(id).also { it.put(DeviceRecord(id, DeviceKind.PHONE, "Pixel 10 Pro")) }
        val garden = assertNotNull(Garden.load(oldFile(key, id, registry)))
        assertEquals(key, garden.key)
        assertEquals(key.id, garden.id)
        assertEquals(0, garden.keys.current.generation)
        assertEquals(garden.identity.publicKey, garden.self!!.details[Identity.DETAIL])
        // Saved and opened again, it is the same identity.
        val again = assertNotNull(Garden.load(garden.save()))
        assertEquals(garden.identity.publicKey, again.identity.publicKey)
        assertEquals(garden.id, again.id)
        assertEquals(garden.registry.digest(), again.registry.digest())
    }

    @Test
    fun `a garden from an older version - its app from before identities is refused, and the updated devices move to a key no invite showed`() {
        // A garden made by older versions: a phone, a Mac on 1.0.0-beta.2 (an identity, but it
        // doesn't sign), an old phone from before identities that never updated, and a tablet
        // taken out long ago.
        val key = GardenKey.create()
        val phone = Device("Pixel 10 Pro")
        val mac = Device("MacBook Pro", DeviceKind.MAC)
        val old = OlderApp(key)
        val phoneId = Registry.newDeviceId()
        val macId = Registry.newDeviceId()
        val tabletId = Registry.newDeviceId()
        val macGarden = Garden.open(key, DeviceRecord(macId, DeviceKind.MAC, "MacBook Pro"))
        val beta2 = macGarden.self!!.let { it.copy(features = emptySet(), sig = null, updatedAt = it.updatedAt + 1) }
        val list = Registry(phoneId).apply {
            put(DeviceRecord(phoneId, DeviceKind.PHONE, "Pixel 10 Pro"))
            restore(listOf(beta2))
            put(DeviceRecord(tabletId, DeviceKind.PHONE, "Pixel Tablet"))
            remove(tabletId)
        }
        list.merge(old.registry.snapshot())
        old.registry.merge(list.snapshot())
        phone.file.writeText(oldFile(key, phoneId, list))
        macGarden.registry.restore(list.snapshot())
        mac.file.writeText(macGarden.save())

        // The phone updates. The old phone, which can't say who it is, is never let in, whoever calls.
        val a = phone.open()
        eventually("the phone opens its garden") { a.state.inGarden == true }
        old.listen()
        old.dial(a.port())
        Thread.sleep(500)
        assertFalse(old.id in a.state.linked)
        assertTrue(old.id in a.state.outdated)
        // While the old phone is in the list, the garden keeps its key, for the old phone to
        // follow once updated (the tablet taken out long ago waits too).
        assertEquals(key.derive("key id", 8).toHex(), a.state.keyId)

        // The Mac updates and links on that key.
        val b = mac.open()
        eventually("the Mac links to the phone") { macId in a.state.linked && phoneId in b.state.linked }
        // The old phone is taken out (it was replaced): the garden moves at last, and, since both
        // devices now sign, to a key no older version had. Its name stays.
        a.remove(old.id)
        eventually("the phone and the Mac move to a sealed key") {
            a.state.keyId != key.derive("key id", 8).toHex() && a.state.keyId == b.state.keyId &&
                Garden.load(phone.file.readWhenFree())!!.keys.current.sealed
        }
        val sealed = a.state.keyId
        assertTrue(a.state.outdated.isEmpty())
        assertEquals(key.id, Garden.load(phone.file.readWhenFree())!!.id)
        assertEquals(key.id, Garden.load(mac.file.readWhenFree())!!.id)
        assertTrue(lan.names.all { it == key.id })
        Thread.sleep(500)
        assertEquals(sealed, a.state.keyId)
        assertEquals(sealed, b.state.keyId)
        // Anyone holding the old key (a photo of an old invite, the long-removed tablet) can't link with it.
        val stale = OlderApp(key, old.id)
        stale.dial(a.port())
        Thread.sleep(500)
        assertFalse(old.id in a.state.linked)
        assertFalse(lasts(keptNode(Garden.open(key, DeviceRecord(tabletId, DeviceKind.PHONE, "Pixel Tablet"))), a.port()))
        assertFalse(lasts(keptNode(Garden.open(key, DeviceRecord(Registry.newDeviceId(), DeviceKind.PHONE, "Someone's phone"))), a.port()))
    }

    @Test
    fun `a device moved to an older app and back keeps its identity and the garden's keys`() {
        val g = Three()
        g.a.remove(g.r.state.selfId)
        eventually("the Mac is on the new key") { g.b.state.keyId == g.a.state.keyId && g.a.state.keyId.isNotEmpty() }
        val before = Garden.load(g.mac.file.readWhenFree())!!
        g.b.close()
        // The older app read the garden file and wrote it back with only what it knows.
        g.mac.file.writeText(oldFile(before.key, before.selfId, before.registry))
        assertNull(Garden.load(g.mac.file.readWhenFree())!!.keys.current.members)

        val b = g.mac.open()
        eventually("the Mac, updated again, links on the same key") { b.state.linked == setOf(g.a.state.selfId) && b.state.keyId == g.a.state.keyId }
        val after = Garden.load(g.mac.file.readWhenFree())!!
        assertEquals(before.identity.publicKey, after.identity.publicKey)
        assertEquals(before.id, after.id)
        assertEquals(1, after.keys.current.generation)
    }

    @Test
    fun `an app from before identities isn't linked to, whichever end calls`() {
        val key = GardenKey.create()
        val old = OlderApp(key)
        old.listen()
        val node = Node(Garden.open(key, DeviceRecord(Registry.newDeviceId(), DeviceKind.MAC, "Mac"))).also { it.start(); closeables += it }
        assertFalse(node.connect(here, old.port))
        old.dial(node.port)
        Thread.sleep(300)
        assertTrue(node.linked().isEmpty())
    }
}

/**
 * Reads a garden file a member may be replacing at that moment. Windows refuses to open a file
 * while it is being moved into place (a sharing violation), so it is tried again for a short while.
 */
private fun File.readWhenFree(): String {
    repeat(40) {
        try {
            return readText()
        } catch (e: java.io.IOException) {
            Thread.sleep(50)
        }
    }
    return readText()
}
