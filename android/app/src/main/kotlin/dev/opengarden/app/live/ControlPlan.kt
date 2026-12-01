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

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/*
 * Using this phone from another device without its helper: what each input message
 * (docs/PROTOCOL.md, "Input") becomes through the accessibility service. Nothing here touches
 * Android, so it is tried in unit tests; PhoneControl does what it plans.
 */

/** A point on this phone's screen, in pixels, the screen turned as it is now. */
data class ScreenPoint(val x: Float, val y: Float)

/**
 * Where a point of the shared picture is on the screen. Android's screen sharing mirrors the
 * screen into a picture of the size it started at, and never turns it: once the phone turns,
 * the screen sits in the middle of the picture, upright and smaller, with bars beside it. A
 * point on a bar is on no part of the screen.
 */
class ScreenMap(pictureWidth: Int, pictureHeight: Int, val screenWidth: Int, val screenHeight: Int) {
    // A picture not described yet is taken to be the screen itself.
    private val width = if (pictureWidth > 0 && pictureHeight > 0) pictureWidth.toDouble() else screenWidth.toDouble()
    private val height = if (pictureWidth > 0 && pictureHeight > 0) pictureHeight.toDouble() else screenHeight.toDouble()
    private val scale = min(width / screenWidth, height / screenHeight)
    private val left = (width - screenWidth * scale) / 2
    private val top = (height - screenHeight * scale) / 2

    /** The point at [fx], [fy], fractions of the picture; null on a bar, unless [nearest] asks for the nearest point on the screen. */
    fun point(fx: Double, fy: Double, nearest: Boolean = false): ScreenPoint? {
        val x = (fx.coerceIn(0.0, 1.0) * width - left) / scale
        val y = (fy.coerceIn(0.0, 1.0) * height - top) / scale
        val on = x >= -0.5 && y >= -0.5 && x <= screenWidth + 0.5 && y <= screenHeight + 0.5
        if (!on && !nearest) return null
        return ScreenPoint(x.coerceIn(0.0, screenWidth - 1.0).toFloat(), y.coerceIn(0.0, screenHeight - 1.0).toFloat())
    }

    /** [p] kept away from the screen's edges, where a finger would pull down the shade or go back. */
    fun inside(p: ScreenPoint): ScreenPoint = ScreenPoint(
        p.x.coerceIn(screenWidth * EDGE_X, screenWidth * (1 - EDGE_X)),
        p.y.coerceIn(screenHeight * EDGE_Y, screenHeight * (1 - EDGE_Y)),
    )

    private companion object {
        const val EDGE_X = 0.08f
        const val EDGE_Y = 0.12f
    }
}

/** One thing an input message does here. */
sealed interface Step {
    /** Fingers on the screen for [ms]: one gesture, carrying on from the last for a finger still down. */
    data class Touch(val strokes: List<Stroke>, val ms: Long) : Step

    /** One of the phone's own keys, as Android's accessibility actions have them. */
    data class Press(val key: PhoneKey) : Step

    /** Text typed into the field being typed in, at its cursor, keeping what is there. */
    data class Type(val text: String) : Step

    /** A key that edits that field, or moves in it; [shift] selects as it moves. */
    data class Edit(val key: EditKey, val shift: Boolean = false) : Step

    /** Sound and what plays, which any app may do. */
    data class Media(val key: MediaKey) : Step
}

/**
 * One finger's part of a gesture, from [from] to [to]: [carries] on from its part in the last
 * gesture (its finger still down), and [stays] down after it for the next.
 */
data class Stroke(val finger: Long, val from: ScreenPoint, val to: ScreenPoint, val carries: Boolean, val stays: Boolean)

enum class PhoneKey { BACK, HOME, RECENTS, NOTIFICATIONS, LOCK, UP, DOWN, LEFT, RIGHT, CENTER }

enum class EditKey { BACKSPACE, DELETE, ENTER, TAB, LEFT, RIGHT, HOME, END, SELECT_ALL, COPY, CUT, PASTE }

enum class MediaKey { PLAY_PAUSE, NEXT, PREVIOUS, STOP, VOLUME_UP, VOLUME_DOWN, MUTE }

/**
 * What the input messages of one session do, in order. Called on one thread. Fingers are kept
 * down between messages ([Stroke.stays]), so a drag follows the other device's mouse as it
 * moves, and a press held there is a long press here. Each part of a gesture lasts as long as
 * the other device took between its messages (within limits), so a flick there is a flick here,
 * and a finger let go after resting doesn't fling.
 *
 * Scrolling has no finger of its own on a phone: it is a drag, from where the pointer is, by
 * [linePx] a line, that rests and lifts once the scrolling stops. It starts only past [slopPx]
 * twice over, so a little scroll is never taken for a tap.
 */
class ControlPlan(private val linePx: Float, private val slopPx: Float) {

    /** The fingers down now, by the other device's ids, and where. */
    private val fingers = LinkedHashMap<Long, ScreenPoint>()
    private var lastTouch = 0L
    private var scrolling: Scrolling? = null
    private var capsLock = false

    private class Scrolling(val origin: ScreenPoint) {
        /** Where its finger is, while it is down. */
        var at: ScreenPoint? = null
        var dx = 0f
        var dy = 0f
        var last = 0L
    }

    val anyDown: Boolean get() = fingers.isNotEmpty() || scrolling?.at != null

    /** What [message] does, at [now] (ms); [map] places the picture on the screen as it is now. */
    fun input(message: JsonObject, map: ScreenMap, now: Long): List<Step> = when (message.text("t")) {
        "touch" -> touch(message, map, now)
        "mouse" -> mouse(message, map, now)
        "scroll" -> scroll(message, map, now)
        "key" -> key(message)
        "text" -> message.text("s")?.takeIf { it.isNotEmpty() }?.let { listOf(Step.Type(it.take(MAX_TEXT))) }.orEmpty()
        "nav" -> nav(message.text("k"))
        else -> emptyList()
    }

    /** Lifts the scrolling finger once scrolling has stopped for a moment; call now and then. */
    fun quiet(now: Long): List<Step> {
        val scroll = scrolling ?: return emptyList()
        if (now - scroll.last < QUIET_MS) return emptyList()
        scrolling = null
        val at = scroll.at ?: return emptyList()
        return listOf(rest(SCROLL, at))
    }

    /** Android let go of every finger (a gesture cancelled): none is down any more. */
    fun lost() {
        fingers.clear()
        scrolling = null
    }

    /** Lets go of every finger, resting first so nothing flings (the session ending, a cancel). */
    fun release(): List<Step> {
        val steps = mutableListOf<Step>()
        scrolling?.at?.let { steps += rest(SCROLL, it) }
        scrolling = null
        if (fingers.isNotEmpty()) {
            steps += Step.Touch(fingers.map { (id, p) -> Stroke(id, p, p, carries = true, stays = false) }, REST_MS)
            fingers.clear()
        }
        return steps
    }

    // ---- Touch

    private fun touch(m: JsonObject, map: ScreenMap, now: Long): List<Step> {
        val id = m.number("id")?.toLong() ?: 0L
        val x = m.number("x") ?: 0.5
        val y = m.number("y") ?: 0.5
        return when (m.text("a")) {
            "down" -> down(id, map.point(x, y) ?: return emptyList(), now)
            "move" -> move(id, map.point(x, y, nearest = true)!!, now)
            "up" -> up(id, map.point(x, y, nearest = true)!!, now)
            "cancel" -> release()
            else -> emptyList()
        }
    }

    /** On a phone the mouse is a finger: the left button touches, right is Back, middle is Home. */
    private fun mouse(m: JsonObject, map: ScreenMap, now: Long): List<Step> {
        val action = m.text("a")
        when (m.text("b") ?: "left") {
            "left" -> {}
            "right" -> return if (action == "down") listOf(Step.Press(PhoneKey.BACK)) else emptyList()
            "middle" -> return if (action == "down") listOf(Step.Press(PhoneKey.HOME)) else emptyList()
            else -> return emptyList()
        }
        // A computer's relative mouse means nothing here.
        val x = m.number("x") ?: return emptyList()
        val y = m.number("y") ?: return emptyList()
        return when (action) {
            "down" -> down(MOUSE, map.point(x, y) ?: return emptyList(), now)
            "move" -> if (MOUSE in fingers) move(MOUSE, map.point(x, y, nearest = true)!!, now) else emptyList()
            "up" -> up(MOUSE, map.point(x, y, nearest = true)!!, now)
            else -> emptyList()
        }
    }

    private fun down(id: Long, at: ScreenPoint, now: Long): List<Step> {
        if (id in fingers) return move(id, at, now)
        if (fingers.size >= MAX_FINGERS) return emptyList()
        val steps = mutableListOf<Step>()
        // A finger scrolling goes first; a new gesture would cut it off anyway.
        scrolling?.at?.let { steps += rest(SCROLL, it) }
        scrolling = null
        val others = fingers.map { (finger, p) -> Stroke(finger, p, p, carries = true, stays = true) }
        // A first finger's touch is short; one beside others lasts as long as the gap, as theirs do.
        steps += Step.Touch(others + Stroke(id, at, at, carries = false, stays = true), if (others.isEmpty()) DOWN_MS else gap(now))
        fingers[id] = at
        lastTouch = now
        return steps
    }

    private fun move(id: Long, to: ScreenPoint, now: Long): List<Step> {
        val from = fingers[id] ?: return emptyList()
        if (from == to) return emptyList()
        val strokes = fingers.map { (finger, p) -> Stroke(finger, p, if (finger == id) to else p, carries = true, stays = true) }
        val step = Step.Touch(strokes, gap(now))
        fingers[id] = to
        lastTouch = now
        return listOf(step)
    }

    private fun up(id: Long, to: ScreenPoint, now: Long): List<Step> {
        val from = fingers[id] ?: return emptyList()
        val strokes = fingers.map { (finger, p) -> if (finger == id) Stroke(finger, from, to, carries = true, stays = false) else Stroke(finger, p, p, carries = true, stays = true) }
        val step = Step.Touch(strokes, gap(now))
        fingers.remove(id)
        lastTouch = now
        return listOf(step)
    }

    /** How long a part of a gesture lasts: as long as the other device took, within limits. */
    private fun gap(now: Long): Long = (now - lastTouch).coerceIn(MIN_PART_MS, MAX_PART_MS)

    /** A finger resting where it is, then let go: still long enough that it doesn't fling. */
    private fun rest(id: Long, at: ScreenPoint) = Step.Touch(listOf(Stroke(id, at, at, carries = true, stays = false)), REST_MS)

    // ---- Scrolling

    /** In lines, as a web page's wheel: positive dy scrolls down, so the finger goes up. */
    private fun scroll(m: JsonObject, map: ScreenMap, now: Long): List<Step> {
        // A finger already pressed there is the person's: scrolling waits for it.
        if (fingers.isNotEmpty()) return emptyList()
        val dx = -(m.number("dx") ?: 0.0).toFloat() * linePx
        val dy = -(m.number("dy") ?: 0.0).toFloat() * linePx
        if (dx == 0f && dy == 0f) return emptyList()
        val scroll = scrolling ?: Scrolling(map.inside(map.point(m.number("x") ?: 0.5, m.number("y") ?: 0.5, nearest = true)!!)).also {
            scrolling = it
            it.last = now
        }
        val gap = (now - scroll.last).coerceIn(MIN_SCROLL_MS, MAX_PART_MS)
        scroll.last = now
        scroll.dx += dx
        scroll.dy += dy
        val steps = mutableListOf<Step>()
        var at = scroll.at
        if (at == null) {
            if (hypot(scroll.dx, scroll.dy) < slopPx * 2) return emptyList()
            at = scroll.origin
        }
        val want = ScreenPoint(at.x + scroll.dx, at.y + scroll.dy)
        val to = map.inside(want)
        steps += Step.Touch(listOf(Stroke(SCROLL, at, to, carries = scroll.at != null, stays = true)), gap)
        // At an edge: let go, resting first, and go on from where it began.
        val stuck = abs(to.x - want.x) > 0.5f || abs(to.y - want.y) > 0.5f
        scroll.dx = if (stuck) (want.x - to.x).coerceIn(-map.screenWidth / 2f, map.screenWidth / 2f) else 0f
        scroll.dy = if (stuck) (want.y - to.y).coerceIn(-map.screenHeight / 2f, map.screenHeight / 2f) else 0f
        if (stuck) {
            steps += rest(SCROLL, to)
            scroll.at = null
        } else {
            scroll.at = to
        }
        return steps
    }

    // ---- Keys

    private fun key(m: JsonObject): List<Step> {
        if (m.text("a") == "up") return emptyList()
        val code = m.text("code") ?: return emptyList()
        val mods = mods(m["mods"])
        val shift = "shift" in mods
        if (code == "CapsLock") {
            capsLock = !capsLock
            return emptyList()
        }
        // Shortcuts: a Mac's menus send ⌘C and the like to a phone as Ctrl-C.
        if ("ctrl" in mods || "meta" in mods) {
            return when (code) {
                "KeyA" -> listOf(Step.Edit(EditKey.SELECT_ALL))
                "KeyC" -> listOf(Step.Edit(EditKey.COPY))
                "KeyX" -> listOf(Step.Edit(EditKey.CUT))
                "KeyV" -> listOf(Step.Edit(EditKey.PASTE))
                else -> emptyList()
            }
        }
        val named: Step? = when (code) {
            "Backspace" -> Step.Edit(EditKey.BACKSPACE)
            "Delete" -> Step.Edit(EditKey.DELETE)
            "Enter", "NumpadEnter" -> Step.Edit(EditKey.ENTER)
            "Tab" -> Step.Edit(EditKey.TAB, shift)
            "ArrowLeft" -> Step.Edit(EditKey.LEFT, shift)
            "ArrowRight" -> Step.Edit(EditKey.RIGHT, shift)
            "Home" -> Step.Edit(EditKey.HOME, shift)
            "End" -> Step.Edit(EditKey.END, shift)
            "ArrowUp" -> Step.Press(PhoneKey.UP)
            "ArrowDown" -> Step.Press(PhoneKey.DOWN)
            "Escape", "BrowserBack" -> Step.Press(PhoneKey.BACK)
            "MediaPlayPause" -> Step.Media(MediaKey.PLAY_PAUSE)
            "MediaTrackNext" -> Step.Media(MediaKey.NEXT)
            "MediaTrackPrevious" -> Step.Media(MediaKey.PREVIOUS)
            "MediaStop" -> Step.Media(MediaKey.STOP)
            "AudioVolumeUp" -> Step.Media(MediaKey.VOLUME_UP)
            "AudioVolumeDown" -> Step.Media(MediaKey.VOLUME_DOWN)
            "AudioVolumeMute" -> Step.Media(MediaKey.MUTE)
            else -> null
        }
        if (named != null) return listOf(named)
        // An Alt shortcut is nothing here (what a Mac's Option composes comes as text).
        if ("alt" in mods) return emptyList()
        return Keyboard.typed(code, shift, capsLock)?.let { listOf(Step.Type(it)) }.orEmpty()
    }

    private fun nav(k: String?): List<Step> = when (k) {
        "back" -> listOf(Step.Press(PhoneKey.BACK))
        "home" -> listOf(Step.Press(PhoneKey.HOME))
        "recents" -> listOf(Step.Press(PhoneKey.RECENTS))
        "notifications" -> listOf(Step.Press(PhoneKey.NOTIFICATIONS))
        // Pressed on a phone in use, the power button locks it.
        "power" -> listOf(Step.Press(PhoneKey.LOCK))
        "volume_up" -> listOf(Step.Media(MediaKey.VOLUME_UP))
        "volume_down" -> listOf(Step.Media(MediaKey.VOLUME_DOWN))
        else -> emptyList()
    }

    companion object {
        /** The mouse's finger and the scrolling one, apart from the other device's touch ids. */
        const val MOUSE = Long.MIN_VALUE
        const val SCROLL = Long.MIN_VALUE + 1

        /** A gesture has at most this many fingers (Android allows 20 strokes). */
        const val MAX_FINGERS = 10

        const val DOWN_MS = 1L
        const val MIN_PART_MS = 1L
        const val MAX_PART_MS = 100L
        const val MIN_SCROLL_MS = 8L

        /** Resting this long before letting go: Android takes a finger still for over 40 ms as stopped. */
        const val REST_MS = 60L

        /** Scrolling has stopped once nothing more came for this long. */
        const val QUIET_MS = 150L

        /** The most typed at once. */
        const val MAX_TEXT = 100_000

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        private fun JsonObject.number(key: String): Double? = (this[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.longOrNull?.toDouble() }

        /** `mods` as a list (["shift", "ctrl"]) or one string ("shift+ctrl"). */
        private fun mods(element: JsonElement?): Set<String> = when (element) {
            is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            is JsonPrimitive -> if (!element.isString) emptySet() else element.content.split(' ', ',', '+').filter { it.isNotEmpty() }.toSet()
            else -> emptySet()
        }
    }
}

/**
 * The characters a US keyboard types, by W3C KeyboardEvent code: what the helper types through
 * Android's virtual keyboard map, here as text, since the accessibility service can't press keys.
 */
object Keyboard {
    private val plain = HashMap<String, Pair<Char, Char>>()

    init {
        for (c in 'A'..'Z') plain["Key$c"] = c.lowercaseChar() to c
        val digits = ")!@#$%^&*("
        for (d in 0..9) {
            plain["Digit$d"] = ('0' + d) to digits[d]
            plain["Numpad$d"] = ('0' + d) to ('0' + d)
        }
        for ((code, chars) in listOf(
            "Space" to "  ", "Minus" to "-_", "Equal" to "=+", "BracketLeft" to "[{", "BracketRight" to "]}",
            "Backslash" to "\\|", "IntlBackslash" to "\\|", "Semicolon" to ";:", "Quote" to "'\"", "Backquote" to "`~",
            "Comma" to ",<", "Period" to ".>", "Slash" to "/?", "NumpadAdd" to "++", "NumpadSubtract" to "--",
            "NumpadMultiply" to "**", "NumpadDivide" to "//", "NumpadDecimal" to "..",
        )) plain[code] = chars[0] to chars[1]
    }

    /** What [code] types, with [shift] held and [capsLock] on (letters only); null for a key that types nothing. */
    fun typed(code: String, shift: Boolean, capsLock: Boolean = false): String? {
        val (lower, upper) = plain[code] ?: return null
        val letter = code.startsWith("Key")
        return (if (shift xor (letter && capsLock)) upper else lower).toString()
    }
}

/**
 * A text field as the accessibility service sees it: its text, and its selection from [anchor]
 * to [focus] (the cursor, where the two are the same). What typing and editing keys make of it.
 */
data class Field(val text: String, val anchor: Int, val focus: Int) {
    val start: Int get() = min(anchor, focus)
    val end: Int get() = maxOf(anchor, focus)

    /** [typed] in place of the selection, the cursor after it; what was there stays. */
    fun type(typed: String): Field {
        val now = text.substring(0, start) + typed + text.substring(end)
        val at = start + typed.length
        return Field(now, at, at)
    }

    /** What [key] makes of the field; null for one that isn't an edit of it (Enter, Tab, copying). */
    fun edit(key: EditKey, shift: Boolean = false): Field? = when (key) {
        EditKey.BACKSPACE -> when {
            start != end -> cut()
            start == 0 -> this
            else -> {
                val from = text.offsetByCodePoints(start, -1)
                Field(text.removeRange(from, start), from, from)
            }
        }
        EditKey.DELETE -> when {
            start != end -> cut()
            end >= text.length -> this
            else -> {
                val to = text.offsetByCodePoints(end, 1)
                Field(text.removeRange(end, to), end, end)
            }
        }
        EditKey.LEFT -> when {
            shift -> copy(focus = if (focus == 0) 0 else text.offsetByCodePoints(focus, -1))
            start != end -> Field(text, start, start)
            start == 0 -> this
            else -> text.offsetByCodePoints(start, -1).let { Field(text, it, it) }
        }
        EditKey.RIGHT -> when {
            shift -> copy(focus = if (focus >= text.length) text.length else text.offsetByCodePoints(focus, 1))
            start != end -> Field(text, end, end)
            end >= text.length -> this
            else -> text.offsetByCodePoints(end, 1).let { Field(text, it, it) }
        }
        EditKey.HOME -> if (shift) copy(focus = 0) else Field(text, 0, 0)
        EditKey.END -> if (shift) copy(focus = text.length) else Field(text, text.length, text.length)
        EditKey.SELECT_ALL -> Field(text, 0, text.length)
        EditKey.ENTER, EditKey.TAB, EditKey.COPY, EditKey.CUT, EditKey.PASTE -> null
    }

    private fun cut() = Field(text.removeRange(start, end), start, start)

    companion object {
        /**
         * A field as read: a selection Android doesn't know (-1) is the end of the text, and one
         * out of range is brought in. A selection is set lowest first, so which end moves is
         * lost: [known], the last one set here, says it while the selection is still that one.
         */
        fun read(text: String, start: Int, end: Int, known: Pair<Int, Int>? = null): Field {
            val length = text.length
            var a = if (start < 0) length else start.coerceAtMost(length)
            var f = if (end < 0) a else end.coerceAtMost(length)
            if (known != null && min(known.first, known.second) == min(a, f) && maxOf(known.first, known.second) == maxOf(a, f)) {
                a = known.first
                f = known.second
            }
            return Field(text, a, f)
        }
    }
}
