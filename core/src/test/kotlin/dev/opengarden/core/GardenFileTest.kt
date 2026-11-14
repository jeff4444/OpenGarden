package dev.opengarden.core

import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class GardenFileTest {
    private fun phone(name: String) = DeviceRecord(id = Registry.newDeviceId(), kind = DeviceKind.PHONE, name = name, model = name)

    @Test
    fun `a saved garden opens as the same garden`() {
        val garden = Garden.start(phone("Pixel 10 Pro"))
        garden.registry.put(DeviceRecord(id = "AA:BB:CC:DD:EE:FF", kind = DeviceKind.EARBUDS, name = "AirPods Pro"))
        garden.registry.remove("AA:BB:CC:DD:EE:FF")

        val again = assertNotNull(Garden.load(garden.save()))
        assertEquals(garden.key, again.key)
        assertEquals(garden.selfId, again.selfId)
        assertEquals(garden.registry.digest(), again.registry.digest())
        assertEquals("Pixel 10 Pro", again.self?.name)
    }

    @Test
    fun `changes made after opening are later than anything saved`() {
        val garden = Garden.start(phone("Pixel 10 Pro"))
        val before = garden.self!!.updatedAt
        val again = Garden.load(garden.save())!!
        val renamed = again.describe(again.self!!.copy(name = "Jeff's phone"))
        assert(renamed.updatedAt > before)
        assertEquals(garden.selfId, renamed.id)
    }

    @Test
    fun `something that is not a garden does not open`() {
        assertNull(Garden.load(""))
        assertNull(Garden.load("{}"))
        assertNull(Garden.load("""{"v":99,"key":"AAAA","selfId":"00","records":[]}"""))
    }

    @Test
    fun `two lists that differ become the same after one exchange each way`() {
        val a = Garden.start(phone("A"))
        val b = Garden.open(a.key, phone("B"))
        val syncA = DeviceListSync(a.registry)
        val syncB = DeviceListSync(b.registry)

        // Each says its digest; each answers the other's with its whole list.
        val fromA = syncB.received(syncA.hello())
        val fromB = syncA.received(syncB.hello())
        syncA.received(assertNotNull(fromA.reply))
        syncB.received(assertNotNull(fromB.reply))

        assertEquals(a.registry.digest(), b.registry.digest())
        assertEquals(2, a.registry.devices().size)
        // Now the digests match, and nothing more is sent.
        assertNull(syncB.received(syncA.hello()).reply)
    }

    @Test
    fun `a message that makes no sense changes nothing`() {
        val a = Garden.start(phone("A"))
        val outcome = DeviceListSync(a.registry).received("not json".toByteArray())
        assertEquals(0, outcome.changed.size)
        assertNull(outcome.reply)
    }

    @Test
    fun `a pairing code survives being drawn and read back`() {
        val garden = Garden.start(phone("Pixel 10 Pro"))
        val text = Invite.create(garden.key, garden.self!!, listOf("192.168.1.23", "10.0.0.7"), 47824).encode()
        val qr = Qr.encode(text)

        // Draw it the way a screen would (8 px a module, a light border) and read it as a camera would.
        val scale = 8
        val border = 4 * scale
        val side = qr.size * scale + 2 * border
        val pixels = ByteArray(side * side) { i ->
            val x = (i % side - border).floorDiv(scale)
            val y = (i / side - border).floorDiv(scale)
            val dark = x in 0 until qr.size && y in 0 until qr.size && qr[x, y]
            if (dark) 0 else 0xFF.toByte()
        }
        val source = object : LuminanceSource(side, side) {
            override fun getRow(y: Int, row: ByteArray?): ByteArray = (row?.takeIf { it.size >= side } ?: ByteArray(side)).also { System.arraycopy(pixels, y * side, it, 0, side) }
            override fun getMatrix(): ByteArray = pixels
        }
        val read = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        assertEquals(text, read)

        // And with the middle covered by a mark, as the screens draw it.
        val mark = Qr.markModules(qr.size)
        val from = (qr.size - mark) / 2
        for (y in from until from + mark) for (x in from until from + mark) {
            for (py in 0 until scale) for (px in 0 until scale) {
                pixels[(border + y * scale + py) * side + border + x * scale + px] = 0xFF.toByte()
            }
        }
        assertEquals(text, QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text)
        assertEquals(garden.key, Invite.decode(read)!!.gardenKey())
    }

    @Test
    fun `a phone removed while it was away stays removed, and learns of it`() {
        val a = Garden.start(phone("A"))
        val b = Garden.open(a.key, phone("B"))
        a.registry.merge(b.registry.snapshot())
        b.registry.merge(a.registry.snapshot())

        // A removes B. B, not knowing, changes its own name later.
        a.registry.remove(b.selfId)
        Thread.sleep(2)
        b.describe(b.self!!.copy(name = "B, renamed"))

        // Whichever way the lists meet, B is out.
        a.registry.merge(b.registry.snapshot())
        b.registry.merge(a.registry.snapshot())
        assertNull(a.registry.find(b.selfId))
        assertNull(b.self)
        assert(b.registry.removed(b.selfId))
        assertEquals(a.registry.digest(), b.registry.digest())
        // And it can't describe its way back in.
        b.describe(phone("B again").copy(id = b.selfId))
        assertNull(b.self)
    }

    @Test
    fun `earbuds that were removed can be added again`() {
        val a = Garden.start(phone("A"))
        val buds = DeviceRecord(id = "AA:BB:CC:DD:EE:FF", kind = DeviceKind.EARBUDS, name = "AirPods Pro")
        a.registry.put(buds)
        a.registry.remove(buds.id)
        assertNull(a.registry.find(buds.id))
        a.registry.put(buds)
        assertNotNull(a.registry.find(buds.id))
    }
}
