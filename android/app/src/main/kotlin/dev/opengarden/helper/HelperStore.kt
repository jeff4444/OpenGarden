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

package dev.opengarden.helper

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

/**
 * What the app keeps about its helper, all under `no_backup/helper/` in the app's private storage.
 * None of it is ever backed up or moved to another phone: the token is the helper's lock, the adb
 * key is authorised on this phone only, and "set up" is only true here.
 *
 *   token    the 32 random bytes the app and its helper prove to each other, as base64 text:
 *            made afresh each time the app starts the helper, and handed to the helper only by
 *            ClipProvider, to the shell user
 *   set-up   exists once the phone's own debugging has accepted the app's key
 *   adb/     that key (see AdbKeyStore)
 *   clips/   files copied on other devices, served by ClipProvider
 */
object HelperStore {
    /** Where the helper listens, on 127.0.0.1. (47824 is ClipBridge's own helper.) */
    const val PORT = 47826

    /** Where it may listen, in order: the next when an app took one first (helper's Main.PORTS). */
    @JvmField
    val PORTS = intArrayOf(PORT, 47836, 47846)

    /** The app's and the helper's names on the channel between them. */
    const val APP_ID = "00000000000000000000000000000002"

    @JvmStatic
    fun dir(context: Context): File = File(context.noBackupFilesDir, "helper").apply { mkdirs() }

    // The token as last read, and the file it came from.
    private var cached: Pair<File, ByteArray>? = null

    /** The token, made the first time it is asked for. */
    @JvmStatic
    @Synchronized
    fun token(context: Context): ByteArray {
        val file = File(dir(context), "token")
        cached?.takeIf { it.first == file }?.let { return it.second.copyOf() }
        val kept = runCatching { Base64.getDecoder().decode(file.readText().trim()) }.getOrNull()?.takeIf { it.size == 32 }
        if (kept != null) {
            cached = file to kept
            return kept.copyOf()
        }
        val fresh = ByteArray(32).also(SecureRandom()::nextBytes)
        val written = File(file.path + ".new")
        written.writeText(Base64.getEncoder().encodeToString(fresh))
        if (!written.renameTo(file)) throw IOException("could not keep the helper's token")
        cached = file to fresh
        return fresh.copyOf()
    }

    /**
     * A new token, in place of the old one, made each time the app starts the helper: whatever
     * held the old one (a helper started before, anything that ever saw it) can't use it any more.
     */
    @JvmStatic
    @Synchronized
    fun renew(context: Context) {
        val file = File(dir(context), "token")
        val fresh = ByteArray(32).also(SecureRandom()::nextBytes)
        val written = File(file.path + ".new")
        written.writeText(Base64.getEncoder().encodeToString(fresh))
        if (!written.renameTo(file)) throw IOException("could not keep the helper's token")
        cached?.second?.fill(0)
        cached = file to fresh
    }

    @JvmStatic
    fun tokenBase64(context: Context): String = Base64.getEncoder().encodeToString(token(context))

    /** True once the phone's own debugging has accepted the app's key: the helper can be started without a code. */
    @JvmStatic
    fun isSetUp(context: Context): Boolean = File(dir(context), "set-up").isFile

    @JvmStatic
    fun markSetUp(context: Context) {
        runCatching { File(dir(context), "set-up").createNewFile() }
    }
}
