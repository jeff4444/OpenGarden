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

import com.sun.nio.file.ExtendedWatchEventModifier
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Hears changes in the person's folders and says which folders changed: at most once a second,
 * however much is changing. Windows reports each whole tree at once (ReadDirectoryChangesW), so
 * nothing is walked and nothing is asked again and again. It starts only once a page has asked
 * for files or photos, and then waits on Windows, costing nothing while nothing changes.
 */
internal class FolderWatch(private val trees: List<Path>, private val heard: (Set<Path>) -> Unit) {
    private val started = AtomicBoolean(false)
    private val pending = ConcurrentHashMap.newKeySet<Path>()
    private val later = Executors.newSingleThreadScheduledExecutor { Thread(it, "folder-changes").apply { isDaemon = true } }
    private var waiting = false

    /** Whether changes are being heard: until then, what is kept of the folders is asked again after a while. */
    @Volatile var hearing = false
        private set

    /** When it started hearing, by this PC's clock. */
    @Volatile var since = 0L
        private set

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val service = runCatching { FileSystems.getDefault().newWatchService() }.getOrNull() ?: return
        val keys = HashMap<WatchKey, Path>()
        for (tree in trees) {
            val key = runCatching { tree.register(service, KINDS, ExtendedWatchEventModifier.FILE_TREE) }
                // Not on Windows (trying it out on a Mac): the folder itself, not what is inside its folders.
                .recoverCatching { tree.register(service, *KINDS) }
                .getOrNull() ?: continue
            keys[key] = tree
        }
        if (keys.isEmpty()) return
        since = System.currentTimeMillis()
        hearing = true
        thread(name = "folder-watch", isDaemon = true) {
            while (keys.isNotEmpty()) {
                val key = runCatching { service.take() }.getOrNull() ?: break
                val tree = keys[key]
                if (tree != null) {
                    for (event in key.pollEvents()) {
                        val changed = (event.context() as? Path)?.let(tree::resolve)
                        // (add, not +=: a Path is also a list of its names)
                        pending.add(if (changed == null || event.kind() == StandardWatchEventKinds.OVERFLOW) tree else changed.parent ?: tree)
                    }
                }
                if (!key.reset()) keys.remove(key)
                soon()
            }
            hearing = false
        }
    }

    /** A second after the first change heard, everything heard since, once. */
    private fun soon() {
        synchronized(this) {
            if (waiting) return
            waiting = true
        }
        later.schedule({
            // Anything heard from here on is for the next time.
            synchronized(this) { waiting = false }
            val batch = HashSet<Path>()
            val each = pending.iterator()
            while (each.hasNext()) {
                batch.add(each.next())
                each.remove()
            }
            if (batch.isNotEmpty()) runCatching { heard(batch) }
        }, 1, TimeUnit.SECONDS)
    }

    private companion object {
        val KINDS = arrayOf(StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE, StandardWatchEventKinds.ENTRY_MODIFY)
    }
}
