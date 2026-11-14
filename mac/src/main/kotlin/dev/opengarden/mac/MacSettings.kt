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

    /** Whether earbuds move to this Mac when something plays here. */
    var handoff: Boolean
        get() = values.getProperty("handoff", "true") == "true"
        set(value) = set("handoff", value.toString())

    /** Whether they may be taken from a device that is itself playing (the newest play wins). */
    var takeFromBusy: Boolean
        get() = values.getProperty("takeFromBusy", "true") == "true"
        set(value) = set("takeFromBusy", value.toString())

    /** Whether, with nothing playing, they follow the device in use. */
    var follow: Boolean
        get() = values.getProperty("follow", "true") == "true"
        set(value) = set("follow", value.toString())

    /**
     * The app this is running from, if it is a real app (OpenGarden.app) and not a run from the
     * source: only a real app can be opened at login.
     */
    val app: File? = System.getProperty("opengarden.native")?.let(::File)?.parentFile?.parentFile?.parentFile?.takeIf { it.name.endsWith(".app") }

    private val atLogin = File(System.getProperty("user.home"), "Library/LaunchAgents/dev.opengarden.mac.plist")

    /**
     * Whether OpenGarden opens when the person logs in, in the menu bar with no window. macOS
     * does the opening: this only leaves it the instruction, or takes it away.
     */
    var openAtLogin: Boolean
        get() = atLogin.exists()
        set(value) {
            val app = app
            if (!value || app == null) {
                atLogin.delete()
                return
            }
            atLogin.parentFile.mkdirs()
            atLogin.writeText(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                    <key>Label</key><string>dev.opengarden.mac</string>
                    <key>ProgramArguments</key>
                    <array>
                        <string>/usr/bin/open</string>
                        <string>-g</string>
                        <string>${app.absolutePath.replace("&", "&amp;").replace("<", "&lt;")}</string>
                        <string>--args</string>
                        <string>--hidden</string>
                    </array>
                    <key>RunAtLoad</key><true/>
                </dict>
                </plist>
                """.trimIndent() + "\n",
            )
        }

    @Synchronized
    private fun set(name: String, value: String) {
        values.setProperty(name, value)
        runCatching { file.outputStream().use { values.store(it, null) } }
    }
}
