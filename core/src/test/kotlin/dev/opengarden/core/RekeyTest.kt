package dev.opengarden.core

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
        fun open() = Member(this).also { it.rekeyAfterMs = 100; members += it }
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < until) {
            if (check()) return
            Thread.sleep(20)
        }
        throw AssertionError("never happened: $what")
    }

    private fun Member.port() = nodePort.also { check(it != 0) }

    /** A node run straight from a garden file, as a removed device that kept it could. */
    private fun keptNode(garden: Garden) = Node(garden).also { it.start(); closeables += it }

    /**
     * Whether [node] gets a link to the member at [port] that lasts. Its own end may think it is
     * linked for a moment: the member hears who it is only then, and closes the link if it refuses.
     */
    private fun lasts(node: Node, port: Int): Boolean {
        node.connect(here, port)
        Thread.sleep(300)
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
        private val server = ServerSocket(0).also { closeables += it }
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
