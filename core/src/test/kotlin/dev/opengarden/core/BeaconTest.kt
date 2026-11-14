package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class BeaconTest {
    private val phone = "0123456789abcdef0123456789abcdef"
    private val mac = "fedcba9876543210fedcba9876543210"
    private val airPods = "54:2A:43:22:E8:78"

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
        assertNotEquals(base, Beacon.uuid(key, phone, "B4:23:A2:09:96:5B", Beacon.State.BUSY))
        assertNotEquals(base, Beacon.uuid(GardenKey.create(), phone, airPods, Beacon.State.BUSY))
    }

    @Test
    fun theTableNamesWhoSaidWhat() {
        val key = GardenKey.create()
        val table = Beacon.table(key, listOf(phone, mac), airPods)
        assertEquals(2 * Beacon.State.entries.size, table.size)
        assertEquals(mac to Beacon.State.TAKING, table[Beacon.uuid(key, mac, airPods, Beacon.State.TAKING)])
    }
}
