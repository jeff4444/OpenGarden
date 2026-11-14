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

package dev.opengarden.mac

import java.io.File
import java.util.Properties

/** The few choices the person makes on this Mac, kept beside its garden. */
class MacSettings(folder: File) {
    private val file = File(folder, "settings.properties")
    private val values = Properties().apply { runCatching { file.inputStream().use(::load) } }

    /** Whether this Mac shares its clipboard with the garden. */
    var clipboard: Boolean
        get() = values.getProperty("clipboard", "true") == "true"
        set(value) = set("clipboard", value.toString())

    @Synchronized
    private fun set(name: String, value: String) {
        values.setProperty(name, value)
        runCatching { file.outputStream().use { values.store(it, null) } }
    }
}
