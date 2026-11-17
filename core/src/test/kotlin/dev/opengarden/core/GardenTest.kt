package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GardenTest {
    private fun phone(id: String, name: String = "Pixel") = DeviceRecord(id = id, kind = DeviceKind.PHONE, name = name)

    @Test
    fun gardenIdNamesTheGardenWithoutTheKey() {
        val a = GardenKey.create()
        val b = GardenKey.create()
        assertEquals(a.id, GardenKey(a.export()).id)
        assertNotEquals(a.id, b.id)
        assertFalse(a.export().toHex().contains(a.id))
    }

    @Test
    fun twoMembersEndUpWithTheSameList() {
        val a = Registry("aa")
        val b = Registry("bb")
        a.put(phone("aa", "Pixel 10 Pro"))
        b.put(DeviceRecord(id = "bb", kind = DeviceKind.MAC, name = "MacBook Pro"))
        b.put(DeviceRecord(id = "AA:BB:CC:00:00:01", kind = DeviceKind.EARBUDS, name = "AirPods Pro", details = mapOf("irk" to "00")))
        assertNotEquals(a.digest(), b.digest())
        a.merge(b.snapshot())
        b.merge(a.snapshot())
        assertEquals(a.digest(), b.digest())
        assertEquals(3, a.devices().size)
    }

    @Test
    fun theLaterChangeWinsWhicheverWayItArrives() {
        val a = Registry("aa")
        val b = Registry("bb")
        a.put(phone("p1", "Old name"))
        b.merge(a.snapshot())
        b.put(phone("p1", "New name"))
        // b's change is later; a takes it, and b ignores a's older copy.
        assertEquals(1, a.merge(b.snapshot()).size)
        assertTrue(b.merge(a.snapshot()).isEmpty())
        assertEquals("New name", a.find("p1")?.name)
        assertEquals("New name", b.find("p1")?.name)
    }

    @Test
    fun aMemberWithASlowClockStillWins() {
        val a = Registry("aa")
        val b = Registry("bb")
        // b's record is stamped hours ahead, as if its clock were wrong.
        b.merge(listOf(phone("p1", "From the future").copy(updatedAt = System.currentTimeMillis() + 3_600_000, updatedBy = "bb")))
        a.merge(b.snapshot())
        // a changes it afterwards; a's change must still be the later one.
        a.put(phone("p1", "Changed after"))
        b.merge(a.snapshot())
        assertEquals("Changed after", b.find("p1")?.name)
    }

    @Test
    fun aChangeCantWinForever() {
        val a = Registry("aa")
        // Stamped further ahead than any clock is wrong by: refused, so it can't beat every later change.
        assertTrue(a.merge(listOf(phone("p1", "Forever").copy(updatedAt = Long.MAX_VALUE, updatedBy = "bb"))).isEmpty())
        assertTrue(a.merge(listOf(phone("p1", "Days ahead").copy(updatedAt = System.currentTimeMillis() + 2 * Registry.AHEAD_MS, updatedBy = "bb"))).isEmpty())
        a.restore(listOf(phone("p2", "Forever").copy(updatedAt = Long.MAX_VALUE, updatedBy = "bb")))
        assertNull(a.find("p2"))
        // The clock goes on counting normally.
        assertTrue(a.put(phone("p3")).updatedAt < System.currentTimeMillis() + 1_000)
    }

    @Test
    fun aNameIsOnlyWords() {
        val a = Registry("aa")
        // Another member's record whose name hides more lines, or turns text around: not kept.
        assertTrue(a.merge(listOf(phone("p1", "Pixel\r\nC:\\evil.lnk\tcmd.exe").copy(updatedAt = 5, updatedBy = "bb"))).isEmpty())
        assertTrue(a.merge(listOf(phone("p2", "Pixel\u202Eexe.gpj").copy(updatedAt = 5, updatedBy = "bb"))).isEmpty())
        assertTrue(a.merge(listOf(phone("p3", "x".repeat(DeviceText.LONGEST + 1)).copy(updatedAt = 5, updatedBy = "bb"))).isEmpty())
        // Nor an id that isn't one devices make.
        assertTrue(a.merge(listOf(phone("..\\x y", "Pixel").copy(updatedAt = 5, updatedBy = "bb"))).isEmpty())
        assertTrue(a.devices().isEmpty())
        // A long name or an emoji is fine.
        assertEquals(1, a.merge(listOf(phone("p4", "Jeff’s Pixel 👨‍👩‍👧 " + "x".repeat(100)).copy(updatedAt = 5, updatedBy = "bb"))).size)
        // What this member writes is made fit: one line, not too long.
        val mine = a.put(phone("aa", "My\nPhone\u202E " + "y".repeat(200)))
        assertTrue(mine.wellFormed())
        assertEquals(DeviceText.NAME, mine.name.length)
        assertTrue(mine.name.startsWith("My Phone y"))
    }

    @Test
    fun aRemovalReachesEveryoneAndDropsTheDetails() {
        val a = Registry("aa")
        val b = Registry("bb")
        a.put(DeviceRecord(id = "e1", kind = DeviceKind.EARBUDS, name = "AirPods", details = mapOf("enc" to "secret")))
        b.merge(a.snapshot())
        a.remove("e1")
        b.merge(a.snapshot())
        assertNull(b.find("e1"))
        assertTrue(b.snapshot().single().removed)
        assertTrue(b.snapshot().single().details.isEmpty())
        assertEquals(a.digest(), b.digest())
    }

    @Test
    fun theListSurvivesBeingWrittenDown() {
        val a = Registry("aa")
        a.put(phone("aa"))
        a.put(DeviceRecord(id = "mm", kind = DeviceKind.MAC, name = "Mac", features = setOf("clipboard", "handoff")))
        val b = Registry("bb")
        b.merge(Registry.decode(a.encode()))
        assertEquals(a.digest(), b.digest())
    }

    @Test
    fun aWindowsPcIsAMemberLikeAnyOther() {
        val a = Registry("aa")
        a.put(phone("aa"))
        a.put(DeviceRecord(id = "pc", kind = DeviceKind.PC, name = "Desktop", system = "Windows 11"))
        val b = Registry("bb")
        b.merge(Registry.decode(a.encode()))
        assertEquals(DeviceKind.PC, b.find("pc")?.kind)
        assertEquals(a.digest(), b.digest())
    }

    @Test
    fun aKindOfDeviceThisVersionDoesntKnowIsLeftOutNotTheWholeList() {
        val a = Registry("aa")
        a.put(phone("aa", "Pixel 10 Pro"))
        a.put(DeviceRecord(id = "mm", kind = DeviceKind.MAC, name = "Mac"))
        // As a newer version would send it, with a kind of device added after this one.
        val newer = a.encode().replace("\"kind\":\"MAC\"", "\"kind\":\"TOASTER\"")
        val known = Registry.decode(newer)
        assertEquals(listOf("aa"), known.map { it.id })
        assertEquals("Pixel 10 Pro", known.single().name)
    }
}
