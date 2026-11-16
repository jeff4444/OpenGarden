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

package dev.opengarden.app.camera

import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.VideoWant
import dev.opengarden.helper.daemon.CameraWindowPlan

/*
 * The camera window's rules that need nothing of Android, for the unit tests: the picture sizes
 * the virtual camera offers and what is asked of the other device, which apps the picker lists,
 * and the mode the helper says the window got. CameraWindow does the rest.
 */

/** The picture sizes. */
internal object CameraWindowSizes {
    val HD = Format(1280, 720, 30)
    val FULL_HD = Format(1920, 1080, 30)

    /**
     * What the virtual camera offers apps: 720p always, and 1080p unless [camera] says it can't
     * reach it (a camera that says nothing about its formats is taken to). An app picks one.
     */
    fun streams(camera: Camera?): List<Format> {
        val formats = camera?.formats.orEmpty()
        val full = formats.isEmpty() || formats.any { maxOf(it.width, it.height) >= FULL_HD.width && minOf(it.width, it.height) >= FULL_HD.height }
        return if (full) listOf(HD, FULL_HD) else listOf(HD)
    }

    /**
     * The picture to ask for when an app opened the camera at [width] by [height]: exactly that,
     * upright, at 30 a second. A size the camera doesn't offer (it shouldn't happen) is asked for
     * as the nearest it does, with the sides kept even.
     */
    fun want(width: Int, height: Int, offered: List<Format> = listOf(HD, FULL_HD)): VideoWant {
        val exact = offered.firstOrNull { it.width == width && it.height == height }
            ?: if (width > 0 && height > 0) Format(width / 2 * 2, height / 2 * 2, 30) else HD
        return VideoWant(maxSide = maxOf(exact.width, exact.height), fps = 30, exact = Format(exact.width, exact.height, 30))
    }

    /** The whole request to the other device: [camera] (null for its own choice), the picture, no sound. */
    fun request(camera: String?, width: Int, height: Int): Request =
        Request(kind = Kind.CAMERA, camera = camera, video = want(width, height), audio = null)

    /** The helper's form of [streams]: [[width, height, fps], …]. */
    fun wire(streams: List<Format>): List<List<Int>> = streams.map { listOf(it.width, it.height, it.fps) }
}

/** The apps the picker lists. */
internal object CameraWindowApps {
    /** A launcher app on this phone: its package, its name, and whether it asks for the camera. */
    data class App(val pkg: String, val label: String, val camera: Boolean)

    /**
     * [all] as the picker lists them: never OpenGarden itself ([self]), each package once, those
     * that ask for the camera first (video calls, cameras), then the rest; by name within each.
     */
    fun list(all: List<App>, self: String): List<App> = all
        .filter { it.pkg != self && it.pkg.isNotBlank() }
        .distinctBy { it.pkg }
        .sortedWith(compareBy<App>({ !it.camera }, { it.label.lowercase() }, { it.pkg }))
}

/** Where the window runs, as the helper said. */
enum class CameraWindowMode {
    /** In OpenGarden's window: only the app there sees the camera, as its front camera. */
    WINDOW,

    /** Every app on the phone lists the camera (Android let the helper make an external one): no window is needed. */
    SYSTEM;

    companion object {
        /** The helper's word for it; an unknown one is the window, which always works. */
        fun of(word: String?): CameraWindowMode = if (word == CameraWindowPlan.MODE_SYSTEM) SYSTEM else WINDOW
    }
}
