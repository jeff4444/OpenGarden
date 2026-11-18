package dev.opengarden.ui

import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WordingTest {
    private val zone = ZoneId.of("Europe/London")
    private fun at(day: Int, hour: Int, minute: Int = 0) = ZonedDateTime.of(2026, 11, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun theLineUnderYourGarden() {
        assertEquals("Just this phone so far.", Wording.summary(1, emptyList()))
        assertEquals("Five devices, all in sync.", Wording.summary(5, emptyList()))
        assertEquals("Five devices. Pixel 6a isn’t connected.", Wording.summary(5, listOf("Pixel 6a")))
        assertEquals(
            "Five devices. Desktop isn’t connected: can’t reach it.",
            Wording.summary(5, listOf("Desktop"), why = Wording.reason(dev.opengarden.core.LinkHealth(dev.opengarden.core.LinkHealth.State.UNREACHABLE))),
        )
        assertEquals(
            "Refused, as nothing shows it was let in",
            Wording.reasonLine(dev.opengarden.core.LinkHealth(dev.opengarden.core.LinkHealth.State.REFUSED_HERE, dev.opengarden.core.Refusal.UNPROVEN)),
        )
        assertEquals(null, Wording.reason(dev.opengarden.core.LinkHealth(dev.opengarden.core.LinkHealth.State.LINKED)))
        assertEquals("Five devices. Two aren’t connected.", Wording.summary(5, listOf("Pixel 6a", "Mac")))
        assertEquals("12 devices, all in sync.", Wording.summary(12, emptyList()))
    }

    @Test
    fun whenADeviceWasLastHere() {
        val now = at(14, 15)
        assertEquals("Not seen yet", Wording.lastHere(null, now, zone))
        assertEquals("Last here just now", Wording.lastHere(now - 30_000, now, zone))
        assertEquals("Last here 12 minutes ago", Wording.lastHere(at(14, 14, 48), now, zone))
        assertEquals("Last here today", Wording.lastHere(at(14, 9), now, zone))
        assertEquals("Last here yesterday", Wording.lastHere(at(13, 23), now, zone))
        assertEquals("Last here on 3 Nov", Wording.lastHere(at(3, 12), now, zone))
    }

    @Test
    fun batteryLeavesOutWhatIsNotKnown() {
        assertEquals("L 82%  ·  R 87%  ·  Case 53%", Wording.battery(82, 87, 53))
        assertEquals("Case 64%", Wording.battery(null, null, 64))
        assertEquals("71%", Wording.battery(null, null, null, whole = 71))
        assertNull(Wording.battery(null, null, null))
    }

    @Test
    fun whatANewMemberAlreadyKnows() {
        fun record(kind: DeviceKind, name: String) = DeviceRecord(id = name, kind = kind, name = name)
        val phone = record(DeviceKind.PHONE, "Pixel 10 Pro")
        val mac = record(DeviceKind.MAC, "MacBook Pro")
        val airpods = record(DeviceKind.EARBUDS, "AirPods Pro")
        val buds = record(DeviceKind.EARBUDS, "Pixel Buds Pro 2")
        assertNull(Wording.knows(emptyList()))
        assertEquals("Pixel 10 Pro", Wording.knows(listOf(phone)))
        assertEquals("your Mac and both pairs of earbuds", Wording.knows(listOf(mac, airpods, buds)))
        assertEquals("Pixel 10 Pro, your Mac and your earbuds", Wording.knows(listOf(phone, mac, airpods)))
        val pc = record(DeviceKind.PC, "Desktop")
        assertEquals("Pixel 10 Pro, your Mac, your PC and your earbuds", Wording.knows(listOf(phone, mac, pc, airpods)))
    }

    @Test
    fun eachDeviceCallsItselfByWhatItIs() {
        assertEquals("Just this PC so far.", Wording.summary(1, emptyList(), DeviceKind.PC))
        assertEquals("Just this Mac so far.", Wording.summary(1, emptyList(), DeviceKind.MAC))
        assertEquals("Computer", Wording.kind(DeviceKind.PC))
    }

    @Test
    fun `before a merge, the devices that won't come along are named`() {
        val self = dev.opengarden.core.DeviceRecord("aa", DeviceKind.PHONE, "Pixel 6a", features = setOf(dev.opengarden.core.Garden.ADMITS))
        val old = dev.opengarden.core.DeviceRecord("bb", DeviceKind.PHONE, "Pixel 10 Pro", features = setOf(dev.opengarden.core.Garden.SIGNS))
        val older = dev.opengarden.core.DeviceRecord("cc", DeviceKind.MAC, "MacBook Pro")
        val buds = dev.opengarden.core.DeviceRecord("AA:BB", DeviceKind.EARBUDS, "AirPods Pro")
        val behind = MergeWords.behind(listOf(self, old, older, buds), "aa")
        assertEquals(listOf("MacBook Pro", "Pixel 10 Pro"), behind)
        assertEquals("MacBook Pro and Pixel 10 Pro are on an older version of OpenGarden and won’t come along. Update them first.", MergeWords.leftBehind(behind))
        assertEquals("Pixel 10 Pro is on an older version of OpenGarden and won’t come along. Update it first.", MergeWords.leftBehind(listOf("Pixel 10 Pro")))
        assertEquals(null, MergeWords.leftBehind(emptyList()))
    }
}
