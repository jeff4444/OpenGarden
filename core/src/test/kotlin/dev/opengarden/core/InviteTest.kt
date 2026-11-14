package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class InviteTest {
    private val mac = DeviceRecord(id = Registry.newDeviceId(), kind = DeviceKind.MAC, name = "Jeff’s MacBook Pro", system = "macOS 27")

    @Test
    fun anInviteCarriesTheGardenAndWhereToFindIt() {
        val garden = GardenKey.create()
        val code = Invite.create(garden, mac, listOf("jeffs-macbook-pro.local", "192.168.1.20"), 47823).encode()
        val read = assertNotNull(Invite.decode(code))
        assertEquals(garden, read.gardenKey())
        assertEquals(mac.id, read.fromId)
        assertEquals("Jeff’s MacBook Pro", read.fromName)
        assertEquals(listOf("jeffs-macbook-pro.local", "192.168.1.20"), read.hosts)
        assertEquals(47823, read.port)
    }

    @Test
    fun aJoinRequestCarriesAOneTimeKeyAndTheNewDevice() {
        val request = JoinRequest.create(mac, listOf("192.168.1.20"), 5000)
        val read = assertNotNull(JoinRequest.decode(request.encode()))
        assertEquals(32, read.key().size)
        assertEquals(mac, read.device)
        // Each request has its own key.
        assertEquals(false, JoinRequest.create(mac, emptyList(), 0).oneTimeKey == request.oneTimeKey)
    }

    @Test
    fun theTwoKindsOfCodeAreNotConfused() {
        val invite = Invite.create(GardenKey.create(), mac, emptyList(), 0).encode()
        val request = JoinRequest.create(mac, emptyList(), 0).encode()
        assertNull(JoinRequest.decode(invite))
        assertNull(Invite.decode(request))
        assertNull(Invite.decode("https://example.com"))
        assertNull(Invite.decode("OG1.not-base64!!"))
        assertNotNull(Invite.decode("  $invite\n"))
    }

    @Test
    fun aCodeIsSmallEnoughToScanEasily() {
        val phone = DeviceRecord(id = Registry.newDeviceId(), kind = DeviceKind.PHONE, name = "Jeff’s Pixel 10 Pro", model = "Pixel 10 Pro", system = "Android 17")
        val invite = Invite.create(GardenKey.create(), phone, listOf("192.168.1.23"), 47824).encode()
        // 32 + 16 bytes of key and id, an address, a port and a name: about a hundred characters.
        assert(invite.length <= 120) { "an invite is ${invite.length} characters" }
        assert(Qr.encode(invite).size <= 53) { "an invite needs ${Qr.encode(invite).size} squares a side" }

        val request = JoinRequest.create(mac.copy(model = "MacBookPro18,3"), listOf("192.168.1.20"), 51234).encode()
        assert(Qr.encode(request).size <= 61) { "a join request needs ${Qr.encode(request).size} squares a side" }
    }

    @Test
    fun damagedOrPaddedCodesAreNotRead() {
        val invite = Invite.create(GardenKey.create(), mac, listOf("192.168.1.20", "macbook.local"), 47824).encode()
        assertNull(Invite.decode(invite.dropLast(6)))
        assertNull(Invite.decode(invite + "AAAA"))
        // A name too long for a code is cut, not refused.
        val long = Invite.create(GardenKey.create(), mac.copy(name = "é".repeat(200)), emptyList(), 1)
        assertEquals("é".repeat(63), assertNotNull(Invite.decode(long.encode())).fromName)
    }
}
