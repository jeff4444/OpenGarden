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

package dev.opengarden.helper

import android.content.Context

/**
 * The Play build has no helper: nothing in it uses Wireless debugging or runs as the shell user,
 * as Google Play requires. Every feature takes Android's own way instead (screen sharing asked
 * each time, the camera with a tap, control through the accessibility service), and what only
 * the helper can do (the camera window, the AirPods as Android's head tracker and microphone)
 * is left out; [HelperLink] stays "not set up".
 */
object HelperLaunch {
    /** Whether this build can have a helper. */
    const val AVAILABLE = false

    fun pair(context: Context): Unit = throw UnsupportedOperationException("no helper in this build")

    fun ensureRunning(context: Context, log: (String) -> Unit) = Unit
}
