package dev.opengarden.windows

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What another device may name on this PC: plain paths on its own drives, never a network or device path (security #10). */
class LocalPathTest {
    @Test
    fun plainPathsOnThisPcsDrives() {
        assertTrue(UserFolders.local("C:\\Users\\jeff\\Pictures\\a.jpg"))
        assertTrue(UserFolders.local("D:/Photos/2026/b.heic"))
    }

    @Test
    fun neverANetworkOrDevicePath() {
        // The one that would hand the person's sign-in to another computer.
        assertFalse(UserFolders.local("\\\\attacker@80\\s\\a.jpg"))
        assertFalse(UserFolders.local("//attacker/s/a.jpg"))
        assertFalse(UserFolders.local("\\\\?\\UNC\\attacker\\s\\a.jpg"))
        assertFalse(UserFolders.local("\\\\?\\C:\\Users\\jeff\\a.jpg"))
        assertFalse(UserFolders.local("\\\\.\\PhysicalDrive0"))
        assertFalse(UserFolders.local("C:a.jpg"))
        assertFalse(UserFolders.local("Pictures\\a.jpg"))
        // Nor a file's alternate stream, nor names Windows doesn't allow.
        assertFalse(UserFolders.local("C:\\Users\\jeff\\a.jpg:secret"))
        assertFalse(UserFolders.local("C:\\Users\\jeff\\a?.jpg"))
        assertFalse(UserFolders.local("C:\\Users\\jeff\\a\u0000.jpg"))
        assertFalse(UserFolders.local(""))
    }
}
