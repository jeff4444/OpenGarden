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

package dev.opengarden.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent

/**
 * Debug builds only: the AirPods case card for any model, with made-up batteries, so its
 * animation can be looked at without those AirPods (LibrePodsService's DEBUG_SHOW_CARD needs real
 * ones it knows). It goes through the same window and settings as a case opening. Logs under
 * CaseCardProbe.
 *
 *   adb shell am broadcast -n dev.opengarden.dev/dev.opengarden.app.CaseCardProbe --es model AIRPODS_PRO_3
 *   adb shell am broadcast -n dev.opengarden.dev/dev.opengarden.app.CaseCardProbe --es model hide
 *
 * The model is one of AirPodsModel's names (AIRPODS_1 … AIRPODS_MAX_2); "--ez connected true"
 * shows the card as for AirPods already connected (no Connect button). Another model while the
 * card is up swaps the pictures and plays the entrance again; to replay the same one, hide it first.
 * "Remove animations" (Settings, Accessibility, Color and motion) shows the still instead.
 */
class CaseCardProbe : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val window = (context.applicationContext as LibrePodsApplication).proximityCardWindow
        val asked = intent.getStringExtra("model") ?: AirPodsModel.AIRPODS_PRO_3.name
        if (asked.equals("hide", ignoreCase = true)) {
            window.close()
            Log.i(TAG, "hid the case card")
            return
        }
        val model = AirPodsModel.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
        if (model == null) {
            Log.w(TAG, "no model called $asked; one of ${AirPodsModel.entries.joinToString()}")
            return
        }
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "the app may not draw over other apps, so the card can't show: allow it under Settings, Apps, OpenGarden, Display over other apps")
        }
        val spec = AirPodsSpecs.getSpec(model)
        val now = System.currentTimeMillis()
        val headset = spec.components.any { it.type == DeviceComponent.HEADSET }
        val batteries = if (headset) {
            setOf(Battery(BatteryComponent.HEADSET, 80, BatteryStatus.NOT_CHARGING, BatterySource.AACP, now))
        } else {
            setOf(
                Battery(BatteryComponent.LEFT, 70, BatteryStatus.CHARGING, BatterySource.AACP, now),
                Battery(BatteryComponent.RIGHT, 68, BatteryStatus.NOT_CHARGING, BatterySource.AACP, now),
                Battery(BatteryComponent.CASE, 20, BatteryStatus.CHARGING, BatterySource.AACP, now),
            )
        }
        window.show(
            name = "[Test] ${spec.displayName}",
            batteries = batteries,
            spec = spec,
            onConnect = { Log.i(TAG, "Connect pressed (nothing to connect: these AirPods are made up)") },
            airPodsConnected = intent.getBooleanExtra("connected", false),
        )
        Log.i(TAG, "showing the case card for $model")
    }

    private companion object {
        const val TAG = "CaseCardProbe"
    }
}
