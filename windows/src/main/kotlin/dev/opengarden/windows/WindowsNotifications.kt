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

import dev.opengarden.desktop.Native
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.Executors
import javax.imageio.ImageIO

/**
 * What other devices are doing with this PC, as Windows' own notifications (windows/native/src/
 * notify.cpp shows them). Set up as the app starts: OpenGarden's app ID for the person, with its
 * icon, the COM class Windows calls back with a press on one (Stop, Show in Explorer, the
 * notification itself), which the native layer answers while it runs, and the Start menu
 * shortcut, given the app ID and that class, without which Windows shows none of them.
 */
internal class WindowsNotifications(
    private val native: Native,
    /** The garden's folder: the icon Windows shows beside them is drawn there. */
    private val folder: File,
    /** OpenGarden.exe, in the installed app: Windows starts it for a press when OpenGarden isn't running. */
    private val app: File?,
    /** The icon, drawn at [side] pixels. */
    private val icon: (side: Int) -> java.awt.image.BufferedImage,
    /**
     * A press on one (stop, open; shown when Explorer has been shown the file), or its clearing
     * (cleared): the action, and the notification's key.
     */
    private val answered: (action: String, key: String) -> Unit,
) {
    /** One at a time, in order, off the caller's thread: the native layer may take a moment. */
    private val queue = Executors.newSingleThreadExecutor { Thread(it, "notifications").apply { isDaemon = true } }

    init {
        native.on("notify.answered") { message ->
            val key = message["key"]?.jsonPrimitive?.content ?: return@on
            message["action"]?.jsonPrimitive?.content?.let { answered(it, key) }
        }
        native.on("notify.cleared") { message -> message["key"]?.jsonPrimitive?.content?.let { key -> answered("cleared", key) } }
        // Now, not with the first notification: Windows takes a moment to see the shortcut's new
        // app ID, and a press on one left from before (OpenGarden started for it) is heard as soon
        // as the class is there again.
        queue.execute {
            val png = File(folder, "notify-icon.png")
            runCatching { ImageIO.write(icon(256), "png", png) }
            native.ask("notify.setup") {
                if (png.isFile) put("icon", png.absolutePath)
                app?.let { put("app", it.absolutePath) }
            }
        }
    }

    /**
     * One notification, in the place of any with its [key]. [quiet] puts it in the notification
     * centre only, with no banner or sound; [silent] shows it without a sound. [file], sent here,
     * gives it Show in Explorer.
     */
    fun show(key: String, title: String, text: String, quiet: Boolean, silent: Boolean, stoppable: Boolean, file: File? = null, stopLabel: String = "Stop") = queue.execute {
        native.ask("notify.show") {
            put("key", key)
            put("title", title)
            put("text", text)
            put("quiet", quiet)
            put("silent", silent)
            put("stoppable", stoppable)
            // Remove, for a device that joined; a native layer from before it says Stop.
            put("stopLabel", stopLabel)
            file?.let { put("file", it.absolutePath) }
        }
    }

    fun remove(key: String) = queue.execute { native.tell("notify.remove") { put("key", key) } }

    companion object {
        /** The app ID OpenGarden's notifications, its Start menu shortcut and its process carry (as notify.cpp has it). */
        const val APP_ID = "dev.opengarden.OpenGarden"
    }
}
