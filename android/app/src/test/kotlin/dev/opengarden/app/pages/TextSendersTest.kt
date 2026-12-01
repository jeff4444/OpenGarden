/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package dev.opengarden.app.pages

import dev.opengarden.core.pages.ServiceError
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Whether each device may send texts from the phone: asked once, kept, waited for a little. No text is sent here. */
class TextSendersTest {
    private val kept = ConcurrentHashMap<String, Boolean>()
    private val store = object : TextSenders.Store {
        override fun get(device: String): Boolean? = kept[device]
        override fun set(device: String, allowed: Boolean?) {
            if (allowed == null) kept.remove(device) else kept[device] = allowed
        }
    }
    private val asked = CopyOnWriteArrayList<Pair<String, String>>()
    private val unasked = CopyOnWriteArrayList<String>()
    private val pool = Executors.newCachedThreadPool()

    @AfterTest
    fun stop() {
        pool.shutdownNow()
    }

    /** Senders whose questions can be shown ([shown]), and that wait [waitMs] for an answer. */
    private fun senders(waitMs: Long = 5_000, shown: Boolean = true, onAsk: (TextSenders, String) -> Unit = { _, _ -> }): TextSenders {
        lateinit var senders: TextSenders
        senders = TextSenders(store, ask = { device, name ->
            asked += device to name
            if (shown) onAsk(senders, device)
            shown
        }, unask = { unasked += it }, waitMs = waitMs)
        return senders
    }

    private fun refusal(block: () -> Unit): String = assertFailsWith<ServiceError> { block() }.also { assertEquals(ServiceError.Code.FAILED, it.code) }.words

    @Test
    fun `a device allowed before sends at once, and one refused is told why, neither asked again`() {
        val senders = senders()
        kept["mac"] = true
        kept["pc"] = false
        senders.check("mac", "MacBook Pro", "Pixel 6a")
        assertEquals("Pixel 6a doesn’t let Desktop send texts. To change that, open OpenGarden on Pixel 6a, then Desktop’s page.", refusal { senders.check("pc", "Desktop", "Pixel 6a") })
        assertEquals(emptyList(), asked.toList())
    }

    @Test
    fun `the first text from a device asks, waits for Allow, and the answer is kept`() {
        val senders = senders(onAsk = { s, device -> pool.execute { Thread.sleep(100); s.answered(device, true) } })
        assertNull(senders.allowed("mac"))
        senders.check("mac", "MacBook Pro", "Pixel 6a")
        assertEquals(listOf("mac" to "MacBook Pro"), asked.toList())
        assertEquals(true, senders.allowed("mac"))
        // The next text goes without asking.
        senders.check("mac", "MacBook Pro", "Pixel 6a")
        assertEquals(1, asked.size)
    }

    @Test
    fun `Don't allow fails the text waiting, and is kept`() {
        val senders = senders(onAsk = { s, device -> pool.execute { Thread.sleep(50); s.answered(device, false) } })
        assertEquals("Pixel 6a didn’t let MacBook Pro send texts. To change that, open OpenGarden on Pixel 6a, then MacBook Pro’s page.", refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") })
        assertEquals(false, senders.allowed("mac"))
        refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") }
        assertEquals(1, asked.size)
    }

    @Test
    fun `texts that come together ask once and all go on the one answer`() {
        val senders = senders()
        val started = CountDownLatch(3)
        val results = (1..3).map {
            pool.submit<Unit> {
                started.countDown()
                senders.check("mac", "MacBook Pro", "Pixel 6a")
            }
        }
        started.await(5, TimeUnit.SECONDS)
        val until = System.currentTimeMillis() + 5_000
        while (asked.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10)
        Thread.sleep(100)
        senders.answered("mac", true)
        results.forEach { it.get(5, TimeUnit.SECONDS) }
        assertEquals(1, asked.size)
    }

    @Test
    fun `a text gives up when nobody answers in time, and the next one asks again`() {
        val senders = senders(waitMs = 100)
        assertEquals("Pixel 6a hasn’t said yet whether MacBook Pro may send texts from it. Answer there, then send again.", refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") })
        assertNull(senders.allowed("mac"))
        refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") }
        assertEquals(2, asked.size)
        // Answered late, on the question still up: kept for the next text.
        senders.answered("mac", true)
        senders.check("mac", "MacBook Pro", "Pixel 6a")
        assertEquals(2, asked.size)
    }

    @Test
    fun `a question swiped away fails the text and keeps nothing`() {
        val senders = senders(onAsk = { s, device -> pool.execute { Thread.sleep(50); s.dismissed(device) } })
        assertTrue(refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") }.startsWith("Pixel 6a hasn’t said yet"))
        assertNull(senders.allowed("mac"))
    }

    @Test
    fun `with notifications off nothing can be asked, and the text says where to allow it`() {
        val senders = senders(shown = false)
        assertEquals(
            "OpenGarden can’t ask on Pixel 6a: its notifications are off. To let MacBook Pro send texts, open OpenGarden on Pixel 6a, then MacBook Pro’s page.",
            refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") },
        )
        // Allowed on the device's page instead.
        senders.set("mac", true)
        senders.check("mac", "MacBook Pro", "Pixel 6a")
    }

    @Test
    fun `changed on the device's page, it is taken back or forgotten and then asked again`() {
        val senders = senders(waitMs = 100)
        kept["mac"] = true
        senders.set("mac", false)
        assertEquals(false, senders.allowed("mac"))
        refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") }
        assertEquals(0, asked.size)
        senders.set("mac", null)
        refusal { senders.check("mac", "MacBook Pro", "Pixel 6a") }
        assertEquals(1, asked.size)
        // Each change takes any question about it away.
        assertEquals(listOf("mac", "mac"), unasked.toList())
    }
}
