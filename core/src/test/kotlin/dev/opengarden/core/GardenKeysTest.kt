package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rules for the garden's keys, without a network: who is let in on which key, and which keys are taken. */
class GardenKeysTest {
    private fun phone(name: String) = DeviceRecord(id = Registry.newDeviceId(), kind = DeviceKind.PHONE, name = name)

    /** Three members of one garden on its first key, each knowing the others' records. */
    private class Three(phone: (String) -> DeviceRecord) {
        val a = Garden.start(phone("A"))
        val b = Garden.open(a.key, phone("B"))
        val r = Garden.open(a.key, phone("R"))
        val all = listOf(a, b, r)

        init {
            repeat(2) { for (x in all) for (y in all) x.registry.merge(y.registry.snapshot()) }
        }
    }

    /** What [from] hands a member that is behind, as it would arrive. */
    private fun gift(from: Garden) = GardenKeys.readGift(from.keys.giftMessage().copyOfRange(1, from.keys.giftMessage().size).toString(Charsets.UTF_8))!!

    private fun take(to: Garden, gift: KeyGift): Boolean {
        to.registry.merge(gift.records)
        return to.keys.offer(gift)
    }

    @Test
    fun `a new key is for everyone but the device taken out, and a member takes it`() {
        val g = Three(::phone)
        g.a.registry.remove(g.r.selfId)
        assertTrue(g.a.keys.needsNew() && g.a.keys.mayMakeNew() && g.a.keys.removedHere())
        val made = g.a.keys.rotate()
        assertEquals(1, made.generation)
        assertEquals(setOf(g.a.selfId, g.b.selfId), made.members!!.keys)
        assertEquals(g.b.identity.publicKey, made.members!![g.b.selfId])
        assertFalse(g.a.keys.needsNew())

        assertTrue(take(g.b, gift(g.a)))
        assertEquals(g.a.key, g.b.key)
        assertEquals(g.a.id, g.b.id)
        // Taking it again changes nothing.
        assertFalse(take(g.b, gift(g.a)))
    }

    @Test
    fun `a key made by a device that was taken out is refused`() {
        val g = Three(::phone)
        // R, not knowing it was removed, makes a key of its own and offers it.
        g.r.registry.remove(g.a.selfId)
        val fake = g.r.keys.rotate()
        g.a.registry.remove(g.r.selfId)
        g.a.keys.rotate()
        assertTrue(take(g.b, gift(g.a)))
        assertFalse(take(g.b, gift(g.r)))
        assertNotEquals(fake.key, g.b.key)
    }

    @Test
    fun `a key whose maker didn't sign it, or that isn't newer, is refused`() {
        val g = Three(::phone)
        g.a.registry.remove(g.r.selfId)
        g.a.keys.rotate()
        val real = gift(g.a)
        // The same key said to come from someone else, or for other members, doesn't pass.
        assertFalse(take(g.b, real.copy(creator = g.r.selfId)))
        assertFalse(take(g.b, real.copy(members = real.members!! + (g.r.selfId to g.r.identity.publicKey))))
        assertFalse(take(g.b, real.copy(garden = "0000000000000000")))
        assertTrue(take(g.b, real))
        // Once B has a newer one, an older one is turned down.
        g.b.registry.remove(g.a.selfId)
        g.b.keys.rotate()
        assertFalse(take(g.b, real))
        assertEquals(2, g.b.keys.current.generation)
    }

    @Test
    fun `who is let in, on which key`() {
        val g = Three(::phone)
        val first = g.a.key
        // On the first key, as before: any member that proves the identity in its record.
        assertEquals(GardenKeys.Admission.MEMBER, g.a.keys.admit(g.b.selfId, g.b.identity.publicKey, first))
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(g.b.selfId, Identity.create().publicKey, first))
        // An app from before identities can't prove one: never let in, whoever it says it is.
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(g.b.selfId, null, first))
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(Registry.newDeviceId(), null, first))

        g.a.registry.remove(g.r.selfId)
        g.a.keys.rotate()
        val newest = g.a.key
        // The member that was away, on the old key: in, if it proves who it is.
        assertEquals(GardenKeys.Admission.MEMBER, g.a.keys.admit(g.b.selfId, g.b.identity.publicKey, first))
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(g.b.selfId, g.r.identity.publicKey, first))
        // The removed device, as itself, or as someone new on the old key, or as an older app.
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(g.r.selfId, g.r.identity.publicKey, first))
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(Registry.newDeviceId(), g.r.identity.publicKey, first))
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(Registry.newDeviceId(), null, first))
        // A device unknown to the key, holding the newest one, joined since: it is on the next key's list.
        val tablet = Registry.newDeviceId()
        val tabletIdentity = Identity.create()
        assertEquals(GardenKeys.Admission.JOINED, g.a.keys.admit(tablet, tabletIdentity.publicKey, newest))
        assertTrue(g.a.keys.eligible(tablet, tabletIdentity.publicKey))
        assertEquals(GardenKeys.Admission.MEMBER, g.a.keys.admit(tablet, tabletIdentity.publicKey, newest))
        g.a.registry.remove(g.b.selfId)
        assertEquals(tabletIdentity.publicKey, g.a.keys.rotate().members!![tablet])
    }

    @Test
    fun `while an app from before identities is in the list, the garden keeps its key`() {
        val a = Garden.start(phone("A"))
        val old = DeviceRecord(id = Registry.newDeviceId(), kind = DeviceKind.MAC, name = "Old Mac")
        a.registry.put(old)
        val gone = phone("Gone")
        a.registry.put(gone)
        a.registry.remove(gone.id)
        assertTrue(a.keys.needsNew())
        assertFalse(a.keys.mayMakeNew())
        assertEquals(setOf(old.id), a.keys.outdated())
        // It updates: its record now carries an identity.
        a.registry.put(old.copy(details = mapOf(Identity.DETAIL to Identity.create().publicKey)))
        assertTrue(a.keys.mayMakeNew())
        assertTrue(a.keys.outdated().isEmpty())
        // Earbuds have no app, and never hold a key back.
        a.registry.put(DeviceRecord(id = "AA:BB:CC:DD:EE:FF", kind = DeviceKind.EARBUDS, name = "AirPods Pro"))
        assertTrue(a.keys.mayMakeNew())
    }

    @Test
    fun `once every device signs, a key an older version may have shown in an invite is replaced, once`() {
        // A garden from before: its key isn't sealed, and B (beta 2) doesn't sign.
        val a = Garden.open(GardenKey.create(), phone("A"))
        val b = Garden.open(a.key, phone("B"))
        a.registry.merge(b.registry.snapshot())
        val older = b.self!!.copy(features = emptySet(), sig = null)
        a.registry.restore(listOf(older.copy(updatedAt = older.updatedAt + 1)))
        assertFalse(a.keys.current.sealed)
        assertFalse(a.keys.needsNew())
        // B updates and signs its own record: now the garden moves, to a sealed key.
        a.registry.merge(b.registry.snapshot())
        Thread.sleep(5)
        b.describe(b.self!!)
        a.registry.merge(b.registry.snapshot())
        assertTrue(a.keys.needsNew() && a.keys.mayMakeNew())
        val made = a.keys.rotate()
        assertTrue(made.sealed)
        assertFalse(a.keys.needsNew())
        // B takes it, and knows it is sealed.
        assertTrue(take(b, gift(a)))
        assertTrue(b.keys.current.sealed)
        assertFalse(b.keys.needsNew())
        // A new garden's first key was never in an older invite.
        assertTrue(Garden.start(phone("C")).keys.current.sealed)
    }

    @Test
    fun `a device that joined by an invite learns which key it holds from the first member it links to`() {
        val a = Garden.start(phone("A"))
        a.keys.rotate()
        val joined = Garden.join(Invite.create(a.key, a.self!!, listOf("127.0.0.1"), 1), phone("Tablet"))
        assertFalse(joined.keys.current.confirmed)
        assertNull(joined.keys.state())
        assertNotEquals(a.id, joined.id)
        // Details altered on the way, or signed by someone the list doesn't name as the maker: not taken.
        val state = a.keys.state()!!
        val stranger = Identity.create()
        assertFalse(joined.keys.confirm(state.copy(members = state.members!! + (Registry.newDeviceId() to stranger.publicKey))))
        assertFalse(joined.keys.confirm(state.copy(g = 5)))
        assertFalse(joined.keys.confirm(state.copy(sig = null)))
        assertFalse(joined.keys.confirm(state.copy(members = state.members!! + (state.creator!! to stranger.publicKey))))
        assertFalse(joined.keys.current.confirmed)
        assertTrue(joined.keys.confirm(state))
        assertEquals(a.id, joined.id)
        assertEquals(1, joined.keys.current.generation)
        assertEquals(a.keys.current.members, joined.keys.current.members)
        // Saved and opened again, it still knows.
        val again = Garden.load(joined.save())!!
        assertEquals(a.id, again.id)
        assertTrue(again.keys.current.confirmed)
    }
}
