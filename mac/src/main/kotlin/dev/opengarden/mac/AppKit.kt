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
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * The few things the app asks of AppKit about itself, through Java's foreign-function API (the
 * app's own process, so not the native layer): a Dock icon only while the window is open, coming
 * to the front, bringing the window to the Space the person is on, whether a mouse button is held, letting OpenGarden Media come to the front, and
 * (from Core Graphics) the displays and whether Screen Recording and Accessibility are given. What
 * changes the app runs on AppKit's main thread. If any of it can't be reached, nothing happens and
 * the app works as before.
 */
internal object AppKit {
    private val linker = Linker.nativeLinker()
    private val arena = Arena.global()

    private val objc: SymbolLookup? = runCatching { SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", arena) }.getOrNull()

    // Frameworks live in the system's shared cache rather than as files: opened by name.
    private val graphics: SymbolLookup? = runCatching { SymbolLookup.libraryLookup("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics", arena) }.getOrNull()
    private val services: SymbolLookup? = runCatching { SymbolLookup.libraryLookup("/System/Library/Frameworks/ApplicationServices.framework/ApplicationServices", arena) }.getOrNull()

    private fun find(name: String): MemorySegment? =
        objc?.find(name)?.orElse(null) ?: graphics?.find(name)?.orElse(null) ?: services?.find(name)?.orElse(null)
            ?: linker.defaultLookup().find(name).orElse(null)

    private fun function(name: String, descriptor: FunctionDescriptor): MethodHandle? =
        runCatching { find(name)?.let { linker.downcallHandle(it, descriptor) } }.getOrNull()

    private val getClass = function("objc_getClass", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val selector = function("sel_registerName", FunctionDescriptor.of(ADDRESS, ADDRESS))

    // objc_msgSend is called with the exact shape of each method, as arm64 requires.
    private val sendForObject = function("objc_msgSend", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))
    private val sendForNumber = function("objc_msgSend", FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS))
    private val sendWithNumber = function("objc_msgSend", FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, ADDRESS, JAVA_LONG))
    private val sendWithYesNo = function("objc_msgSend", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_BOOLEAN))

    private val sendWithPid = function("objc_msgSend", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT))
    private val sendWithObject = function("objc_msgSend", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS))
    private val sendAsking = function("objc_msgSend", FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, ADDRESS, ADDRESS))
    private val sendForYesNo = function("objc_msgSend", FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, ADDRESS))
    private val sendForItem = function("objc_msgSend", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG))
    private val sendWithFlags = function("objc_msgSend", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_LONG))

    // Core Graphics and Accessibility: plain C, safe on any thread.
    private val screenCaptureGiven = function("CGPreflightScreenCaptureAccess", FunctionDescriptor.of(JAVA_BOOLEAN))
    private val accessibilityGiven = function("AXIsProcessTrusted", FunctionDescriptor.of(JAVA_BOOLEAN))
    private val activeDisplays = function("CGGetActiveDisplayList", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS))
    private val mainDisplay = function("CGMainDisplayID", FunctionDescriptor.of(JAVA_INT))
    private val pixelsWide = function("CGDisplayPixelsWide", FunctionDescriptor.of(JAVA_LONG, JAVA_INT))
    private val pixelsHigh = function("CGDisplayPixelsHigh", FunctionDescriptor.of(JAVA_LONG, JAVA_INT))
    private val builtIn = function("CGDisplayIsBuiltin", FunctionDescriptor.of(JAVA_INT, JAVA_INT))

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
    private const val YIELD = 4L
    private const val HERE = 5L
    private const val SETTLE = 6L

    // NSWindow's style mask and collection behavior bits.
    private const val TITLED = 1L
    private const val FULL_SCREEN = 1L shl 14
    private const val ALL_SPACES = 1L
    private const val TO_ACTIVE_SPACE = 1L shl 1

    /** The windows [HERE] moved, by address, with the collection behavior each had before. Touched on the main thread only. */
    private val moved = HashMap<Long, Long>()

    /** Whether a [SETTLE] is on its way. Main thread only. */
    private var settling = false

    /** The app's windows, from AppKit: called on the main thread. */
    private fun windows(app: MemorySegment): List<MemorySegment> {
        val list = sendForObject?.invokeWithArguments(app, sel("windows")) as MemorySegment? ?: return emptyList()
        if (list.address() == 0L) return emptyList()
        val count = sendForNumber?.invokeWithArguments(list, sel("count")) as Long? ?: 0L
        return (0 until count).mapNotNull { (sendForItem?.invokeWithArguments(list, sel("objectAtIndex:"), it) as MemorySegment?)?.takeIf { window -> window.address() != 0L } }
    }

    /** Callers of [dockIcon] waiting for their change to be made, in the order they asked. */
    private val applied = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.CountDownLatch>()

    /** The process [YIELD] lets come to the front. */
    @Volatile private var yieldTo = 0

    private val onMainStub: MemorySegment? = runCatching {
        val handle = MethodHandles.lookup().findStatic(AppKit::class.java, "onMain", MethodType.methodType(Void.TYPE, MemorySegment::class.java))
        linker.upcallStub(handle, FunctionDescriptor.ofVoid(ADDRESS), arena)
    }.getOrNull()

    /** Called by AppKit's main thread, through [onMainStub]. */
    @JvmStatic
    fun onMain(context: MemorySegment) {
        try {
            work(context)
        } finally {
            if (context.address() == SHOW || context.address() == HIDE) applied.poll()?.countDown()
        }
    }

    private fun work(context: MemorySegment) {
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
                // macOS 14 and later only let an app come forward that the app in front lets.
                YIELD -> {
                    val other = sendWithPid?.invokeWithArguments(type("NSRunningApplication"), sel("runningApplicationWithProcessIdentifier:"), yieldTo) as MemorySegment?
                    val can = sendAsking?.invokeWithArguments(app, sel("respondsToSelector:"), sel("yieldActivationToApplication:")) as Boolean? ?: false
                    if (other != null && other.address() != 0L && can) sendWithObject?.invokeWithArguments(app, sel("yieldActivationToApplication:"), other)
                }
                // A window left on another Space (another app's full-screen one, where it opened)
                // comes to the one the person is on: macOS moves a window that may go to the
                // active Space when it is ordered front. Then the app comes forward, with its
                // window already here. A window already here is left as it is.
                HERE -> {
                    var any = false
                    for (window in windows(app)) {
                        if (sendForYesNo?.invokeWithArguments(window, sel("isVisible")) != true) continue
                        if (sendForYesNo?.invokeWithArguments(window, sel("isOnActiveSpace")) == true) continue
                        val style = sendForNumber?.invokeWithArguments(window, sel("styleMask")) as Long? ?: continue
                        if (style and TITLED == 0L || style and FULL_SCREEN != 0L) continue
                        if (window.address() !in moved) {
                            val behavior = sendForNumber?.invokeWithArguments(window, sel("collectionBehavior")) as Long? ?: continue
                            if (behavior and (ALL_SPACES or TO_ACTIVE_SPACE) != 0L) continue
                            moved[window.address()] = behavior
                            sendWithFlags?.invokeWithArguments(window, sel("setCollectionBehavior:"), behavior or TO_ACTIVE_SPACE)
                        }
                        sendWithObject?.invokeWithArguments(window, sel("orderFront:"), MemorySegment.NULL)
                        any = true
                    }
                    if (any) {
                        sendWithYesNo?.invokeWithArguments(app, sel("activateIgnoringOtherApps:"), true)
                        if (!settling) {
                            settling = true
                            java.util.Timer("settle", true).schedule(object : java.util.TimerTask() {
                                override fun run() {
                                    onMain(SETTLE)
                                }
                            }, 1_500)
                        }
                    }
                }
                // Once moved, each goes back to how macOS had it (only windows still open are touched).
                SETTLE -> {
                    settling = false
                    for (window in windows(app)) {
                        val behavior = moved[window.address()] ?: continue
                        sendWithFlags?.invokeWithArguments(window, sel("setCollectionBehavior:"), behavior)
                    }
                    moved.clear()
                }
            }
        }
    }

    /** Has AppKit's main thread do [what]; false if it couldn't be asked. */
    private fun onMain(what: Long): Boolean {
        val queue = mainQueue ?: return false
        val stub = onMainStub ?: return false
        val send = dispatchAsync ?: return false
        return runCatching { send.invokeWithArguments(queue, MemorySegment.ofAddress(what), stub) }.isSuccess
    }

    /**
     * The app in the Dock (and the app switcher) and in front, or only in the menu bar. Returns
     * once AppKit has made the change (or after a second): a window opened before it, while the
     * app is in the menu bar only, goes on whatever Space is in front, another app's full-screen
     * one too, and stays there.
     */
    fun dockIcon(shown: Boolean) {
        val done = java.util.concurrent.CountDownLatch(1)
        applied += done
        if (!onMain(if (shown) SHOW else HIDE)) {
            applied -= done
            return
        }
        done.await(1, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Brings the app to the front, for a dialog it shows from the menu bar. */
    fun comeForward() {
        onMain(FORWARD)
    }

    /** Brings a window of the app that is on another Space to the one the person is on, and the app to the front; nothing if none is. */
    fun bringHere() {
        onMain(HERE)
    }

    /**
     * Lets the process [pid] (OpenGarden Media opening a window the person asked for here) come
     * to the front: macOS gives way only when the app in front says so.
     */
    fun yieldTo(pid: Int) {
        yieldTo = pid
        onMain(YIELD)
    }

    /** Whether Screen Recording is given to OpenGarden, without asking. */
    fun screenRecording(): Boolean = runCatching { screenCaptureGiven?.invokeWithArguments() as Boolean? ?: false }.getOrDefault(false)

    /** Whether Accessibility is given to OpenGarden (to post the mouse and keys), without asking. */
    fun accessibility(): Boolean = runCatching { accessibilityGiven?.invokeWithArguments() as Boolean? ?: false }.getOrDefault(false)

    /** This Mac's displays: id, whether built in, and size in pixels; the main one first. */
    fun displays(): List<Triple<Int, Boolean, Pair<Int, Int>>> = runCatching {
        Arena.ofConfined().use { scratch ->
            val ids = scratch.allocate(JAVA_INT, 16)
            val count = scratch.allocate(JAVA_INT)
            if (activeDisplays?.invokeWithArguments(16, ids, count) as Int? != 0) return@use emptyList()
            val main = mainDisplay?.invokeWithArguments() as Int? ?: 0
            (0 until count.get(JAVA_INT, 0)).map { ids.getAtIndex(JAVA_INT, it.toLong()) }
                .sortedBy { if (it == main) 0 else 1 }
                .map { id ->
                    val size = (pixelsWide?.invokeWithArguments(id) as Long? ?: 0L).toInt() to (pixelsHigh?.invokeWithArguments(id) as Long? ?: 0L).toInt()
                    Triple(id, (builtIn?.invokeWithArguments(id) as Int? ?: 0) != 0, size)
                }
        }
    }.getOrDefault(emptyList())

    /** Whether a mouse button is held down anywhere on screen (a drag may be on its way). */
    fun pointerHeld(): Boolean = runCatching {
        val held = sendForNumber?.invokeWithArguments(type("NSEvent"), sel("pressedMouseButtons")) as Long? ?: 0L
        held != 0L
    }.getOrDefault(false)

    private val classMethod = function("class_getClassMethod", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))
    private val setImplementation = function("method_setImplementation", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))

    /**
     * Keeps the JVM's menu bar mark from registering OpenGarden with macOS's old notifications
     * (NSUserNotificationCenter). java.awt.TrayIcon asks for their default center as it is made,
     * for TrayIcon.displayMessage, which OpenGarden never uses; that alone asks the person whether
     * OpenGarden may notify (on a Mac that hasn't seen it before), lists it in System Settings
     * beside OpenGarden Notices, which posts the real ones (MacNotices), and leaves macOS refusing
     * notifications in the app's own name. Here that center is nil from then on, and what AWT asks
     * of it does nothing. Called before the mark is made; if it can't be done, nothing changes.
     * True once it is done.
     */
    @Synchronized
    fun noOldNotifications(): Boolean = noOld || runCatching {
        val center = type("NSUserNotificationCenter")?.takeIf { it.address() != 0L } ?: return false
        val method = classMethod?.invokeWithArguments(center, sel("defaultUserNotificationCenter")) as MemorySegment? ?: return false
        if (method.address() == 0L) return false
        val nothing = linker.upcallStub(
            MethodHandles.lookup().findStatic(AppKit::class.java, "noCenter", MethodType.methodType(MemorySegment::class.java, MemorySegment::class.java, MemorySegment::class.java)),
            FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS),
            arena,
        )
        val before = setImplementation?.invokeWithArguments(method, nothing) as MemorySegment? ?: return false
        noOld = before.address() != 0L
        noOld
    }.getOrDefault(false)

    @Volatile private var noOld = false

    /** +[NSUserNotificationCenter defaultUserNotificationCenter] once [noOldNotifications] has run: none. */
    @JvmStatic
    fun noCenter(self: MemorySegment, command: MemorySegment): MemorySegment = MemorySegment.NULL
}
