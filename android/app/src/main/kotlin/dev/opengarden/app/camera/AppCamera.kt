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

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.opengarden.app.live.Codecs
import dev.opengarden.app.live.LiveJson
import dev.opengarden.app.live.PhoneLive
import dev.opengarden.app.pages.phoneName
import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Sender
import dev.opengarden.core.live.Sending
import dev.opengarden.core.pages.DevicePages
import dev.opengarden.core.pages.Destination
import dev.opengarden.core.pages.PageListener
import dev.opengarden.core.pages.Transfer
import dev.opengarden.helper.daemon.CameraInfo
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * The Camera feature on a phone whose helper isn't set up: the app sends its own camera
 * ([CameraCast]), handed the sessions [PhoneLive] can't give its helper.
 *
 * Android lets an app open the camera only while it is on screen, or from a camera foreground
 * service started while it was: so a session starts only while OpenGarden is open, and the live
 * notice ([dev.opengarden.app.live.LiveNotice]) then keeps it going with the camera type when the
 * person leaves the app. One camera session at a time.
 *
 * Photos (`camera.photo`) are written under the app's cache and sent to the watcher as an
 * ordinary device-pages transfer; each is deleted once its transfer is done or cancelled. Those
 * the helper takes, for a session it sends, come here too ([PhoneLive.photoOut]).
 */
class AppCamera(
    context: Context,
    private val host: PhoneLive,
    private val pages: DevicePages,
) : Sender {

    private val context = context.applicationContext
    private val casts = ConcurrentHashMap<String, CameraCast>()
    @Volatile private var listed: List<CameraInfo>? = null

    override val kinds: Set<Kind> = setOf(Kind.CAMERA)

    /**
     * Where a photo goes: written under the app's cache and sent to the watcher; its transfer's id.
     * The debug probe swaps it for one that only counts.
     */
    @Volatile internal var deliver: (watcher: String, jpeg: ByteArray, to: Destination) -> String = ::store

    /** Photos on their way, by transfer: deleted once there. */
    private val sending = ConcurrentHashMap<String, File>()

    init {
        pages.listen(object : PageListener {
            override fun transfersChanged(transfers: List<Transfer>) = settled(transfers)
        })
        // The helper's photos go the same way as the app's own camera's.
        host.photoOut = { watcher, jpeg, to -> deliver(watcher, jpeg, CameraChoices.destination(to)) }
        // Any left from before (the app closed while one was on its way): a week is long enough.
        thread(name = "camera-photos", isDaemon = true) {
            val old = System.currentTimeMillis() - WEEK_MS
            photos().listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
        }
    }

    private fun allowed(): Boolean = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun inFront(): Boolean = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    /** This phone's cameras, listed once (no camera is opened); none without the permission. */
    internal fun infos(): List<CameraInfo> {
        if (!allowed()) return emptyList()
        listed?.let { return it }
        return try {
            CameraInfo.list(context).also { if (it.isNotEmpty()) listed = it }
        } catch (t: Throwable) {
            Log.i(TAG, "camera: the cameras couldn't be listed: ${t.javaClass.simpleName}: ${t.message}")
            emptyList()
        }
    }

    /** As the helper lists them, so a watcher sees the same cameras either way. */
    override fun cameras(): List<Camera> = infos().mapNotNull { info ->
        runCatching { LiveJson.json.decodeFromString(Camera.serializer(), info.toJson().toString()) }.getOrNull()
    }

    override fun send(session: String, key: ByteArray, request: Request, watcher: String): Sending {
        val phone = phoneName(context)
        if (!allowed()) throw LiveError(LiveError.Code.NEEDS_PERMISSION, CameraChoices.noPermission(phone))
        if (!inFront()) throw LiveError(LiveError.Code.NOT_OFFERED, CameraChoices.background(phone))
        val want = request.video ?: throw LiveError(LiveError.Code.FAILED, "A camera sends pictures: none were asked for.")
        casts.values.firstOrNull { !it.ended }?.let { throw LiveError(LiveError.Code.BUSY, CameraChoices.busy(phone, host.deviceName(it.watcher))) }
        val camera = request.camera?.takeIf { it.isNotBlank() }
            ?: CameraChoices.firstCamera(infos().map { it.id to it.facing })
            ?: throw LiveError(LiveError.Code.NOT_OFFERED, "$phone has no camera it can share.")
        val codec = CameraChoices.codec(want.codecs, Codecs.encodes)
        val cast = CameraCast(
            context, session, watcher, host.deviceName(watcher), phone, codec, CameraChoices.ask(camera, want), want.bitrate,
            ::infos, { to, jpeg, where -> deliver(to, jpeg, where) },
        ) { done, why, here -> ended(done, why, here) }
        casts[session] = cast
        val port = try {
            cast.start(key)
        } catch (t: Throwable) {
            casts.remove(session, cast)
            throw t
        }
        Log.i(TAG, "camera: sending camera $camera without the helper")
        return Sending(port, codec, null)
    }

    override fun end(session: String, why: String?) {
        casts[session]?.stop(why, here = false)
    }

    private fun ended(cast: CameraCast, why: String?, here: Boolean) {
        casts.remove(cast.session, cast)
        if (here) host.senderEnded(cast.session, why)
    }

    // ---- Photos

    private fun photos(): File = File(context.cacheDir, PHOTOS)

    private fun store(watcher: String, jpeg: ByteArray, to: Destination): String {
        val folder = photos().apply { mkdirs() }
        val now = LocalDateTime.now()
        var n = 1
        var file = File(folder, CameraChoices.photoName(now))
        while (file.exists()) file = File(folder, CameraChoices.photoName(now, ++n))
        file.writeBytes(jpeg)
        val transfer = try {
            pages.transfers.send(watcher, listOf(file), to).single()
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
        sending[transfer.id] = file
        return transfer.id
    }

    private fun settled(transfers: List<Transfer>) {
        if (sending.isEmpty()) return
        for (transfer in transfers) {
            if (transfer.state != Transfer.State.DONE && transfer.state != Transfer.State.CANCELLED) continue
            sending.remove(transfer.id)?.delete()
        }
    }

    companion object {
        private const val TAG = "OpenGarden"
        private const val PHOTOS = "camera"
        private const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L

        /**
         * Asks for the camera, if this phone's helper can't send it and the app may not use it yet:
         * call when the person turns on this phone's Camera switch under "Shared with your garden".
         * [then] hears whether the app may use the camera now. Refused at once (Android won't ask
         * again), it opens OpenGarden's page in Settings instead, as the other permissions do.
         * On the main thread.
         */
        fun ensurePermission(activity: ComponentActivity, then: (Boolean) -> Unit = {}) {
            val live = PhoneLive.of(activity)
            if (live.helperSends(Kind.CAMERA) ||
                activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            ) {
                return then(true)
            }
            val asked = SystemClock.elapsedRealtime()
            var launcher: ActivityResultLauncher<String>? = null
            launcher = activity.activityResultRegistry.register("opengarden.camera.$asked", ActivityResultContracts.RequestPermission()) { granted ->
                launcher?.unregister()
                if (granted) {
                    // The garden hears this phone's cameras.
                    live.offerChanged()
                } else if (SystemClock.elapsedRealtime() - asked < 400) {
                    activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${activity.packageName}".toUri()))
                }
                then(granted)
            }
            launcher.launch(Manifest.permission.CAMERA)
        }
    }
}
