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

package dev.opengarden.mac

import dev.opengarden.desktop.DragOutPlatform
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dragging files and photos that are on another device out of OpenGarden's window into Finder:
 * the system's file promises, through the app's own library (mac/drag), which this process loads
 * since a drag must start in the process whose window the pointer is in. Where it is dropped,
 * macOS names the folder and waits; the file is fetched there and macOS is told it is in place.
 */
internal object MacDragOut : DragOutPlatform {
    private val linker = Linker.nativeLinker()
    private val arena = Arena.global()

    /** The library: in the app beside the Java runtime's own, or beside the native layer in a build. */
    private val library: SymbolLookup? = runCatching {
        val native = System.getProperty("opengarden.native")?.let(::File) ?: return@runCatching null
        val inApp = File(native.parentFile.parentFile, "app/native/libopengarden-drag.dylib")
        val inBuild = File(native.parentFile.parentFile, "drag/libopengarden-drag.dylib")
        val file = listOf(inApp, inBuild).firstOrNull { it.isFile } ?: return@runCatching null
        SymbolLookup.libraryLookup(file.toPath(), arena)
    }.getOrNull()

    private fun function(name: String, descriptor: FunctionDescriptor): MethodHandle? =
        runCatching { library?.find(name)?.orElse(null)?.let { linker.downcallHandle(it, descriptor) } }.getOrNull()

    private val begin = function("og_drag_begin", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS))
    private val done = function("og_drag_done", FunctionDescriptor.ofVoid(JAVA_INT, JAVA_INT, JAVA_INT))
    private val setFetcher = function("og_drag_set_fetcher", FunctionDescriptor.ofVoid(ADDRESS))
    private val test = function("og_drag_test", FunctionDescriptor.ofVoid(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS))

    /** Each drag's way to fetch what is dropped, by its token. */
    private val drags = ConcurrentHashMap<Int, (Int, File, (File?) -> Unit) -> Unit>()
    private val tokens = AtomicInteger(1)

    /** Whether dragging out can be done here: the library is in place. */
    val ready: Boolean = runCatching {
        val handle = MethodHandles.lookup().findStatic(MacDragOut::class.java, "fetch", MethodType.methodType(Void.TYPE, Int::class.java, Int::class.java, MemorySegment::class.java))
        val stub = linker.upcallStub(handle, FunctionDescriptor.ofVoid(JAVA_INT, JAVA_INT, ADDRESS), arena)
        setFetcher!!.invoke(stub)
        begin != null && done != null
    }.getOrDefault(false)

    override fun start(names: List<String>, sizes: List<Long>, fetch: (index: Int, folder: File, done: (File?) -> Unit) -> Unit): Boolean {
        if (!ready || names.isEmpty()) return false
        val token = tokens.getAndIncrement()
        drags[token] = fetch
        return Arena.ofConfined().use { local ->
            val list = local.allocate(ADDRESS, names.size.toLong())
            names.forEachIndexed { i, name -> list.setAtIndex(ADDRESS, i.toLong(), local.allocateFrom(name)) }
            (begin!!.invoke(token, names.size, list) as Int) == 1
        }
    }

    /** Tests only: as if [names] had been dragged out and dropped in [folder]. */
    fun test(names: List<String>, folder: File, fetch: (index: Int, folder: File, done: (File?) -> Unit) -> Unit) {
        if (!ready) return
        val token = tokens.getAndIncrement()
        drags[token] = fetch
        Arena.ofConfined().use { local ->
            val list = local.allocate(ADDRESS, names.size.toLong())
            names.forEachIndexed { i, name -> list.setAtIndex(ADDRESS, i.toLong(), local.allocateFrom(name)) }
            test?.invoke(token, names.size, list, local.allocateFrom(folder.absolutePath))
        }
    }

    /** Called by the library, on a thread of its own, once something dragged out was dropped in [folder]. */
    @JvmStatic
    fun fetch(token: Int, index: Int, folder: MemorySegment) {
        val path = runCatching { folder.reinterpret(4096).getString(0) }.getOrNull()
        val fetch = drags[token]
        if (path == null || fetch == null) {
            done?.invoke(token, index, 0)
            return
        }
        runCatching { fetch(index, File(path)) { file -> runCatching { done?.invoke(token, index, if (file != null) 1 else 0) } } }
            .onFailure { done?.invoke(token, index, 0) }
    }
}
