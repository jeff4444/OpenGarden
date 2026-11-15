package dev.opengarden.mac.pages

import dev.opengarden.desktop.Native
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pages' native layer comes back after it stops, with what it had been told. */
class LayerTest {
    private val binary = File(System.getProperty("opengarden.native") ?: error("the build sets opengarden.native"))

    @Test
    fun aLayerThatStopsIsStartedAgainAndRewatches() {
        val first = Native(binary)
        var started = 0
        val layer = NativeLayer(start = { started++; Native(binary) }, first = first)
        layer.on("device.changed") {}
        assertNotNull(layer.ask("hello"))
        assertNotNull(layer.ask("device.watch"))

        // As when macOS quits it: its input closes and it ends.
        first.close()
        val until = System.currentTimeMillis() + 5_000
        while (!first.stopped && System.currentTimeMillis() < until) Thread.sleep(50)
        assertTrue(first.stopped)

        assertNotNull(layer.ask("hello"), "a new layer answers")
        assertTrue(started == 1, "started once")
    }

    @Test
    fun anArgumentCalledIdDoesNotLoseTheAnswer() {
        // Photos once sent the photo's id as "id", the question's own number was lost, and every
        // thumbnail went unanswered.
        val native = Native(binary)
        try {
            assertNotNull(native.ask("hello") { put("id", "8F936AFD/L0/001") })
        } finally {
            native.close()
        }
    }

    @Test
    fun aLayerThatCantStartIsNotTriedOverAndOver() {
        val first = Native(binary)
        var tries = 0
        val layer = NativeLayer(start = { tries++; null }, first = first)
        first.close()
        val until = System.currentTimeMillis() + 5_000
        while (!first.stopped && System.currentTimeMillis() < until) Thread.sleep(50)
        repeat(5) { assertNull(layer.ask("hello")) }
        assertTrue(tries == 1, "tried once, then waits a while before trying again")
    }

    @Test
    fun startWithOneFileRunsThatFile() {
        // A second one-file start once took the PC's layer for a troubles file, and the PC app
        // came up with no layer at all.
        val folder = kotlin.io.path.createTempDirectory("layer").toFile()
        val script = File(folder, "layer.sh").apply {
            writeText("#!/bin/sh\ntouch \"$0.ran\"\ncat >/dev/null\n")
            setExecutable(true)
        }
        val native = assertNotNull(Native.start(script))
        try {
            val until = System.currentTimeMillis() + 5_000
            while (!File(folder, "layer.sh.ran").exists() && System.currentTimeMillis() < until) Thread.sleep(50)
            assertTrue(File(folder, "layer.sh.ran").exists(), "the file given is the one started")
        } finally {
            native.close()
            folder.deleteRecursively()
        }
    }
}
