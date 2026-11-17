package dev.opengarden.core.pages

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A file from another device is marked as downloaded, as a browser marks one (security #12). */
class DownloadedTest {
    @Test
    fun theMarksAreTheSystemsOwn() {
        assertEquals("0081;6a1b2c3d;OpenGarden;", Downloaded.quarantine(0x6a1b2c3d))
        assertEquals("[ZoneTransfer]\r\nZoneId=3\r\n", Downloaded.ZONE)
    }

    @Test
    fun onAMacTheFileIsQuarantined() {
        if (!System.getProperty("os.name").startsWith("Mac")) return
        val file = Files.createTempFile("received", ".docm")
        try {
            Downloaded.mark(file)
            val read = ProcessBuilder("/usr/bin/xattr", "-p", "com.apple.quarantine", file.toString()).redirectErrorStream(true).start()
            val value = read.inputStream.readAllBytes().toString(Charsets.UTF_8).trim()
            assertTrue(value.startsWith("0081;") && value.endsWith(";OpenGarden;"), value)
        } finally {
            Files.deleteIfExists(file)
        }
    }
}

class InertNamesTest {
    @Test
    fun namesExplorerReadsByItselfArriveAsText() {
        assertEquals("desktop.ini.txt", Names.inert("desktop.ini"))
        assertEquals("Desktop.INI.txt", Names.inert("Desktop.INI"))
        assertEquals("evil.url.txt", Names.inert("evil.url"))
        assertEquals("a.library-ms.txt", Names.inert("a.library-ms"))
        assertEquals("x.lnk.txt", Names.inert("x.lnk"))
        assertEquals("photo.jpg", Names.inert("photo.jpg"))
        assertEquals("notes.url.md", Names.inert("notes.url.md"))
    }
}
