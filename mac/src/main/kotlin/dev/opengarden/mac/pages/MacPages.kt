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

package dev.opengarden.mac.pages

import dev.opengarden.core.pages.Catalogue
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.PermissionAsker
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.Source
import dev.opengarden.core.pages.Sources
import kotlinx.serialization.json.put
import java.io.File
import kotlin.concurrent.thread

/**
 * What this Mac shows the rest of the garden on its device page (see core's pages/Sources.kt):
 * its overview, the home folder's places, the Photos library, the Contacts app's people and
 * iMessage. Each reads its own part of macOS, through java.nio or the native layer ([layer]); with
 * no native layer there are only the overview's plainer facts and the files.
 *
 * Nothing that needs the person's leave is touched until they have given it: the catalogue is made
 * from what macOS already says, and macOS's own questions come only when another device's page
 * presses Ask ([asker]).
 */
class MacPages(
    private val layer: Layer?,
    /** The person's home folder. */
    home: File,
    /** Where the Mac's pages keep what they must remember (which folders have been asked for). */
    folder: File,
    /** The Messages database. */
    chatDb: File = File(home, "Library/Messages/chat.db"),
    /** What this Mac is called, for the words on other devices' pages: "Jeff's MacBook Pro". */
    name: () -> String,
) {
    /** Where the sources say what changed: the device services' [Changes], once they are running. */
    @Volatile var changes: Changes = Quiet

    internal val words = Words(name)

    private val log = File(folder, "pages.log")

    /**
     * Notes in pages.log what is worth knowing when something looks wrong on another device's
     * page: counts and one-word answers, never a name, a number or anything else of the person's.
     */
    internal fun note(what: String) {
        runCatching { log.appendText("${java.time.LocalTime.now().withNano(0)} $what\n") }
    }

    val overview = MacOverview(layer, this)
    val files = MacFiles(home, folder, layer, this)
    val contacts: MacContacts? = layer?.let { MacContacts(it, this) }
    val photos: MacPhotos? = layer?.let { MacPhotos(it, this, File(folder, "mac-pages-photos")) }
    val messages: MacMessages? = layer?.let { MacMessages(it, chatDb, home, contacts, this) }

    /** Asks the person, on this Mac, for what a category needs: macOS's own question, or the pane of System Settings where it is allowed. */
    val asker = PermissionAsker { category ->
        thread(name = "pages-ask", isDaemon = true) {
            runCatching {
                when (category) {
                    Category.FILES -> files.ask()
                    Category.PHOTOS -> photos?.ask()
                    Category.CONTACTS -> contacts?.ask()
                    Category.MESSAGES -> messages?.ask()
                    Category.OVERVIEW, Category.NOTIFICATIONS -> {}
                }
            }
        }
    }

    val sources = Sources(overview = overview, files = files, photos = photos, contacts = contacts, messages = messages, asker = asker)

    /** Opens a pane of System Settings' Privacy & Security for the person ("Privacy_AllFiles"). */
    internal fun openSettings(pane: String) {
        layer?.ask("settings.open") { put("pane", pane) }
    }

    /**
     * After the person was sent to System Settings: looks every few seconds, for a few minutes,
     * whether [source] has been allowed, and has the catalogue made again once it has. macOS says
     * nothing when a switch there is turned on.
     */
    internal fun watchUntilReady(source: Source) {
        thread(name = "pages-allowed", isDaemon = true) {
            val until = System.currentTimeMillis() + 5 * 60_000
            while (System.currentTimeMillis() < until) {
                Thread.sleep(2_000)
                if (runCatching { source.readiness().first }.getOrNull() == Readiness.READY) {
                    changes.catalogueChanged()
                    return@thread
                }
            }
        }
    }

    private object Quiet : Changes {
        override fun catalogueChanged() {}
        override fun overviewChanged(overview: Overview) {}
    }

    companion object {
        /** The catalogue this Mac would offer with every category shared (for checking by hand). */
        fun catalogue(sources: Sources): Catalogue = Catalogue(
            offers = Category.entries.mapNotNull { category ->
                val source = sources.of(category) ?: return@mapNotNull null
                val (readiness, needs) = source.readiness()
                dev.opengarden.core.pages.Offer(category, readiness, needs, source.abilities())
            },
        )
    }
}

/** The words this Mac's sources give other devices' pages, which show them as they are. */
internal class Words(private val name: () -> String) {
    val device: String get() = name()

    fun needs(what: String) = "$what need a permission on $device"

    fun needsOne(what: String) = "$what needs a permission on $device"

    /** Where in System Settings it is allowed, after macOS's own question was answered no. */
    fun allowIn(what: String, pane: String) = "${needs(what)}. Turn on OpenGarden in System Settings, Privacy & Security, $pane."

    fun fullDiskAccess() = "Messages need Full Disk Access on $device. Turn on OpenGarden in System Settings, Privacy & Security, Full Disk Access."

    fun folder(folder: String, asked: Boolean) =
        if (!asked) needsOne(folder) else "${needsOne(folder)}. Turn on $folder Folder under OpenGarden in System Settings, Privacy & Security, Files & Folders."

    fun sending() = "Sending needs a permission on $device. Turn on Messages under OpenGarden in System Settings, Privacy & Security, Automation."

    fun notShared() = "That isn't in a folder $device shares."

    /** macOS is holding a look into [folder] until the person on this Mac answers its question. */
    fun macAsking(folder: String) = "macOS is asking on $device whether OpenGarden may open $folder. Answer it there, then try again."

    fun gone(what: String) = "That $what isn't on $device any more."

    fun busy() = "$device is busy. Try again in a moment."

    fun wrong() = "Something went wrong on $device. Try again."

    fun noRoom() = "There isn't room for it on $device."

    fun noNative() = "$device can't do that just now. Opening OpenGarden there again may help."
}
