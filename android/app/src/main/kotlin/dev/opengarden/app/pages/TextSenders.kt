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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Which of the garden's devices may send texts from this phone. A text sent from another device
 * goes out as this phone's, to someone else, and can't be taken back: so the first time each
 * device sends one, the person here is asked ([ask], a notification with Allow and Don't allow),
 * and the answer is kept ([store]) until they change it on that device's page.
 *
 * A text that comes before the answer waits for it, for [waitMs] at most (less than the sending
 * device waits for its reply), however many come; then it fails with words saying why.
 */
internal class TextSenders(
    private val store: Store,
    /** Asks the person about [device], called [name]; false if it can't (notifications are off). */
    private val ask: (device: String, name: String) -> Boolean,
    /** Takes the question about [device] away: it has been answered here some other way. */
    private val unask: (device: String) -> Unit = {},
    private val waitMs: Long = WAIT_MS,
) {
    /** Where the answers are kept: true, false, or null for never asked. */
    interface Store {
        fun get(device: String): Boolean?
        fun set(device: String, allowed: Boolean?)
    }

    /** The questions out now, by device: what their texts wait on (null: no answer, the question went). */
    private val asking = ConcurrentHashMap<String, CompletableFuture<Boolean?>>()

    /** Whether [device] may send texts from here: true, false, or null if it hasn't asked yet. */
    fun allowed(device: String): Boolean? = store.get(device)

    /** The person said so on the device's page; null forgets, and it is asked again next time. */
    fun set(device: String, allowed: Boolean?) {
        store.set(device, allowed)
        if (allowed != null) asking.remove(device)?.complete(allowed)
        unask(device)
    }

    /** Allow or Don't allow, on the question. */
    fun answered(device: String, allowed: Boolean) {
        store.set(device, allowed)
        asking.remove(device)?.complete(allowed)
    }

    /** The question went unanswered (swiped away): what waits on it fails, and nothing is kept. */
    fun dismissed(device: String) {
        asking.remove(device)?.complete(null)
    }

    /**
     * Before [device] (called [name]) sends a text from [phone]: returns once it may, or throws
     * the words its page shows. Blocks while the person is asked.
     */
    fun check(device: String, name: String, phone: String) {
        when (store.get(device)) {
            true -> return
            false -> throw ServiceError(ServiceError.Code.FAILED, "$phone doesn’t let $name send texts. To change that, open OpenGarden on $phone, then $name’s page.")
            null -> Unit
        }
        var asked = true
        val answer = asking.computeIfAbsent(device) {
            CompletableFuture<Boolean?>().also { if (!ask(device, name)) asked = false }
        }
        if (!asked) {
            asking.remove(device, answer)
            throw ServiceError(ServiceError.Code.FAILED, "OpenGarden can’t ask on $phone: its notifications are off. To let $name send texts, open OpenGarden on $phone, then $name’s page.")
        }
        val allowed = try {
            answer.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // The question stays up; whatever is answered there is kept for the next text.
            asking.remove(device, answer)
            null
        }
        when (allowed) {
            true -> return
            false -> throw ServiceError(ServiceError.Code.FAILED, "$phone didn’t let $name send texts. To change that, open OpenGarden on $phone, then $name’s page.")
            null -> throw ServiceError(ServiceError.Code.FAILED, "$phone hasn’t said yet whether $name may send texts from it. Answer there, then send again.")
        }
    }

    companion object {
        /** How long a text waits for the answer: well inside the minute the sending device waits. */
        const val WAIT_MS = 45_000L
    }
}
