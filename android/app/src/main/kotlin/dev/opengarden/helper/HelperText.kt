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

/**
 * Everything the helper's setup says to the person, in one place (in the notification, and in
 * [HelperState.Failed] and [HelperState.Stopped] for a screen to show). The explanations are
 * ClipBridge's, kept because each one answers a way setup really went wrong.
 */
object HelperText {
    // The setup notification.
    const val CHANNEL_NAME = "Setting up the shared clipboard"
    const val CHANNEL_DESCRIPTION = "Takes the pairing code while OpenGarden is being set up"
    const val TYPE_CODE_TITLE = "Type the six digits from the pairing screen"
    const val HOW = "In Settings › Developer options › Wireless debugging, tap “Pair device with pairing code”. " +
        "Then swipe down and type the 6-digit code here."
    const val REPLY_LABEL = "6-digit code"
    const val REPLY_ACTION = "Enter code"
    const val NOT_A_CODE_TITLE = "That didn’t look like the code"
    const val NOT_A_CODE = "Type the 6 digits shown in the pairing dialog."
    const val PAIRING_TITLE = "Pairing…"
    const val PAIRING = "Setting up OpenGarden."
    const val FAILED_TITLE = "Pairing didn’t work"
    const val DONE_TITLE = "OpenGarden is set up"
    const val DONE = "What you copy on this phone can now be pasted on your other devices, and the other way round."

    // Why setup failed.
    const val TIMED_OUT = "Timed out. Start pairing to try again."
    const val COULD_NOT_START_SETUP = "Couldn’t start. Open OpenGarden and start pairing from there."
    const val NO_DIALOG = "Couldn’t find the pairing dialog. Check that “Pair device with pairing code” is open, " +
        "then type the code again. If this keeps happening, type the code and then the port, which is the " +
        "number after the colon in the dialog: 123456 34567"
    const val NO_DIALOG_NOT_ALLOWED = "Couldn’t look for the pairing dialog: OpenGarden isn’t allowed to find devices on " +
        "your network yet. Allow nearby devices for OpenGarden, then type the code again. Or type the code and " +
        "then the port, which is the number after the colon in the dialog: 123456 34567"
    const val DIALOG_CLOSED = "The pairing dialog had closed, or that port was wrong. Open “Pair device with pairing " +
        "code” again and type the new code."
    const val CODE_REFUSED = "That code wasn’t accepted. Open “Pair device with pairing code” again and type the new code."

    @JvmStatic
    fun pairedButNotStarted(what: String) = "Paired, but OpenGarden couldn’t start sharing in the background ($what). Check that " +
        "Wireless debugging is still on, then start pairing again. No new code is needed."

    @JvmStatic
    fun somethingWentWrong(what: String) = "Something went wrong ($what). Try again."

    // Why the helper isn't running.
    const val STOPPED_WIRELESS_OFF = "Wireless debugging is off. Turn it on in Developer options, then reconnect. " +
        "There is no need to pair again."
    const val STOPPED_NOT_FOUND = "Sharing in the background stops when the phone restarts, and Wireless debugging wasn’t found to " +
        "start it again. Make sure Wireless debugging is on, then reconnect. There is no need to pair again."
    const val STOPPED_NOT_ALLOWED = "OpenGarden isn’t allowed to find devices on your network, so it can’t find this " +
        "phone’s Wireless debugging to start sharing in the background. Allow nearby devices for OpenGarden, then reconnect."
    const val STOPPED_KEY_REFUSED = "This phone no longer accepts OpenGarden’s debugging key (pairings can be " +
        "removed in Wireless debugging). Set it up again."
    const val STOPPED_FOREIGN = "Another copy of OpenGarden on this phone is sharing its clipboard. Reconnect to take over."

    @JvmStatic
    fun stoppedBecause(what: String) = "Sharing in the background couldn’t be started ($what). Check that Wireless debugging is on, " +
        "then reconnect. If it keeps failing, set it up again."
}
