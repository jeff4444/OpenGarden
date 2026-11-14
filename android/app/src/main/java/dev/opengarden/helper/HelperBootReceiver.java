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

package dev.opengarden.helper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * After a reboot (or an app update), bring the helper back and make sure the periodic watchdog is
 * scheduled. Does nothing until the person has completed setup. (ClipBridge's BootReceiver; the
 * app's other boot receiver is for its earbuds service and stays separate.)
 */
public final class HelperBootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : null;
        if (action == null) return;
        if (!HelperStore.isSetUp(context)) return;
        switch (action) {
            case Intent.ACTION_BOOT_COMPLETED:
            case Intent.ACTION_MY_PACKAGE_REPLACED:
                Reconnector.scheduleWatchdog(context);
                // A job, not a foreground service: Android 15+ does not let a boot receiver start
                // a dataSync foreground service.
                Reconnector.scheduleBootReconnect(context);
                break;
            default:
                break;
        }
    }
}
