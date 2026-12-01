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

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.PowerManager
import dev.opengarden.core.Clipboard
import dev.opengarden.core.ClipboardSync
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Invite
import dev.opengarden.core.JoinRequest
import dev.opengarden.core.Member
import dev.opengarden.app.pages.PhoneSources
import dev.opengarden.app.pages.ShareCopies
import dev.opengarden.app.pages.ShareNotices
import dev.opengarden.app.pages.ShareShortcuts
import dev.opengarden.app.pages.phoneName
import dev.opengarden.app.activity.ActivityNotices
import dev.opengarden.app.camera.AppCamera
import dev.opengarden.app.live.PhoneLive
import dev.opengarden.core.activity.Activities
import dev.opengarden.core.activity.follow
import dev.opengarden.core.live.LiveService
import dev.opengarden.core.pages.DeviceServices
import dev.opengarden.core.pages.PageListener
import dev.opengarden.core.pages.Transfer
import dev.opengarden.helper.HelperLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * This phone's garden, for as long as the app runs. Everything it does is the core's [Member];
 * this is the Android around it: where the garden is kept, how the phone describes itself,
 * whether the person has allowed the local network, and finding other members by mDNS.
 */
class GardenHost(private val context: Context) {

    private val _state = MutableStateFlow(Member.State())
    val state: StateFlow<Member.State> = _state.asStateFlow()

    /** The garden itself. Features (the clipboard, hand-off) hang on it. */
    internal val member = Member(
        object : Member.Platform {
            // Not backed up: the key is the membership, and a restored copy would be a second this-phone.
            override val folder: File get() = context.noBackupFilesDir

            override fun describe(id: String, joined: Long) = DeviceRecord(
                id = id,
                kind = DeviceKind.PHONE,
                name = phoneName(context),
                model = Build.MODEL,
                system = "Android ${Build.VERSION.RELEASE}",
                features = setOf("earbuds"),
                details = mapOf("joined" to joined.toString()),
            )

            // From Android 17 an app needs the person's say-so to talk to devices on the local network.
            override fun mayUseNetwork(): Boolean =
                Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

            override fun discover(gardenId: String, selfId: String, port: Int, found: (String, List<String>, Int) -> Unit): Member.Discovery =
                Discovery(context, gardenId, selfId, port, found).also { it.start() }
        },
    ) {
        _state.value = it
        shareShortcuts?.changed()
    }

    /**
     * The phone's helper: the small program that runs as the shell user and reads and writes the
     * clipboard for the app. Its [HelperLink.state] says whether it is set up and running, and it
     * is where setup begins ([HelperLink.startPairing]).
     */
    val helper = HelperLink(context)

    /**
     * This phone's clipboard as the app reaches it, without the helper: it writes what arrives,
     * and reads what the person sends with Send clipboard ([SendClipboard]).
     */
    internal val phoneClipboard = PhoneClipboard(context)

    /**
     * The shared clipboard. The core decides everything; the helper is its hands on this phone
     * where it runs. Without it, what arrives is still put on the clipboard, by the app.
     */
    val clipboard = ClipboardSync(
        member,
        object : ClipboardSync.Local {
            override val clips: File get() = helper.clips
            override fun write(clip: Clipboard.Clip, files: List<File>): Boolean =
                (helper.running && helper.write(clip, files)) || phoneClipboard.write(clip, files)
        },
    )

    private val _sharingWith = MutableStateFlow(emptySet<String>())

    /** The linked members that really share their clipboard, which is not everyone who is nearby. */
    val sharingWith: StateFlow<Set<String>> = _sharingWith.asStateFlow()

    private val settings = context.getSharedPreferences("opengarden", Context.MODE_PRIVATE)
    private val _shareClipboard = MutableStateFlow(settings.getBoolean(SHARE_CLIPBOARD, true))

    /**
     * Whether the person wants this phone's clipboard shared with the garden. On unless they turn
     * it off. Copies from the other devices arrive either way; what is copied here goes by itself
     * only while the helper runs, and otherwise when the person sends it (Send clipboard).
     */
    val shareClipboard: StateFlow<Boolean> = _shareClipboard.asStateFlow()

    fun setShareClipboard(on: Boolean) {
        settings.edit().putBoolean(SHARE_CLIPBOARD, on).apply()
        _shareClipboard.value = on
        helper.setSharing(on)
        applySharing()
    }

    @Volatile private var helperRunning = false

    /** Whether the screen is on: what the phone tells the garden while the helper, which says it otherwise, isn't running. */
    @Volatile private var screenOn = context.getSystemService(PowerManager::class.java).isInteractive

    init {
        // Shared as the person chose, helper or not: a copy from another device can always be put
        // on the clipboard, by the helper or by the app. Turning it on again tells the other
        // devices what this phone holds, and they send what is newer.
        clipboard.enabled = _shareClipboard.value
        clipboard.awake = screenOn
        helper.setSharing(_shareClipboard.value)
        member.add(clipboard)
        clipboard.onSharingWith = { _sharingWith.value = clipboard.sharingWith() }
        helper.onCopied = { items, files, sensitive -> clipboard.copied(items, files, sensitive) }
        helper.onAwake = { if (helperRunning) clipboard.awake = it }
        helper.onRunning = {
            helperRunning = it
            // Without the helper, the screen says whether this phone is in use, as the helper would.
            if (!it) clipboard.awake = screenOn
            applySharing()
        }
        // A copy made on a Mac mustn't wake a phone whose screen is off: it catches up when it wakes.
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                screenOn = intent.action == Intent.ACTION_SCREEN_ON
                if (!helperRunning) clipboard.awake = screenOn
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, Context.RECEIVER_NOT_EXPORTED)
        // A copy that arrived and that Android wouldn't let the app put on the clipboard from the
        // background: a notification says so, and its tap puts it there.
        clipboard.onShared = { shared ->
            val from = shared.from
            if (from != null && phoneClipboard.waiting != null) ClipboardNotice.waiting(context, state.value.devices.firstOrNull { it.id == from }?.name ?: "another device")
        }
    }

    /** What this phone shows the rest of the garden on its page, read from Android (dev.opengarden.app.pages). */
    val pages = PhoneSources(context)

    /**
     * Device pages: this phone serves what [pages] hold to the other members, and its screens
     * look at theirs through [DeviceServices.pages]. What it keeps between runs is in its own
     * folder, not backed up, like the garden.
     */
    val services = DeviceServices(member, pages.sources, File(context.noBackupFilesDir, "pages"))

    /**
     * What the garden's other devices do with this phone (sending it files, copying files off it,
     * opening its photos, sending a text from it), for the person here to see. The device pages'
     * server and the live sessions raise it; [activityNotices] shows it.
     */
    val activities = Activities()

    /** The notifications for [activities], but for the live sessions, which [dev.opengarden.app.live.LiveNotice] shows with Stop. */
    internal val activityNotices = ActivityNotices(context, activities)

    /** Files handed to OpenGarden by another app's share sheet, kept until they have gone. */
    internal val shareCopies = ShareCopies(context)

    /** The notifications for what the share sheet sends: how far it is, sent, waiting, or why not. */
    internal val shareNotices = ShareNotices(context) { services.pages.transfers.all }

    /**
     * Each device that takes files as its own target in Android's share sheet. Set once the
     * device pages run (what a device takes is in its catalogue); the garden's changes reach it.
     */
    @Volatile private var shareShortcuts: ShareShortcuts? = null

    /**
     * Live sessions: this phone's part ([PhoneLive]: its helper's screen and sound relayed, a
     * computer's screen shown here) under the garden's ([LiveService], channel 17).
     */
    val liveHost = PhoneLive(context, helper, state)

    /** Live sessions as the screens use them ([dev.opengarden.ui.LocalLive]). */
    val live = LiveService(member, liveHost, File(context.noBackupFilesDir, "live"))

    /** Before another device sees or uses this phone, the person here is asked (a notification). */
    internal val liveQuestions = dev.opengarden.app.live.LiveQuestions(context, live)

    /** The Camera feature's own camera, for sessions the helper can't send. */
    internal val appCamera = AppCamera(context, liveHost, services.pages).also(liveHost::addSender)

    init {
        // What a session's hello says is at this end.
        dev.opengarden.core.live.LiveChannel.app = "OpenGarden ${me.kavishdevar.librepods.BuildConfig.VERSION_NAME} Android"
        liveHost.attach(live)
        member.add(live)
        // The helper coming, going or saying what it can do changes what this phone offers.
        liveHost.start()
    }

    init {
        // Told before the pages start serving, so nothing another device does here goes untold.
        services.activities = activities
        activities.follow(live, "this phone") { id -> state.value.devices.firstOrNull { it.id == id }?.name }
        // Every device that joins the garden, with Remove; every device this phone turns away.
        activities.follow(member)
        member.add(services)
        // What is fetched here from other devices lands in the phone's own Download folder.
        services.downloads = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        pages.changes = services.changes
        pages.start()
        services.pages.listen(object : PageListener {
            /** Copies from other devices already shown to the phone's index. */
            private val indexed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

            override fun transfersChanged(transfers: List<Transfer>) {
                // The phone stays awake, and its Wi-Fi quick, while a copy runs; never otherwise.
                pages.locks.holdWhile(transfers.any { it.state == Transfer.State.RUNNING })
                shareCopies.settled(transfers)
                shareNotices.changed()
                // Open on Mac: a file opens there once it has arrived.
                liveHost.transfersChanged(transfers)
                // A file fetched into Download is there, but Files and the gallery only see it once it's indexed.
                transfers.filter { !it.outgoing && it.state == Transfer.State.DONE && it.local != null && indexed.add(it.id) }
                    .forEach { MediaScannerConnection.scanFile(context, arrayOf(it.local!!.path), null, null) }
            }

            // What a device takes is in its catalogue: the share sheet's targets follow.
            override fun catalogueChanged(device: String, catalogue: dev.opengarden.core.pages.Catalogue?) {
                shareShortcuts?.changed()
            }
        })
        shareShortcuts = ShareShortcuts(context) { dev.opengarden.ui.ShareTargets.of(state.value, services.pages) }.also { it.changed() }
    }

    @Synchronized
    private fun applySharing() {
        val on = _shareClipboard.value
        if (clipboard.enabled != on) clipboard.enabled = on
    }

    /** Makes a new garden with this phone as its first device. */
    suspend fun start() = io { member.start() }

    /** Joins the garden of a scanned invite. The phone is a member from here on; linking follows. */
    suspend fun join(invite: Invite) = io { member.join(invite) }

    /** Lets in a device whose join request was scanned (a Mac or a PC). Throws if it can't be reached. */
    suspend fun admit(request: JoinRequest): DeviceRecord = io { member.admit(request) }

    /** Another garden's devices, from its code, for the person to say whether to merge the two. Throws if it can't be reached. */
    suspend fun peek(invite: Invite): dev.opengarden.core.Join.Preview = io { member.peek(invite) }

    /** The person said yes: this phone's garden merges into [invite]'s (see [Member.merge]). Throws if it can't be reached. */
    suspend fun merge(invite: Invite) = io { member.merge(invite) }

    /** The name of the garden this phone is in, or null. */
    val gardenId: String? get() = member.gardenId

    /** Takes another device out of the garden. */
    suspend fun remove(id: String) = io { member.remove(id) }

    /** Takes this phone out of its garden and forgets the garden. */
    suspend fun leave() = io { member.leave() }

    /** The pairing code another phone scans to join, or null if this phone has no address to give. */
    suspend fun invite(): String? = io { member.invite() }

    /** The earbuds code knows these earbuds: they belong in the garden. */
    fun earbuds(known: List<Member.Earbuds>) = member.earbuds(known)

    /** Call when the person has just allowed nearby devices: finding and linking can begin. */
    fun allowed() = member.allowed()

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private companion object {
        const val SHARE_CLIPBOARD = "share_clipboard"
    }
}
