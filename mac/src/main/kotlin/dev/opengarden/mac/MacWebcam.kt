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

import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveListener
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.VideoWant
import dev.opengarden.desktop.Native
import dev.opengarden.ui.Webcam
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * OpenGarden Camera, as the Camera tab's "Use as this Mac's camera" sets it: which device's camera
 * feeds the camera other apps see. The phone's camera runs only while an app reads OpenGarden
 * Camera: the native layer says when the first opens it and at which size (`camera.readers`), and
 * this starts a session to the camera extension (Output.WEBCAM, cropped to exactly that size); after
 * the last app closes it, the session stops, and the phone's camera with it.
 *
 * Turned on the first time, it asks macOS to turn on the camera extension, which macOS has the
 * person allow once in System Settings.
 */
class MacWebcam(
    private val live: Live,
    private val native: Native?,
    /** Where the choice is kept: the device and camera, a line each. */
    private val file: File,
    /** The app's own program, which alone may ask macOS about the extension; null outside an installed app. */
    private val program: File?,
    private val note: (String) -> Unit = {},
) : Webcam {
    override val name = "OpenGarden Camera"

    @Volatile override var device: String? = null
        private set

    @Volatile override var camera: String? = null
        private set

    // macOS doesn't say which app reads a camera.
    override val user: String? = null

    @Volatile override var problem: String? = null
        private set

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
        native?.on("camera.readers") { heard(it) }
        // The session ending at the other end (the phone went away, its camera was taken) is
        // started again by the next change, or when an app opens the camera again.
        live.listen(object : LiveListener {
            override fun ended(session: String, why: String?) {
                if (session == this@MacWebcam.session) {
                    this@MacWebcam.session = null
                    if (why != null) {
                        note("webcam: ended: $why")
                        problem = why
                    }
                    changed()
                }
            }
        })
        thread(name = "webcam-watch", isDaemon = true) { native?.ask("camera.watch", 10)?.let(::heard) }
    }

    override fun use(device: String?, camera: String?) {
        val was = this.device to this.camera
        this.device = device
        this.camera = camera
        problem = null
        runCatching { file.parentFile?.mkdirs(); file.writeText("${device.orEmpty()}\n${camera.orEmpty()}\n") }
        changed()
        thread(name = "webcam-use", isDaemon = true) {
            if (device != null) turnOnExtension()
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
                    val why = error.cause?.message ?: error.message
                    note("webcam: couldn't start: $why")
                    problem = why
                } else if (readers == 0) {
                    // Every app closed the camera while it started.
                    live.stop(id)
                } else {
                    session = id
                    problem = null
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
     * Has macOS turn on the camera extension if it isn't: the first time, the person allows it
     * in System Settings (macOS shows the way). Through the app's own program, which alone may ask.
     */
    private fun turnOnExtension() {
        val program = program ?: return
        fun ask(what: String): List<String> = runCatching {
            val process = ProcessBuilder(program.absolutePath, "--camera-extension", what).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().readLines().also { process.waitFor() }
        }.getOrDefault(emptyList())
        val status = ask("status").lastOrNull().orEmpty()
        note("webcam: extension $status")
        if (status == "status: on") return
        val answer = ask("activate")
        note("webcam: activate: ${answer.joinToString(", ")}")
        if (answer.any { it == "on" }) native?.ask("camera.watch", 10)?.let(::heard)
    }

    companion object {
        /** The app's own program (OpenGarden.app/Contents/MacOS/OpenGarden), from where the native layer is. */
        fun program(): File? = System.getProperty("opengarden.native")?.let(::File)?.parentFile?.let { File(it, "OpenGarden") }?.takeIf { it.canExecute() }
    }
}
