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

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import dev.opengarden.helper.daemon.CameraWindowPlan

/**
 * Where the helper hands the camera window's Binder to the app ([CameraWindow.handoff]): a
 * Surface can't cross the helper's socket, a Binder in a Bundle can. It holds nothing else.
 *
 * Exported because the helper runs as the shell, which can't be granted anything of the app's.
 * A call is taken only from the shell's uid, and only with the one-time nonce the app sent just
 * before over the helper's own channel, which is authenticated and encrypted with a token only the
 * app and its helper hold: another shell process can't know it. Everything else is refused.
 */
class CameraWindowProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != CameraWindowPlan.HANDOFF) return null
        if (Binder.getCallingUid() != SHELL_UID) throw SecurityException("only OpenGarden's helper hands over a camera window")
        val context = context ?: return null
        val window = extras?.getBinder(CameraWindowPlan.KEY_WINDOW)
        val mode = extras?.getString(CameraWindowPlan.KEY_MODE)
        val why = extras?.getString(CameraWindowPlan.KEY_WHY)
        val mine = CameraWindow.of(context).handoff(arg, window, mode, why) ?: return null
        return Bundle().apply { putBinder(CameraWindowPlan.KEY_CALLBACK, mine) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    private companion object {
        const val SHELL_UID = 2000
    }
}
