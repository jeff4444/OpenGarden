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
 * How the app sets up and starts its helper, in the full build (published on GitHub): through
 * the phone's own Wireless debugging ([PairingService], [Reconnector]). The Play build has its
 * own [HelperLaunch], with no helper at all.
 */
object HelperLaunch {
    /** Whether this build can have a helper. */
    const val AVAILABLE = true

    /** Posts the setup notification that takes the pairing code. Only while the app is in front. */
    fun pair(context: Context) = PairingService.start(context)

    /** Starts the helper again with the key the phone already accepted, if it isn't running. */
    fun ensureRunning(context: Context, log: (String) -> Unit) {
        Reconnector.ensureRunning(context, true) { log(it) }
    }
}
