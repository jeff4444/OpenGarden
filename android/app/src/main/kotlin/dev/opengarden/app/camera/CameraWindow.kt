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

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import dev.opengarden.app.live.PhoneLive
import dev.opengarden.app.live.WebcamTarget
import dev.opengarden.core.live.Format
import dev.opengarden.core.live.LiveError
import dev.opengarden.core.live.Output
import dev.opengarden.helper.HelperLink
import dev.opengarden.helper.daemon.CameraWindowPlan
import dev.opengarden.ui.WindowCamera
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The phone's camera window (the Camera feature's): an app on this phone, opened inside
 * OpenGarden's window ([CameraWindowActivity]), whose front camera is another garden device's.
 * One at a time, kept here, not by the screen, so it outlives the screen turning.
 *
 * The helper does what only the shell may: a virtual device whose camera is ours, and a display of
 * its own that the app runs on, drawn straight onto the window (dev.opengarden.helper.daemon.
 * CameraWindow). It hands its Binder over through [CameraWindowProvider]; this answers with one of
 * its own. Over them go the window's Surface and touches one way, and the camera's Surface the
 * other, whenever the app opens the camera.
 *
 * The picture: while an app has the camera open at a size, this asks the chosen device for exactly
 * that ([CameraWindowSizes]) into [Output.WEBCAM], and PhoneLive decodes it into the camera's
 * Surface, which this hands over as its [WebcamTarget]. The camera runs only while the app uses it.
 */
class CameraWindow private constructor(context: Context) : WebcamTarget {
    private val context = context.applicationContext

    enum class Phase {
        NONE,
        /** Asked of the helper; its window hasn't come yet. */
        OPENING,
        OPEN,
        /** Over at the helper's end, or it never came: [State.why] says why. */
        ENDED,
    }

    /** Where the window stands, for its screen. */
    data class State(
        val phase: Phase = Phase.NONE,
        val mode: CameraWindowMode = CameraWindowMode.WINDOW,
        val camera: WindowCamera? = null,
        val app: String? = null,
        val appName: String? = null,
        /** The app shows on the window. */
        val ready: Boolean = false,
        /** An app has the camera open, at this size. */
        val streaming: Format? = null,
        /** The other device's picture is coming. */
        val feeding: Boolean = false,
        /** Something to say in the bar for now: the picture stopped, or the app couldn't open. */
        val notice: String? = null,
        val why: String? = null,
    )

    /** Where the picture comes from: the chosen device, through the garden (a debug build may stand in a test picture). */
    interface Feed {
        /** Starts [camera]'s picture at [width] by [height] into [Output.WEBCAM]; completes with the session. */
        fun start(context: Context, camera: WindowCamera, width: Int, height: Int): CompletableFuture<String>

        fun stop(context: Context, session: String)
    }

    @Volatile var feed: Feed = LiveFeed

    /** Debug builds: a mode to ask the helper for ("window" skips trying the system-wide camera). */
    @Volatile var askMode: String? = null

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val lock = Any()
    // All guarded by lock.
    private var pending: String? = null
    private var window: IBinder? = null
    private var want: Want? = null
    private var launched = false
    private var stream: Stream? = null
    private var feedSession: String? = null
    private var feedFuture: CompletableFuture<String>? = null
    /** A feed is starting for the stream: the next WEBCAM session may take its Surface. */
    private var expecting = false
    private val stopping = HashSet<String>()

    /** Calls to the helper, in order, and things done a little later. */
    private val calls = Executors.newSingleThreadScheduledExecutor { Thread(it, "camera-window").apply { isDaemon = true } }

    private class Want(val surface: Surface?, val width: Int, val height: Int, val dpi: Int)
    private class Stream(val id: Int, val surface: Surface, val width: Int, val height: Int)

    private fun set(change: (State) -> State) {
        _state.value = change(_state.value)
    }

    // ---- Opening and closing

    /** Opens [app] (named [appName]) in the window, with [camera] as its front camera. */
    fun open(camera: WindowCamera, app: String, appName: String, activity: String? = null) {
        close()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        synchronized(lock) {
            pending = nonce
            launchActivity = activity
            _state.value = State(Phase.OPENING, camera = camera, app = app, appName = appName)
        }
        PhoneLive.of(context).setWebcam(this)
        val streams = JSONArray(CameraWindowSizes.wire(CameraWindowSizes.streams(camera.camera)).map { JSONArray(it) })
        val message = JSONObject().put("t", "camwin.open").put("nonce", nonce).put("streams", streams)
        askMode?.let { message.put("mode", it) }
        tellHelper(message) {
            val still = synchronized(lock) { pending == nonce }
            if (still) end("OpenGarden’s helper isn’t running on this phone, so it can’t open an app with another camera.", tellHelper = false)
        }
        calls.schedule({
            val late = synchronized(lock) { pending == nonce }
            if (late) end("The helper didn’t answer. Try again.", tellHelper = true)
        }, HANDOFF_WAIT_S, TimeUnit.SECONDS)
    }

    /** Debug builds open an activity of the package rather than its launcher's ([open]'s [activity]). */
    private var launchActivity: String? = null

    /** Ends the window and everything in it: the app there, the camera, the picture. */
    fun close() {
        val win: IBinder?
        val wasPending: Boolean
        val session: String?
        val old: Stream?
        synchronized(lock) {
            if (_state.value.phase == Phase.NONE) return
            win = window
            wasPending = pending != null
            session = feedSession
            old = stream
            reset()
            _state.value = State()
        }
        win?.let {
            runCatching { it.unlinkToDeath(helperGone, 0) }
            call(it, CameraWindowPlan.CLOSE, oneWay = true) {}
        }
        if (wasPending) tellHelper(JSONObject().put("t", "camwin.close"))
        session?.let(::stopFeed)
        old?.let { releaseLater(it.surface) }
        PhoneLive.of(context).setWebcam(null)
        Log.i(TAG, "camera window: closed")
    }

    /** The screen has said why the window ended: back to nothing. */
    fun forget() {
        synchronized(lock) {
            if (_state.value.phase == Phase.ENDED) _state.value = State()
        }
    }

    /** Over without being asked here: the helper ended it, went, or never answered. */
    private fun end(why: String?, tellHelper: Boolean) {
        val session: String?
        val old: Stream?
        val win: IBinder?
        synchronized(lock) {
            if (_state.value.phase == Phase.NONE || _state.value.phase == Phase.ENDED) return
            session = feedSession
            old = stream
            win = window
            reset()
            set { State(Phase.ENDED, it.mode, it.camera, it.app, it.appName, why = why) }
        }
        win?.let { runCatching { it.unlinkToDeath(helperGone, 0) } }
        if (tellHelper) tellHelper(JSONObject().put("t", "camwin.close"))
        session?.let(::stopFeed)
        old?.let { releaseLater(it.surface) }
        PhoneLive.of(context).setWebcam(null)
        Log.i(TAG, "camera window: ended" + (why?.let { " ($it)" } ?: ""))
    }

    /** A `camwin.*` message to the helper, off the caller's thread (the main thread may not use the network). */
    private fun tellHelper(message: JSONObject, failed: () -> Unit = {}) {
        calls.execute { if (!HelperLink.of(context).cameraWindow(message)) failed() }
    }

    /** Must hold [lock]. */
    private fun reset() {
        pending = null
        window = null
        launched = false
        stream = null
        feedSession = null
        feedFuture = null
        expecting = false
        launchActivity = null
    }

    private val helperGone = IBinder.DeathRecipient { end("OpenGarden’s helper stopped.", tellHelper = false) }

    /**
     * The helper's window, from [CameraWindowProvider] (the caller is the shell; the provider has
     * checked): for [nonce], which must be the one sent. Null [window] means it couldn't, and
     * [why]. Returns this side's Binder, or null if the window isn't wanted (any more).
     */
    internal fun handoff(nonce: String?, window: IBinder?, mode: String?, why: String?): IBinder? {
        synchronized(lock) {
            val asked = pending ?: return null
            if (nonce == null || !MessageDigest.isEqual(asked.toByteArray(), nonce.toByteArray())) return null
            pending = null
        }
        if (window == null) {
            end(why ?: "The camera couldn’t be made on this phone.", tellHelper = false)
            return null
        }
        try {
            window.linkToDeath(helperGone, 0)
        } catch (e: RemoteException) {
            end("OpenGarden’s helper stopped.", tellHelper = false)
            return null
        }
        val got = CameraWindowMode.of(mode)
        val wanted = synchronized(lock) {
            // Closed while the helper was handing it over: it isn't taken, and the helper closes it.
            (_state.value.phase == Phase.OPENING).also { still ->
                if (still) {
                    this.window = window
                    set { it.copy(phase = Phase.OPEN, mode = got) }
                }
            }
        }
        if (!wanted) {
            runCatching { window.unlinkToDeath(helperGone, 0) }
            return null
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(LAST_MODE, got.name).apply()
        Log.i(TAG, "camera window: open, ${got.name.lowercase()} mode")
        // The window's Surface may be waiting already.
        calls.execute(::pushDisplay)
        return callback
    }

    /** The mode the helper last gave, for the picker to say before anything opens. */
    fun lastMode(): CameraWindowMode =
        CameraWindowMode.of(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LAST_MODE, null)?.lowercase())

    // ---- The window's display

    /**
     * The window's Surface for the display ([surface] null once it is gone), its size and density.
     * Going is said to the helper before this returns: the surface goes as soon as it does.
     */
    fun display(surface: Surface?, width: Int, height: Int, dpi: Int) {
        synchronized(lock) { want = Want(surface, width, height, dpi) }
        val done = calls.submit(::pushDisplay)
        if (surface == null) runCatching { done.get(GONE_WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    /** On [calls]: gives the helper the window's Surface; the first time, starts the app on it. */
    private fun pushDisplay() {
        val win: IBinder
        val asked: Want
        synchronized(lock) {
            win = window ?: return
            if (_state.value.mode == CameraWindowMode.SYSTEM) return
            asked = want ?: return
        }
        var id = -1
        var why: String? = null
        call(win, CameraWindowPlan.DISPLAY, oneWay = false, reply = { r ->
            id = r.readInt()
            why = r.readString()
        }) { p ->
            val surface = asked.surface?.takeIf { it.isValid }
            p.writeInt(if (surface != null) 1 else 0)
            surface?.writeToParcel(p, 0)
            p.writeInt(asked.width)
            p.writeInt(asked.height)
            p.writeInt(asked.dpi)
        }
        if (id < 0) {
            why?.let { words -> set { it.copy(notice = words) } }
            return
        }
        val app: String
        val activity: String?
        synchronized(lock) {
            if (launched || window !== win) return
            launched = true
            app = _state.value.app ?: return
            activity = launchActivity
        }
        var refused: String? = "The app didn’t answer."
        call(win, CameraWindowPlan.LAUNCH, oneWay = false, reply = { r -> refused = r.readString() }) { p ->
            p.writeString(app)
            p.writeString(activity)
        }
        set { it.copy(ready = refused == null, notice = refused) }
    }

    // ---- Input

    /** A touch on the window, for the app on it. */
    fun touch(event: MotionEvent) {
        val win = synchronized(lock) { window } ?: return
        val pointers = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> listOf(event.actionIndex to ACTION_DOWN)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> listOf(event.actionIndex to ACTION_UP)
            MotionEvent.ACTION_MOVE -> (0 until event.pointerCount).map { it to ACTION_MOVE }
            MotionEvent.ACTION_CANCEL -> (0 until event.pointerCount).map { it to ACTION_CANCEL }
            else -> return
        }.filter { (index, _) -> event.getPointerId(index) < CameraWindowPlan.MAX_POINTERS }
        if (pointers.isEmpty()) return
        call(win, CameraWindowPlan.TOUCH, oneWay = true) { p ->
            p.writeInt(pointers.size)
            for ((index, action) in pointers) {
                p.writeInt(action)
                p.writeInt(event.getPointerId(index))
                p.writeFloat(event.getX(index))
                p.writeFloat(event.getY(index))
                p.writeFloat(event.getPressure(index).coerceIn(0f, 1f))
                p.writeFloat(event.getTouchMajor(index).coerceAtLeast(0f))
            }
        }
    }

    /** Back, for the app on the window. */
    fun back() {
        val win = synchronized(lock) { window } ?: return
        call(win, CameraWindowPlan.KEY, oneWay = true) { it.writeInt(KeyEvent.KEYCODE_BACK) }
    }

    private fun call(to: IBinder, code: Int, oneWay: Boolean, reply: ((Parcel) -> Unit)? = null, body: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        val answer = if (oneWay) null else Parcel.obtain()
        try {
            data.writeInterfaceToken(CameraWindowPlan.WINDOW)
            body(data)
            to.transact(code, data, answer, if (oneWay) IBinder.FLAG_ONEWAY else 0)
            if (answer != null) reply?.invoke(answer)
        } catch (t: Throwable) {
            Log.i(TAG, "camera window: call $code to the helper failed: ${t.javaClass.simpleName}")
        } finally {
            data.recycle()
            answer?.recycle()
        }
    }

    // ---- The camera

    /** This side's Binder: the helper says when an app opens and closes the camera, and when the window ends. */
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            // The helper alone: the shell, which handed this over (only the window's own helper has it).
            if (getCallingUid() != SHELL_UID) return false
            try {
                data.enforceInterface(CameraWindowPlan.CALLBACK)
            } catch (e: SecurityException) {
                return false
            }
            when (code) {
                CameraWindowPlan.STREAM -> {
                    val id = data.readInt()
                    val width = data.readInt()
                    val height = data.readInt()
                    data.readInt() // the format: YUV, which the decoder's output goes into as it is
                    val surface = Surface.CREATOR.createFromParcel(data)
                    streamConfigured(id, surface, width, height)
                }
                CameraWindowPlan.STREAM_CLOSED -> streamClosed(data.readInt())
                CameraWindowPlan.ENDED -> {
                    val why = data.readString()
                    end(if (why == CameraWindowPlan.ENDED_APP_CLOSED) null else why, tellHelper = false)
                }
                else -> return false
            }
            return true
        }
    }

    private fun streamConfigured(id: Int, surface: Surface, width: Int, height: Int) {
        val old: Stream?
        val oldSession: String?
        synchronized(lock) {
            if (_state.value.phase != Phase.OPEN) {
                surface.release()
                return
            }
            old = stream
            oldSession = feedSession
            stream = Stream(id, surface, width, height)
            feedSession = null
            feedFuture = null
            set { it.copy(streaming = Format(width, height, 30), feeding = false, notice = null) }
        }
        Log.i(TAG, "camera window: an app opened the camera at ${width}x$height")
        oldSession?.let(::stopFeed)
        old?.let { releaseLater(it.surface) }
        startFeed()
    }

    private fun streamClosed(id: Int) {
        val gone: Stream
        val session: String?
        synchronized(lock) {
            gone = stream?.takeIf { it.id == id } ?: return
            stream = null
            session = feedSession
            feedSession = null
            feedFuture = null
            expecting = false
            set { it.copy(streaming = null, feeding = false) }
        }
        Log.i(TAG, "camera window: the app let the camera go")
        session?.let(::stopFeed)
        releaseLater(gone.surface)
    }

    /** Asks the chosen device for the open stream's picture. */
    private fun startFeed() {
        val camera: WindowCamera
        val s: Stream
        synchronized(lock) {
            if (_state.value.phase != Phase.OPEN) return
            camera = _state.value.camera ?: return
            s = stream ?: return
            expecting = true
        }
        val future = try {
            feed.start(context, camera, s.width, s.height)
        } catch (t: Throwable) {
            CompletableFuture.failedFuture(t)
        }
        synchronized(lock) { if (stream === s) feedFuture = future }
        future.whenComplete { session, error ->
            var stray: String? = null
            synchronized(lock) {
                val current = stream === s && feedFuture === future
                if (error != null) {
                    if (current) {
                        expecting = false
                        val cause = (error as? java.util.concurrent.CompletionException)?.cause ?: error
                        val words = (cause as? LiveError)?.words ?: "${camera.deviceName} didn’t send its camera."
                        set { it.copy(notice = words, feeding = false) }
                    }
                } else if (!current || (feedSession != null && feedSession != session)) {
                    stray = session
                } else {
                    feedSession = session
                }
            }
            stray?.let(::stopFeed)
        }
    }

    private fun stopFeed(session: String) {
        synchronized(lock) { stopping += session }
        runCatching { feed.stop(context, session) }
    }

    /** After whatever was decoding into it has let it go. */
    private fun releaseLater(surface: Surface) {
        calls.schedule({ runCatching { surface.release() } }, RELEASE_AFTER_S, TimeUnit.SECONDS)
    }

    /** Another camera, for the same app: the picture starts again from it, the app carries on. */
    fun switchTo(camera: WindowCamera) {
        val session: String?
        val again: Boolean
        synchronized(lock) {
            if (_state.value.phase != Phase.OPEN) return
            if (camera == _state.value.camera && feedSession != null) return
            set { it.copy(camera = camera, notice = null) }
            session = feedSession
            feedSession = null
            feedFuture = null
            expecting = false
            again = stream != null
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(LAST_DEVICE, camera.device).putString(LAST_CAMERA, camera.camera.id).apply()
        session?.let(::stopFeed)
        // The old picture lets go of the camera's Surface first: it takes one at a time.
        if (again) calls.schedule(::startFeed, if (session != null) SWITCH_GAP_MS else 0L, TimeUnit.MILLISECONDS)
    }

    // ---- WebcamTarget: where PhoneLive decodes the picture

    override fun surface(session: String, width: Int, height: Int): Surface? = synchronized(lock) {
        val s = stream ?: return null
        if (s.width != width || s.height != height) return null
        val mine = feedSession == session || (feedSession == null && expecting)
        if (!mine) return null
        feedSession = session
        expecting = false
        set { it.copy(feeding = true, notice = null) }
        s.surface
    }

    override fun ended(session: String, why: String?) {
        synchronized(lock) {
            val asked = stopping.remove(session)
            if (feedSession != session) return
            feedSession = null
            val camera = _state.value.camera
            set { it.copy(feeding = false, notice = if (asked || stream == null) it.notice else why ?: camera?.let { c -> "${c.deviceName} stopped sending its camera." }) }
        }
    }

    /** The chosen device, through the garden. */
    private object LiveFeed : Feed {
        override fun start(context: Context, camera: WindowCamera, width: Int, height: Int): CompletableFuture<String> {
            val live = PhoneLive.of(context).live
                ?: return CompletableFuture.failedFuture(LiveError(LiveError.Code.FAILED, "Live sessions aren’t ready on this phone."))
            return live.start(camera.device, CameraWindowSizes.request(camera.camera.id, width, height), Output.WEBCAM)
        }

        override fun stop(context: Context, session: String) = PhoneLive.of(context).stop(session)
    }

    companion object {
        private const val TAG = "OpenGarden"
        private const val SHELL_UID = 2000
        private const val HANDOFF_WAIT_S = 15L
        private const val GONE_WAIT_MS = 500L
        private const val RELEASE_AFTER_S = 2L
        private const val SWITCH_GAP_MS = 600L
        private const val ACTION_DOWN = 0
        private const val ACTION_UP = 1
        private const val ACTION_MOVE = 2
        private const val ACTION_CANCEL = 3

        internal const val PREFS = "camera_window"
        internal const val LAST_DEVICE = "last_device"
        internal const val LAST_CAMERA = "last_camera"
        private const val LAST_MODE = "last_mode"

        @Volatile private var made: CameraWindow? = null

        /** The phone's one camera window. */
        fun of(context: Context): CameraWindow = made ?: synchronized(this) { made ?: CameraWindow(context).also { made = it } }
    }
}
