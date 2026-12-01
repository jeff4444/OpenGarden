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

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Changes
import dev.opengarden.core.pages.Conversation
import dev.opengarden.core.pages.Message
import dev.opengarden.core.pages.Note
import dev.opengarden.core.pages.Overview
import dev.opengarden.core.pages.PermissionAsker
import dev.opengarden.core.pages.RcsPairing
import dev.opengarden.core.pages.Readiness
import dev.opengarden.core.pages.ServiceError
import dev.opengarden.core.pages.Sources
import java.io.ByteArrayOutputStream
import java.util.concurrent.Semaphore

/** What the phone is called in the garden: the name in its settings, else its model. */
fun phoneName(context: Context): String =
    Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

/**
 * Everything this phone shows the rest of the garden on its page (core's pages/Sources.kt), read
 * from Android's own stores in the ordinary, public ways. Each source asks for its permission
 * only when another device's page needs it, through [asker].
 *
 * Nothing here runs unless asked: the sources answer when the device services call them (on
 * worker threads of theirs), and the few things that listen (the battery, the photo library, the
 * text store, the notification listener) only pass on what changed. Listening is on a thread of
 * its own, never the main one.
 */
class PhoneSources(internal val context: Context) {

    /** Where the device services hear what changed. Set once, when they are made. */
    @Volatile var changes: Changes? = null

    /** The thread the listeners (observers, receivers, callbacks) run on. */
    internal val worker: Handler = Handler(HandlerThread("OpenGarden pages").apply { start() }.looper)

    /** At most four thumbnails are made at a time, whatever asks: the phone keeps cool. */
    internal val thumbnails = Semaphore(4)

    /** Holds the Wi-Fi and the CPU awake while a file is being sent or received, and only then. */
    internal val locks = TransferLocks(context)

    /** Hears the same changes as the device services; for the debug build's probe only. */
    @Volatile internal var tap: Changes? = null

    internal val out: Changes = object : Changes {
        private fun each(tell: Changes.() -> Unit) {
            changes?.tell()
            tap?.tell()
        }
        override fun catalogueChanged() = each { catalogueChanged() }
        override fun overviewChanged(overview: Overview) = each { overviewChanged(overview) }
        override fun notePosted(note: Note) = each { notePosted(note) }
        override fun noteRemoved(key: String) = each { noteRemoved(key) }
        override fun messageChanged(message: Message) = each { messageChanged(message) }
        override fun conversationChanged(conversation: Conversation) = each { conversationChanged(conversation) }
        override fun photosChanged() = each { photosChanged() }
        override fun folderChanged(path: String) = each { folderChanged(path) }
        override fun rcsChanged(pairing: RcsPairing) = each { rcsChanged(pairing) }
    }

    val ringing = Ringing(this)
    val overview = PhoneOverview(this)
    val files = PhoneFiles(this)
    val photos = PhonePhotos(this)
    val contacts = PhoneContacts(this)
    val notifications = PhoneNotifications(this)
    val messages = PhoneTexts(this)
    val asker = PhoneAsker(this)

    val sources = Sources(
        overview = overview,
        files = files,
        photos = photos,
        contacts = contacts,
        notifications = notifications,
        messages = messages,
        // Every category asks the same way, Files too: the disclosure first, then what it needs
        // (All files access, or in the Play build the folder picker: PermissionActivity).
        asker = asker,
    )

    /** This phone's name, for the words a page shows ("Files need All files access on Pixel 6a"). */
    internal fun name(): String = phoneName(context)

    internal fun granted(vararg permissions: String): Boolean =
        permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /**
     * Whether this app was installed from a file (downloaded, or opened in Files), as OpenGarden's
     * GitHub build is. Android then holds back "restricted settings" (texts, Notification access)
     * until the person taps Allow restricted settings in its App info, and only then is that
     * hint shown. Whether they have can't be read by the app itself; an app installed over adb,
     * or from Google Play, isn't held back.
     */
    fun installedFromFile(): Boolean {
        val info = runCatching { context.packageManager.getInstallSourceInfo(context.packageName) }.getOrNull() ?: return false
        if (info.installingPackageName == PLAY_STORE) return false
        return info.packageSource == PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE || info.packageSource == PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE
    }

    /** Throws the source's own words when it can't answer for want of a permission. */
    internal fun need(source: dev.opengarden.core.pages.Source) {
        val (readiness, words) = source.readiness()
        if (readiness != Readiness.READY) throw ServiceError(ServiceError.Code.NEEDS_PERMISSION, words ?: "It needs a permission on ${name()}.")
    }

    private var lastReadiness: Map<Category, Readiness>? = null

    /**
     * Looks again at what each source needs, and tells the device services if any of it changed:
     * a permission allowed in Settings or withdrawn. Asked whenever the app comes to the front or
     * goes, and when a permission step ends; Android gives an app no way to hear it otherwise.
     */
    fun recheck() {
        worker.post {
            val now = Category.entries.associateWith { sources.of(it)?.readiness()?.first ?: Readiness.READY }
            val changed = synchronized(this) {
                val before = lastReadiness
                lastReadiness = now
                before != null && before != now
            }
            // Whatever has just become allowed can start listening (the texts only while a page watches them).
            photos.listen()
            messages.listen()
            if (changed) {
                Log.i(TAG, "what this phone can offer changed")
                out.catalogueChanged()
            }
        }
    }

    /** Starts the little that listens. Called once, when the device services are made. */
    fun start() {
        overview.listen()
        recheck()
        // A permission allowed or taken back in Settings changes its app op: Android tells an app
        // of its own, so the catalogue follows without OpenGarden being opened.
        val ops = context.getSystemService(AppOpsManager::class.java)
        for (op in WATCHED_OPS) {
            runCatching { ops.startWatchingMode(op, context.packageName) { _, _ -> recheck() } }
                .onFailure { Log.w(TAG, "can't watch ${op.substringAfter(':')}: ${it.javaClass.simpleName}") }
        }
        Handler(Looper.getMainLooper()).post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = recheck()
                override fun onStop(owner: LifecycleOwner) = recheck()
            })
        }
    }

    /** The notification listener came or went: notifications, and what is playing, depend on it. */
    internal fun listenerChanged() {
        overview.listenToSessions()
        recheck()
    }

    companion object {
        internal const val TAG = "OpenGarden"

        /** Google Play, as the installer of an app it installed. */
        private const val PLAY_STORE = "com.android.vending"

        /** The app ops behind the sources' permissions. */
        private val WATCHED_OPS = listOf(
            AppOpsManager.OPSTR_READ_SMS,
            AppOpsManager.OPSTR_READ_CONTACTS,
            "android:read_media_images",
            "android:read_media_video",
            "android:manage_external_storage",
        )
    }
}

/** Scaled down, keeping its shape, so that neither side is longer than [size]. */
internal fun Bitmap.fit(size: Int): Bitmap {
    val longer = maxOf(width, height)
    if (longer <= size || size <= 0) return this
    val scale = size.toFloat() / longer
    return Bitmap.createScaledBitmap(this, maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt()), true)
}

internal fun Bitmap.jpeg(quality: Int = 82): ByteArray =
    ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

internal fun Bitmap.png(): ByteArray =
    ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

/** Runs [block] while holding one of the four places for making thumbnails. */
internal inline fun <T> PhoneSources.thumbnail(block: () -> T): T {
    thumbnails.acquire()
    try {
        return block()
    } finally {
        thumbnails.release()
    }
}
