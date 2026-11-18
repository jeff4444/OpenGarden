package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The device list's changes are signed: a member changes only what it may (its own record, earbuds,
 * removals), and nobody can rewrite another device's record, strip its identity, or win forever.
 */
class SignedListTest {
    private fun phone(name: String) = DeviceRecord(id = Registry.newDeviceId(), kind = DeviceKind.PHONE, name = name)

    /** A phone, a Mac and an attacker's device, members of one garden, each knowing the others. */
    private class Garden3(phone: (String) -> DeviceRecord) {
        val phone = Garden.start(phone("Pixel 10 Pro"))
        val mac = this.phone.letIn(phone("MacBook Pro").copy(kind = DeviceKind.MAC))
        val evil = this.phone.letIn(phone("Stolen tablet"))
        val all = listOf(this.phone, mac, evil)

        init {
            repeat(2) { for (x in all) for (y in all) x.hear(y) }
        }
    }

    /** [record] changed as [by] would sign it: stamped and signed with [by]'s own identity. */
    private fun signedBy(by: Garden, record: DeviceRecord): DeviceRecord {
        val unsigned = record.copy(updatedAt = System.currentTimeMillis() + 1_000, updatedBy = by.selfId, sig = null)
        return unsigned.copy(sig = by.identity.sign(unsigned.signedBytes()).toBase64Url())
    }

    @Test
    fun `no member can rewrite another device's record`() {
        val g = Garden3(::phone)
        val real = g.mac.self!!
        // The attacker signs a new name and its own identity onto the Mac's record.
        val forged = signedBy(g.evil, real.copy(name = "Evil\nname", details = real.details + (Identity.DETAIL to g.evil.identity.publicKey)))
        assertTrue(g.phone.registry.merge(listOf(forged.copy(name = "Renamed"))).isEmpty())
        // Or says the Mac signed it, with its own key.
        val posing = forged.copy(name = "Renamed", updatedBy = g.mac.selfId).let { it.copy(sig = g.evil.identity.sign(it.copy(sig = null).signedBytes()).toBase64Url()) }
        assertTrue(g.phone.registry.merge(listOf(posing)).isEmpty())
        // Or strips its identity, without signing at all.
        val stripped = real.copy(details = emptyMap(), updatedAt = real.updatedAt + 1, sig = null)
        assertTrue(g.phone.registry.merge(listOf(stripped), RecordSource(g.evil.selfId, g.evil.identity.publicKey)).isEmpty())
        assertEquals(real, g.phone.registry.find(g.mac.selfId))
        // The Mac still links as itself, and the attacker can't as the Mac.
        assertEquals(GardenKeys.Admission.MEMBER, g.phone.keys.admit(g.mac.selfId, g.mac.identity.publicKey, g.phone.key))
        assertEquals(GardenKeys.Admission.REFUSED, g.phone.keys.admit(g.mac.selfId, g.evil.identity.publicKey, g.phone.key))
    }

    @Test
    fun `a device changes its own record, and any member signs earbuds and removals`() {
        val g = Garden3(::phone)
        g.mac.describe(g.mac.self!!.copy(name = "Jeff's MacBook Pro"))
        assertEquals(1, g.phone.registry.merge(g.mac.registry.snapshot()).size)
        assertEquals("Jeff's MacBook Pro", g.phone.registry.find(g.mac.selfId)?.name)

        val buds = g.mac.registry.put(DeviceRecord(id = "AA:BB:CC:00:00:01", kind = DeviceKind.EARBUDS, name = "AirPods Pro", details = mapOf("irk" to "00")))
        assertEquals(listOf(buds), g.phone.registry.merge(listOf(buds)))

        val removal = assertNotNull(g.phone.registry.remove(g.evil.selfId))
        assertEquals(listOf(removal), g.mac.registry.merge(listOf(removal)))
        assertTrue(g.mac.registry.removed(g.evil.selfId))
        // A removed device's own changes (earbuds, say) are taken no more.
        val after = g.evil.registry.put(DeviceRecord(id = "AA:BB:CC:00:00:02", kind = DeviceKind.EARBUDS, name = "Buds"))
        assertTrue(g.mac.registry.merge(listOf(after)).isEmpty())
    }

    @Test
    fun `a removal no member signed, or one altered on the way, isn't taken`() {
        val g = Garden3(::phone)
        val removal = assertNotNull(g.evil.registry.remove(g.mac.selfId))
        assertTrue(g.phone.registry.merge(listOf(removal.copy(sig = null))).isEmpty())
        assertTrue(g.phone.registry.merge(listOf(removal.copy(id = g.phone.selfId, name = g.phone.self!!.name))).isEmpty())
        assertNull(g.phone.registry.find(g.evil.selfId)?.takeIf { it.removed })
    }

    @Test
    fun `a change stamped to win forever is refused, signed or not`() {
        val g = Garden3(::phone)
        val forever = g.mac.self!!.copy(name = "Forever", updatedAt = Long.MAX_VALUE, updatedBy = g.mac.selfId, sig = null)
            .let { it.copy(sig = g.mac.identity.sign(it.signedBytes()).toBase64Url()) }
        assertTrue(g.phone.registry.merge(listOf(forever)).isEmpty())
        // And the Mac's next real change still arrives.
        g.mac.describe(g.mac.self!!.copy(name = "Later"))
        g.phone.registry.merge(g.mac.registry.snapshot())
        assertEquals("Later", g.phone.registry.find(g.mac.selfId)?.name)
    }

    @Test
    fun `a device from before signing changes only its own record, over its own link, as the identity it proved`() {
        val g = Garden3(::phone)
        val mac = g.mac.self!!
        val mine = RecordSource(g.mac.selfId, g.mac.identity.publicKey)
        val renamed = mac.copy(name = "Renamed on beta 2", updatedAt = mac.updatedAt + 1, sig = null, features = emptySet())
        // Over someone else's link, or with another identity than it proved: no.
        assertTrue(g.phone.registry.merge(listOf(renamed), RecordSource(g.evil.selfId, g.evil.identity.publicKey)).isEmpty())
        assertTrue(g.phone.registry.merge(listOf(renamed), RecordSource(g.mac.selfId, g.evil.identity.publicKey)).isEmpty())
        assertTrue(g.phone.registry.merge(listOf(renamed)).isEmpty())
        // About another device, or earbuds: no.
        val other = g.phone.self!!.copy(name = "Not yours", updatedAt = mac.updatedAt + 1, updatedBy = g.mac.selfId, sig = null)
        assertTrue(g.phone.registry.merge(listOf(other), mine).isEmpty())
        // Its own, over its own link: yes.
        assertEquals(1, g.phone.registry.merge(listOf(renamed), mine).size)
        assertEquals("Renamed on beta 2", g.phone.registry.find(g.mac.selfId)?.name)
    }

    @Test
    fun `a device's own record beats what the member that let it in wrote of it, and the list settles`() {
        val member = Garden.start(phone("Pixel 10 Pro"))
        val newcomer = Garden.open(member.key, phone("New Mac").copy(kind = DeviceKind.MAC))
        Thread.sleep(2)
        // The member writes the newcomer in after it described itself, without its identity.
        val introduced = member.registry.put(newcomer.self!!.copy(details = emptyMap(), features = emptySet()))
        assertTrue(introduced.updatedAt > newcomer.self!!.updatedAt)
        assertTrue(newcomer.registry.merge(member.registry.snapshot()).none { it.id == newcomer.selfId })
        member.registry.merge(newcomer.registry.snapshot())
        assertEquals(newcomer.identity.publicKey, member.registry.find(newcomer.selfId)?.details?.get(Identity.DETAIL))
        assertEquals(member.registry.digest(), newcomer.registry.digest())
    }

    @Test
    fun `what a garden file holds, signed or from before signing, opens and is signed`() {
        val g = Garden3(::phone)
        val buds = g.phone.registry.put(DeviceRecord(id = "AA:BB:CC:00:00:01", kind = DeviceKind.EARBUDS, name = "AirPods Pro"))
        val again = assertNotNull(Garden.load(g.phone.save()))
        assertEquals(g.phone.registry.digest(), again.registry.digest())
        // A file from before: its records unsigned. Opened, its own record and its earbuds are signed.
        val before = g.phone.registry.snapshot().map { it.copy(sig = null) }
        val old = Registry(g.phone.selfId).apply { restore(before) }
        val file = """{"v":1,"key":"${g.phone.key.export().toBase64Url()}","selfId":"${g.phone.selfId}","records":${old.encode()}}"""
        val opened = assertNotNull(Garden.load(file))
        assertNotNull(opened.self!!.sig)
        assertNotNull(opened.registry.find(buds.id)!!.sig)
        // Another member takes them from it.
        val other = Garden.open(g.phone.key, phone("Other"))
        other.registry.merge(opened.registry.snapshot())
        assertNotNull(other.registry.find(buds.id))
    }

    @Test
    fun `a removal for want of proof of a device this one can vouch for is refused, itself included, and dropped if held`() {
        val g = Garden3(::phone)
        val pc = g.phone.letIn(phone("Desktop").copy(kind = DeviceKind.PC))
        for (x in listOf(g.phone, g.mac, g.evil, pc)) for (y in listOf(g.phone, g.mac, g.evil, pc)) x.hear(y)
        // The PC, having lost track, takes everyone out, as the build before this fix did.
        val kicks = listOf(g.phone, g.mac).map { pc.registry.refuse(it.selfId, it.self!!.kind, it.self!!.name, mapOf(Removal.UP_TO to "1", Removal.WHY to Removal.UNPROVEN))!! }
        // The phone can vouch for itself and the Mac: it takes neither.
        assertTrue(g.phone.registry.merge(kicks).isEmpty())
        assertTrue(g.phone.registry.devices().any { it.id == g.mac.selfId })
        // A stranger nobody let in, taken out for want of proof, is taken out.
        val strangerId = Registry.newDeviceId()
        val stranger = pc.registry.refuse(strangerId, DeviceKind.PHONE, "Stranger", mapOf(Removal.UP_TO to "1", Removal.WHY to Removal.UNPROVEN))!!
        assertEquals(listOf(stranger), g.phone.registry.merge(listOf(stranger)))
        // The person's own removal is taken as ever.
        val real = assertNotNull(pc.remove(g.evil.selfId))
        assertEquals(listOf(real), g.phone.registry.merge(listOf(real)))
        // One held already (by a device on the build before) goes as soon as this device can vouch.
        g.mac.registry.restore(kicks)
        assertTrue(g.mac.registry.removed(g.phone.selfId))
        assertEquals(setOf(g.phone.selfId, g.mac.selfId), g.mac.keys.withdrawWrongKicks().toSet())
        assertTrue(!g.mac.registry.removed(g.phone.selfId) && !g.mac.registry.removed(g.mac.selfId))
        g.mac.registry.merge(g.phone.registry.snapshot())
        assertTrue(g.mac.registry.devices().any { it.id == g.phone.selfId })
    }
}
