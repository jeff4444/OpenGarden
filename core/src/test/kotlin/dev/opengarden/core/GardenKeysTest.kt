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
        val b = a.letIn(phone("B"))
        val r = a.letIn(phone("R"))
        val all = listOf(a, b, r)

        init {
            repeat(2) { for (x in all) for (y in all) x.hear(y) }
        }
    }

    /** What [from] hands a member that is behind, as it would arrive. */
    private fun gift(from: Garden) = GardenKeys.readGift(from.keys.giftMessage().copyOfRange(1, from.keys.giftMessage().size).toString(Charsets.UTF_8))!!

    private fun take(to: Garden, gift: KeyGift): Boolean {
        to.registry.merge(gift.records)
        return to.keys.offer(gift)
    }

    /** [this] gift with its newest key changed by [change], everywhere it is said: what an attacker would have to hand over. */
    private fun KeyGift.altered(change: (SavedKey) -> SavedKey): KeyGift {
        val newest = chain!!.maxBy { it.g }
        val changed = change(newest)
        return copy(creator = changed.creator, members = changed.members, chain = chain.map { if (it === newest) changed else it })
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
        assertFalse(take(g.b, real.altered { it.copy(creator = g.r.selfId) }))
        assertFalse(take(g.b, real.altered { it.copy(members = it.members!! + (g.r.selfId to g.r.identity.publicKey)) }))
        assertFalse(take(g.b, real.copy(garden = "0000000000000000")))
        // Signed by the maker the list names, but the maker is no member B knows.
        val stranger = Identity.create()
        assertFalse(take(g.b, real.altered { k -> k.copy(members = k.members!! + (k.creator!! to stranger.publicKey)).let { it.copy(sig = stranger.sign(GardenKeys.signed(g.a.id, KeyState(it.g, it.entry()!!.id, g.a.id, it.creator, it.members, null))).toBase64Url()) } }))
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
        // On the garden's first key: a member let in with a proof, that proves the identity in it.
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
        assertEquals(GardenKeys.Admission.REFUSED, g.a.keys.admit(Registry.newDeviceId(), null, first))
        // A device no key lists and no proof vouches for, on any key, even the newest: it must show
        // it was let in before anything else, and nothing is handed it meanwhile.
        val tablet = Registry.newDeviceId()
        val tabletIdentity = Identity.create()
        assertTrue(g.a.keys.strict())
        assertEquals(GardenKeys.Admission.PENDING, g.a.keys.admit(Registry.newDeviceId(), g.r.identity.publicKey, first))
        assertEquals(GardenKeys.Admission.PENDING, g.a.keys.admit(tablet, tabletIdentity.publicKey, newest))
        assertFalse(g.a.keys.eligible(tablet, tabletIdentity.publicKey))
        // B lets it in: once A hears B's proof, it is a member, and on the next key's list.
        val proof = g.b.keys.letIn(tablet, tabletIdentity.publicKey, AdmissionProof.inviteId(Crypto.randomBytes(32)))
        g.b.keys.keep(proof)
        g.a.hear(g.b)
        assertEquals(GardenKeys.Admission.MEMBER, g.a.keys.admit(tablet, tabletIdentity.publicKey, newest))
        assertTrue(g.a.keys.eligible(tablet, tabletIdentity.publicKey))
        assertEquals(tabletIdentity.publicKey, g.a.keys.rotate().members!![tablet])
    }

    @Test
    fun `while a member makes no proofs, a device given the newest key is taken as one that joined since, and vouched for`() {
        val g = Three(::phone)
        g.b.asBeta3()
        g.a.hear(g.b)
        assertFalse(g.a.keys.strict())
        val tablet = Registry.newDeviceId()
        val tabletIdentity = Identity.create()
        // Heard out first, whatever key it holds: it may show a proof.
        g.a.registry.remove(g.r.selfId)
        val older = g.a.key
        g.a.keys.rotate()
        assertEquals(GardenKeys.Admission.PENDING, g.a.keys.admit(tablet, tabletIdentity.publicKey, older))
        assertEquals(GardenKeys.Admission.PENDING, g.a.keys.admit(tablet, tabletIdentity.publicKey, g.a.key))
        // Showing none: on an older key, no; on the newest, it joined since.
        assertFalse(g.a.keys.joinedSince(tablet, tabletIdentity.publicKey, older))
        assertTrue(g.a.keys.joinedSince(tablet, tabletIdentity.publicKey, g.a.key))
        assertEquals(GardenKeys.Admission.MEMBER, g.a.keys.admit(tablet, tabletIdentity.publicKey, g.a.key))
        // A vouches for it, so every member knows it once all make proofs.
        val vouch = g.a.keys.vouch(tablet, tabletIdentity.publicKey)!!
        assertEquals(AdmissionProof.KEY, vouch.how)
        val c = g.a.letIn(phone("C"))
        c.hear(g.a)
        assertEquals(tabletIdentity.publicKey, c.keys.members()[tablet])
    }

    @Test
    fun `while an app from before identities is in the list, the garden keeps its key`() {
        // A garden from before (its first key lists nobody).
        val a = Garden.open(GardenKey.create(), phone("A"))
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

    @Test
    fun `the 17 November garden - the PC on its own gen 2 takes the newest key through the ones before it, and lets the new 6a in`() {
        val g = Incident()
        // As it was: the PC is on its own fork, which doesn't list the new 6a, and refuses it.
        assertEquals(g.pcGen2.id, g.pc.keys.current.id)
        assertFalse(g.new6a.selfId in g.pcGen2.members!!)
        // (1.0.0-beta.3 refused it outright; now it may show a proof of admission first, and it has none.)
        assertEquals(GardenKeys.Admission.PENDING, g.pc.keys.admit(g.new6a.selfId, g.new6a.identity.publicKey, g.gen1.key))
        assertFalse(g.pc.keys.eligible(g.new6a.selfId, g.new6a.identity.publicKey))
        // Handed only the newest key, as 1.0.0-beta.3 did, it can't check it: its maker is the new
        // 6a, which no key the PC holds lists. That was the PC stuck for ever.
        val only = g.gift(g.mac).copy(chain = null)
        assertFalse(g.hand(g.mac, g.pc, only))
        assertEquals(g.pcGen2.id, g.pc.keys.current.id)

        // Handed the keys before it too: gen 2 (the Pixel's) by the new Pixel 10 Pro, whom the PC's
        // own gen 2 lists; gen 3 by the same; gen 4 by the new 6a, whom those two list.
        assertTrue(g.hand(g.mac, g.pc))
        assertEquals(g.gen4.id, g.pc.keys.current.id)
        assertEquals(GardenKeys.Admission.MEMBER, g.pc.keys.admit(g.new6a.selfId, g.new6a.identity.publicKey, g.gen1.key))
        assertEquals(GardenKeys.Admission.MEMBER, g.new6a.keys.admit(g.pc.selfId, g.pc.identity.publicKey, g.gen4.key))
        // Every device now knows every other by the same identity, and is on the same key.
        for (x in g.members) {
            assertEquals(g.gen4.id, x.keys.current.id)
            assertEquals(g.members.associate { it.selfId to it.identity.publicKey }, x.keys.members())
        }
        // Nobody is behind any more, and the PC's own gen 2 is just an older key it still holds.
        assertEquals(GardenKeys.Order.SAME, g.mac.keys.compare(g.pc.keys.state()!!))
        assertEquals(GardenKeys.Order.MINE_NEWER, g.mac.keys.compare(g.pcGen2.public(g.pc.id)))
    }

    @Test
    fun `two keys made at once - both devices end on the same one, whichever hands first`() {
        val g = Three(::phone)
        g.a.registry.remove(g.r.selfId)
        g.b.registry.merge(g.a.registry.snapshot())
        val fromA = g.a.keys.rotate()
        val fromB = g.b.keys.rotate()
        assertEquals(fromA.generation, fromB.generation)
        val winner = listOf(fromA, fromB).maxBy { it.id }
        // The one behind is told, and hands over or is handed: either way both end on the larger.
        take(g.a, gift(g.b))
        take(g.b, gift(g.a))
        assertEquals(winner.id, g.a.keys.current.id)
        assertEquals(winner.id, g.b.keys.current.id)
        assertFalse(g.a.keys.needsNew() || g.b.keys.needsNew())
    }

    @Test
    fun `a removed device's forged keys are refused, and one taken before the removal was known is dropped`() {
        val g = Three(::phone)
        val accomplice = Garden.open(g.a.key, phone("Accomplice"))
        val kept = Garden.load(g.r.save())!!
        // Taken out by this version: the removal says how far R's keys count.
        g.a.remove(g.r.selfId)
        g.a.keys.rotate()
        g.b.registry.merge(g.a.registry.snapshot())
        assertTrue(take(g.b, gift(g.a)))
        val real = g.a.keys.current.id

        // R kept its garden. It makes keys of its own with a higher generation, listing an
        // accomplice, and signed... by R, since it can't sign as anyone else.
        kept.registry.merge(accomplice.registry.snapshot())
        kept.keys.rotate()
        kept.keys.rotate()
        val forged = gift(kept)
        assertFalse(g.b.keys.offer(forged))
        assertFalse(g.a.keys.offer(forged))
        assertEquals(real, g.b.keys.current.id)
        assertEquals(GardenKeys.Admission.PENDING, g.b.keys.admit(accomplice.selfId, accomplice.identity.publicKey, kept.key))
        assertFalse(g.b.keys.eligible(accomplice.selfId, accomplice.identity.publicKey))

        // A device that hadn't heard of the removal took R's key; told of it, it stops using it,
        // and takes the garden's real key from a member that knows.
        val c = Garden.open(g.b.keys.all().last(), phone("C"))
        for (x in listOf(g.a, g.b, kept)) c.registry.merge(x.registry.snapshot().filter { it.id != g.r.selfId || !it.removed })
        assertTrue(c.keys.offer(gift(kept)))
        assertEquals(kept.keys.current.id, c.keys.current.id)
        c.registry.merge(g.a.registry.snapshot())
        assertTrue(c.registry.removed(g.r.selfId))
        assertTrue(kept.keys.current.id != c.keys.current.id)
        assertEquals(GardenKeys.Order.MINE_NEWER, g.a.keys.compare(kept.keys.state()!!))
        assertTrue(take(c, gift(g.a)))
        assertEquals(real, c.keys.current.id)
    }

    @Test
    fun `a key that gives a member another identity is refused`() {
        val g = Three(::phone)
        g.a.registry.remove(g.r.selfId)
        // B, a member, makes a key that lists A with an identity B holds: it could then pass for A.
        val swapped = Identity.create()
        val b = g.b
        val fake = KeyEntry(1, GardenKey.create(), b.selfId, sortedMapOf(b.selfId to b.identity.publicKey, g.a.selfId to swapped.publicKey), null)
        val signed = KeyEntry(1, fake.key, fake.creator, fake.members, b.identity.sign(GardenKeys.signed(b.id, fake.public(b.id))).toBase64Url())
        val gift = gift(b).copy(chain = listOf(signed.saved()))
        val c = Garden.open(g.a.key, phone("C"))
        c.registry.merge(g.a.registry.snapshot())
        c.registry.merge(b.registry.snapshot())
        assertFalse(c.keys.offer(gift))
        assertEquals(g.a.identity.publicKey, c.keys.identityOf(g.a.selfId))
    }

    @Test
    fun `a code's id another device already came in by is refused, and the second device's proof is forged`() {
        val g = Three(::phone)
        val invite = AdmissionProof.inviteId(Crypto.randomBytes(32))
        val first = Registry.newDeviceId() to Identity.create()
        val second = Registry.newDeviceId() to Identity.create()
        g.a.keys.keep(g.a.keys.letIn(first.first, first.second.publicKey, invite))
        // B (taken over, or with a bug) signs another device in by the same code.
        val again = g.b.keys.letIn(second.first, second.second.publicKey, invite)
        val c = g.a.letIn(phone("C"))
        c.hear(g.a)
        val learnt = c.keys.learn(emptyList(), listOf(again))
        assertEquals(listOf(second.first), learnt.forged.map { it.device })
        assertEquals(first.second.publicKey, c.keys.members()[first.first])
        assertFalse(second.first in c.keys.members())
    }

    @Test
    fun `a proof signed by anyone but the member it names, of another garden, or by a removed member, is no proof`() {
        val g = Three(::phone)
        val d = Registry.newDeviceId()
        val dKey = Identity.create()
        val real = g.a.keys.letIn(d, dKey.publicKey, AdmissionProof.inviteId(Crypto.randomBytes(32)))
        // Signed by D itself, saying A let it in.
        val forged = real.signed(dKey)
        assertEquals(listOf(d), g.b.keys.learn(emptyList(), listOf(forged)).forged.map { it.device })
        assertFalse(d in g.b.keys.members())
        // A neighbour's garden's proof.
        val neighbour = Garden.start(phone("Neighbour"))
        assertFalse(g.b.keys.learn(emptyList(), listOf(neighbour.keys.letIn(d, dKey.publicKey, AdmissionProof.inviteId(Crypto.randomBytes(32))))).changed)
        // The word of a member taken out, given after.
        g.b.remove(g.r.selfId)
        assertFalse(g.b.keys.learn(emptyList(), listOf(g.r.keys.letIn(d, dKey.publicKey, AdmissionProof.inviteId(Crypto.randomBytes(32))))).changed)
        assertFalse(d in g.b.keys.members())
        // The real one, from A.
        assertEquals(listOf(d), g.b.keys.learn(emptyList(), listOf(real)).joined.map { it.device })
        assertEquals(dKey.publicKey, g.b.keys.members()[d])
    }

    @Test
    fun `a device let in by a member is on the next key, whoever makes it, and a removal of it calls for one`() {
        val g = Three(::phone)
        // B lets in a tablet; A never meets it, only hears B's proofs.
        val tablet = g.b.letIn(phone("Tablet"))
        g.a.hear(g.b)
        g.a.remove(tablet.selfId)
        assertTrue(g.a.keys.needsNew())
        g.a.registry.merge(g.b.registry.snapshot())
        val c = g.b.letIn(phone("C"))
        g.a.hear(g.b)
        g.a.remove(g.r.selfId)
        val made = g.a.keys.rotate()
        assertTrue(c.selfId in made.members!!)
        assertFalse(tablet.selfId in made.members!!)
        assertFalse(g.a.keys.needsNew())
    }

    @Test
    fun `a garden from before proofs takes devices given its key, and moves to a key that lists them once all make proofs`() {
        val a = Garden.open(GardenKey.create(), phone("A"))
        val b = Garden.open(a.key, phone("B")).asBeta3()
        a.registry.merge(b.registry.snapshot())
        assertFalse(a.keys.strict())
        Thread.sleep(5)
        b.describe(b.self!!)
        a.registry.merge(b.registry.snapshot())
        assertTrue(a.keys.needsNew())
        val made = a.keys.rotate()
        assertEquals(setOf(a.selfId, b.selfId), made.members!!.keys)
        assertTrue(a.keys.strict())
        assertFalse(a.keys.needsNew())
    }

    @Test
    fun `a member follows its garden into another only by a consent one of its members signed, listing it, with the new garden's keys`() {
        val one = Three(::phone)
        val two = Garden.start(phone("Other phone"))
        // A is let into garden two as itself, and carries garden one over.
        val a = two.letInAs(one.a)
        val consent = a.absorb(one.a)
        assertEquals(setOf(one.b.selfId, one.r.selfId), consent.members.keys)
        val merged = a.keys.mergedFor(one.a.id)!!
        // A neighbour's consent: signed by a device no member of garden one knows.
        val neighbour = Identity.create()
        assertFalse(one.b.follow(merged.copy(consent = consent.copy(by = two.selfId).signed(neighbour))))
        // One that leaves B out.
        assertFalse(one.b.follow(merged.copy(consent = consent.copy(members = consent.members - one.b.selfId).signed(one.a.identity))))
        // One that names a key not handed over.
        assertFalse(one.b.follow(merged.copy(consent = consent.copy(key = "0000000000000000").signed(one.a.identity))))
        // One changed on the way: A's signature no longer holds.
        assertFalse(one.b.follow(merged.copy(consent = consent.copy(members = consent.members + (Registry.newDeviceId() to neighbour.publicKey)))))
        // One for another garden than B's.
        assertFalse(two.follow(merged))
        assertEquals(one.a.id, one.b.id)

        // The real one: B is in garden two, on its key, knowing its members.
        assertTrue(one.b.follow(merged))
        assertEquals(two.id, one.b.id)
        assertEquals(a.keys.current.id, one.b.keys.current.id)
        assertEquals(GardenKeys.Admission.MEMBER, one.b.keys.admit(two.selfId, two.identity.publicKey, two.key))
        assertEquals(setOf(one.a.id), one.b.keys.retired())
        // Garden two's members know B and R by A's proofs.
        two.hear(a)
        assertEquals(one.b.identity.publicKey, two.keys.members()[one.b.selfId])
        assertEquals(AdmissionProof.MERGE, two.keys.proofs().admissions.first { it.device == one.r.selfId }.how)
        // Never back into the garden it left.
        val back = Merged(MergeConsent(two.id, one.a.id, one.a.keys.current.id, two.selfId, 0, mapOf(one.b.selfId to one.b.identity.publicKey)).signed(two.identity), one.a.keys.gift(), one.a.keys.proofs())
        assertFalse(one.b.follow(back))
        assertEquals(two.id, one.b.id)
    }

    @Test
    fun `a device with a proof is never taken by the older rule, even while a member makes no proofs`() {
        val g = Three(::phone)
        g.r.asBeta3()
        g.a.hear(g.r)
        assertFalse(g.a.keys.strict())
        // B lets a tablet in; A hasn't heard B's proofs yet when the tablet links.
        val tablet = g.b.letIn(phone("Tablet"))
        assertEquals(GardenKeys.Admission.PENDING, g.a.keys.admit(tablet.selfId, tablet.identity.publicKey, g.a.key))
        // It shows its proof: A knows it by B's word, and has nothing to vouch for.
        val learnt = g.a.keys.learn(tablet.keys.proofs().entries, tablet.keys.proofs().admissions)
        assertEquals(listOf(AdmissionProof.INVITE), learnt.joined.map { it.how })
        assertEquals(GardenKeys.Admission.MEMBER, g.a.keys.admit(tablet.selfId, tablet.identity.publicKey, g.a.key))
        assertFalse(g.a.keys.joinedSince(tablet.selfId, tablet.identity.publicKey, g.a.key))
        assertTrue(g.a.keys.proofs().admissions.none { it.how == AdmissionProof.KEY })
    }

    @Test
    fun `a proof naming who let a device in, after it was known only as joined since, is the better one`() {
        val g = Three(::phone)
        // C knows the garden's members, and nothing yet of the tablet.
        val c = g.a.letIn(phone("C"))
        c.hear(g.a)
        val tablet = g.b.letIn(phone("Tablet"))
        val real = tablet.keys.proofs().admissions.single { it.device == tablet.selfId }
        // R vouched for it by its key before it saw B's proof; A hears R's word first.
        val vouch = g.r.keys.letIn(tablet.selfId, tablet.identity.publicKey, "key:${tablet.selfId}", AdmissionProof.KEY)
        val first = g.a.keys.learn(emptyList(), listOf(vouch))
        assertEquals(listOf(AdmissionProof.KEY), first.joined.map { it.how })
        val then = g.a.keys.learn(emptyList(), listOf(real))
        assertTrue(then.joined.isEmpty())
        assertEquals(listOf(real), then.better)
        // Both at once, the weak one first: the one naming the member is the one said.
        assertEquals(listOf(real), c.keys.learn(emptyList(), listOf(vouch, real)).joined)
    }

    @Test
    fun `17 November evening - a garden merged into a lone Mac's, then that Mac removed, still knows everyone, and new keys list everyone`() {
        // Jeff's garden: the 6a (which merges), the Mac and the PC, on this version.
        val sixA = Garden.start(phone("Jeff's Pixel 6a"))
        val mac = sixA.letIn(phone("MacBook Pro").copy(kind = DeviceKind.MAC))
        val pc = sixA.letIn(phone("Desktop").copy(kind = DeviceKind.PC))
        repeat(2) { for (x in listOf(sixA, mac, pc)) for (y in listOf(sixA, mac, pc)) x.hear(y) }
        // A throwaway Mac starts a garden of its own; the 6a merges Jeff's into it.
        val testMac = Garden.start(phone("Test Garden Mac").copy(kind = DeviceKind.MAC))
        val sixAIn = testMac.letInAs(sixA)
        sixAIn.absorb(sixA)
        val merged = sixAIn.keys.mergedFor(sixA.id)!!
        assertTrue(mac.follow(merged))
        assertTrue(pc.follow(merged))
        testMac.hear(sixAIn)
        val everyone = setOf(sixA.selfId, mac.selfId, pc.selfId)
        for (x in listOf(mac, pc, sixAIn)) assertTrue(x.keys.members().keys.containsAll(everyone))

        // The 6a removes the Test Garden Mac; the Mac and the PC hear of it.
        sixAIn.remove(testMac.selfId)
        for (x in listOf(mac, pc)) x.registry.merge(sixAIn.registry.snapshot())
        // Each still knows every member: the proofs they took stay good though their maker is out.
        for (x in listOf(mac, pc, sixAIn)) assertEquals(everyone, x.keys.members().keys, "as ${x.self!!.name} knows them")
        // Whoever makes the new key lists everyone; each takes the others' keys; they end on one.
        val keys = listOf(sixAIn, mac, pc).map { it.keys.rotate() }
        for (made in keys) assertEquals(everyone, made.members!!.keys)
        val all = listOf(sixAIn, mac, pc)
        repeat(2) { for (x in all) for (y in all) if (x !== y) y.keys.offer(GardenKeys.readGift(x.keys.giftMessage().let { it.copyOfRange(1, it.size) }.toString(Charsets.UTF_8))!!) }
        assertEquals(1, all.map { it.keys.current.id }.toSet().size)
        assertEquals(everyone, mac.keys.current.members!!.keys)
    }
}
