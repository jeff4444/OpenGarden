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

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
import java.io.File

/**
 * What the desktop screens say and leave room for on each kind of computer: its name ("this Mac",
 * "this PC"), where the window's own buttons are, and where the app waits with its window closed.
 */
class Desktop(
    /** What this computer is in the garden. */
    val kind: DeviceKind,
    /** What the person calls it: "Mac", "PC". */
    val name: String,
    /** Where the app sits with no window: "menu bar", "notification area". */
    val tray: String,
    /** Room left at the start of the window's first row for the window's own buttons (a Mac's are drawn over the content). */
    val buttonsAtStart: Dp,
    /** Room left above the sidebar's first item for them. */
    val buttonsAbove: Dp,
) {
    /** "this Mac", "this PC". */
    val self: String get() = "this $name"

    companion object {
        /** The Mac's window draws right to its top, under its close, minimise and zoom buttons. */
        val Mac = Desktop(DeviceKind.MAC, "Mac", "menu bar", buttonsAtStart = 84.dp, buttonsAbove = 46.dp)

        /** A Windows window has its title bar above the content, and its buttons on the right. */
        val Windows = Desktop(DeviceKind.PC, "PC", "notification area", buttonsAtStart = 24.dp, buttonsAbove = 20.dp)
    }
}

/** This app's version ("1.0.0-beta.9"), written into the app when it is built; null where it wasn't. */
val appVersion: String? by lazy {
    Desktop::class.java.getResourceAsStream("/opengarden-version.txt")?.use { it.readBytes().toString(Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
        ?: System.getProperty("opengarden.version")?.takeIf { it.isNotBlank() }
}

/** Which computer the screens are on. */
val LocalDesktop = staticCompositionLocalOf { Desktop.Mac }

/** What the garden needs from a computer, and what the desktop app shows of it. */
interface DesktopPlatform : Member.Platform {
    /** The model, as the computer names it: what picks its picture. */
    val model: String

    /** The system's own picture of this computer, as a PNG; null if there isn't one. */
    fun picture(): File? = null
}

/** Whether the app opens when the person logs in, with no window. */
interface AtLogin {
    var on: Boolean
}

/**
 * Everything the desktop app needs to know of the computer it runs on. The Mac app and the Windows
 * app each give one to [DesktopApp], which is the same for both.
 */
interface Host {
    val desktop: Desktop

    /** Starts a native layer (each part of the app that needs one gets its own). Null if it isn't there. */
    fun startNative(): Native?

    fun platform(native: Native?): DesktopPlatform

    /**
     * What this computer shows the rest of the garden on its device page: its overview, files,
     * photos and, on a Mac, contacts and messages (see core's pages/Sources.kt). [native] is the
     * layer the sources may ask. None by default: the computer only looks at others.
     */
    fun sources(native: Native?, platform: DesktopPlatform): dev.opengarden.core.pages.Sources = dev.opengarden.core.pages.Sources.NONE

    /** Called once the device's services run: where this computer's sources say what changed. */
    fun serving(services: dev.opengarden.core.pages.DeviceServices) {}

    /**
     * This computer's part in live sessions (its screen to a phone, a phone's screen here), or
     * null where it has none yet: then it offers nothing and shows nothing.
     */
    fun live(native: Native?, platform: DesktopPlatform): dev.opengarden.core.live.LiveHost? = null

    /**
     * "Show this Mac on a phone", from the menu bar panel: the system's picker on this computer,
     * then [phone] is invited to watch what was chosen. Null where this computer can't; then the
     * panel's card is hidden. The garden's live service has been made by the time it is called.
     */
    fun showHere(): ((phone: String) -> Unit)? = null

    /**
     * The system's share menus: the Mac's Share menu (OpenGarden's Share extension) or Windows'
     * Send to, offering [share]'s devices so a file goes to one in a single step. Nothing where
     * the computer has none.
     */
    fun shareMenu(share: DesktopShare) {}

    /**
     * Dragging files and photos out of a device's page onto this computer (Finder, Explorer, the
     * desktop): the system's own drag of files that aren't here yet. Null where it can't be done.
     */
    fun dragOut(): DragOutPlatform? = null

    /** What the garden's devices are called, for the words in live sessions' own windows. */
    fun nameDevices(names: (String) -> String?) {}

    /**
     * This computer's own camera for other apps, fed by another device's camera (OpenGarden
     * Camera on a Mac), whose sessions it starts through [live]; null where it has none, and the
     * Camera tab's "Use as this Mac's camera" switch hides.
     */
    fun webcam(live: dev.opengarden.core.live.Live): dev.opengarden.ui.Webcam? = null

    /** Opening at login; null when it can't be chosen (not running as an installed app). */
    fun atLogin(): AtLogin? = null

    /**
     * What another device of the garden is doing with this computer, for the system's own
     * notifications, so the person here always knows: a phone showing this screen or using it,
     * playing its sound or using its camera, copying files off it, sending it files, opening its
     * photos or texts, sending a text or answering a notification from it. The panel's "Happening
     * here" card shows the same, whatever the platform does with this.
     *
     * Called for every change of the feed ([dev.opengarden.core.activity.Activities]), on the
     * thread that made it, which it must not hold up: [activity] is new, or replaces what was
     * shown with [key]; null, the one with [key] is over or was cleared, and its notification
     * goes. [ActivityNotices] says which changes are worth a notification, the same on every
     * computer: each one once as it starts, again (in its place, without a sound) only when
     * there is more in it. A platform keeps one and hands it every call.
     *
     * Its words are the activity's own ([Activity.title], [Activity.text]); its buttons Stop when
     * [Activity.stoppable], and Show in Finder or Explorer for [dev.opengarden.core.activity.Doing.SENT_FILES]
     * whose files are still here ([DesktopActivities.files]). [Activity.quiet] ones make no sound
     * and, where the system has the choice, show no banner. What the person does with them goes
     * to the [ActivityAnswers] given to [activityAnswers]. Nothing by default.
     */
    fun notify(key: String, activity: dev.opengarden.core.activity.Activity?) {}

    /**
     * Where [notify]'s notifications answer: Stop, Show, a press on the notification, and its
     * being closed. Given once, before the first [notify].
     */
    fun activityAnswers(answers: ActivityAnswers) {}

    /** The app's mark where it waits with no window: the menu bar, the notification area. */
    fun trayImage(): java.awt.Image

    /**
     * The mark while another device is doing something with this computer that goes on (showing
     * its screen, using its camera): with a dot, where the platform draws one. The plain mark by
     * default.
     */
    fun trayImage(busy: Boolean): java.awt.Image = trayImage()

    /** The window's icon, where the system shows one (the taskbar); null to leave it to the system. */
    fun windowIcon(): Painter? = null

    /** Before anything else happens. */
    fun prepare() {}

    /** Makes the main window this computer's own: how its top looks, in light or dark. */
    fun decorate(window: ComposeWindow, dark: Boolean) {}

    /**
     * Makes sure this is the only copy of the app running. False if another copy is: it has been
     * asked to show its window, and this one should stop. [show] is called when a later copy asks.
     */
    fun claim(show: () -> Unit): Boolean = true

    /**
     * The garden window opened or closed. A Mac shows the app in the Dock only while it is open,
     * and otherwise keeps it in the menu bar alone, the way a menu bar app is. Returns once that is
     * done (the window appears after it); called off the UI thread.
     */
    fun windowShown(shown: Boolean) {}

    /** Brings the app to the front, for a dialog it opens from the menu bar panel. */
    fun comeForward() {}

    /**
     * The garden window comes to where the person is, if it was left elsewhere: on a Mac, the
     * Space they are on (it opens on another app's full-screen Space when that is where the
     * person was, and macOS may then take them to the desktop without it). Nothing if it is
     * already there. Asked each time the person asks for the window, and for a moment after it
     * opens.
     */
    fun bringHere() {}

    /**
     * Whether a mouse button is held down anywhere on screen: files may be being dragged to the
     * menu bar panel, which then stays open for them. False where the system won't say.
     */
    fun pointerHeld(): Boolean = false
}
