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

import dev.opengarden.core.Member
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.PageListener
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.ShareTarget
import dev.opengarden.ui.ShareTargets
import androidx.compose.foundation.layout.fillMaxSize
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What a computer's share menu needs: the devices, their pictures, and sending to one. */
interface ShareSource {
    /** Null until the garden is read; then whether this computer is in one. */
    val inGarden: Boolean?

    /** The devices that take files, those here first. */
    fun targets(): List<ShareTarget>

    /** [target]'s picture as a PNG, drawn once for each look. */
    fun picture(target: ShareTarget, dark: Boolean): ByteArray?

    /** A new, empty folder for one share's copies. */
    fun folder(): File

    /**
     * Sends [files] to the device [id]. [copiesIn] is the folder the files were copied into (see
     * [folder]), deleted once they have gone; null when they are the person's own files, where they are.
     */
    fun send(id: String, files: List<File>, copiesIn: File? = null): Sent
}

/** What came of sending: the words to show, or why it couldn't. */
data class Sent(val ok: Boolean, val words: String, val transfers: List<Transfer> = emptyList())

/**
 * What the system's share menus on a computer ask of the garden: the Mac's Share menu (through
 * OpenGarden's Share extension) and Windows' Send to. Which devices take files, their pictures,
 * and sending to one through the same transfers as a device's page, so what is sent shows in the
 * panel and waits for a device that is away.
 *
 * What another app shares may be gone the moment the menu closes (Photos hands over a copy it then
 * deletes), so it arrives here as a copy, in [folder]s of the app's own, each deleted once its
 * transfer is done or cancelled, and any left after a week regardless.
 */
class DesktopShare(
    private val member: Member,
    private val pages: DevicePages,
    appFolder: File,
    /** Draws a device's picture as a PNG, in the light look or the dark; null if it can't. */
    private val draw: (PictureOf, dark: Boolean) -> ByteArray?,
) : ShareSource {
    private val copies = File(appFolder, "shared")

    /** Each transfer's copy, while it is on its way. */
    private val held = ConcurrentHashMap<String, File>()

    private val drawn = ConcurrentHashMap<Pair<PictureOf, Boolean>, ByteArray>()

    init {
        Thread({
            val weekAgo = System.currentTimeMillis() - WEEK
            copies.listFiles()?.filter { it.lastModified() < weekAgo }?.forEach { it.deleteRecursively() }
        }, "shared-tidy").apply { isDaemon = true }.start()
        pages.listen(object : PageListener {
            override fun transfersChanged(transfers: List<Transfer>) {
                for (transfer in transfers) {
                    if (transfer.state != Transfer.State.DONE && transfer.state != Transfer.State.CANCELLED) continue
                    val folder = held.remove(transfer.id) ?: continue
                    // A folder holds one share's copies: it goes with the last of them.
                    if (folder !in held.values) folder.deleteRecursively()
                }
            }
        })
    }

    override val inGarden: Boolean? get() = member.state.inGarden

    override fun targets(): List<ShareTarget> = ShareTargets.of(member.state, pages)

    override fun picture(target: ShareTarget, dark: Boolean): ByteArray? {
        val key = target.picture to dark
        drawn[key]?.let { return it }
        return runCatching { draw(target.picture, dark) }.getOrNull()?.also { drawn[key] = it }
    }

    override fun folder(): File = File(copies, UUID.randomUUID().toString()).apply { mkdirs() }

    override fun send(id: String, files: List<File>, copiesIn: File?): Sent {
        val target = targets().firstOrNull { it.id == id }
        if (target == null) {
            copiesIn?.deleteRecursively()
            val name = member.state.devices.firstOrNull { it.id == id }?.name
            return Sent(false, if (name == null) "That device isn’t in your garden any more." else "$name doesn’t take files.")
        }
        val sendable = files.filter { it.isFile }
        if (sendable.isEmpty()) {
            copiesIn?.deleteRecursively()
            return Sent(false, if (files.any { it.isDirectory }) "Folders can’t be sent yet. Choose the files inside." else "There was nothing to send.")
        }
        val transfers = ShareTargets.send(pages, target, sendable)
        if (copiesIn != null) {
            transfers.forEach { held[it.id] = copiesIn }
            if (transfers.isEmpty()) copiesIn.deleteRecursively()
        }
        val refused = sendable.size - transfers.size
        return Sent(transfers.isNotEmpty(), ShareTargets.said(target, transfers.size, refused), transfers)
    }

    private companion object {
        const val WEEK = 7 * 24 * 60 * 60 * 1000L
    }
}

/**
 * A device's picture as a PNG, 56 points square at twice the pixels, drawn the way the app draws
 * it ([look] wraps it in the app's look, with the pictures other computers gave). Off screen, on
 * whichever thread asks.
 */
internal fun drawPicture(of: PictureOf, dark: Boolean, look: @androidx.compose.runtime.Composable (@androidx.compose.runtime.Composable () -> Unit) -> Unit): ByteArray? {
    val side = 112
    val scene = androidx.compose.ui.ImageComposeScene(side, side, androidx.compose.ui.unit.Density(2f)) {
        look { dev.opengarden.ui.DevicePicture(of, androidx.compose.ui.Modifier.fillMaxSize()) }
    }
    return try {
        // A few frames: pictures load on the first.
        var image = scene.render()
        for (frame in 1..4) {
            if (!scene.hasInvalidations()) break
            image = scene.render(frame * 16_000_000L)
        }
        image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes
    } finally {
        scene.close()
    }
}
