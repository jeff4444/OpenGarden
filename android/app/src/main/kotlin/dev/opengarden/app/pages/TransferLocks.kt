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

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Wi-Fi lock and wake lock a transfer needs, held only while one runs: a file being read
 * out to another device, one being written here, or one this phone is sending. Each holder takes
 * a hold and gives it back; the locks go when the last is given back. A hold that is never given
 * back (a stream nobody closed) still lets go after [LIMIT_MS].
 */
class TransferLocks(context: Context) {

    private val wake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenGarden:transfer")
        .apply { setReferenceCounted(false) }

    // Low latency only works in the foreground with the screen on; this one works with it off.
    @Suppress("DEPRECATION")
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OpenGarden:transfer")
        ?.apply { setReferenceCounted(false) }

    private var holds = 0

    /** Whether the phone itself is sending something now ([holdWhile]). */
    private var sending = false

    @Synchronized
    fun take() {
        holds++
        apply()
    }

    @Synchronized
    fun giveBack() {
        if (holds > 0) holds--
        apply()
    }

    /** Held while this phone's own transfers run (those it sends, from the transfer tray). */
    @Synchronized
    fun holdWhile(running: Boolean) {
        if (sending == running) return
        sending = running
        apply()
    }

    private fun apply() {
        val on = holds > 0 || sending
        if (on) {
            // Taken again each time, so the limit counts from the latest use.
            wake.acquire(LIMIT_MS)
            if (wifi?.isHeld == false) runCatching { wifi?.acquire() }
        } else {
            if (wake.isHeld) wake.release()
            if (wifi?.isHeld == true) wifi.release()
        }
        Log.d(PhoneSources.TAG, "transfer locks ${if (on) "held" else "let go"}")
    }

    /** [stream], holding the locks until it is closed. */
    fun holding(stream: InputStream): InputStream {
        take()
        val given = AtomicBoolean(false)
        return object : FilterInputStream(stream) {
            override fun close() {
                try { super.close() } finally { if (given.compareAndSet(false, true)) giveBack() }
            }
        }
    }

    /** [stream], holding the locks until [done] is called (the file is put in place or thrown away). */
    fun holding(stream: OutputStream): Pair<OutputStream, () -> Unit> {
        take()
        val given = AtomicBoolean(false)
        val done = { if (given.compareAndSet(false, true)) giveBack() }
        // Writes go straight through: FilterOutputStream writes one byte at a time otherwise.
        return object : FilterOutputStream(stream) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        } to done
    }

    private companion object {
        /** No single stretch of work keeps the phone awake longer than this. */
        const val LIMIT_MS = 10 * 60 * 1000L
    }
}
