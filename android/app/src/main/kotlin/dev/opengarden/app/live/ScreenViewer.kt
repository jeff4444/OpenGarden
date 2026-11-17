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

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import dev.opengarden.core.DeviceKind
import org.json.JSONObject
import me.kavishdevar.librepods.R
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A Mac's or PC's screen on this phone, full screen and in landscape (drawing Phone-Mac-Screen):
 * the picture as fast as the hardware decodes it, its sound, and the phone as the computer's
 * trackpad or touch screen and keyboard. Trackpad or Touch, Keyboard, Sound and Stop float at the
 * top; a row of extra keys runs along the bottom. The screen stays on while it shows, and going
 * Home leaves it in a small window, to watch only.
 */
class ScreenViewer : ComponentActivity() {

    private lateinit var live: PhoneLive
    private var watch: Watch? = null
    private val over = AtomicBoolean(false)
    @Volatile private var line: LiveLine? = null
    private var why: String? = null

    private lateinit var surfaceView: SurfaceView
    private lateinit var frame: PictureFrame
    private lateinit var pad: TouchPad
    private lateinit var keys: KeyInput
    private lateinit var input: InputSender
    private lateinit var modifiers: Modifiers

    private val decoder = VideoDecoder(askKeyFrame = { control(LiveJson.message("keyframe")) }) { w, h -> runOnUiThread { picture(w, h) } }
    private val sound = SoundPlayer()

    // Input and control go out on a thread of their own: the main thread may not touch the network.
    private val outgoing = LinkedBlockingQueue<Pair<Int, String>>()
    /** Whether this window works the computer, or only shows it (see onCreate). */
    private var canControl = true
    /** Why it only shows it, for the bar where the keys would be; null when it works it. */
    private var watchOnly: String? = null

    // What the controls show.
    private var mode by mutableStateOf(PadMode.TRACKPAD)
    private var soundOn by mutableStateOf(true)
    private var inPip by mutableStateOf(false)
    /** Watching only: the person at the computer was asked to allow it from here. */
    private var askedToAllow by mutableStateOf(false)
    /** Watching only, and the computer now lets itself be used: one press starts again with control. */
    private var nowAllowed by mutableStateOf(false)
    private var offers: java.io.Closeable? = null
    private var status by mutableStateOf<String?>(null)
    private var held by mutableIntStateOf(0)
    private var fps = 60

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live = PhoneLive.of(this)
        val session = intent.getStringExtra(SESSION)
        val watch = session?.let { live.watching(it) }
        if (watch == null) {
            finish()
            return
        }
        this.watch = watch
        watch.onEnd = { reason -> runOnUiThread { end(reason ?: "${watch.sourceName} stopped showing its screen.") } }
        watch.control = { json -> outgoing.offer(Tracks.CONTROL to json) }
        soundOn = watch.request.audio != null
        // Only what was asked to be worked from here, and the source lets be: a Mac without
        // Accessibility for OpenGarden can be watched, not worked.
        val offer = runCatching { live.service?.offer(watch.source) }.getOrNull()
        canControl = watch.request.control && offer?.control != false
        watchOnly = if (canControl) null else offer?.needs?.get(watch.request.kind)
            ?: "Watching only: ${watch.sourceName} doesn't take input from here"
        if (!canControl) {
            // Allowed there while watching (after "Ask on …"): offered to start again with control.
            offers = runCatching {
                live.service?.listen(object : dev.opengarden.core.live.LiveListener {
                    override fun offerChanged(device: String, offer: dev.opengarden.core.live.Offer?) {
                        if (device == watch.source && offer?.control == true) runOnUiThread { nowAllowed = true }
                    }
                })
            }.getOrNull()
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        modifiers = Modifiers { held++ }
        input = InputSender({ message ->
            outgoing.offer(Tracks.INPUT to message.toString())
            sentKinds.merge(message.optString("t"), 1, Int::plus)
        }, modifiers)
        build(watch)
        status = "Connecting to ${watch.sourceName}…"
        connect(watch)
        thread(name = "live-viewer-out", isDaemon = true) { sendLoop() }
        pip()
    }

    // ---- The screen's parts

    private fun build(watch: Watch) {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF0E0E10.toInt()) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val stage = FrameLayout(this)

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                rate(holder.surface)
                decoder.surface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                decoder.surface(null)
            }
        })
        frame = PictureFrame(this).apply { addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        stage.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        pad = TouchPad(this, input) { pictureRect() }
        pad.isEnabled = canControl
        pad.pc = watch.sourceKind == DeviceKind.PC
        stage.addView(pad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val top = ComposeView(this).apply { setContent { if (!inPip) TopControls(watch) } }
        stage.addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = (16 * resources.displayMetrics.density).toInt()
        })
        val said = ComposeView(this).apply { setContent { status?.let { Status(it) } } }
        stage.addView(said, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        column.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val bar = ComposeView(this).apply { setContent { if (!inPip) KeysRow(watch.sourceKind == DeviceKind.PC) } }
        column.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        keys = KeyInput(this, input)
        root.addView(keys, FrameLayout.LayoutParams(1, 1))

        // The keyboard pushes the extra keys up above it, and the picture shrinks to fit.
        ViewCompat.setOnApplyWindowInsetsListener(column) { view, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(0, 0, 0, ime.bottom)
            insets
        }
        setContentView(root)
    }

    private fun pictureRect(): RectF? {
        val v = surfaceView
        if (v.width == 0) return null
        val at = IntArray(2)
        val padAt = IntArray(2)
        v.getLocationInWindow(at)
        pad.getLocationInWindow(padAt)
        val left = (at[0] - padAt[0]).toFloat()
        val top = (at[1] - padAt[1]).toFloat()
        return RectF(left, top, left + v.width, top + v.height)
    }

    private fun picture(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        frame.aspect = width.toFloat() / height
        status = null
        pip()
    }

    private fun rate(surface: Surface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { surface.setFrameRate(fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ALWAYS) }
        }
    }

    // ---- The session

    private fun connect(watch: Watch) {
        thread(name = "live-viewer", isDaemon = true) {
            var reason: String? = null
            try {
                val connected = watch.connect()
                line = connected
                if (over.get()) {
                    connected.stopAndClose()
                    return@thread
                }
                while (!over.get()) {
                    val f = connected.receive()
                    when (f.track) {
                        Tracks.VIDEO -> decoder.frame(f.flags, f.pts, f.payload)
                        Tracks.AUDIO -> sound.frame(f.flags, f.pts, f.payload)
                        Tracks.CONTROL -> if (!said(JSONObject(String(f.payload, Charsets.UTF_8)))) break
                    }
                }
                reason = why
            } catch (t: Throwable) {
                if (!over.get()) {
                    Log.i(TAG, "live: the viewer's connection ended: ${t.javaClass.simpleName}")
                    reason = if (line == null) "Couldn’t connect to ${watch.sourceName}." else "The connection to ${watch.sourceName} was lost."
                }
            }
            if (!over.get()) runOnUiThread { end(reason ?: "${watch.sourceName} stopped showing its screen.") }
        }
    }

    /** A control message from the source. False when it said the session has ended. */
    private fun said(message: JSONObject): Boolean {
        when (message.optString("t")) {
            "format" -> {
                val codec = LiveJson.codec(message.optString("codec")) ?: return true
                val w = message.optInt("width")
                val h = message.optInt("height")
                fps = message.optInt("fps", 60).coerceIn(1, 240)
                decoder.format(codec, w, h, fps)
                val rotated = message.optInt("rotation") % 180 != 0
                runOnUiThread {
                    picture(if (rotated) h else w, if (rotated) w else h)
                    status = "Waiting for the first picture…"
                    rate(surfaceView.holder.surface)
                }
                // The screens show the picture's real size and rate (the Camera tab) from it too.
                watch?.let { live.controlled(it.session, message.toString()) }
            }
            "audio" -> LiveJson.codec(message.optString("codec"))?.let {
                sound.format(it, message.optInt("rate", 48_000), message.optInt("channels", 2))
                sound.muted = !soundOn
            }
            "ended" -> {
                why = message.optString("why").takeIf { it.isNotBlank() }
                return false
            }
            "hello" -> {}
            // Anything else is the screens' (camera.state, and names added later).
            else -> watch?.let { live.controlled(it.session, message.toString()) }
        }
        return true
    }

    private fun control(message: JSONObject) {
        outgoing.offer(Tracks.CONTROL to message.toString())
    }

    private fun sendLoop() {
        while (!over.get()) {
            val (track, json) = try {
                outgoing.take()
            } catch (e: InterruptedException) {
                return
            }
            if (track < 0) return
            val to = line ?: continue // before the connection, nothing to send to
            try {
                to.sendJson(track, json)
            } catch (t: Throwable) {
                if (!over.get()) Log.i(TAG, "live: couldn't send to the source: ${t.javaClass.simpleName}")
            }
        }
    }

    /** Leaves, saying why if it wasn't the person who stopped it. */
    private fun end(reason: String?) {
        if (reason != null) android.widget.Toast.makeText(this, reason, android.widget.Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { offers?.close() }
        close()
        runCatching { unregisterReceiver(pipStop) }
    }

    /** How many input messages of each kind went to the computer: logged as counts only, never what was typed. */
    private val sentKinds = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Ends this window's session, once. */
    private fun close() {
        if (sentKinds.isNotEmpty()) android.util.Log.i("OpenGarden", "live: input sent: " + sentKinds.entries.joinToString { "${it.key} ${it.value}" })
        if (watch == null || !over.compareAndSet(false, true)) return
        decoder.stop()
        sound.stop()
        outgoing.offer(-1 to "")
        line?.stopAndClose()
        watch?.let { live.watchEnded(it.session, why) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val next = intent.getStringExtra(SESSION)
        if (next == null || next == watch?.session) return
        // Another computer's screen: this one ends, and the window starts again with that one.
        close()
        setIntent(intent)
        recreate()
    }

    // ---- Keyboard and keys

    private fun keyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        if (keys.isFocused && isKeyboardShown()) {
            imm.hideSoftInputFromWindow(keys.windowToken, 0)
            keys.clearFocus()
        } else {
            keys.requestFocus()
            imm.showSoftInput(keys, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun isKeyboardShown(): Boolean =
        ViewCompat.getRootWindowInsets(keys)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // A hardware keyboard: every key it has goes to the computer, except Back and the volume keys.
        val code = Keys.code(event.keyCode)
        val hardware = event.device?.isVirtual == false && event.keyCode != KeyEvent.KEYCODE_BACK &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN
        if (hardware && code != null && !inPip && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            input.key(event.action == KeyEvent.ACTION_DOWN, code, Keys.mods(event))
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---- Picture-in-picture: a small window to watch only

    private val pipStop = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end(null)
    }

    private fun pip() {
        val aspect = frame.aspect.takeIf { it > 0 } ?: (16f / 9f)
        // Android takes ratios between 1:2.39 and 2.39:1.
        val ratio = Rational((aspect.coerceIn(1 / 2.39f, 2.39f) * 1000).toInt(), 1000)
        val hint = Rect().also { surfaceView.getGlobalVisibleRect(it) }
        val stop = RemoteAction(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop", "Stop showing ${watch?.sourceName ?: "it"}",
            PendingIntent.getBroadcast(this, 0, Intent(PIP_STOP).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE),
        )
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .setAutoEnterEnabled(true)
            .setSeamlessResizeEnabled(true)
            .setActions(listOf(stop))
            .apply { if (!hint.isEmpty) setSourceRectHint(hint) }
            .build()
        runCatching { setPictureInPictureParams(params) }
    }

    override fun onStart() {
        super.onStart()
        runCatching { registerReceiver(pipStop, IntentFilter(PIP_STOP), RECEIVER_NOT_EXPORTED) }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        pad.isEnabled = canControl && !isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(keys.windowToken, 0)
            // A small window needs less: the source may send less, and catch up when it is big again.
            control(LiveJson.message("bitrate").put("bps", PIP_BPS))
        } else {
            control(LiveJson.message("bitrate").put("bps", FULL_BPS))
            // Closed from its small window (its X): the person is done.
            if (lifecycle.currentState == Lifecycle.State.CREATED) end(null)
        }
    }

    // ---- The controls, as drawn

    private val inter = FontFamily(listOf(400, 500, 600).map { Font(R.font.inter, FontWeight(it)) })

    @Composable
    private fun TopControls(watch: Watch) {
        Row(
            Modifier.height(40.dp).background(Color(0xC7141418), RoundedCornerShape(20.dp)).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (canControl) {
                Row(Modifier.background(Color(0x1FFFFFFF), RoundedCornerShape(15.dp)).padding(2.dp)) {
                    Segment("Trackpad", mode == PadMode.TRACKPAD) { choose(PadMode.TRACKPAD) }
                    Segment("Touch", mode == PadMode.TOUCH) { choose(PadMode.TOUCH) }
                }
                Plain("Keyboard", "Keyboard") { keyboard() }
            }
            if (watch.request.audio != null) {
                Plain(if (soundOn) "Sound" else "Sound off", if (soundOn) "Sound on the phone: on" else "Sound on the phone: off") { toggleSound() }
            }
            Box(
                Modifier.height(30.dp).background(Color.White, RoundedCornerShape(15.dp)).clickable(role = Role.Button) { end(null) }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) { Text("Stop", style = label(Color(0xFF111113))) }
        }
    }

    /** A white pill, as Stop is drawn: the one thing to press. */
    @Composable
    private fun Bright(text: String, onClick: () -> Unit) {
        Box(
            Modifier.height(36.dp).background(Color.White, RoundedCornerShape(18.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) { Text(text, style = label(Color(0xFF111113)), maxLines = 1) }
    }

    /** Allowed there now: this watch-only session ends and the same one starts again, used from here. */
    private fun useIt(watch: Watch) {
        val service = live.service ?: return
        val again = watch.request.copy(control = true)
        end(null)
        thread(isDaemon = true) {
            Thread.sleep(400)
            runCatching { service.start(watch.source, again, dev.opengarden.core.live.Output.WINDOW) }
        }
    }

    @Composable
    private fun Segment(text: String, selected: Boolean, onClick: () -> Unit) {
        Box(
            Modifier.height(26.dp)
                .background(if (selected) Color.White else Color.Transparent, RoundedCornerShape(13.dp))
                .semantics { role = Role.Tab; this.selected = selected }
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) { Text(text, style = label(if (selected) Color(0xFF111113) else Color.White, if (selected) FontWeight.SemiBold else FontWeight.Medium)) }
    }

    @Composable
    private fun Plain(text: String, says: String, onClick: () -> Unit) {
        Box(
            Modifier.height(30.dp).semantics { contentDescription = says }.clickable(role = Role.Button, onClick = onClick).padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) { Text(text, style = label(Color.White)) }
    }

    @Composable
    private fun KeysRow(pc: Boolean) {
        watchOnly?.let { why ->
            // Nothing to type or press: why, where the keys would be, and a way to change it.
            val watch = this.watch
            Row(
                Modifier.height(64.dp).fillMaxWidth().background(Color(0xFF1C1C20)).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    when {
                        nowAllowed -> "${watch?.sourceName ?: "It"} can be used from here now"
                        askedToAllow -> "Asked on ${watch?.sourceName ?: "it"}: switch on OpenGarden there"
                        else -> why
                    },
                    Modifier.weight(1f),
                    style = TextStyle(fontFamily = inter, fontSize = 13.sp, color = Color(0xFFB4B4BE), textAlign = TextAlign.Center),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (watch != null && nowAllowed) {
                    Bright("Use it") { useIt(watch) }
                } else if (watch != null && !askedToAllow && watch.sourceKind != DeviceKind.PHONE) {
                    Bright("Ask on ${watch.sourceName}") {
                        askedToAllow = true
                        thread(isDaemon = true) { runCatching { live.service?.askToAllow(watch.source, watch.request.kind)?.get(10, java.util.concurrent.TimeUnit.SECONDS) } }
                    }
                }
            }
            return
        }
        @Suppress("UNUSED_VARIABLE") val changed = held // read, so latched keys redraw
        Row(
            Modifier.height(64.dp).background(Color(0xFF1C1C20)).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Key("Esc", "Escape") { input.press("Escape") }
            Key("Tab", "Tab") { input.press("Tab") }
            val mods = if (pc) listOf("Ctrl" to "ctrl", "⊞" to "meta", "Alt" to "alt", "⇧" to "shift")
            else listOf("⌘" to "meta", "⌥" to "alt", "⌃" to "ctrl", "⇧" to "shift")
            for ((text, mod) in mods) {
                Key(text, MOD_NAMES.getValue(mod) + if (modifiers.has(mod)) ", held for the next key" else "", latched = modifiers.has(mod)) { modifiers.toggle(mod) }
            }
            Text(
                if (mode == PadMode.TRACKPAD) "One finger moves · tap clicks · two fingers scroll or pinch · three swipe"
                else "Tap clicks · hold for a right click · two fingers scroll or pinch · three swipe",
                Modifier.weight(1f),
                style = TextStyle(fontFamily = inter, fontSize = 12.sp, color = Color(0xFF9A9AA6), textAlign = TextAlign.Center),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Key("←", "Left arrow", narrow = true) { input.press("ArrowLeft") }
            Key("↑", "Up arrow", narrow = true) { input.press("ArrowUp") }
            Key("↓", "Down arrow", narrow = true) { input.press("ArrowDown") }
            Key("→", "Right arrow", narrow = true) { input.press("ArrowRight") }
        }
    }

    @Composable
    private fun Key(text: String, says: String, latched: Boolean = false, narrow: Boolean = false, onClick: () -> Unit) {
        Box(
            Modifier.height(40.dp).widthIn(min = if (narrow) 40.dp else 48.dp)
                .background(if (latched) ACCENT else Color(0xFF2E2E34), RoundedCornerShape(10.dp))
                .semantics { contentDescription = says }
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) { Text(text, style = label(Color.White)) }
    }

    @Composable
    private fun Status(text: String) {
        Box(Modifier.background(Color(0xC7141418), RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(text, style = TextStyle(fontFamily = inter, fontSize = 14.sp, color = Color.White))
        }
    }

    private fun label(color: Color, weight: FontWeight = FontWeight.SemiBold) = TextStyle(fontFamily = inter, fontSize = 12.sp, fontWeight = weight, color = color)

    private fun choose(mode: PadMode) {
        this.mode = mode
        pad.mode = mode
    }

    private fun toggleSound() {
        soundOn = !soundOn
        sound.muted = !soundOn
        // Not here: the computer keeps its own sound. Here again: as it was asked for (quiet there
        // only if the request said so).
        val diverted = soundOn && watch?.request?.audio?.divert == true
        control(LiveJson.message("divert").put("on", diverted))
    }

    companion object {
        private const val TAG = "OpenGarden"
        const val SESSION = "session"
        private const val PIP_STOP = "dev.opengarden.live.PIP_STOP"
        private const val PIP_BPS = 2_000_000L
        private const val FULL_BPS = 100_000_000L
        private val ACCENT = Color(0xFF1A7F45)
        private val MOD_NAMES = mapOf("meta" to "Command", "alt" to "Option", "ctrl" to "Control", "shift" to "Shift")

        fun intent(context: Context, session: String): Intent =
            Intent(context, ScreenViewer::class.java).putExtra(SESSION, session).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** Holds the picture at its own shape, as large as fits, centred: never stretched. */
@SuppressLint("ViewConstructor")
class PictureFrame(context: Context) : FrameLayout(context) {
    var aspect = 0f
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        var w = width
        var h = height
        if (aspect > 0 && width > 0 && height > 0) {
            if (width.toFloat() / height > aspect) w = (height * aspect).toInt() else h = (width / aspect).toInt()
        }
        for (i in 0 until childCount) getChildAt(i).measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val l = (width - child.measuredWidth) / 2
            val t = (height - child.measuredHeight) / 2
            child.layout(l, t, l + child.measuredWidth, t + child.measuredHeight)
        }
    }
}
