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
import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** Trackpad (the pointer moves as on a laptop's trackpad) or Touch (tap where you mean). */
enum class PadMode { TRACKPAD, TOUCH }

/**
 * Modifier keys held down for the next key, click or letter, as the extra-keys row latches them:
 * tapped once, they apply to the next thing typed or clicked, then let go.
 */
class Modifiers(private val onChange: () -> Unit) {
    private val held = linkedSetOf<String>()

    fun has(mod: String) = synchronized(held) { mod in held }

    fun toggle(mod: String) {
        synchronized(held) { if (!held.remove(mod)) held += mod }
        onChange()
    }

    /** The held ones, letting them go: they apply to one thing. */
    fun take(): List<String> {
        val taken = synchronized(held) { held.toList().also { held.clear() } }
        if (taken.isNotEmpty()) onChange()
        return taken
    }

    companion object {
        /** Each modifier's own key, for wrapping a click in it. */
        val CODES = mapOf("meta" to "MetaLeft", "alt" to "AltLeft", "ctrl" to "ControlLeft", "shift" to "ShiftLeft")
    }
}

/** Builds and sends input messages (docs/PROTOCOL.md, "Input"). [send] must not wait on the network. */
class InputSender(private val send: (JSONObject) -> Unit, private val modifiers: Modifiers) {

    fun moveBy(dx: Double, dy: Double) = send(LiveJson.message("mouse").put("a", "move").put("dx", round(dx)).put("dy", round(dy)))

    fun moveTo(x: Double, y: Double) = send(LiveJson.message("mouse").put("a", "move").put("x", round4(x)).put("y", round4(y)))

    fun button(down: Boolean, button: String, x: Double? = null, y: Double? = null) {
        val m = LiveJson.message("mouse").put("a", if (down) "down" else "up").put("b", button)
        if (x != null && y != null) m.put("x", round4(x)).put("y", round4(y))
        send(m)
    }

    /** A click, with whatever modifiers are latched held around it. */
    fun click(button: String, x: Double? = null, y: Double? = null) {
        val mods = modifiers.take()
        mods.forEach { key(true, Modifiers.CODES.getValue(it), emptyList()) }
        button(true, button, x, y)
        button(false, button, x, y)
        mods.asReversed().forEach { key(false, Modifiers.CODES.getValue(it), emptyList()) }
    }

    fun scroll(dx: Double, dy: Double, x: Double? = null, y: Double? = null) {
        val m = LiveJson.message("scroll").put("dx", round(dx)).put("dy", round(dy))
        if (x != null && y != null) m.put("x", round4(x)).put("y", round4(y))
        send(m)
    }

    fun key(down: Boolean, code: String, mods: List<String>) {
        val m = LiveJson.message("key").put("a", if (down) "down" else "up").put("code", code)
        if (mods.isNotEmpty()) m.put("mods", JSONArray(mods))
        send(m)
    }

    /** A key pressed and let go, with the latched modifiers and any of its own. */
    fun press(code: String, own: List<String> = emptyList()) {
        val mods = (modifiers.take() + own).distinct()
        key(true, code, mods)
        key(false, code, mods)
    }

    /** Typed text. With a modifier latched, a single letter or digit goes as its key (⌘C, Ctrl+V). */
    fun text(text: String) {
        if (text.isEmpty()) return
        val single = text.singleOrNull()
        if (single != null && (single.isLetterOrDigit() && single.code < 128) && modifiersHeld()) {
            press(if (single.isDigit()) "Digit$single" else "Key${single.uppercaseChar()}")
            return
        }
        if (text == "\n") return press("Enter")
        send(LiveJson.message("text").put("s", text))
    }

    private fun modifiersHeld() = Modifiers.CODES.keys.any { modifiers.has(it) }

    private fun round(v: Double) = Math.round(v * 10) / 10.0
    private fun round4(v: Double) = Math.round(v * 10000) / 10000.0
}

/**
 * The viewer's touch surface: turns fingers into the computer's pointer, as Chrome Remote
 * Desktop and Moonlight do (the research note's "B6").
 *
 * Trackpad: one finger moves the pointer, a tap clicks, a two-finger tap is a right click and a
 * three-finger tap a middle one, two fingers dragged scroll, and tap-and-hold then drag drags.
 * Touch: a tap clicks where it lands, holding is a right click, one finger dragged drags, two
 * fingers scroll.
 *
 * Either way, as on the computer's own trackpad: two fingers pinched zoom, and three fingers
 * swiped do the computer's own gestures (a Mac: up Mission Control, down App Exposé, sideways the
 * next desktop; a PC: up Task View, down the desktop, sideways the next app), sent as the keys
 * that do the same there.
 */
@SuppressLint("ViewConstructor")
class TouchPad(context: Context, private val input: InputSender, private val picture: () -> RectF?) : View(context) {

    var mode = PadMode.TRACKPAD

    /** The computer is a PC, not a Mac: its own keys for the gestures. */
    var pc = false

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val lineHeight = 18 * density

    private var downAt = 0L
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastTime = 0L
    private var fingers = 0
    private var moved = false
    private var dragging = false
    private var pressed = false
    private var scrolling = false
    private var held = false
    private var centroidX = 0f
    private var centroidY = 0f
    private var scrollTotal = 0f
    /** Two fingers: how far apart when the gesture began, and at the last zoom step. */
    private var spreadStart = 0f
    private var spreadStep = 0f
    private var pinching = false
    /** Three fingers: where their middle was when the third came down, and whether it swiped. */
    private var threeX = 0f
    private var threeY = 0f
    private var swiped = false

    private val hold = Runnable {
        if (fingers != 1 || moved) return@Runnable
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        held = true
        when (mode) {
            // Hold, then drag: the button stays down until the finger lifts.
            PadMode.TRACKPAD -> {
                dragging = true
                input.button(true, "left")
            }
            // Holding is a right click where the finger is.
            PadMode.TOUCH -> at(startX, startY)?.let { (x, y) -> input.click("right", x, y) }
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Edge swipes go to the computer, not to Android's Back (as far as Android allows: 200 dp an edge).
        val band = (200 * density).toInt()
        val middle = (bottom - top) / 2
        val edge = (24 * density).toInt()
        systemGestureExclusionRects = listOf(
            Rect(0, middle - band / 2, edge, middle + band / 2),
            Rect(right - left - edge, middle - band / 2, right - left, middle + band / 2),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downAt = event.eventTime
                startX = event.x; startY = event.y
                lastX = event.x; lastY = event.y
                lastTime = event.eventTime
                fingers = 1
                moved = false; dragging = false; pressed = false; scrolling = false; held = false
                scrollTotal = 0f
                pinching = false; swiped = false
                postDelayed(hold, if (mode == PadMode.TRACKPAD) HOLD_MS else RIGHT_CLICK_MS)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                fingers = maxOf(fingers, event.pointerCount)
                removeCallbacks(hold)
                centroid(event, -1)
                if (event.pointerCount == 2) {
                    spreadStart = spread(event); spreadStep = spreadStart
                }
                if (event.pointerCount == 3) {
                    threeX = centroidX; threeY = centroidY
                }
            }
            MotionEvent.ACTION_MOVE -> move(event)
            MotionEvent.ACTION_POINTER_UP -> centroid(event, event.actionIndex)
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                up(event)
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                if (dragging) input.button(false, "left")
                if (pressed) input.button(false, "left")
                dragging = false; pressed = false
            }
        }
        return true
    }

    private fun move(event: MotionEvent) {
        if (fingers >= 3) {
            // Three fingers: one swipe, once they have gone far enough one way; then nothing until
            // all are up.
            if (swiped || event.pointerCount < 3) return
            val (cx, cy) = centre(event, -1)
            val dx = cx - threeX
            val dy = cy - threeY
            if (hypot(dx, dy) < SWIPE_DP * density) return
            swiped = true
            swipe(if (abs(dx) > abs(dy)) { if (dx < 0) Swipe.LEFT else Swipe.RIGHT } else { if (dy < 0) Swipe.UP else Swipe.DOWN })
            return
        }
        var opening = 0f
        if (event.pointerCount == 2 && !scrolling) {
            // Two fingers: a pinch once they have moved apart or together more than together.
            val spread = spread(event)
            opening = abs(spread - spreadStart)
            if (!pinching && opening > PINCH_DP * density && opening > scrollTotal) pinching = true
            if (pinching) {
                // A step of zoom each time they have gone a fifth further apart or closer.
                if (spread > spreadStep * PINCH_STEP) { zoom(true); spreadStep = spread }
                else if (spread < spreadStep / PINCH_STEP) { zoom(false); spreadStep = spread }
                return
            }
        }
        if (event.pointerCount >= 2) {
            val (cx, cy) = centre(event, -1)
            val dx = cx - centroidX
            val dy = cy - centroidY
            centroidX = cx; centroidY = cy
            scrollTotal += abs(dx) + abs(dy)
            // A scroll once they have moved together more than apart (else it may be a pinch yet).
            if (!scrolling && (scrollTotal < slop || scrollTotal < opening)) return
            scrolling = true
            // Content follows the fingers, as on a trackpad: fingers up scrolls down (dy > 0, as a
            // web page's wheel event says it).
            val at = if (mode == PadMode.TOUCH) at(cx, cy) else null
            input.scroll((-dx / lineHeight).toDouble(), (-dy / lineHeight).toDouble(), at?.first, at?.second)
            return
        }
        if (fingers > 1) return // the rest of a two-finger gesture: nothing until all are up
        val x = event.x
        val y = event.y
        if (!moved && hypot(x - startX, y - startY) > slop) {
            moved = true
            if (!held) removeCallbacks(hold)
            if (mode == PadMode.TOUCH && !held) {
                // Dragging from where the finger came down.
                at(startX, startY)?.let { (sx, sy) ->
                    input.moveTo(sx, sy)
                    input.button(true, "left", sx, sy)
                    pressed = true
                }
            }
        }
        if (!moved && !dragging) return
        when (mode) {
            PadMode.TRACKPAD -> {
                val dt = maxOf(1L, event.eventTime - lastTime)
                val dx = (x - lastX) / density
                val dy = (y - lastY) / density
                // Faster fingers go further, as a laptop's trackpad does.
                val speed = hypot(dx, dy) / dt
                val gain = BASE_GAIN * (1f + min(2.5f, speed * 1.5f))
                input.moveBy((dx * gain).toDouble(), (dy * gain).toDouble())
            }
            PadMode.TOUCH -> if (pressed) at(x, y)?.let { (px, py) -> input.moveTo(px, py) }
        }
        lastX = x; lastY = y
        lastTime = event.eventTime
    }

    private fun up(event: MotionEvent) {
        val quick = event.eventTime - downAt < TAP_MS
        when {
            dragging -> input.button(false, "left")
            pressed -> at(event.x, event.y)?.let { (x, y) -> input.button(false, "left", x, y) }
            held || moved || scrolling || pinching || swiped -> {}
            quick && mode == PadMode.TRACKPAD -> input.click(when (fingers) { 1 -> "left"; 2 -> "right"; else -> "middle" })
            quick && mode == PadMode.TOUCH -> when (fingers) {
                1 -> at(startX, startY)?.let { (x, y) ->
                    input.moveTo(x, y)
                    input.click("left", x, y)
                }
                2 -> input.click("right")
            }
        }
        dragging = false; pressed = false
    }

    private enum class Swipe { UP, DOWN, LEFT, RIGHT }

    /** A three-finger swipe, as the computer's own trackpad has it. */
    private fun swipe(way: Swipe) {
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        android.util.Log.i("OpenGarden", "live: three fingers swiped ${way.name.lowercase()}")
        if (pc) when (way) {
            Swipe.UP -> input.press("Tab", listOf("meta")) // Task View
            Swipe.DOWN -> input.press("KeyD", listOf("meta")) // the desktop
            Swipe.LEFT -> input.press("Tab", listOf("alt", "shift")) // the app before
            Swipe.RIGHT -> input.press("Tab", listOf("alt")) // the app after
        } else when (way) {
            Swipe.UP -> input.press("ArrowUp", listOf("ctrl")) // Mission Control
            Swipe.DOWN -> input.press("ArrowDown", listOf("ctrl")) // App Exposé
            // The desktop beside, as the fingers push it: left brings the one on the right.
            Swipe.LEFT -> input.press("ArrowRight", listOf("ctrl"))
            Swipe.RIGHT -> input.press("ArrowLeft", listOf("ctrl"))
        }
    }

    /** One step of zoom, as the computer's apps take it from the keyboard. */
    private fun zoom(closer: Boolean) {
        android.util.Log.i("OpenGarden", "live: pinched ${if (closer) "out, closer" else "in, further"}")
        input.press(if (closer) "Equal" else "Minus", listOf(if (pc) "ctrl" else "meta"))
    }

    /** How far apart two fingers are. */
    private fun spread(event: MotionEvent): Float =
        if (event.pointerCount < 2) 0f else hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))

    private fun centroid(event: MotionEvent, leaving: Int) {
        val (x, y) = centre(event, leaving)
        centroidX = x; centroidY = y
    }

    private fun centre(event: MotionEvent, leaving: Int): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        var n = 0
        for (i in 0 until event.pointerCount) {
            if (i == leaving) continue
            x += event.getX(i); y += event.getY(i); n++
        }
        return if (n == 0) event.x to event.y else x / n to y / n
    }

    /** A point on this view as a fraction of the picture, or null outside it. */
    private fun at(x: Float, y: Float): Pair<Double, Double>? {
        val rect = picture() ?: return null
        if (rect.width() <= 0 || rect.height() <= 0) return null
        val fx = ((x - rect.left) / rect.width()).coerceIn(0f, 1f)
        val fy = ((y - rect.top) / rect.height()).coerceIn(0f, 1f)
        return fx.toDouble() to fy.toDouble()
    }

    companion object {
        /** How far three fingers go before it is a swipe; how far two move apart before a pinch; a zoom step. */
        private const val SWIPE_DP = 48f
        private const val PINCH_DP = 16f
        private const val PINCH_STEP = 1.2f
        private const val TAP_MS = 250L
        private const val HOLD_MS = 450L
        private const val RIGHT_CLICK_MS = 650L
        private const val BASE_GAIN = 1.2f
    }
}

/**
 * Where the phone's keyboard types into: an invisible view whose input connection turns letters
 * into `text` and editing keys into `key`. Typed as a password field's, so the keyboard sends
 * what is typed at once, never as suggestions to be corrected later.
 */
@SuppressLint("ViewConstructor")
class KeyInput(context: Context, private val input: InputSender) : View(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true

    /**
     * Keys that come as plain key events and not through the keyboard's connection: another app
     * or a tool typing (an accessibility keyboard, `adb shell input`). A printable one goes as its
     * text, so case and symbols come out as typed; an editing one as its key. Back is left alone.
     * A hardware keyboard's keys never get here: the viewer takes them first.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val char = event.unicodeChar
        if (char != 0 && !Character.isISOControl(char) && keyCode != KeyEvent.KEYCODE_SPACE) {
            input.text(String(Character.toChars(char)))
            return true
        }
        Keys.code(keyCode)?.let {
            input.press(it, Keys.mods(event))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                // What was being composed is this text now: it goes once, not again on finishComposingText.
                composing = null
                input.text(text.toString())
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                // Some keyboards compose even here: what they settle on is sent when they finish.
                composing = text.toString()
                return true
            }

            override fun finishComposingText(): Boolean {
                composing?.let { input.text(it) }
                composing = null
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtMost(64)) { input.press("Backspace") }
                repeat(afterLength.coerceAtMost(64)) { input.press("Delete") }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) Keys.code(event.keyCode)?.let { input.press(it, Keys.mods(event)) }
                return true
            }

            private var composing: String? = null
        }
    }
}

/** Android's key codes as the W3C's (KeyboardEvent.code), which the computer's end reads. */
object Keys {
    fun code(keyCode: Int): String? = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> "Key" + ('A' + (keyCode - KeyEvent.KEYCODE_A))
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> "Digit" + (keyCode - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "F" + (keyCode - KeyEvent.KEYCODE_F1 + 1)
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "Enter"
        KeyEvent.KEYCODE_DEL -> "Backspace"
        KeyEvent.KEYCODE_FORWARD_DEL -> "Delete"
        KeyEvent.KEYCODE_TAB -> "Tab"
        KeyEvent.KEYCODE_ESCAPE -> "Escape"
        KeyEvent.KEYCODE_SPACE -> "Space"
        KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
        KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
        KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
        KeyEvent.KEYCODE_MOVE_HOME -> "Home"
        KeyEvent.KEYCODE_MOVE_END -> "End"
        KeyEvent.KEYCODE_PAGE_UP -> "PageUp"
        KeyEvent.KEYCODE_PAGE_DOWN -> "PageDown"
        KeyEvent.KEYCODE_MINUS -> "Minus"
        KeyEvent.KEYCODE_EQUALS -> "Equal"
        KeyEvent.KEYCODE_LEFT_BRACKET -> "BracketLeft"
        KeyEvent.KEYCODE_RIGHT_BRACKET -> "BracketRight"
        KeyEvent.KEYCODE_BACKSLASH -> "Backslash"
        KeyEvent.KEYCODE_SEMICOLON -> "Semicolon"
        KeyEvent.KEYCODE_APOSTROPHE -> "Quote"
        KeyEvent.KEYCODE_GRAVE -> "Backquote"
        KeyEvent.KEYCODE_COMMA -> "Comma"
        KeyEvent.KEYCODE_PERIOD -> "Period"
        KeyEvent.KEYCODE_SLASH -> "Slash"
        KeyEvent.KEYCODE_SHIFT_LEFT -> "ShiftLeft"
        KeyEvent.KEYCODE_SHIFT_RIGHT -> "ShiftRight"
        KeyEvent.KEYCODE_CTRL_LEFT -> "ControlLeft"
        KeyEvent.KEYCODE_CTRL_RIGHT -> "ControlRight"
        KeyEvent.KEYCODE_ALT_LEFT -> "AltLeft"
        KeyEvent.KEYCODE_ALT_RIGHT -> "AltRight"
        KeyEvent.KEYCODE_META_LEFT -> "MetaLeft"
        KeyEvent.KEYCODE_META_RIGHT -> "MetaRight"
        else -> null
    }

    fun mods(event: KeyEvent): List<String> = buildList {
        if (event.isShiftPressed) add("shift")
        if (event.isCtrlPressed) add("ctrl")
        if (event.isAltPressed) add("alt")
        if (event.isMetaPressed) add("meta")
    }
}
