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

package dev.opengarden.windows

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.WString
import dev.opengarden.desktop.DragOutPlatform
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.awt.dnd.DropTarget
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * Dragging files and photos that are on another device out of OpenGarden's window into Explorer:
 * virtual files, through the app's own library (windows/native/drag), loaded into this process
 * since a drag must start on the thread that owns the window. Explorer asks for each file's bytes
 * after the drop, on a thread of its own with its own progress; the file is fetched into the app's
 * folder first (drag/, emptied as the app starts) and handed over from there.
 */
internal object WindowsDragOut : DragOutPlatform {
    /** Longer than anyone holds a drag: a drag not heard to end stops counting then. */
    private const val DRAG_LONGEST_MS = 120_000L

    @Suppress("FunctionName")
    private interface Drag : Library {
        fun og_drag_set_fetcher(fetch: Fetch)
        fun og_drag_begin(token: Int, count: Int, names: Array<WString>, sizes: LongArray): Int
        fun og_drag_done(token: Int, index: Int, ok: Int, path: WString?)
    }

    private fun interface Fetch : Callback {
        fun invoke(token: Int, index: Int)
    }

    /** The library: beside the native layer, in the installed app or the build. */
    private val library: Drag? = runCatching {
        val folder = System.getProperty("opengarden.native")?.let(::File)?.parentFile
            ?: System.getProperty("compose.application.resources.dir")?.let(::File)
            ?: return@runCatching null
        val file = File(folder, "opengarden-drag.dll").takeIf { it.isFile } ?: return@runCatching null
        Native.load(file.absolutePath, Drag::class.java)
    }.getOrNull()

    /** Where fetched files wait until Explorer has taken them. */
    private val folder = File(gardenFolder(), "drag").apply {
        // What earlier drags left: Explorer has long taken it.
        runCatching { deleteRecursively() }
    }

    private val drags = ConcurrentHashMap<Int, (Int, File, (File?) -> Unit) -> Unit>()
    private val tokens = AtomicInteger(1)

    /** Drags begun and not yet let go, with when each began. */
    private val going = ConcurrentHashMap<Int, Long>()

    // A drag let go tells the library's fetcher (index -1); one that somehow never does stops
    // counting after a while, so the window doesn't refuse every drop from then on.
    override val dragging: Boolean
        get() = going.values.any { System.currentTimeMillis() - it < DRAG_LONGEST_MS }

    /** Kept, so the library's pointer to it stays good. */
    private val fetch = Fetch { token, index -> fetched(token, index) }

    val ready: Boolean = runCatching { library!!.og_drag_set_fetcher(fetch); true }.getOrDefault(false)

    override fun start(names: List<String>, sizes: List<Long>, fetch: (index: Int, folder: File, done: (File?) -> Unit) -> Unit): Boolean {
        val library = library ?: return false
        if (!ready || names.isEmpty()) return false
        val token = tokens.getAndIncrement()
        drags[token] = fetch
        going[token] = System.currentTimeMillis()
        stillDrops()
        val begun = library.og_drag_begin(token, names.size, names.map(::WString).toTypedArray(), sizes.map { it.coerceAtLeast(0) }.toLongArray()) == 1
        if (!begun) {
            going.remove(token)
            wakeDrops()
        }
        return begun
    }

    /** The app's drop targets switched off for its own drag, to switch back on after it. */
    private val stilled = ArrayList<DropTarget>()

    /**
     * Switches off every drop target in the app's windows for as long as its own drag lasts: let
     * go over its own window, Java's drop handling would take the dragged files into %TEMP%,
     * fetching every byte from the other device (finding 18). Switched off, a window answers the
     * drag with "no drop" and Windows never offers it the files. On the window's (Java's) thread.
     */
    private fun stillDrops() {
        fun still(component: Component) {
            component.dropTarget?.takeIf { it.isActive }?.let {
                it.isActive = false
                stilled += it
            }
            if (component is Container) component.components.forEach(::still)
        }
        Window.getWindows().forEach(::still)
        // A drag never heard to end still lets the windows take drops again in the end.
        Timer(DRAG_LONGEST_MS.toInt() + 1_000) { wakeDrops() }.apply { isRepeats = false }.start()
    }

    /** Lets the app's windows take drops again, once none of its drags is under way. */
    private fun wakeDrops() = SwingUtilities.invokeLater {
        if (dragging) return@invokeLater
        stilled.forEach { it.isActive = true }
        stilled.clear()
    }

    /**
     * Called by the library, on one of COM's threads, when Explorer wants a dropped file's bytes;
     * with index -1, on the window's thread, when the drag is let go.
     */
    private fun fetched(token: Int, index: Int) {
        if (index < 0) {
            going.remove(token)
            wakeDrops()
            return
        }
        val library = library ?: return
        val fetch = drags[token] ?: return library.og_drag_done(token, index, 0, null)
        val into = File(folder, "$token-$index").apply { mkdirs() }
        runCatching {
            fetch(index, into) { file -> library.og_drag_done(token, index, if (file != null) 1 else 0, file?.let { WString(it.absolutePath) }) }
        }.onFailure { library.og_drag_done(token, index, 0, null) }
    }
}
