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
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.Sharing

/**
 * How the device pages reach the garden. Each app provides these at the root of its screens
 * (the phone in its activity, the computers in DesktopApp); the screens read them and never
 * touch the garden directly. Null where an app hasn't provided them (a snapshot without data).
 */
val LocalDevicePages = staticCompositionLocalOf<DevicePages?> { null }

/** This device's own sharing switches, for its own page. */
val LocalSharing = staticCompositionLocalOf<Sharing?> { null }

/**
 * Live sessions (a phone's screen on a Mac, an app's sound, a computer's screen on a phone), and
 * this device's Screen switch. Null where the app has none (a snapshot, a build without them).
 */
val LocalLive = staticCompositionLocalOf<dev.opengarden.core.live.Live?> { null }
