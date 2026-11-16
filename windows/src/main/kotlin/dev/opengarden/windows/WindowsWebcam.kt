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

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.ShellAPI
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.VideoWant
import dev.opengarden.ui.Webcam
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** OpenGarden Camera from the app's side: who reads it, and putting it on this PC. Media's, through [WindowsLive]. */
interface CameraMedia {
    /** Hears `camera.readers {count, width?, height?}` as it changes. */
    fun onReaders(heard: (JsonObject) -> Unit)

    /** How it is now: `{count, width?, height?, on, installed, current}`; null when Media didn't answer. */
    fun watchCamera(): JsonObject?

    /** Installs it (Windows asks the person for an administrator, once) and has Media make it. True when it is there. */
    fun installCamera(): Boolean
}

/**
 * OpenGarden Camera, the webcam other apps on this PC can choose (Camera, Teams, Zoom, a browser),
 * fed by a garden device's camera, as the Mac's ([dev.opengarden.mac.MacWebcam] in mac/): the
 * phone's camera runs only while an app reads OpenGarden Camera, at exactly the size that app
 * chose; when the last app closes it, the phone's stops. The choice of device and camera is kept
 * in [file], a line each.
 *
 * The camera is a media source Windows' Camera Frame Server loads (windows/native/camera), so it
 * is installed once with an administrator's leave: the first time the person switches it on.
 * Windows doesn't say which app reads a camera, so [user] is null.
 */
class WindowsWebcam(
    private val live: Live,
    /** Media's side of the camera; null in tests, where readers are [heard] by hand. */
    private val media: CameraMedia?,
    private val file: File,
    private val note: (String) -> Unit = {},
) : Webcam {
    override val name = "OpenGarden Camera"

    @Volatile override var device: String? = null
        private set

    @Volatile override var camera: String? = null
        private set

    override val user: String? = null

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** How many apps read OpenGarden Camera now, and at which size. */
    @Volatile private var readers = 0
    @Volatile private var size: Format? = null

    /** The session feeding it, once granted. */
    @Volatile private var session: String? = null
    @Volatile private var starting = false

    init {
        runCatching { file.readLines() }.getOrNull()?.let { lines ->
            device = lines.getOrNull(0)?.takeIf { it.isNotBlank() }
            camera = lines.getOrNull(1)?.takeIf { it.isNotBlank() }
        }
        media?.onReaders { heard(it) }
        // The session ending at the other end (the phone went away, its Camera switch went off) is
        // started again by the next change, or when an app opens the camera again.
        live.listen(object : LiveListener {
            override fun ended(session: String, why: String?) {
                if (session == this@WindowsWebcam.session) {
                    this@WindowsWebcam.session = null
                    if (why != null) note("webcam: ended: $why")
                    changed()
                }
            }
        })
        if (media != null) thread(name = "webcam-watch", isDaemon = true) { media.watchCamera()?.let(::heard) }
    }

    override fun use(device: String?, camera: String?) {
        val was = this.device to this.camera
        this.device = device
        this.camera = camera
        runCatching { file.parentFile?.mkdirs(); file.writeText("${device.orEmpty()}\n${camera.orEmpty()}\n") }
        changed()
        thread(name = "webcam-use", isDaemon = true) {
            if (device != null) install()
            if (was != (device to camera)) restart()
        }
    }

    override fun listen(changed: () -> Unit): Closeable {
        listeners += changed
        return Closeable { listeners -= changed }
    }

    private fun changed() = listeners.forEach { runCatching { it() } }

    internal fun heard(event: JsonObject) {
        val count = event["count"]?.jsonPrimitive?.intOrNull ?: 0
        val width = event["width"]?.jsonPrimitive?.intOrNull
        val height = event["height"]?.jsonPrimitive?.intOrNull
        val newSize = if (width != null && height != null) Format(width, height, 30) else size
        val sizeChanged = newSize != size
        readers = count
        size = newSize
        thread(name = "webcam-readers", isDaemon = true) {
            when {
                count == 0 -> stop()
                session == null -> start()
                // The app chose another size: the phone is asked for exactly that one.
                sizeChanged -> restart()
            }
        }
    }

    @Synchronized
    private fun start() {
        val from = device ?: return
        if (readers == 0 || session != null || starting) return
        val exact = size ?: Format(1280, 720, 30)
        starting = true
        val request = Request(
            kind = Kind.CAMERA,
            camera = camera,
            video = VideoWant(maxSide = maxOf(exact.width, exact.height), fps = exact.fps, exact = exact),
            audio = null,
        )
        live.start(from, request, Output.WEBCAM).whenComplete { id, error ->
            synchronized(this) {
                starting = false
                if (error != null) {
                    note("webcam: couldn't start: ${error.cause?.message ?: error.message}")
                } else if (readers == 0) {
                    // Every app closed the camera while it started.
                    live.stop(id)
                } else {
                    session = id
                }
            }
            changed()
        }
    }

    @Synchronized
    private fun stop() {
        session?.let(live::stop)
        session = null
        changed()
    }

    private fun restart() {
        stop()
        start()
    }

    /**
     * Puts OpenGarden Camera on this PC if it isn't: Windows asks the person, once, to let
     * OpenGarden make a change (it goes in Program Files, where Windows' camera service can load
     * it). Turned down, the camera stays off and the choice stays for next time.
     */
    private fun install() {
        val media = media ?: return
        val state = media.watchCamera()
        // On, and the one this copy of OpenGarden carries: nothing to do. An older one (OpenGarden
        // was updated) is installed again, with the same one question from Windows.
        val on = state?.get("on")?.jsonPrimitive?.booleanOrNull == true
        val current = state?.get("current")?.jsonPrimitive?.booleanOrNull ?: true
        if (on && current) return
        note(if (on) "webcam: updating OpenGarden Camera" else "webcam: installing OpenGarden Camera")
        val done = media.installCamera()
        note(if (done) "webcam: OpenGarden Camera is on" else "webcam: OpenGarden Camera wasn't installed")
        if (done) media.watchCamera()?.let(::heard)
    }
}

/** A program run with an administrator's rights, after Windows asks the person (UAC). */
internal object Elevated {
    /** Runs [program] with [arguments] elevated and waits for it: its exit code, or -1 when it didn't run (turned down, say). */
    fun run(program: File, arguments: String): Int {
        val info = ShellAPI.SHELLEXECUTEINFO().apply {
            fMask = 0x00000040 // SEE_MASK_NOCLOSEPROCESS: a handle to wait on
            lpVerb = "runas"
            lpFile = program.absolutePath
            lpParameters = arguments
            nShow = WinUser.SW_HIDE
        }
        if (!Shell32.INSTANCE.ShellExecuteEx(info) || info.hProcess == null) return -1
        return try {
            Kernel32.INSTANCE.WaitForSingleObject(info.hProcess, WinBase.INFINITE)
            val code = IntByReference()
            if (Kernel32.INSTANCE.GetExitCodeProcess(info.hProcess, code)) code.value else -1
        } finally {
            Kernel32.INSTANCE.CloseHandle(info.hProcess)
        }
    }
}
