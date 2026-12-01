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

package me.kavishdevar.librepods.presentation.activities

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.net.toUri
import dev.opengarden.app.GardenSurface
import dev.opengarden.ui.PRIVACY_POLICY_URL
import dev.opengarden.ui.PrivacyScreen

/**
 * What OpenGarden does with what it knows. Health Connect opens this when the person asks why
 * the app wants their heart rate (the manifest says so), which is why it is its own activity.
 * The full policy opens in the browser.
 */
class PrivacyPolicyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GardenSurface {
                PrivacyScreen(onBack = ::finish, onPolicy = ::policy, helper = dev.opengarden.helper.HelperLaunch.AVAILABLE)
            }
        }
    }

    private fun policy() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, PRIVACY_POLICY_URL.toUri()))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No app on this phone opens web pages. The policy is at $PRIVACY_POLICY_URL", Toast.LENGTH_LONG).show()
        }
    }
}
