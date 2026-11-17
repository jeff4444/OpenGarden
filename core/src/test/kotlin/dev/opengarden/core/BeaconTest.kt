package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class BeaconTest {
    private val phone = "0123456789abcdef0123456789abcdef"
    private val mac = "fedcba9876543210fedcba9876543210"
    private val airPods = "AA:BB:CC:00:00:01"

    @Test
    fun membersWorkOutTheSameUuid() {
        val key = GardenKey.create()
        val same = GardenKey(key.export())
        assertEquals(Beacon.uuid(key, phone, airPods, Beacon.State.BUSY), Beacon.uuid(same, phone, airPods, Beacon.State.BUSY))
    }

    @Test
    fun everythingThatDiffersGivesADifferentUuid() {
        val key = GardenKey.create()
        val base = Beacon.uuid(key, phone, airPods, Beacon.State.BUSY)
        assertNotEquals(base, Beacon.uuid(key, phone, airPods, Beacon.State.IDLE))
        assertNotEquals(base, Beacon.uuid(key, mac, airPods, Beacon.State.BUSY))
        assertNotEquals(base, Beacon.uuid(key, phone, "AA:BB:CC:00:00:02", Beacon.State.BUSY))
        assertNotEquals(base, Beacon.uuid(GardenKey.create(), phone, airPods, Beacon.State.BUSY))
    }

    @Test
    fun theTableNamesWhoSaidWhat() {
        val key = GardenKey.create()
        val table = Beacon.table(key, listOf(phone, mac), airPods)
        // The windows before, at and after now.
        assertEquals(3 * 2 * Beacon.State.entries.size, table.size)
        assertEquals(mac to Beacon.State.TAKING, table[Beacon.uuid(key, mac, airPods, Beacon.State.TAKING)])
    }

    @Test
    fun aBeaconChangesEveryFiveMinutesAndAnOldOneIsntTaken() {
        val key = GardenKey.create()
        val at = 1_794_900_000_000L
        val now = Beacon.window(at)
        val said = Beacon.uuid(key, phone, airPods, Beacon.State.TAKING, now)
        // Five minutes on, the same thing is said with another UUID: nobody can follow the device by it.
        assertNotEquals(said, Beacon.uuid(key, phone, airPods, Beacon.State.TAKING, now + 1))
        // Heard a moment later, or by a clock a little behind or ahead: taken.
        assertEquals(phone to Beacon.State.TAKING, Beacon.table(key, listOf(phone), airPods, at + Beacon.WINDOW_MS)[said])
        assertEquals(phone to Beacon.State.TAKING, Beacon.table(key, listOf(phone), airPods, at - Beacon.WINDOW_MS)[said])
        // Recorded and played back ten minutes later: not.
        assertEquals(null, Beacon.table(key, listOf(phone), airPods, at + 2 * Beacon.WINDOW_MS)[said])
    }
}
