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

package dev.opengarden.app.consent

import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveService
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.DeviceServices
import java.io.File

/**
 * What a new install shares at first: nothing private. Messages, Contacts, Photos, Files and
 * Notifications wait, off until the person shares them (in setup, on this phone's page, or when
 * another device asks), each after its [Disclosure]; the Screen and Camera switches start off.
 * An install from before keeps every choice it has, and what it shared stays shared.
 */
object FirstShares {
    /** The device pages' categories that wait. The overview (battery, storage) is shared from the start. */
    val CATEGORIES = setOf(Category.MESSAGES, Category.CONTACTS, Category.PHOTOS, Category.FILES, Category.NOTIFICATIONS)

    /** The live switches that start off: the Screen switch's kinds, and the camera. */
    val KINDS = setOf(Kind.SCREEN, Kind.APP, Kind.COMPUTER, Kind.CAMERA)

    /**
     * Called as the app starts, before the garden opens, with where it keeps it ([folder], the
     * no-backup files). The device pages and live sessions make their folders the first time
     * they run: with neither there, nothing has run yet, and this is a new install.
     */
    fun apply(folder: File) {
        if (!isNew(folder)) return
        DeviceServices.startOff(File(folder, PAGES), CATEGORIES)
        LiveService.startOff(File(folder, LIVE), KINDS)
    }

    fun isNew(folder: File): Boolean = !File(folder, PAGES).exists() && !File(folder, LIVE).exists()

    /** As GardenHost names them. */
    private const val PAGES = "pages"
    private const val LIVE = "live"
}
