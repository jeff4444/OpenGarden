package dev.opengarden.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Links between members that each have an [Identity] ([SecureChannel.link]). */
class LinkTest {
    /** Everything written to [out], also kept, as someone listening on the network would. */
    private class Tap(private val out: OutputStream) : OutputStream() {
        val seen = ByteArrayOutputStream()
        override fun write(b: Int) { seen.write(b); out.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { seen.write(b, off, len); out.write(b, off, len) }
        override fun flush() = out.flush()
    }

    private class Wire {
        val aToB = PipedOutputStream()
        val bFromA = PipedInputStream(aToB, 4 shl 20)
        val bToA = PipedOutputStream()
        val aFromB = PipedInputStream(bToA, 4 shl 20)
        val tapA = Tap(aToB)
        val tapB = Tap(bToA)
    }

    private fun <T> both(a: () -> T, b: () -> T): Pair<Result<T>, Result<T>> {
        val fa = CompletableFuture.supplyAsync { runCatching(a) }
        val fb = CompletableFuture.supplyAsync { runCatching(b) }
        return fa.get(10, TimeUnit.SECONDS) to fb.get(10, TimeUnit.SECONDS)
    }

    private val alice = Registry.newDeviceId()
    private val bob = Registry.newDeviceId()
    private val aliceIdentity = Identity.create()
    private val bobIdentity = Identity.create()

    private fun link(aliceKeys: List<GardenKey>, bobKeys: List<GardenKey>, wire: Wire = Wire()) = both(
        { SecureChannel.link(wire.aFromB, wire.tapA, aliceKeys, aliceKeys.first(), aliceIdentity, alice, initiator = true) },
        { SecureChannel.link(wire.bFromA, wire.tapB, bobKeys, bobKeys.first(), bobIdentity, bob, initiator = false) },
    )

    @Test
    fun eachEndLearnsWhoTheOtherProvedItIs() {
        val key = GardenKey.create()
        val (a, b) = link(listOf(key), listOf(key))
        val ac = a.getOrThrow()
        val bc = b.getOrThrow()
        assertEquals(bobIdentity.publicKey, ac.peerIdentity)
        assertEquals(aliceIdentity.publicKey, bc.peerIdentity)
        ac.send(16, "a page".toByteArray())
        assertContentEquals("a page".toByteArray(), bc.receive().body)
        bc.send(2, "a copy".toByteArray())
        assertContentEquals("a copy".toByteArray(), ac.receive().body)
    }

    @Test
    fun someoneWhoHoldsTheGardenKeyAndRecordedTheLinkCantReadIt() {
        val key = GardenKey.create()
        val wire = Wire()
        val (a, b) = link(listOf(key), listOf(key), wire)
        a.getOrThrow().send(16, "a message".toByteArray())
        assertContentEquals("a message".toByteArray(), b.getOrThrow().receive().body)

        // What was said from the initiator, as recorded: its greeting, then frames.
        val said = DataInputStream(wire.tapA.seen.toByteArray().inputStream())
        val heard = wire.tapB.seen.toByteArray()
        val greeting = ByteArray(45).also(said::readFully)
        // The keys a holder of the garden key works out from both greetings, as the opening alone would allow.
        val salt = greeting.copyOfRange(29, 45) + heard.copyOfRange(29, 45)
        val info = "i2r".toByteArray() + greeting.copyOfRange(13, 29) + heard.copyOfRange(13, 29)
        val v1 = Crypto.hkdf(key.derive("link"), salt, info, 32)
        val frames = generateSequence { runCatching { ByteArray(said.readInt()).also(said::readFully) }.getOrNull() }.toList()
        assertEquals(4, frames.size) // proof, hello, identity, the message
        // The opening does open with them (so this is the right key)...
        assertTrue(runCatching { Crypto.open(v1, 0, frames[0]) }.isSuccess)
        assertTrue(runCatching { Crypto.open(v1, 1, frames[1]) }.isSuccess)
        // ...but nothing after the key agreement does.
        for (counter in 0L..3L) {
            assertTrue(runCatching { Crypto.open(v1, counter, frames[2]) }.isFailure)
            assertTrue(runCatching { Crypto.open(v1, counter, frames[3]) }.isFailure)
        }
    }

    @Test
    fun aMemberAKeyBehindLinksOnTheOlderKey() {
        val older = GardenKey.create()
        val newer = GardenKey.create()
        // Alice moved on and offers the new key; Bob, away meanwhile, has only the old one.
        val (a, b) = link(listOf(newer, older), listOf(older))
        assertEquals(older, a.getOrThrow().key)
        assertEquals(older, b.getOrThrow().key)
        // And the other way round: Bob calls with the old key, and Alice answers with it.
        val wire = Wire()
        val (c, d) = both(
            { SecureChannel.link(wire.aFromB, wire.tapA, listOf(older), older, bobIdentity, bob, initiator = true) },
            { SecureChannel.link(wire.bFromA, wire.tapB, listOf(newer, older), newer, aliceIdentity, alice, initiator = false) },
        )
        assertEquals(older, c.getOrThrow().key)
        assertEquals(older, d.getOrThrow().key)
        assertEquals(aliceIdentity.publicKey, c.getOrThrow().peerIdentity)
    }

    @Test
    fun anInitiatorAnsweredWithAKeyItDoesntHoldIsToldSo() {
        val wire = Wire()
        val mine = GardenKey.create()
        val (a, b) = both(
            // As a node does, the initiator hangs up when it can't go on.
            { runCatching { SecureChannel.link(wire.aFromB, wire.tapA, listOf(mine), mine, aliceIdentity, alice, initiator = true) }.also { wire.aToB.close() }.getOrThrow() },
            { SecureChannel.link(wire.bFromA, wire.tapB, listOf(GardenKey.create()), GardenKey.create(), bobIdentity, bob, initiator = false) },
        )
        assertTrue(a.exceptionOrNull() is OtherKeyException)
        assertTrue(b.isFailure)
    }

    @Test
    fun anOlderAppLinksWithoutAnIdentity() {
        val key = GardenKey.create()
        val wire = Wire()
        val (a, b) = both(
            { SecureChannel.open(wire.aFromB, wire.aToB, key, alice, initiator = true).also { it.send(1, "digest".toByteArray()) } },
            { SecureChannel.link(wire.bFromA, wire.bToA, listOf(key), key, bobIdentity, bob, initiator = false) },
        )
        val old = a.getOrThrow()
        val new = b.getOrThrow()
        assertNull(new.peerIdentity)
        // What the older app said first is not lost while finding that out.
        val first = new.receive()
        assertEquals(1, first.channel)
        assertContentEquals("digest".toByteArray(), first.body)
        // The older app hears the question on channel 6 and, knowing nothing of it, carries on.
        assertEquals(SecureChannel.KEYS, old.receive().channel)
        new.send(2, "copied".toByteArray())
        assertContentEquals("copied".toByteArray(), old.receive().body)
    }
}
