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

package dev.opengarden.desktop

import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.PageListener
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.DragItem
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Dragging files out of the window onto the computer, the system's own way: on a Mac file promises
 * (Finder says where each was dropped and waits for it), on Windows virtual files (Explorer pulls
 * each one's bytes and shows its own progress). The file isn't here yet when the drag starts:
 * it is on another device, and comes only once dropped.
 */
interface DragOutPlatform {
    /**
     * Starts dragging [names] out of the window, from where the pointer is. When one is dropped
     * it is fetched: [fetch] is told which and into which folder, and answers with the file once
     * it is there, or null when it couldn't be. False if no drag could start.
     */
    fun start(names: List<String>, sizes: List<Long>, fetch: (index: Int, folder: File, done: (File?) -> Unit) -> Unit): Boolean

    /**
     * A drag out of the window is under way: the window takes no drop then. On Windows, Java turns
     * a dropped file that isn't there yet into an empty one in Temp just by looking at it.
     */
    val dragging: Boolean get() = false
}

/**
 * Copies what was dragged out of a page into the folder it was dropped in, through the transfers,
 * so it shows in the panel and on the page as any copy does, and waits for a device that is away.
 */
class DragFetch(private val pages: DevicePages) {
    private val waiting = ConcurrentHashMap<String, (File?) -> Unit>()

    init {
        pages.listen(object : PageListener {
            override fun transfersChanged(transfers: List<Transfer>) = settle(transfers)
        })
    }

    /** Fetches [item] into [folder]; [done] hears the file once it's there, or null if it never will be. */
    fun fetch(item: DragItem, folder: File, done: (File?) -> Unit) {
        val transfer = pages.transfers.fetch(item.device, item.what, item.name, item.size, folder)
        waiting[transfer.id] = done
        // It may have settled before it was waited for.
        settle(pages.transfers.all)
    }

    private fun settle(transfers: List<Transfer>) {
        for (transfer in transfers) {
            val file = when (transfer.state) {
                Transfer.State.DONE -> transfer.local
                Transfer.State.FAILED, Transfer.State.CANCELLED -> null
                else -> continue
            }
            waiting.remove(transfer.id)?.invoke(file)
        }
    }
}

