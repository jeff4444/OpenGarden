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

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BOOLEAN
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * The few things the app asks of AppKit about itself, through Java's foreign-function API (the
 * app's own process, so not the native layer): a Dock icon only while the window is open, coming
 * to the front, and whether a mouse button is held. What changes the app runs on AppKit's main
 * thread. If any of it can't be reached, nothing happens and the app works as before.
 */
internal object AppKit {
    private val linker = Linker.nativeLinker()
    private val arena = Arena.global()

    private val objc: SymbolLookup? = runCatching { SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", arena) }.getOrNull()

    private fun find(name: String): MemorySegment? =
        objc?.find(name)?.orElse(null) ?: linker.defaultLookup().find(name).orElse(null)

    private fun function(name: String, descriptor: FunctionDescriptor): MethodHandle? =
        runCatching { find(name)?.let { linker.downcallHandle(it, descriptor) } }.getOrNull()

    private val getClass = function("objc_getClass", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val selector = function("sel_registerName", FunctionDescriptor.of(ADDRESS, ADDRESS))

    // objc_msgSend is called with the exact shape of each method, as arm64 requires.
    private val sendForObject = function("objc_msgSend", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))
    private val sendForNumber = function("objc_msgSend", FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS))
    private val sendWithNumber = function("objc_msgSend", FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, ADDRESS, JAVA_LONG))
    private val sendWithYesNo = function("objc_msgSend", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_BOOLEAN))

    private val dispatchAsync = function("dispatch_async_f", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS))
    private val mainQueue: MemorySegment? = runCatching { find("_dispatch_main_q") }.getOrNull()

    private val names = HashMap<String, MemorySegment>()

    @Synchronized
    private fun cString(text: String): MemorySegment = names.getOrPut(text) { arena.allocateFrom(text) }

    private fun type(name: String): MemorySegment? = getClass?.invokeWithArguments(cString(name)) as MemorySegment?
    private fun sel(name: String): MemorySegment? = selector?.invokeWithArguments(cString(name)) as MemorySegment?

    /** What [onMain] is to do, carried as the dispatched call's context. */
    private const val SHOW = 1L
    private const val HIDE = 2L
    private const val FORWARD = 3L

    private val onMainStub: MemorySegment? = runCatching {
        val handle = MethodHandles.lookup().findStatic(AppKit::class.java, "onMain", MethodType.methodType(Void.TYPE, MemorySegment::class.java))
        linker.upcallStub(handle, FunctionDescriptor.ofVoid(ADDRESS), arena)
    }.getOrNull()

    /** Called by AppKit's main thread, through [onMainStub]. */
    @JvmStatic
    fun onMain(context: MemorySegment) {
        runCatching {
            val app = sendForObject?.invokeWithArguments(type("NSApplication"), sel("sharedApplication")) as MemorySegment? ?: return
            if (app.address() == 0L) return
            when (context.address()) {
                // 0 is NSApplicationActivationPolicyRegular, 1 Accessory (the menu bar only).
                SHOW -> {
                    sendWithNumber?.invokeWithArguments(app, sel("setActivationPolicy:"), 0L)
                    sendWithYesNo?.invokeWithArguments(app, sel("activateIgnoringOtherApps:"), true)
                }
                HIDE -> sendWithNumber?.invokeWithArguments(app, sel("setActivationPolicy:"), 1L)
                FORWARD -> sendWithYesNo?.invokeWithArguments(app, sel("activateIgnoringOtherApps:"), true)
            }
        }
    }

    private fun onMain(what: Long) {
        val queue = mainQueue ?: return
        val stub = onMainStub ?: return
        runCatching { dispatchAsync?.invokeWithArguments(queue, MemorySegment.ofAddress(what), stub) }
    }

    /** The app in the Dock (and the app switcher) and in front, or only in the menu bar. */
    fun dockIcon(shown: Boolean) = onMain(if (shown) SHOW else HIDE)

    /** Brings the app to the front, for a dialog it shows from the menu bar. */
    fun comeForward() = onMain(FORWARD)

    /** Whether a mouse button is held down anywhere on screen (a drag may be on its way). */
    fun pointerHeld(): Boolean = runCatching {
        val held = sendForNumber?.invokeWithArguments(type("NSEvent"), sel("pressedMouseButtons")) as Long? ?: 0L
        held != 0L
    }.getOrDefault(false)
}
