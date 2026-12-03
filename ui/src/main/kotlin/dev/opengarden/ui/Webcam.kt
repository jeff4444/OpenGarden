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

import androidx.compose.runtime.staticCompositionLocalOf
import java.io.Closeable

/**
 * This computer's own camera for other apps (OpenGarden Camera on a Mac): another device's camera,
 * listed beside the built-in one in FaceTime's and Zoom's camera menus. The platform keeps the
 * session itself, watched into [dev.opengarden.core.live.Output.WEBCAM] and started when an app
 * opens the camera, so it carries on with OpenGarden's window closed. The screens only read and
 * set here which device feeds it: the Camera tab's "Use as this Mac's camera" switch, and Stop on
 * the menu bar panel's camera card.
 */
interface Webcam {
    /** What the system calls it in other apps' camera menus: "OpenGarden Camera". */
    val name: String

    /** The device whose camera feeds it; null while it is off. */
    val device: String?

    /** Which of that device's cameras ([dev.opengarden.core.live.Camera.id]); null for its first back camera. */
    val camera: String?

    /** The app using it now ("FaceTime"), where the system says; null when none is, or it can't tell. */
    val user: String?

    /**
     * Why the last try to feed it ended, in words, while it is on and nothing has fed it since
     * ("OpenGarden Camera on this Mac wouldn't take the picture."); null when all is well.
     */
    val problem: String? get() = null

    /** Feeds it from [device]'s [camera], or switches it off with a null [device]. */
    fun use(device: String?, camera: String? = null)

    /** Hears any of the above change, on any thread. Close to stop. */
    fun listen(changed: () -> Unit): Closeable
}

/** This computer's [Webcam], where its platform has one (a Mac); null elsewhere, and the switch hides. */
val LocalWebcam = staticCompositionLocalOf<Webcam?> { null }
