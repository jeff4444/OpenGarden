package dev.opengarden.core

import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeTest {
    private val nodes = ArrayList<Node>()

    @AfterTest
    fun stop() = nodes.forEach { it.close() }

    private fun device(name: String, kind: DeviceKind = DeviceKind.PHONE) =
        DeviceRecord(id = Registry.newDeviceId(), kind = kind, name = name)

    private class Seen : Node.Events {
        val changed = CopyOnWriteArrayList<DeviceRecord>()
        val frames = CopyOnWriteArrayList<Triple<String, Int, String>>()
        override fun devicesChanged(changed: List<DeviceRecord>) { this.changed += changed }
        override fun received(from: String, channel: Int, body: ByteArray) { frames += Triple(from, channel, body.toString(Charsets.UTF_8)) }
    }

    private fun node(garden: Garden, events: Node.Events = object : Node.Events {}) =
        Node(garden, events).also { it.start(); nodes += it }

    private fun eventually(what: String, timeoutMs: Long = 5_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (check()) return
            Thread.sleep(20)
        }
        throw AssertionError("never happened: $what")
    }

    private val here = listOf("127.0.0.1")

    @Test
    fun `a device that scanned an invite links and both end up with the same list`() {
        // A garden made before proofs of admission, whose codes held the garden key.
        val first = Garden.open(GardenKey.create(), device("Pixel 10 Pro"))
        first.registry.put(DeviceRecord(id = "AA:BB:CC:DD:EE:FF", kind = DeviceKind.EARBUDS, name = "AirPods Pro"))
        val a = node(first)

        val invite = Invite.decode(Invite.create(first.key, first.self!!, here, a.port).encode())!!
        val second = Garden.join(invite, device("Pixel 6a"))
        val b = node(second)

        assertTrue(b.connect(invite.hosts, invite.port))
        eventually("both lists hold three devices") {
            first.registry.devices().size == 3 && second.registry.devices().size == 3
        }
        assertEquals(first.registry.digest(), second.registry.digest())
        assertEquals(setOf(second.selfId), a.linked())
        assertEquals(setOf(first.selfId), b.linked())
    }

    @Test
    fun `a change made on one member reaches the others, through a member in between`() {
        val key = Garden.start(device("A"))
        val a = node(key)
        val gardenB = key.letIn(device("B"))
        val seenB = Seen()
        val b = node(gardenB, seenB)
        val gardenC = key.letIn(device("C"))
        val seenC = Seen()
        val c = node(gardenC, seenC)

        // A - B - C: A and C are not linked to each other.
        assertTrue(b.connect(here, a.port))
        assertTrue(c.connect(here, b.port))
        eventually("everyone knows everyone") { listOf(key, gardenB, gardenC).all { it.registry.devices().size == 3 } }

        val buds = key.registry.put(DeviceRecord(id = "11:22:33:44:55:66", kind = DeviceKind.EARBUDS, name = "Pixel Buds Pro 2"))
        a.announce(listOf(buds))
        eventually("C hears of the earbuds A added") { gardenC.registry.find(buds.id) != null }
        assertTrue(seenC.changed.any { it.id == buds.id })

        val gone = key.registry.remove(buds.id)!!
        a.announce(listOf(gone))
        eventually("and of their removal") { gardenC.registry.find(buds.id) == null }
    }

    @Test
    fun `two members that connect to each other at once keep one link`() {
        val first = Garden.start(device("A"))
        val second = first.letIn(device("B"))
        val a = node(first)
        val b = node(second)

        val t1 = Thread { a.connect(here, b.port) }
        val t2 = Thread { b.connect(here, a.port) }
        t1.start(); t2.start(); t1.join(); t2.join()

        eventually("each is linked to the other") { a.linked() == setOf(second.selfId) && b.linked() == setOf(first.selfId) }
        Thread.sleep(300)
        assertEquals(setOf(second.selfId), a.linked())
        assertEquals(setOf(first.selfId), b.linked())
        // The surviving link still carries frames both ways.
        val seenB = first.selfId
        assertTrue(a.send(second.selfId, 16, "hello".toByteArray()))
        assertTrue(b.send(seenB, 16, "hello back".toByteArray()))
    }

    @Test
    fun `a feature's frames reach the other member and nobody else`() {
        val first = Garden.start(device("A"))
        val second = first.letIn(device("B"))
        val seen = Seen()
        val a = node(first)
        val b = node(second, seen)
        assertTrue(a.connect(here, b.port))
        eventually("linked") { b.linked().isNotEmpty() }

        assertTrue(a.send(second.selfId, 16, "copied text".toByteArray()))
        eventually("the frame arrives") { seen.frames.isNotEmpty() }
        assertEquals(Triple(first.selfId, 16, "copied text"), seen.frames.single())
        assertFalse(a.send("00".repeat(16), 16, "to nobody".toByteArray()))
    }

    @Test
    fun `an address that doesn't answer is passed over for the next one found`() {
        // As on a Wi-Fi where two devices can't reach each other over IPv4 but can over IPv6,
        // which discovery gives after it: 192.0.2.1 is kept for documentation and never answers.
        val first = Garden.start(device("A"))
        val second = first.letIn(device("B"))
        val a = node(first)
        val b = node(second)
        a.found(second.selfId, listOf("192.0.2.1") + here, b.port)
        eventually("linked at the second address", timeoutMs = 10_000) { a.linked() == setOf(second.selfId) }
    }

    @Test
    fun `a stranger's garden is turned away`() {
        val mine = Garden.start(device("A"))
        val theirs = Garden.start(device("Stranger"))
        val a = node(mine)
        val s = node(theirs)

        assertFalse(s.connect(here, a.port))
        Thread.sleep(200)
        assertTrue(a.linked().isEmpty())
        assertEquals(1, mine.registry.devices().size)
    }

    @Test
    fun `a member that goes away is no longer linked, and links again when found`() {
        val first = Garden.start(device("A"))
        val second = first.letIn(device("B"))
        val a = node(first)
        val b = node(second)
        assertTrue(b.connect(here, a.port))
        eventually("linked") { a.linked().isNotEmpty() }

        b.close()
        eventually("A notices B has gone") { a.linked().isEmpty() }

        val again = node(second)
        a.found(second.selfId, here, again.port)
        eventually("linked again") { a.linked() == setOf(second.selfId) }
        // Being told twice about a member it is already linked to changes nothing.
        a.found(second.selfId, here, again.port)
        Thread.sleep(200)
        assertEquals(setOf(second.selfId), a.linked())
    }

    @Test
    fun `nothing listening is not an error`() {
        val port = ServerSocket(0).use { it.localPort }
        val a = node(Garden.start(device("A")))
        assertFalse(a.connect(here, port, timeoutMs = 300))
    }

    @Test
    fun `a new device that shows a code is let in by a member that scans it`() {
        val member = Garden.start(device("Pixel 10 Pro"))
        member.registry.put(DeviceRecord(id = "AA:BB:CC:DD:EE:FF", kind = DeviceKind.EARBUDS, name = "AirPods Pro"))
        val a = node(member)

        val mac = device("Jeff's MacBook Pro", DeviceKind.MAC)
        val waiting = Join.wait(mac, here)
        var joined: Join.Joined? = null
        val waiter = Thread { joined = waiting.await() }.also { it.start() }

        // The code travels by camera: only its text.
        val scanned = JoinRequest.decode(waiting.request.encode())!!
        val admitted = Join.admit(scanned, member, a.port)
        waiter.join(5_000)

        val result = assertNotNull(joined)
        assertEquals(mac.id, admitted.id)
        assertEquals(member.key, result.garden.key)
        assertEquals(mac.id, result.garden.selfId)
        assertEquals(3, result.garden.registry.devices().size)
        assertEquals(a.port, result.memberPort)

        // It can now link to the member like any other.
        val b = node(result.garden)
        assertTrue(b.connect(listOf(result.memberHost), result.memberPort))
        eventually("same list on both") { member.registry.digest() == result.garden.registry.digest() }
    }

    @Test
    fun `a code that was not scanned lets nobody in`() {
        val member = Garden.start(device("Pixel 10 Pro"))
        val waiting = Join.wait(device("Mac", DeviceKind.MAC), here)
        var joined: Join.Joined? = null
        val waiter = Thread { runCatching { joined = waiting.await() } }.also { it.start() }

        // Someone who knows where the new device is, but never saw its code.
        val guess = JoinRequest.create(waiting.request.device, here, waiting.request.port)
        runCatching { Join.admit(guess, member, 1, timeoutMs = 500) }
        Thread.sleep(200)
        assertNull(joined)
        assertNull(member.registry.find(waiting.request.device.id))

        waiting.close()
        waiter.join(2_000)
        assertFalse(waiter.isAlive)
    }

    @Test
    fun `a link turned away says why, at both ends`() {
        val first = Garden.start(device("A"))
        val second = first.letIn(device("B"))
        first.remove(second.selfId)
        val a = node(first)
        val b = node(second)
        // B doesn't know it was taken out: it calls, and is turned away.
        b.connect(here, a.port)
        eventually("A says it turned B away, as removed") {
            a.health(second.selfId).let { it.state == LinkHealth.State.REFUSED_HERE && it.why == Refusal.REMOVED }
        }
        eventually("B says A turned it away, and why") {
            b.health(first.selfId).let { it.state == LinkHealth.State.REFUSED_THERE && it.why == Refusal.REMOVED }
        }
        assertTrue(a.linked().isEmpty())
        // Somewhere nothing answers.
        val nobody = ServerSocket(0).use { it.localPort }
        val c = node(first.letIn(device("C")))
        val d = first.letIn(device("D"))
        c.found(d.selfId, here, nobody)
        eventually("C can't reach D") { c.health(d.selfId).state == LinkHealth.State.UNREACHABLE }
    }

    @Test
    fun `under test every listener is on the loopback alone, so another program on this computer can't take its connections`() {
        assertTrue(Listening.loopbackOnly)
        Listening.on(Node.DEFAULT_PORT).use { assertTrue(it.inetAddress.isLoopbackAddress) }
        val a = node(Garden.start(device("A")))
        assertTrue(a.port != 0)
    }
}
