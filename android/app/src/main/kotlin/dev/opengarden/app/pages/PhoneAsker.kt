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

package dev.opengarden.app.pages

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.PermissionAsker
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R

/**
 * "Ask on Pixel 6a", pressed on another device's page: a notification on this phone that, when
 * tapped, opens exactly what the category needs, the permission's own question or the one switch
 * in Settings ([PermissionActivity]). The page fills in by itself once it's allowed.
 */
class PhoneAsker(private val phone: PhoneSources) : PermissionAsker {

    private val context = phone.context
    private val notifications = context.getSystemService(NotificationManager::class.java)

    override fun ask(category: Category) {
        // Already allowed: nothing to ask. (The overview is always ready; what it asks for is what is playing.)
        val allowed = if (category == Category.OVERVIEW) phone.notifications.allowed() else phone.sources.of(category)?.readiness()?.first == Readiness.READY
        if (allowed) return
        if (!phone.granted(Manifest.permission.POST_NOTIFICATIONS) || !notifications.areNotificationsEnabled()) {
            throw ServiceError(ServiceError.Code.FAILED, "OpenGarden can’t show notifications on ${phone.name()}. Open OpenGarden there to allow this.")
        }
        val (title, text) = words(category)
        post(category, title, text)
        Log.i(PhoneSources.TAG, "asked for ${category.name.lowercase()}")
    }

    /** Takes the notification away once it has been answered. */
    internal fun answered(category: Category) = notifications.cancel(NOTIFICATIONS + category.ordinal)

    /**
     * In place of the asking notification while App info is open: what to tap there. Tapping
     * this one asks again, should the person have left App info some other way.
     */
    internal fun restricted(category: Category) {
        val what = if (category == Category.MESSAGES) "texts" else "Notification access"
        val text = "Android holds $what back from apps installed from a file. In App info, tap ⋮ at the top right, then Allow restricted settings, then go back."
        post(category, "Allow restricted settings for OpenGarden", text)
    }

    private fun post(category: Category, title: String, text: String) {
        if (notifications.getNotificationChannel(CHANNEL) == null) {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Asked for by your other devices", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            context,
            category.ordinal,
            Intent(context, PermissionActivity::class.java)
                .putExtra(PermissionActivity.CATEGORY, category.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        notifications.notify(NOTIFICATIONS + category.ordinal, notification)
    }

    private fun words(category: Category): Pair<String, String> = when (category) {
        Category.FILES -> "Let your garden see this phone’s files" to "Tap, then turn on Allow access to manage all files."
        Category.PHOTOS -> "Let your garden see this phone’s photos" to "Tap, then choose Allow all."
        Category.CONTACTS -> "Let your garden see this phone’s contacts" to "Tap, then Allow."
        Category.NOTIFICATIONS -> "Let your garden see this phone’s notifications" to "Tap, then turn on Allow notification access."
        Category.OVERVIEW -> "Let your garden see what this phone is playing" to "Tap, then turn on Allow notification access."
        Category.MESSAGES -> "Let your garden see this phone’s texts" to "Tap, then Allow."
    }

    private companion object {
        const val CHANNEL = "asks"
        const val NOTIFICATIONS = 0x6f67_0100
    }
}

/**
 * What the asking notification opens: the permission's own question, or its switch in Settings.
 * It shows nothing of its own, and when the person comes back the phone looks again at what it
 * can offer, so the other device's page fills in.
 *
 * Texts and Notification access are "restricted settings" for an app installed from a file, as
 * OpenGarden is: Android says "App was denied access to SMS" instead of asking (seen on Android
 * 17). Once that has been said, App info's ⋮ menu has Allow restricted settings. So when it
 * happens, this opens App info with a notification saying what to tap, and asks again as soon
 * as the person comes back with it allowed.
 */
class PermissionActivity : ComponentActivity() {

    private val pages get() = (applicationContext as LibrePodsApplication).garden.pages
    private lateinit var category: Category
    private var askedAt = 0L
    /** App info is open for Allow restricted settings. */
    private var allowingRestricted = false
    /** It has been, once already: if it's still refused, the person chose so. */
    private var triedRestricted = false

    private val appInfo get() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())

    private val question = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val refused = result.keys.filter { result[it] != true }
        // Refused, though Android never put its question (after "Don't allow" it would want a reason given):
        // it said "App was denied access" instead.
        val heldBack = refused.isNotEmpty() && refused.none(::shouldShowRequestPermissionRationale)
        when {
            refused.isEmpty() -> done()
            category in RESTRICTED && heldBack && pages.installedFromFile() && !triedRestricted -> allowRestricted()
            // Android didn't ask at all (refused twice before): the app's page in Settings is where it can still be allowed.
            SystemClock.elapsedRealtime() - askedAt < ANSWERED_AT_ONCE_MS -> settings(appInfo)
            else -> done()
        }
    }

    private val setting = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val ready = if (category == Category.OVERVIEW) pages.notifications.allowed() else pages.sources.of(category)?.readiness()?.first == Readiness.READY
        when {
            // Back from App info: ask straight away. With restricted settings allowed, Android asks properly this time.
            allowingRestricted -> {
                allowingRestricted = false
                if (ready) done() else begin()
            }
            // The Notification access switch was greyed out ("Restricted setting").
            category in RESTRICTED && !ready && pages.installedFromFile() && !triedRestricted -> allowRestricted()
            else -> done()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        category = intent.getStringExtra(CATEGORY)?.let { name -> Category.entries.firstOrNull { it.name == name } } ?: return finish()
        if (savedInstanceState != null) return
        begin()
    }

    private fun allowRestricted() {
        allowingRestricted = true
        triedRestricted = true
        pages.asker.restricted(category)
        settings(appInfo)
    }

    private fun begin() {
        when (category) {
            Category.FILES -> settings(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri()))
            Category.NOTIFICATIONS, Category.OVERVIEW -> settings(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(this, PagesListener::class.java).flattenToString()),
                fallback = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
            )
            Category.PHOTOS -> ask(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION)
            Category.CONTACTS -> ask(Manifest.permission.READ_CONTACTS)
            Category.MESSAGES -> ask(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS)
        }
    }

    private fun ask(vararg permissions: String) {
        askedAt = SystemClock.elapsedRealtime()
        question.launch(arrayOf(*permissions))
    }

    private fun settings(intent: Intent, fallback: Intent? = null) {
        try {
            setting.launch(intent)
        } catch (e: ActivityNotFoundException) {
            if (fallback != null) settings(fallback) else done()
        }
    }

    private fun done() {
        pages.asker.answered(category)
        pages.recheck()
        finish()
    }

    companion object {
        const val CATEGORY = "category"
        private const val ANSWERED_AT_ONCE_MS = 500L
        /** What Android holds back from an app installed from a file. */
        private val RESTRICTED = setOf(Category.MESSAGES, Category.NOTIFICATIONS, Category.OVERVIEW)
    }
}
