package dev.opengarden.core.pages

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What is kept of other devices survives saves that come at once. */
class KeptStoreTest {
    private val folder = createTempDirectory("kept").toFile()

    @AfterTest
    fun tidy() {
        folder.deleteRecursively()
    }

    @Test
    fun `saves of one catalogue at once never leave it half written`() {
        // A device's catalogue is kept each time it is heard, on several writer threads: two saves
        // once shared one ".new" file and could leave a catalogue that didn't read back.
        val kept = KeptStore(folder)
        val device = "0123456789abcdef0123456789abcdef"
        val catalogues = (1..16).map { n -> Catalogue(offers = (0 until n % 5 + 1).map { Offer(Category.entries[it], abilities = setOf("x".repeat(n * 200))) }) }
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        repeat(400) { i ->
            pool.execute {
                start.await()
                kept.keepCatalogue(device, catalogues[i % catalogues.size])
                kept.put(device, "list|/x", ByteArray(4000 + i % 7) { i.toByte() })
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))

        val read = assertNotNull(kept.catalogue(device), "the catalogue reads back")
        assertTrue(read in catalogues)
        val (bytes, _) = assertNotNull(kept.get(device, "list|/x"))
        assertTrue(bytes.size in 4000..4006)
        assertEquals(emptyList(), folder.walk().filter { it.name.endsWith(".new") }.map { it.name }.toList(), "nothing left half-written")
    }

    @Test
    fun `a half-written save from an earlier run is cleared away`() {
        val dir = File(folder, "0123456789abcdef0123456789abcdef").apply { mkdirs() }
        File(dir, "catalogue.json.1a2b3c4d.new").writeText("{")
        KeptStore(folder).scan()
        assertEquals(emptyList(), dir.listFiles()!!.map { it.name })
    }
}
