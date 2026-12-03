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

package dev.opengarden.app.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.opengarden.app.pages.phoneName
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import dev.opengarden.core.live.AudioWant
import dev.opengarden.core.live.Camera
import dev.opengarden.core.live.Codec
import dev.opengarden.core.live.Display
import dev.opengarden.core.live.Facing
import dev.opengarden.core.live.Grant
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Live
import dev.opengarden.core.live.LiveChannel
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.LiveHost
import dev.opengarden.core.live.LiveService
import dev.opengarden.core.live.Offer
import dev.opengarden.core.live.Output
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Sender
import dev.opengarden.core.live.Sending
import dev.opengarden.core.live.VideoWant
import dev.opengarden.core.pages.Transfer
import dev.opengarden.helper.HelperLaunch
import dev.opengarden.helper.HelperLink
import dev.opengarden.helper.HelperState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The phone's part in live sessions (core's [LiveHost]): what it can send and show, relaying its
 * helper's screen, app sound and camera to a watcher, and showing a Mac's or PC's screen.
 *
 * - **Sending** goes through the helper, which captures and encodes as the shell user; this only
 *   relays ([Relay]) and keeps the phone awake with a notification that has Stop ([LiveNotice]).
 *   Without the helper, the phone can still show its screen once the person has said yes to
 *   Android's own screen sharing, started here ([PhoneProjection]); kinds another feature can
 *   send itself (the Camera feature's in-app camera) go to its [Sender].
 * - **Watching** a computer opens [ScreenViewer], full screen; sound only plays here ([SoundWatch]).
 * - **Asking a computer to watch** this phone ("Play on", "Show this phone on") is [invite]: it
 *   asks back for what it was invited to watch.
 */
class PhoneLive(
    private val context: Context,
    private val helper: HelperLink,
    private val garden: StateFlow<Member.State>,
) : LiveHost {

    /** The live service, once made. Before core-live lands its every call throws: callers here wrap them. */
    @Volatile var service: LiveService? = null
        private set

    /** The live service as the screens see it. */
    val live: Live? get() = service

    override fun attach(service: LiveService) {
        this.service = service
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val name get() = phoneName(context)

    private val port = object : HelperPort {
        override fun send(message: JSONObject) = helper.liveSend(message)
        override fun input(slot: Int, json: ByteArray, offset: Int, length: Int) = helper.liveInput(slot, json, offset, length)
    }

    private val bySlot = ConcurrentHashMap<Int, Relay>()
    private val relays = ConcurrentHashMap<String, Relay>()
    private val delegated = ConcurrentHashMap<String, Delegated>()
    private val senders = CopyOnWriteArrayList<Sender>()
    private val watches = ConcurrentHashMap<String, Watch>()
    private val sounds = ConcurrentHashMap<String, SoundWatch>()
    private val webcams = ConcurrentHashMap<String, WebcamWatch>()

    /**
     * Where a photo the helper took goes (the Camera feature's: written and sent to [watcher] as a
     * transfer into `to`, "gallery" or "downloads"); its transfer's id. Set by the Camera feature.
     */
    @Volatile var photoOut: ((watcher: String, jpeg: ByteArray, to: String?) -> String)? = null

    /** The Camera feature's camera window, while it is ready to take a camera ([setWebcam]). */
    @Volatile private var webcam: WebcamTarget? = null

    /**
     * Where sessions watched as this phone's camera go (the camera window); null when there is
     * none. While one is set, this phone shows cameras.
     */
    fun setWebcam(target: WebcamTarget?) {
        if (webcam === target) return
        webcam = target
        runCatching { service?.offerChanged() }
    }

    /** Android's own screen sharing: the way to show this phone without the helper. */
    val projection = PhoneProjection(context, this)

    private val settings = context.getSharedPreferences("live", Context.MODE_PRIVATE)

    init {
        helper.onLive = { message ->
            val relay = bySlot[message.optInt("slot", -1)]
            if (relay != null) {
                if (message.optString("t") == "live.started") relay.started.complete(message) else relay.helperSaid(message)
            }
        }
        helper.onLiveFrame = { channel, slot, flags, pts, body, offset -> bySlot[slot]?.fromHelper(channel, flags, pts, body, offset) }
        helper.onLiveLost = {
            for (relay in bySlot.values.toList()) relay.stop("The helper on $name stopped.", here = true, helperGone = true)
        }
    }

    /**
     * Tells the garden this phone's offer has changed, when the helper comes, goes or says what it
     * can do, and when the accessibility service (being used without the helper) goes on or off.
     */
    fun start() {
        scope.launch {
            combine(helper.state, helper.liveOffer, LibrePodsAccessibilityService.instance) { state, offer, service -> Triple(state.javaClass, offer?.toString(), service != null) }
                .distinctUntilChanged()
                .collect { offerChanged() }
        }
    }

    /** The offer may have changed: the garden hears it. */
    fun offerChanged() {
        val to = service ?: return
        try {
            to.offerChanged()
        } catch (t: Throwable) {
            // core-live's stub, until it lands.
        }
    }

    // ---- What this phone can send and show

    override fun offer(): Offer {
        val from = helper.liveOffer.value
        val ready = helper.running && from != null
        val sends = mutableSetOf<Kind>()
        val needs = mutableMapOf<Kind, String>()
        val cameras = mutableListOf<Camera>()
        var displays = emptyList<Display>()
        var encodes = emptySet<Codec>()
        if (ready) {
            sends += helperKinds(from!!)
            displays = displays(from)
            encodes = codecs(from.optJSONArray("encodes"))
            cameras += cameras(from)
        } else {
            val why = notReady()
            needs[Kind.SCREEN] = why
            // Without a helper in this build an app's sound can't be sent at all: not offered, not waited for.
            if (HelperLaunch.AVAILABLE) needs[Kind.APP] = why
        }
        // Android's screen sharing, once the person has said yes on this phone for one Mac, and for
        // as long as it is shared: the yes is used up the moment the Mac asks, and the garden
        // checks again just after the sharing starts that the screen is still offered.
        if (projection.waiting || projection.sharing) {
            sends += Kind.SCREEN
            needs.remove(Kind.SCREEN)
            if (displays.isEmpty()) displays = listOf(projection.display())
            if (encodes.isEmpty()) encodes = Codecs.encodes
        }
        for (sender in senders) {
            val more = sender.kinds - sends
            if (more.isEmpty()) continue
            sends += more
            more.forEach(needs::remove)
            cameras += runCatching { sender.cameras() }.getOrDefault(emptyList())
        }
        val separate = ready && from!!.optBoolean("separate", false) &&
            (runCatching { service?.separateAllowed }.getOrNull() ?: false)
        // Used, not only watched: through the helper, or else through the accessibility service.
        val control = if (ready) from.optBoolean("control", true) else PhoneControl.ready
        return Offer(
            sends = sends,
            shows = if (webcam != null) setOf(Kind.COMPUTER, Kind.CAMERA) else setOf(Kind.COMPUTER),
            displays = displays,
            cameras = cameras.distinctBy { it.id },
            encodes = encodes,
            decodes = Codecs.decodes,
            control = control,
            separate = separate,
            needs = needs,
            controlNeeds = if (control || ready) null else "To use it from here, turn on “Let my devices use it” on $name.",
        )
    }

    /** Why the helper can't send now, in the words a page shows. */
    private fun notReady(): String = if (!HelperLaunch.AVAILABLE) {
        // No helper in this build: the screen is shown from the phone, which asks Android each time.
        "Shown only when started on $name. Android asks there each time."
    } else when (helper.state.value) {
        HelperState.NotSetUp, is HelperState.Failed, HelperState.WaitingForCode, HelperState.Pairing ->
            "Showing $name needs its helper: set up the shared clipboard in OpenGarden on $name first."
        HelperState.Starting -> "The helper on $name is starting. Try again in a moment."
        is HelperState.Stopped -> "The helper on $name isn’t running. Open OpenGarden there to start it again."
        is HelperState.Running -> "The helper on $name is from an older OpenGarden. Open OpenGarden there to start it again."
    }

    /** Whether the helper sends [kind] now; the Camera feature asks for the app's own camera only when it doesn't. */
    fun helperSends(kind: Kind): Boolean {
        val from = helper.liveOffer.value
        return helper.running && from != null && kind in helperKinds(from)
    }

    private fun helperKinds(from: JSONObject): Set<Kind> {
        val kinds = mutableSetOf(Kind.SCREEN, Kind.APP)
        if ((from.optJSONArray("cameras")?.length() ?: 0) > 0) kinds += Kind.CAMERA
        return kinds
    }

    private fun displays(from: JSONObject): List<Display> {
        val list = from.optJSONArray("displays") ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.map {
            Display(it.optString("id", Request.MAIN_DISPLAY), it.optString("name", name), it.optInt("width"), it.optInt("height"))
        }
    }

    private fun cameras(from: JSONObject): List<Camera> {
        val list = from.optJSONArray("cameras") ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull {
            runCatching { LiveJson.json.decodeFromString(Camera.serializer(), it.toString()) }.getOrElse { _ ->
                Camera(it.optString("id"), it.optString("name"), if (it.optString("facing") == "front") Facing.FRONT else Facing.BACK)
            }
        }
    }

    private fun codecs(list: JSONArray?): Set<Codec> =
        if (list == null) emptySet() else (0 until list.length()).mapNotNull { LiveJson.codec(list.optString(it)) }.toSet()

    // ---- Sending

    override fun send(session: String, key: ByteArray, request: Request, watcher: String): Sending {
        // The screen the person has just allowed Android to share with this very watcher.
        projection.claim(watcher, request)?.let { return it.start(session, key, request, watcher) }

        if (!helperSends(request.kind)) {
            val sender = senders.firstOrNull { request.kind in it.kinds }
            if (sender != null) {
                // Known before it starts, so a session the sender ends at once is still found.
                delegated[session] = Delegated(sender, request, watcher)
                val sending = try {
                    sender.send(session, key, request, watcher)
                } catch (t: Throwable) {
                    delegated.remove(session)
                    update()
                    throw t
                }
                update()
                return sending
            }
            if (request.kind == Kind.SCREEN || request.kind == Kind.APP) throw LiveError(LiveError.Code.NEEDS_PERMISSION, notReady())
            throw LiveError(LiveError.Code.NOT_OFFERED, "$name can’t send that.")
        }
        return relay(session, key, request, watcher)
    }

    private fun relay(session: String, key: ByteArray, request: Request, watcher: String): Sending {
        val slot = synchronized(bySlot) { (1..255).firstOrNull { it !in bySlot.keys } }
            ?: throw LiveError(LiveError.Code.BUSY, "$name is already sending as much as it can.")
        val listener = try {
            LiveChannel.Listener(session, key)
        } catch (t: Throwable) {
            throw LiveError(LiveError.Code.FAILED, "$name couldn’t make the connection.", t)
        }
        val relay = Relay(session, slot, request, watcher, deviceName(watcher), port) { done, why, here -> relayStopped(done, why, here) }
        relay.onDivert = { update() }
        relay.onPhoto = { asked, jpeg -> (photoOut ?: error("no photo delivery")).invoke(watcher, jpeg, asked?.optString("to")) }
        bySlot[slot] = relay
        relays[session] = relay

        val start = JSONObject().put("t", "live.start").put("slot", slot).put("kind", LiveJson.name(request.kind)).put("control", request.control)
        request.display?.let { start.put("display", it) }
        request.app?.let { start.put("app", it) }
        request.camera?.let { start.put("camera", it) }
        request.video?.let { start.put("video", JSONObject(LiveJson.json.encodeToString(VideoWant.serializer(), it))) }
        request.audio?.let { start.put("audio", JSONObject(LiveJson.json.encodeToString(AudioWant.serializer(), it))) }

        fun fail(words: String, cause: Throwable? = null): Nothing {
            relay.stop(null, here = false)
            runCatching { listener.close() }
            throw LiveError(LiveError.Code.FAILED, words, cause)
        }

        if (!helper.liveSend(start)) fail("The helper on $name isn’t running. Open OpenGarden there to start it again.")
        val answer = try {
            relay.started.get(START_WAIT_S, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            fail("The helper on $name didn’t answer. Open OpenGarden there to start it again.", e)
        }
        if (!answer.optBoolean("ok", false)) {
            val error = answer.optString("error").takeIf { it.isNotBlank() && it != "stopped" }
            fail(error?.let { if (it.endsWith(".")) it else "$name couldn’t start it: $it." } ?: "$name couldn’t start it.")
        }
        val port = try {
            listener.port
        } catch (t: Throwable) {
            fail("$name couldn’t make the connection.", t)
        }
        relay.begin {
            try {
                ChannelLine(listener.accept()).also { remember(watcher) }
            } finally {
                runCatching { listener.close() }
            }
        }
        Log.i(TAG, "live: sending ${LiveJson.name(request.kind)} in slot $slot")
        update()
        return Sending(port, LiveJson.codec(answer.optString("video")), LiveJson.codec(answer.optString("audio")))
    }

    private fun relayStopped(relay: Relay, why: String?, here: Boolean) {
        bySlot.remove(relay.slot, relay)
        relays.remove(relay.session, relay)
        if (here) tellEnded(relay.session, why)
        update()
    }

    /** The service hears that a session ended at this end. */
    internal fun tellEnded(session: String, why: String?) {
        try {
            service?.ended(session, why)
        } catch (t: Throwable) {
            // core-live's stub, until it lands.
        }
    }

    /**
     * A control message from the screens ([Live.control]): to the source of a session this phone
     * watches, or to the watcher of one it sends.
     */
    override fun control(session: String, message: JsonObject) {
        val text = message.toString()
        when {
            watches.containsKey(session) -> watches[session]?.control?.invoke(text)
            sounds.containsKey(session) -> sounds[session]?.watch?.control?.invoke(text)
            relays.containsKey(session) -> relays[session]?.toWatcher(text)
        }
    }

    /** A control message from the other end that nothing here handles: up to the screens. */
    internal fun controlled(session: String, text: String) {
        try {
            service?.controlled(session, LiveJson.json.parseToJsonElement(text).jsonObject)
        } catch (t: Throwable) {
            Log.i(TAG, "live: a control message couldn't be handed on: ${t.javaClass.simpleName}")
        }
    }

    override fun addSender(sender: Sender) {
        senders += sender
        offerChanged()
    }

    /** A [Sender] ended [session] at its end (the watcher gone, the camera taken): the garden hears it. */
    fun senderEnded(session: String, why: String?) {
        if (delegated.remove(session) != null) tellEnded(session, why)
        update()
    }

    /** A session another feature's [Sender] sends, for the notification. */
    private class Delegated(val sender: Sender, val request: Request, val watcher: String)

    override fun end(session: String, why: String?) {
        relays[session]?.stop(why, here = false)
        delegated.remove(session)?.let { runCatching { it.sender.end(session, why) } }
        watches.remove(session)?.let { runCatching { it.onEnd(why) } }
        sounds.remove(session)?.stop()
        webcams.remove(session)?.let {
            it.stop()
            runCatching { webcam?.ended(session, why) }
        }
        projection.end(session, why)
        update()
    }

    /** Stops a session this phone sends or watches, as the notification's Stop and Bring back do. */
    fun stop(session: String) {
        val told = try {
            service?.stop(session)
            service != null
        } catch (t: Throwable) {
            false
        }
        // Before core-live lands, or with no service: at least stop it here.
        if (!told) {
            end(session, null)
            tellEnded(session, null)
        }
    }

    // ---- Watching a computer's screen

    override fun watch(session: String, grant: Grant, source: String, request: Request, output: Output) {
        val key = Base64.getUrlDecoder().decode(grant.key)
        show(Watch(session, source, deviceName(source), device(source)?.kind, request, output) {
            ChannelLine(LiveChannel.connect(grant.hosts, grant.port, session, key))
        })
    }

    /**
     * Shows [watch]: its window, or its sound alone. [opener], an activity on screen, opens the
     * window when there is one (the debug build's test picture comes in that way).
     */
    fun show(watch: Watch, opener: Context? = null) {
        watches[watch.session] = watch
        when (watch.output) {
            Output.WINDOW -> openViewer(watch, opener)
            // TODO(live-phone): small pictures for OpenGarden's own screens (Live.preview). Until
            // then a preview session plays its sound, if it has any, and shows nothing.
            Output.PREVIEW, Output.NONE -> {
                watches.remove(watch.session)
                val sound = SoundWatch(watch, { why -> soundEnded(watch.session, why) }) { text -> controlled(watch.session, text) }
                sounds[watch.session] = sound
                sound.start()
            }
            Output.WEBCAM -> {
                watches.remove(watch.session)
                val target = webcam
                val exact = watch.request.video?.exact
                val surface = if (target == null || exact == null) null else runCatching { target.surface(watch.session, exact.width, exact.height) }.getOrNull()
                if (surface == null) {
                    tellEnded(watch.session, "$name has no camera window open for it.")
                } else {
                    val camera = WebcamWatch(watch, surface, { why -> webcamEnded(watch.session, why) }) { text -> controlled(watch.session, text) }
                    webcams[watch.session] = camera
                    camera.start()
                }
            }
        }
        update()
    }

    private fun webcamEnded(session: String, why: String?) {
        if (webcams.remove(session) != null) {
            runCatching { webcam?.ended(session, why) }
            tellEnded(session, why)
        }
        update()
    }

    private fun soundEnded(session: String, why: String?) {
        if (sounds.remove(session) != null) tellEnded(session, why)
        update()
    }

    override fun preview(session: String, frames: (ByteArray) -> Unit): Closeable {
        // TODO(live-phone): decode into an ImageReader and hand on JPEGs about 15 times a second.
        Log.i(TAG, "live: previews aren't made on the phone yet")
        return Closeable {}
    }

    /** The viewer takes its session from here. */
    fun watching(session: String): Watch? = watches[session]

    /** The viewer is done with [session]: closed by the person ([why] null), or the connection ended. */
    fun watchEnded(session: String, why: String?) {
        if (watches.remove(session) != null) tellEnded(session, why)
        update()
    }

    private fun openViewer(watch: Watch, opener: Context?) {
        val intent = ScreenViewer.intent(context, watch.session)
        if (opener != null) return opener.startActivity(intent)
        val front = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (front || Settings.canDrawOverlays(context)) {
            try {
                context.startActivity(intent)
                return
            } catch (e: Exception) {
                Log.i(TAG, "live: the viewer couldn't be opened from here: ${e.javaClass.simpleName}")
            }
        }
        // In the background Android lets no app open a window by itself: the person taps instead.
        ready(watch, intent)
    }

    private fun ready(watch: Watch, intent: Intent) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        LiveNotice.channels(context)
        val open = PendingIntent.getActivity(context, watch.session.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(context, LiveNotice.READY_CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle("${watch.sourceName}’s screen is ready")
            .setContentText("Tap to see it on this phone.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(LiveChannel.ACCEPT_MS.toLong())
            .build()
        notifications.notify(LiveNotice.READY_ID, notification)
    }

    // ---- Opening what another device sent (a link "Open on" a phone)

    override fun open(url: String, at: Double?, from: String) {
        val uri = Uri.parse(Playing.at(url, at))
        // OpenGarden's own links (opengarden:) mean nothing on a phone yet; only web addresses open.
        if (uri.scheme?.lowercase() !in setOf("http", "https")) {
            Log.i(TAG, "live: only web addresses are opened here (${uri.scheme})")
            return
        }
        val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val front = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (front || Settings.canDrawOverlays(context)) {
            if (runCatching { context.startActivity(view) }.isSuccess) return
        }
        LiveNotice.channels(context)
        val notification = Notification.Builder(context, LiveNotice.READY_CHANNEL)
            .setSmallIcon(R.drawable.ic_opengarden)
            .setContentTitle("${deviceName(from)} sent a link")
            .setContentText(uri.host ?: "Tap to open it.")
            .setContentIntent(PendingIntent.getActivity(context, url.hashCode(), view, PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(LiveNotice.LINK_ID, notification)
    }

    /**
     * Asks [device] to watch this phone (INVITE): it then asks for [request] as if it had started
     * it there, into a window for a picture and nowhere for sound alone.
     */
    fun invite(device: String, request: Request): CompletableFuture<Unit> {
        val live = service ?: return CompletableFuture.failedFuture(LiveError(LiveError.Code.FAILED, "Live sessions aren’t ready on $name."))
        return try {
            live.invite(device, request)
        } catch (t: Throwable) {
            CompletableFuture.failedFuture(LiveError(LiveError.Code.FAILED, "Live sessions aren’t ready on $name.", t))
        }
    }

    // ---- The computers this phone plays on and opens things on

    private fun device(id: String): DeviceRecord? = garden.value.devices.firstOrNull { it.id == id }

    fun deviceName(id: String): String = device(id)?.name ?: "the other device"

    /** The linked Macs and PCs, those that show [kind] if it is given. */
    fun computers(kind: Kind? = null): List<DeviceRecord> {
        val state = garden.value
        return state.devices.filter { record ->
            !record.removed && record.id != state.selfId && record.id in state.linked &&
                (record.kind == DeviceKind.MAC || record.kind == DeviceKind.PC) &&
                (kind == null || shows(record.id, kind))
        }
    }

    private fun shows(device: String, kind: Kind): Boolean = try {
        service?.offer(device)?.shows?.contains(kind) == true
    } catch (t: Throwable) {
        false
    }

    /**
     * Where Play on and Open on Mac go: the computer that last showed this phone, if it is here;
     * else, of those here, the one linked most recently.
     */
    fun target(kind: Kind? = null): DeviceRecord? {
        val here = computers(kind)
        val last = settings.getString(LAST_WATCHER, null)
        here.firstOrNull { it.id == last }?.let { return it }
        val lastHere = garden.value.lastHere
        return here.maxByOrNull { lastHere[it.id] ?: 0L }
    }

    /** Makes [device] the one Play on and Open on Mac go to, as long-pressing the tile chooses. */
    fun remember(device: String) {
        if (device(device)?.kind.let { it == DeviceKind.MAC || it == DeviceKind.PC }) settings.edit().putString(LAST_WATCHER, device).apply()
    }

    // ---- Play on <Mac>

    /** Sends what is playing (its sound only; the phone goes quiet) to [device]. */
    fun playOn(device: String): CompletableFuture<Unit> {
        remember(device)
        val request = Request(kind = Kind.APP, app = Playing.app(context), video = null, audio = AudioWant(divert = true), control = false)
        return invite(device, request)
    }

    /** What plays on another device now, if anything. */
    fun playingOn(): Relay? = relays.values.firstOrNull { it.request.kind == Kind.APP && !it.ended }

    /** Brings the sound back to this phone. */
    fun bringBack() {
        relays.values.filter { it.request.kind == Kind.APP }.forEach { stop(it.session) }
    }

    /** "Show the picture too": the playing app on a separate screen, in a window on the same computer. */
    fun showPicture(session: String) {
        val relay = relays[session] ?: return
        val request = Request(
            kind = Kind.SCREEN,
            display = Request.NEW_DISPLAY,
            app = relay.request.app ?: Playing.app(context),
            video = VideoWant(),
            audio = null,
            control = true,
        )
        invite(relay.watcher, request).exceptionally { t ->
            Log.i(TAG, "live: the picture couldn't be asked for: ${t.javaClass.simpleName}")
            null
        }
    }

    // ---- Files sent by Open on Mac, opened there once they have arrived

    private val toOpen = ConcurrentHashMap<String, String>()

    /** Opens [transfers] on [device] when each is done. */
    fun openWhenSent(device: String, transfers: List<String>) {
        transfers.forEach { toOpen[it] = device }
    }

    /** The device pages' transfers changed (GardenHost passes every change on). */
    fun transfersChanged(transfers: List<Transfer>) {
        if (toOpen.isEmpty()) return
        for (transfer in transfers) {
            val device = toOpen[transfer.id] ?: continue
            when (transfer.state) {
                Transfer.State.DONE -> {
                    toOpen.remove(transfer.id)
                    // TODO(live-mac): the Mac opens opengarden://downloads/<name> from its Downloads
                    // (requests.md, 4). Until it does, the file is only there, unopened.
                    try {
                        service?.open(device, DOWNLOADS + Uri.encode(transfer.name), null)
                    } catch (t: Throwable) {
                        Log.i(TAG, "live: couldn't ask for the file to be opened: ${t.javaClass.simpleName}")
                    }
                }
                Transfer.State.FAILED, Transfer.State.CANCELLED -> toOpen.remove(transfer.id)
                else -> {}
            }
        }
    }

    // ---- What the notification, the tile and the locks follow

    private val _doing = MutableStateFlow<List<Doing>>(emptyList())

    /** What this phone sends and plays now, newest last. */
    val doing: StateFlow<List<Doing>> = _doing.asStateFlow()

    private val wake by lazy {
        context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenGarden:live").apply { setReferenceCounted(false) }
    }

    @Suppress("DEPRECATION")
    private val wifi by lazy {
        context.applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "OpenGarden live").apply { setReferenceCounted(false) }
    }

    @Synchronized
    internal fun update() {
        val now = mutableListOf<Doing>()
        for (relay in relays.values) if (!relay.ended) {
            val app = relay.request.app
            now += Doing(relay.session, relay.watcher, deviceName(relay.watcher), relay.request.kind, sending = true, app = app,
                appName = Playing.label(context, app), diverted = relay.diverted, newDisplay = relay.request.display == Request.NEW_DISPLAY)
        }
        for ((session, sent) in delegated) {
            // The app's own camera, without the helper: the notice's service needs Android's camera type.
            now += Doing(session, sent.watcher, deviceName(sent.watcher), sent.request.kind, sending = true, appCamera = sent.request.kind == Kind.CAMERA)
        }
        for ((session, watcher, control) in projection.sessions()) {
            now += Doing(session, watcher, deviceName(watcher), Kind.SCREEN, sending = true, projection = true, control = control)
        }
        for (sound in sounds.values) {
            now += Doing(sound.watch.session, sound.watch.source, sound.watch.sourceName, sound.watch.request.kind, sending = false)
        }
        val busy = now.isNotEmpty() || watches.isNotEmpty()
        // Awake and quick on Wi-Fi while anything goes either way; never otherwise.
        if (busy) {
            if (!wake.isHeld) wake.acquire(LOCK_MS)
            if (!wifi.isHeld) wifi.acquire()
        } else {
            if (wake.isHeld) wake.release()
            if (wifi.isHeld) wifi.release()
        }
        if (_doing.value != now) {
            _doing.value = now
            LiveNotice.update(context, now)
            PlayOnTile.refresh(context)
        }
    }

    companion object {
        private const val TAG = "OpenGarden"
        private const val START_WAIT_S = 10L
        private const val LAST_WATCHER = "last_watcher"

        /** The wake lock is let go after this long even if something forgets it. */
        private const val LOCK_MS = 6 * 60 * 60 * 1000L

        /** An OPEN of this, and a file's name, opens what was just sent to Downloads (requests.md, 4). */
        const val DOWNLOADS = "opengarden://downloads/"

        fun of(context: Context): PhoneLive = (context.applicationContext as LibrePodsApplication).garden.liveHost
    }
}

/** A session this phone watches, until its viewer or player takes it. */
class Watch(
    val session: String,
    val source: String,
    val sourceName: String,
    val sourceKind: DeviceKind?,
    val request: Request,
    val output: Output,
    /** Connects to the source; throws if it can't. */
    val connect: () -> LiveLine,
) {
    /** Set by whatever shows it: the session was ended from elsewhere. */
    @Volatile var onEnd: (String?) -> Unit = {}

    /** Set by whatever shows it: sends one control message (JSON) to the source, for [PhoneLive.control]. */
    @Volatile var control: (String) -> Unit = {}
}

/** One thing this phone sends or plays now, for its notification and the tile. */
data class Doing(
    val session: String,
    val device: String,
    val deviceName: String,
    val kind: Kind,
    val sending: Boolean,
    val app: String? = null,
    val appName: String? = null,
    val diverted: Boolean = false,
    val newDisplay: Boolean = false,
    val projection: Boolean = false,
    /** The app captures the camera itself (no helper): its notice's service is a camera one. */
    val appCamera: Boolean = false,
    /** Android's screen sharing, used from the other device too (through the accessibility service). */
    val control: Boolean = false,
)

/** The codecs this phone's hardware has, looked at once. */
internal object Codecs {
    private val all by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isAlias } }

    private fun video(info: MediaCodecInfo): Set<Codec> = info.supportedTypes.mapNotNull {
        when (it.lowercase()) {
            "video/avc" -> Codec.H264
            "video/hevc" -> Codec.H265
            "video/av01" -> Codec.AV1
            else -> null
        }
    }.toSet()

    /** Video it decodes in hardware, and the sound every Android plays. */
    val decodes: Set<Codec> by lazy {
        all.filter { !it.isEncoder && it.isHardwareAccelerated }.flatMap(::video).toSet() + setOf(Codec.OPUS, Codec.AAC, Codec.PCM)
    }

    /** Video it encodes in hardware. */
    val encodes: Set<Codec> by lazy { all.filter { it.isEncoder && it.isHardwareAccelerated }.flatMap(::video).toSet() }

    /**
     * The decoders for [mime], best first: hardware ones that say they have a low-latency mode,
     * other hardware ones, then software (for a phone whose hardware decoder fails, as the
     * emulator's does).
     */
    fun decoders(mime: String): List<MediaCodecInfo> {
        val fit = all.filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
        fun low(info: MediaCodecInfo) = runCatching {
            info.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        }.getOrDefault(false)
        return fit.sortedBy { if (it.isHardwareAccelerated) (if (low(it)) 0 else 1) else 2 }
    }

    /** A hardware encoder for [mime]. */
    fun encoder(mime: String): MediaCodecInfo? {
        val fit = all.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
        return fit.firstOrNull { it.isHardwareAccelerated } ?: fit.firstOrNull()
    }

    fun mime(codec: Codec): String? = when (codec) {
        Codec.H264 -> "video/avc"
        Codec.H265 -> "video/hevc"
        Codec.AV1 -> "video/av01"
        Codec.OPUS -> "audio/opus"
        Codec.AAC -> "audio/mp4a-latm"
        Codec.PCM -> null
    }
}
