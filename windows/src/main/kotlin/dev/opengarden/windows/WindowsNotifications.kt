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
import java.net.URLDecoder
import java.util.concurrent.Executors
import javax.imageio.ImageIO

/**
 * What other devices are doing with this PC, as Windows' own notifications (windows/native/src/
 * notify.cpp shows them). The first one registers OpenGarden's app ID for the person, with its
 * icon, and, in the installed app, the opengarden: links its buttons use: Stop and a click on it
 * come back through OpenGarden.exe to the copy that runs ([WindowsLinks]), and Show in Explorer
 * opens the folder itself.
 */
internal class WindowsNotifications(
    private val native: Native,
    /** The garden's folder: the icon Windows shows beside them is drawn there. */
    private val folder: File,
    /** OpenGarden.exe, in the installed app; null when run from the source (no links then). */
    private val app: File?,
    /** The icon, drawn at [side] pixels. */
    private val icon: (side: Int) -> java.awt.image.BufferedImage,
) {
    /** One at a time, in order, off the caller's thread: the native layer may take a moment. */
    private val queue = Executors.newSingleThreadExecutor { Thread(it, "notifications").apply { isDaemon = true } }
    @Volatile private var ready = false

    /** The person dismissed one, or cleared it from the notification centre. */
    @Volatile var cleared: ((key: String) -> Unit)? = null

    init {
        native.on("notify.cleared") { message -> message["key"]?.jsonPrimitive?.content?.let { key -> cleared?.invoke(key) } }
    }

    fun show(key: String, title: String, text: String, quiet: Boolean, stoppable: Boolean, folder: File? = null) = queue.execute {
        setUp()
        native.ask("notify.show") {
            put("key", key)
            put("title", title)
            put("text", text)
            put("quiet", quiet)
            put("stoppable", stoppable && app != null)
            folder?.let { put("folder", it.absolutePath) }
        }
    }

    fun remove(key: String) = queue.execute { native.tell("notify.remove") { put("key", key) } }

    private fun setUp() {
        if (ready) return
        val png = File(folder, "notify-icon.png")
        runCatching { ImageIO.write(icon(256), "png", png) }
        native.ask("notify.setup") {
            if (png.isFile) put("icon", png.absolutePath)
            app?.let { put("app", it.absolutePath) }
        }
        ready = true
    }
}

/**
 * The opengarden: links a notification's buttons open (OpenGarden.exe is started with the link):
 * `opengarden://open/` shows OpenGarden, `opengarden://stop/<key>` stops what that notification
 * is about, `opengarden://clear/<key>` says it was cleared.
 */
internal object WindowsLinks {
    data class Link(val action: String, val key: String)

    /** The link among what OpenGarden.exe was started with, if any. */
    fun asked(args: List<String>): Link? = args.firstNotNullOfOrNull(::parse)

    fun parse(link: String): Link? {
        if (!link.startsWith("opengarden:", ignoreCase = true)) return null
        val rest = link.substringAfter(':').trimStart('/')
        val action = rest.substringBefore('/').lowercase()
        val key = runCatching { URLDecoder.decode(rest.substringAfter('/', ""), Charsets.UTF_8) }.getOrNull() ?: return null
        return when (action) {
            "open" -> Link("open", "")
            "stop", "clear" -> if (key.isEmpty()) null else Link(action, key)
            else -> null
        }
    }
}
