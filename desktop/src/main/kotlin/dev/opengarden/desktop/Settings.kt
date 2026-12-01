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

import java.io.File
import java.util.Properties

/** The few choices the person makes on this computer, kept beside its garden. */
class Settings(folder: File) {
    private val file = File(folder, "settings.properties")
    private val values = Properties().apply { runCatching { file.inputStream().use(::load) } }

    /** Whether this computer shares its clipboard with the garden. */
    var clipboard: Boolean
        get() = values.getProperty("clipboard", "true") == "true"
        set(value) = set("clipboard", value.toString())

    /** Whether earbuds move to this computer when something plays here. */
    var handoff: Boolean
        get() = values.getProperty("handoff", "true") == "true"
        set(value) = set("handoff", value.toString())

    /** Whether they may be taken from a device that is itself playing (the newest play wins). */
    var takeFromBusy: Boolean
        get() = values.getProperty("takeFromBusy", "true") == "true"
        set(value) = set("takeFromBusy", value.toString())

    /** Whether, with nothing playing, they follow the device in use. */
    var follow: Boolean
        // Off unless turned on: the earbuds stay on a device of the garden until another needs them.
        get() = values.getProperty("follow", "false") == "true"
        set(value) = set("follow", value.toString())

    @Synchronized
    private fun set(name: String, value: String) {
        values.setProperty(name, value)
        runCatching { file.outputStream().use { values.store(it, null) } }
    }
}
