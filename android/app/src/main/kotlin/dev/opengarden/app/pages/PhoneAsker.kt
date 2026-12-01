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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import dev.opengarden.app.GardenSurface
import dev.opengarden.app.consent.Disclosure
import dev.opengarden.app.consent.DisclosureScreen
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.PermissionAsker
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R

/**
 * "Ask on Pixel 6a", pressed on another device's page: a notification on this phone that, when
 * tapped, says what the category would share ([Disclosure]) and, on Continue, shares it and opens
 * exactly what it needs, the permission's own question or the one switch in Settings
 * ([PermissionActivity]). The page fills in by itself once it's allowed.
 */
class PhoneAsker(private val phone: PhoneSources) : PermissionAsker {

    private val context = phone.context
    private val notifications = context.getSystemService(NotificationManager::class.java)

    override fun ask(category: Category) = post(category, null, waiting = false)

    override fun ask(category: Category, name: String, waiting: Boolean) = post(category, name, waiting)

    /** [asker] is the device that pressed Ask; [waiting] when nobody here has chosen to share it yet. */
    private fun post(category: Category, asker: String?, waiting: Boolean) {
        // Shared and allowed already: nothing to ask.
        if (!waiting && ready(category)) return
        if (!phone.granted(Manifest.permission.POST_NOTIFICATIONS) || !notifications.areNotificationsEnabled()) {
            throw ServiceError(ServiceError.Code.FAILED, "OpenGarden can’t show notifications on ${phone.name()}. Open OpenGarden there to allow this.")
        }
        val title = if (asker != null) "$asker wants to see ${what(category)}" else "Let your garden see ${what(category)}"
        post(category, title, "Tap to see what it would see, and choose.", asker)
        Log.i(PhoneSources.TAG, "asked for ${category.name.lowercase()}${if (waiting) ", not shared yet" else ""}")
    }

    /** Whether [category] has what it needs. (The overview is always ready; what it asks for is what is playing.) */
    internal fun ready(category: Category): Boolean =
        if (category == Category.OVERVIEW) phone.notifications.allowed() else phone.sources.of(category)?.readiness()?.first == Readiness.READY

    /** Takes the notification away once it has been answered. */
    internal fun answered(category: Category) = notifications.cancel(NOTIFICATIONS + category.ordinal)

    /**
     * In place of the asking notification while App info is open: what to tap there. Tapping
     * this one asks again, should the person have left App info some other way; they have seen
     * what is shared already, so it goes straight on.
     */
    internal fun restricted(category: Category) {
        val what = if (category == Category.MESSAGES) "texts" else "Notification access"
        val text = "Android holds $what back from apps installed from a file. In App info, tap ⋮ at the top right, then Allow restricted settings, then go back."
        post(category, "Allow restricted settings for OpenGarden", text, null, agreed = true)
    }

    private fun post(category: Category, title: String, text: String, asker: String?, agreed: Boolean = false) {
        if (notifications.getNotificationChannel(CHANNEL) == null) {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Asked for by your other devices", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            context,
            category.ordinal,
            Intent(context, PermissionActivity::class.java)
                .putExtra(PermissionActivity.CATEGORY, category.name)
                .putExtra(PermissionActivity.ASKER, asker)
                .putExtra(PermissionActivity.AGREED, agreed)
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

    private fun what(category: Category): String = when (category) {
        Category.FILES -> "this phone’s files"
        Category.PHOTOS -> "this phone’s photos"
        Category.CONTACTS -> "this phone’s contacts"
        Category.NOTIFICATIONS -> "this phone’s notifications"
        Category.OVERVIEW -> "what this phone is playing"
        Category.MESSAGES -> "this phone’s texts"
    }

    private companion object {
        const val CHANNEL = "asks"
        const val NOTIFICATIONS = 0x6f67_0100
    }
}

/**
 * What the asking notification opens, and every other way the app asks for something private:
 * first the [Disclosure] (what is read, where it goes, how to take it back), and only on Continue
 * the permission's own question, or its switch in Settings. With [CATEGORY], Continue also shares
 * the category; with [DISCLOSURE] alone, the activity only tells and answers, and its caller asks
 * Android (see [dev.opengarden.app.consent.Disclosures]). Either way it answers RESULT_OK once the
 * person has said Continue.
 *
 * Once past the disclosure it shows nothing of its own, and when the person comes back the phone
 * looks again at what it can offer, so the other device's page fills in.
 *
 * Texts and Notification access are "restricted settings" for an app installed from a file, as
 * OpenGarden's GitHub build is: Android says "App was denied access to SMS" instead of asking
 * (seen on Android 17). Once that has been said, App info's ⋮ menu has Allow restricted settings.
 * So when it happens, this opens App info with a notification saying what to tap, and asks again
 * as soon as the person comes back with it allowed.
 */
class PermissionActivity : ComponentActivity() {

    private val garden get() = (applicationContext as LibrePodsApplication).garden
    private val pages get() = garden.pages
    /** What is asked for; null for a disclosure alone. */
    private var category: Category? = null
    private lateinit var kind: Disclosure
    /** The disclosure is on screen: nothing has been asked of Android yet. */
    private var disclosing by mutableStateOf(true)
    private var askedAt = 0L
    /** App info is open for Allow restricted settings. */
    private var allowingRestricted = false
    /** It has been, once already: if it's still refused, the person chose so. */
    private var triedRestricted = false

    private val appInfo get() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())

    private val question = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val category = category ?: return@registerForActivityResult finish()
        val refused = result.keys.filter { result[it] != true }
        // Refused, though Android never put its question (after "Don't allow" it would want a reason given):
        // it said "App was denied access" instead.
        val heldBack = refused.isNotEmpty() && refused.none(::shouldShowRequestPermissionRationale)
        when {
            refused.isEmpty() -> done()
            category in RESTRICTED && heldBack && pages.installedFromFile() && !triedRestricted -> allowRestricted(category)
            // Android didn't ask at all (refused twice before): the app's page in Settings is where it can still be allowed.
            SystemClock.elapsedRealtime() - askedAt < ANSWERED_AT_ONCE_MS -> settings(appInfo)
            else -> done()
        }
    }

    private val setting = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val category = category ?: return@registerForActivityResult finish()
        val ready = pages.asker.ready(category)
        when {
            // Back from App info: ask straight away. With restricted settings allowed, Android asks properly this time.
            allowingRestricted -> {
                allowingRestricted = false
                if (ready) done() else begin(category)
            }
            // The Notification access switch was greyed out ("Restricted setting").
            category in RESTRICTED && !ready && pages.installedFromFile() && !triedRestricted -> allowRestricted(category)
            else -> done()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        category = intent.getStringExtra(CATEGORY)?.let { name -> Category.entries.firstOrNull { it.name == name } }
        kind = category?.let(Disclosure::of)
            ?: intent.getStringExtra(DISCLOSURE)?.let { name -> Disclosure.entries.firstOrNull { it.name == name } }
            ?: return finish()
        disclosing = savedInstanceState?.getBoolean(DISCLOSING) ?: !intent.getBooleanExtra(AGREED, false)
        enableEdgeToEdge()
        setContent {
            if (disclosing) GardenSurface {
                BackHandler(onBack = ::notNow)
                DisclosureScreen(kind, intent.getStringExtra(ASKER), onContinue = ::agreed, onNotNow = ::notNow)
            }
        }
        // Opened again from the restricted-settings notification: told already, so straight on.
        if (savedInstanceState == null && !disclosing) agreed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(DISCLOSING, disclosing)
    }

    /** Continue: shared from now on, and Android is asked for what it needs. */
    private fun agreed() {
        disclosing = false
        setResult(RESULT_OK)
        // A disclosure alone: its caller asks Android now.
        val category = category ?: return finish()
        // The overview is always shared; what it asks for is only what is playing.
        if (category != Category.OVERVIEW) garden.services.sharing.setShared(category, true)
        if (pages.asker.ready(category)) done() else begin(category)
    }

    /** Not now (or Back): nothing changes, and nothing is asked. */
    private fun notNow() {
        setResult(RESULT_CANCELED)
        category?.let { pages.asker.answered(it) }
        finish()
    }

    private fun allowRestricted(category: Category) {
        allowingRestricted = true
        triedRestricted = true
        pages.asker.restricted(category)
        settings(appInfo)
    }

    private fun begin(category: Category) {
        when (category) {
            // The Play build shares only folders the person picks: Android's folder picker, which
            // asks nothing more of Android. The full build takes All files access.
            Category.FILES -> pages.files.folders?.let { folders ->
                folders.add()
                done()
            } ?: settings(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri()))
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
        category?.let { pages.asker.answered(it) }
        pages.recheck()
        finish()
    }

    companion object {
        /** The category to share and ask for (its name). */
        const val CATEGORY = "category"
        /** A disclosure alone (a [Disclosure]'s name), for a caller that asks Android itself. */
        const val DISCLOSURE = "disclosure"
        /** The device that asked, for the disclosure to say so. */
        const val ASKER = "asker"
        /** Told already: straight on to Android's question. */
        const val AGREED = "agreed"
        private const val DISCLOSING = "disclosing"
        private const val ANSWERED_AT_ONCE_MS = 500L
        /** What Android holds back from an app installed from a file. */
        private val RESTRICTED = setOf(Category.MESSAGES, Category.NOTIFICATIONS, Category.OVERVIEW)
    }
}
