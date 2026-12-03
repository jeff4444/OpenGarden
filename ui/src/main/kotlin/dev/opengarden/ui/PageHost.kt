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

package dev.opengarden.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import java.io.File

/**
 * What a device's page needs from the app it runs in: the few things only that platform can do.
 * Each app provides one with [LocalPageHost], beside [LocalDevicePages] (the phone in its
 * activity, the computers in DesktopApp). Everything else a page does goes through the garden.
 */
interface PageHost {
    /** What this device calls itself, for "Save to this Mac" and "Copied to this phone". */
    val here: String

    /** A thumbnail or preview, decoded the platform's way; null if it can't be. */
    fun image(bytes: ByteArray): ImageBitmap?

    /** Opens a copy that is here with the app that would open it here. */
    fun open(file: File) {}

    /** What showing a copy in its folder is called here ("Show in Finder"); null where it can't be done. */
    val reveal: String? get() = null

    fun reveal(file: File) {}

    /** Whether there is a way to choose files and photos to send (a file chooser, the phone's picker). */
    val canPick: Boolean get() = false

    /**
     * Lets the person choose files and photos, then hands them to [then] as files here (the phone
     * copies what its picker gives into its own folder first). Nothing happens if they choose none.
     */
    fun pick(then: (List<File>) -> Unit) {}

    /**
     * Makes an area take files dropped on it from the system (Finder, Explorer). [hover] hears how
     * many files are over it while a drag is (0 when it can't tell), and null when the drag leaves;
     * [drop] gets the files. Where nothing can be dropped, the area is left as it is.
     */
    @Composable
    fun dropTarget(hover: (Int?) -> Unit, drop: (List<File>) -> Unit): Modifier = Modifier

    /**
     * Lets what [items] gives be dragged out of the window onto this computer (its desktop, a
     * Finder or Explorer window): dropped there, each is copied from its device straight into that
     * folder, through the transfers, so the copy shows how it goes. [items] is asked as a drag
     * starts (the chosen ones, when one of them is dragged). Where nothing can be dragged out (a
     * phone), the area is left as it is.
     */
    @Composable
    fun dragSource(items: () -> List<DragItem>): Modifier = Modifier

    /**
     * Before this device's Camera switch goes on: whatever the system needs first. A phone without
     * its helper asks for the camera permission (Android's own question); [then] hears whether
     * the camera can be shared now. Elsewhere nothing is needed.
     */
    fun cameraTurningOn(then: (Boolean) -> Unit) = then(true)

    /**
     * Whether this device asks anything before one of its categories is shared: a phone shows
     * what it would read and where that goes, then Android's own question. False elsewhere, and
     * Messages asks with the shared question instead.
     */
    val asksBeforeSharing: Boolean get() = false

    /**
     * Before [category] is shared from here, where [asksBeforeSharing]: [then] hears whether the
     * person said yes, and it is shared now.
     */
    fun sharingTurningOn(category: dev.opengarden.core.pages.Category, then: (Boolean) -> Unit) = then(true)

    /**
     * Whether the originals of photos sent from here keep where they were taken, where this
     * device can leave that out (a phone). Null elsewhere, and the switch under Photos hides.
     */
    val keepsPhotoPlaces: Boolean? get() = null

    fun keepPhotoPlaces(on: Boolean) {}

    /**
     * Before this device's "Let my devices use it" switch goes on, and from its "Turn on…":
     * whatever the system needs first. A phone without its helper explains its accessibility
     * service and opens Android's settings for it; [then] hears whether to switch it on (false:
     * the person said not now). Elsewhere nothing is needed.
     */
    fun controlTurningOn(then: (Boolean) -> Unit) = then(true)

    /**
     * What this device's system still needs before another device can use it, in words for the
     * switch's line ("Needs Android’s accessibility setting"); null when nothing does, or where a
     * switch of its own says so (a computer's Screen switch). Read while drawing: it changes when
     * the setting does.
     */
    @Composable
    fun controlNeeds(): String? = null

    /**
     * Shows this device's screen on another of the garden's, started here: a phone without its
     * helper, whose screen Android shares only when asked on the phone itself. Null where the
     * other device starts it from its own page; the button beside the Screen switch then hides.
     */
    val showScreen: (() -> Unit)? get() = null

    /**
     * Whether another device can open this device's apps on a screen of its own: a phone that can
     * have its helper. False (a phone's Play build) hides "Let my computers open apps here".
     */
    val opensAppsApart: Boolean get() = true

    /**
     * Opens this phone's camera window, "Use another camera in an app": an app here with another
     * device's camera as its front camera. Null where there is none (a computer, a phone without
     * its helper), and the row beside the Camera switch hides.
     */
    val cameraWindow: (() -> Unit)? get() = null

    /**
     * Which OpenGarden this app is ("1.0.0-beta.9"), listed with the facts on this device's own
     * page. Null where the page doesn't say it (a phone, whose system lists its apps' versions).
     */
    val version: String? get() = null
}

/** Something on another device that can be dragged out of its page: where it is, what it is called and how big. */
data class DragItem(val device: String, val what: dev.opengarden.core.pages.Remote, val name: String, val size: Long)

/** Where a page reaches its [PageHost]. Null where the app gives none: pictures then stay as placeholders. */
val LocalPageHost = staticCompositionLocalOf<PageHost?> { null }
