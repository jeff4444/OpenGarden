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

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Using this phone from another device without its helper: through OpenGarden's accessibility
 * service, which the person turns on in Android's settings (after [ControlDisclosure] says what
 * it does). Touches, drags and scrolling become gestures, Back, Home and the rest Android's own
 * actions, and typing goes into the field being typed in. Only a session the person allowed
 * to be used makes one ([ControlSession]); the input of any other is dropped before it gets here.
 */
object PhoneControl {
    /** The accessibility service, while it is on. */
    val service: LibrePodsAccessibilityService? get() = LibrePodsAccessibilityService.instance.value

    /** Whether this phone can be used from another device without its helper now. */
    val ready: Boolean get() = service != null

    /** The input of one session that may use this phone, its picture [pictureSize] (width, height) as it last said. */
    fun session(context: Context, pictureSize: () -> Pair<Int, Int>?): ControlSession = ControlSession(context.applicationContext, pictureSize)
}

/**
 * One session's input, done in order on a thread of its own: the network's reading thread never
 * waits for the phone's apps, which answer the accessibility service in their own time.
 */
class ControlSession internal constructor(private val context: Context, private val pictureSize: () -> Pair<Int, Int>?) : Closeable {
    private val runner = Executors.newSingleThreadScheduledExecutor { Thread(it, "live-control").apply { isDaemon = true } }
    private val plan = ViewConfiguration.get(context).let { ControlPlan(it.scaledVerticalScrollFactor, it.scaledTouchSlop.toFloat()) }

    // Only the runner's thread touches these.
    /** Each finger's last part, which its next carries on from. */
    private val strokes = HashMap<Long, GestureDescription.StrokeDescription>()
    private var gestures = 0
    private var quietCheck: ScheduledFuture<*>? = null
    /** The last selection set here, in the field it was set in (see [Field.read]). */
    private var selection: Pair<AccessibilityNodeInfo, Pair<Int, Int>>? = null
    /** What was typed into a password field here, which Android shows only as dots. */
    private var password: Pair<AccessibilityNodeInfo, String>? = null
    private var nowhere = 0
    private var off = false
    @Volatile private var closed = false

    /** One input message (JSON, UTF-8), as the watcher sent it. */
    fun input(payload: ByteArray) {
        if (closed) return
        runCatching {
            runner.execute {
                val message = runCatching { LiveJson.json.parseToJsonElement(String(payload, Charsets.UTF_8)).jsonObject }.getOrNull() ?: return@execute
                handle(message)
            }
        }
    }

    private fun handle(message: JsonObject) {
        val service = PhoneControl.service
        if (service == null) {
            if (!off) Log.i(TAG, "live: input came, and the accessibility service is off: dropped")
            off = true
            if (plan.anyDown) plan.lost()
            strokes.clear()
            return
        }
        off = false
        val map = map() ?: return
        val steps = try {
            plan.input(message, map, SystemClock.uptimeMillis())
        } catch (t: Throwable) {
            Log.i(TAG, "live: an input message couldn't be read: ${t.javaClass.simpleName}")
            return
        }
        steps.forEach { run(service, it) }
        // The scrolling finger lifts once the scrolling stops.
        if ((message["t"] as? JsonPrimitive)?.content == "scroll" && !closed) {
            quietCheck?.cancel(false)
            quietCheck = runCatching {
                runner.schedule({ PhoneControl.service?.let { s -> plan.quiet(SystemClock.uptimeMillis()).forEach { run(s, it) } } }, ControlPlan.QUIET_MS + 20, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    /** The picture as it lands on the screen now: the screen may have turned since it began. */
    private fun map(): ScreenMap? {
        val bounds = runCatching { context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds }.getOrNull() ?: return null
        if (bounds.width() <= 0 || bounds.height() <= 0) return null
        val (width, height) = pictureSize() ?: (bounds.width() to bounds.height())
        return ScreenMap(width, height, bounds.width(), bounds.height())
    }

    private fun run(service: AccessibilityService, step: Step) {
        try {
            when (step) {
                is Step.Touch -> touch(service, step)
                is Step.Press -> press(service, step.key)
                is Step.Type -> type(service, step.text)
                is Step.Edit -> edit(service, step.key, step.shift)
                is Step.Media -> media(step.key)
            }
        } catch (t: Throwable) {
            Log.i(TAG, "live: input couldn't be done here: ${t.javaClass.simpleName}")
        }
    }

    // ---- Gestures

    private fun touch(service: AccessibilityService, step: Step.Touch) {
        val gesture = GestureDescription.Builder()
        val made = HashMap<Long, GestureDescription.StrokeDescription>()
        for (stroke in step.strokes) {
            // In whole pixels: Android carries a stroke on only from exactly where the last one
            // ended, which it measures along the path, and whole numbers come out exact.
            val path = Path().apply {
                moveTo(stroke.from.x.whole(), stroke.from.y.whole())
                if (stroke.to != stroke.from) lineTo(stroke.to.x.whole(), stroke.to.y.whole())
            }
            val before = strokes[stroke.finger]?.takeIf { stroke.carries && it.willContinue() }
            // A finger whose last part Android cut off starts again where it is.
            val part = before?.continueStroke(path, 0, step.ms, stroke.stays) ?: GestureDescription.StrokeDescription(path, 0, step.ms, stroke.stays)
            gesture.addStroke(part)
            made[stroke.finger] = part
        }
        for (stroke in step.strokes) {
            if (stroke.stays) strokes[stroke.finger] = made.getValue(stroke.finger) else strokes.remove(stroke.finger)
        }
        val mine = ++gestures
        val sent = service.dispatchGesture(gesture.build(), object : AccessibilityService.GestureResultCallback() {
            override fun onCancelled(gestureDescription: GestureDescription?) {
                // The person touched the phone, or a gesture couldn't carry on: no finger of this
                // session is down any more. One cut off by this session's own next gesture is no news.
                runCatching {
                    runner.execute {
                        if (mine == gestures) {
                            plan.lost()
                            strokes.clear()
                        }
                    }
                }
            }
        }, null)
        if (!sent) {
            plan.lost()
            strokes.clear()
        }
    }

    private fun press(service: AccessibilityService, key: PhoneKey) {
        val action = when (key) {
            PhoneKey.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            PhoneKey.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            PhoneKey.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
            PhoneKey.NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            PhoneKey.LOCK -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            PhoneKey.UP -> AccessibilityService.GLOBAL_ACTION_DPAD_UP
            PhoneKey.DOWN -> AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
            PhoneKey.LEFT -> AccessibilityService.GLOBAL_ACTION_DPAD_LEFT
            PhoneKey.RIGHT -> AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT
            PhoneKey.CENTER -> AccessibilityService.GLOBAL_ACTION_DPAD_CENTER
        }
        service.performGlobalAction(action)
    }

    // ---- Typing: into the field that has the input focus, read and set whole

    /** The field being typed in, freshly asked for (a remembered one may have gone). */
    private fun field(service: AccessibilityService): AccessibilityNodeInfo? {
        service.clearCache()
        return service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
    }

    private fun read(node: AccessibilityNodeInfo): Field {
        val shown = node.text?.toString().orEmpty()
        val text = when {
            node.isShowingHintText -> ""
            // Android shows a password only as dots: what was typed into it here, while it is still that.
            node.isPassword -> password?.takeIf { it.first == node && it.second.length == shown.length }?.second.orEmpty()
            else -> shown
        }
        val known = selection?.takeIf { it.first == node }?.second
        return Field.read(text, node.textSelectionStart, node.textSelectionEnd, known)
    }

    /** Sets [after] in [node]: its text, if it changed, then its cursor or selection. */
    private fun write(node: AccessibilityNodeInfo, before: Field, after: Field) {
        if (after.text != before.text) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, after.text) }
            if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return
            if (node.isPassword) password = node to after.text
        }
        if (after.text.isEmpty()) return
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, after.start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, after.end)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
        selection = node to (after.anchor to after.focus)
    }

    private fun type(service: AccessibilityService, text: String) {
        val node = field(service)
        if (node == null) {
            // Counted, never logged: what was typed is the person's.
            if (nowhere++ % 50 == 0) Log.i(TAG, "live: typing came with no field to type in ($nowhere so far)")
            return
        }
        val before = read(node)
        write(node, before, before.type(text))
    }

    private fun edit(service: AccessibilityService, key: EditKey, shift: Boolean) {
        val node = field(service)
        if (node == null) {
            // Outside a field, the keys that move do as the phone's own direction keys.
            when (key) {
                EditKey.LEFT -> press(service, PhoneKey.LEFT)
                EditKey.RIGHT -> press(service, PhoneKey.RIGHT)
                EditKey.ENTER -> press(service, PhoneKey.CENTER)
                else -> {}
            }
            return
        }
        when (key) {
            EditKey.ENTER -> {
                // The keyboard's own Enter (Send, Search, Next) where the field has one; else a new line where it takes them.
                val enter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
                when {
                    node.actionList.any { it.id == enter.id } -> node.performAction(enter.id)
                    node.isMultiLine -> read(node).let { write(node, it, it.type("\n")) }
                }
            }
            EditKey.TAB -> node.focusSearch(if (shift) View.FOCUS_BACKWARD else View.FOCUS_FORWARD)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            EditKey.COPY -> node.performAction(AccessibilityNodeInfo.ACTION_COPY)
            EditKey.CUT -> node.performAction(AccessibilityNodeInfo.ACTION_CUT)
            EditKey.PASTE -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            else -> {
                val before = read(node)
                before.edit(key, shift)?.let { write(node, before, it) }
            }
        }
    }

    // ---- Sound: Android lets any app do these

    private fun media(key: MediaKey) {
        val audio = context.getSystemService(AudioManager::class.java)
        fun volume(direction: Int) = audio.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
        fun press(code: Int) {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        when (key) {
            MediaKey.VOLUME_UP -> volume(AudioManager.ADJUST_RAISE)
            MediaKey.VOLUME_DOWN -> volume(AudioManager.ADJUST_LOWER)
            MediaKey.MUTE -> volume(AudioManager.ADJUST_TOGGLE_MUTE)
            MediaKey.PLAY_PAUSE -> press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            MediaKey.NEXT -> press(KeyEvent.KEYCODE_MEDIA_NEXT)
            MediaKey.PREVIOUS -> press(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            MediaKey.STOP -> press(KeyEvent.KEYCODE_MEDIA_STOP)
        }
    }

    /** Lets go of any finger still down (the session ended mid-touch), then stops. Safe to call twice. */
    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            runner.execute {
                PhoneControl.service?.let { service -> plan.release().forEach { run(service, it) } }
                if (nowhere > 0) Log.i(TAG, "live: $nowhere typed pieces had no field to go in")
            }
        }
        runner.shutdown()
    }

    private companion object {
        const val TAG = "OpenGarden"

        fun Float.whole(): Float = kotlin.math.round(this).coerceAtLeast(0f)
    }
}
