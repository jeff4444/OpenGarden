package dev.opengarden.core

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SecureChannelTest {
    /** Two ends of a connection, as a pair of pipes. */
    private class Wire {
        val aToB = PipedOutputStream()
        val bFromA = PipedInputStream(aToB, 4 shl 20)
        val bToA = PipedOutputStream()
        val aFromB = PipedInputStream(bToA, 4 shl 20)
    }

    private fun <T> both(a: () -> T, b: () -> T): Pair<Result<T>, Result<T>> {
        val fa = CompletableFuture.supplyAsync { runCatching(a) }
        val fb = CompletableFuture.supplyAsync { runCatching(b) }
        return fa.get(10, TimeUnit.SECONDS) to fb.get(10, TimeUnit.SECONDS)
    }

    private val alice = Registry.newDeviceId()
    private val bob = Registry.newDeviceId()

    private fun connect(aliceKey: GardenKey, bobKey: GardenKey, wire: Wire = Wire()) = both(
        { SecureChannel.open(wire.aFromB, wire.aToB, aliceKey, alice, initiator = true) },
        { SecureChannel.open(wire.bFromA, wire.bToA, bobKey, bob, initiator = false) },
    )

    @Test
    fun membersOfTheSameGardenCanTalkBothWays() {
        val garden = GardenKey.create()
        val (a, b) = connect(garden, garden)
        val ac = a.getOrThrow()
        val bc = b.getOrThrow()
        assertEquals(bob, ac.peerId)
        assertEquals(alice, bc.peerId)

        ac.send(3, "copied on the phone".toByteArray())
        bc.send(4, "taking the AirPods".toByteArray())
        val atB = bc.receive()
        val atA = ac.receive()
        assertEquals(3, atB.channel)
        assertContentEquals("copied on the phone".toByteArray(), atB.body)
        assertEquals(4, atA.channel)
        assertContentEquals("taking the AirPods".toByteArray(), atA.body)
    }

    @Test
    fun aLargeFrameArrivesWhole() {
        val garden = GardenKey.create()
        val (a, b) = connect(garden, garden)
        val body = Crypto.randomBytes(SecureChannel.MAX_BODY)
        a.getOrThrow().send(9, body)
        assertContentEquals(body, b.getOrThrow().receive().body)
        assertFailsWith<IllegalArgumentException> { a.getOrThrow().send(9, ByteArray(SecureChannel.MAX_BODY + 1)) }
    }

    @Test
    fun aDeviceFromAnotherGardenIsTurnedAway() {
        val (a, b) = connect(GardenKey.create(), GardenKey.create())
        assertTrue(a.exceptionOrNull() is NotInGardenException)
        assertTrue(b.exceptionOrNull() is NotInGardenException)
    }

    @Test
    fun somethingThatIsNotOpenGardenIsTurnedAway() {
        val wire = Wire()
        val result = both(
            { SecureChannel.open(wire.aFromB, wire.aToB, GardenKey.create(), alice, initiator = true) },
            {
                wire.bToA.write("GET / HTTP/1.1\r\nHost: example\r\n\r\n".toByteArray() + ByteArray(64))
                wire.bToA.flush()
                throw IllegalStateException("not a member")
            },
        )
        assertTrue(result.first.exceptionOrNull() is NotInGardenException)
    }

    @Test
    fun aFrameChangedOnTheWayIsRejected() {
        val garden = GardenKey.create()
        // A man in the middle: bob's frames reach alice through a pipe we can tamper with.
        val wire = Wire()
        val tamperedOut = PipedOutputStream()
        val tamperedIn = PipedInputStream(tamperedOut, 1 shl 16)
        val (a, b) = both(
            { SecureChannel.open(wire.aFromB, wire.aToB, garden, alice, initiator = true) },
            { SecureChannel.open(wire.bFromA, wire.bToA, garden, bob, initiator = false) },
        )
        val ac = a.getOrThrow()
        b.getOrThrow().send(1, "genuine".toByteArray())
        // Read bob's frame off the wire, flip one bit, and check alice's keys refuse it.
        val length = java.io.DataInputStream(wire.aFromB).readInt()
        val sealed = ByteArray(length).also { java.io.DataInputStream(wire.aFromB).readFully(it) }
        sealed[5] = (sealed[5].toInt() xor 0x10).toByte()
        java.io.DataOutputStream(tamperedOut).apply { writeInt(length); write(sealed); flush() }
        val field = SecureChannel::class.java.getDeclaredField("input").apply { isAccessible = true }
        field.set(ac, java.io.DataInputStream(tamperedIn))
        assertFailsWith<NotInGardenException> { ac.receive() }
    }
}
