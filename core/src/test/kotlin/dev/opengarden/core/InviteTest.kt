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
}
