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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControlPlanTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    /** A phone held upright, shared at its own size. */
    private val upright = ScreenMap(1080, 2400, 1080, 2400)

    private fun near(expected: Float, actual: Float) = assertTrue(kotlin.math.abs(expected - actual) < 1f, "expected $expected, was $actual")

    // ---- Where the pointer is

    @Test
    fun `a point of the picture is the same point of the screen, at any size`() {
        val small = ScreenMap(540, 1200, 1080, 2400)
        val p = assertNotNull(small.point(0.25, 0.5))
        near(270f, p.x)
        near(1200f, p.y)
        // The corners stay on the screen.
        assertEquals(ScreenPoint(0f, 0f), small.point(0.0, 0.0))
        assertEquals(ScreenPoint(1079f, 2399f), small.point(1.0, 1.0))
    }

    @Test
    fun `turned sideways, the screen sits in the middle of the picture, and the bars are no point on it`() {
        // Shared upright at 1080 by 2400; the phone turned, its screen is 2400 by 1080, fitted
        // into the picture's width with bars above and below.
        val turned = ScreenMap(1080, 2400, 2400, 1080)
        // The picture's middle is the screen's middle.
        val middle = assertNotNull(turned.point(0.5, 0.5))
        near(1200f, middle.x)
        near(540f, middle.y)
        // The screen fills 1080 by 486 of the picture, from 957 down.
        val top = assertNotNull(turned.point(0.0, 957.0 / 2400))
        near(0f, top.x)
        near(0f, top.y)
        assertNull(turned.point(0.5, 0.1), "a bar")
        assertNull(turned.point(0.5, 0.9), "a bar")
        // A drag that wanders onto a bar stays at the screen's edge.
        val edge = assertNotNull(turned.point(0.5, 0.95, nearest = true))
        near(1079f, edge.y)
    }

    @Test
    fun `a picture not yet described is the screen`() {
        val unknown = ScreenMap(0, 0, 1080, 2400)
        val p = assertNotNull(unknown.point(0.5, 0.5))
        near(540f, p.x)
        near(1200f, p.y)
    }

    // ---- Touch

    @Test
    fun `a tap is a finger down, kept down, then let go where it is`() {
        val plan = ControlPlan(linePx = 100f, slopPx = 20f)
        val down = plan.input(json("""{"t":"touch","a":"down","id":0,"x":0.5,"y":0.5}"""), upright, 1000)
        val press = down.single() as Step.Touch
        val first = press.strokes.single()
        assertEquals(false, first.carries)
        assertEquals(true, first.stays)
        assertEquals(first.from, first.to)
        val up = plan.input(json("""{"t":"touch","a":"up","id":0,"x":0.5,"y":0.5}"""), upright, 1050)
        val lift = (up.single() as Step.Touch)
        assertEquals(true, lift.strokes.single().carries)
        assertEquals(false, lift.strokes.single().stays)
        // As long as the other device held it.
        assertEquals(50, lift.ms)
        assertTrue(!plan.anyDown)
    }

    @Test
    fun `a drag carries each finger on from where it was, for as long as the other device took`() {
        val plan = ControlPlan(100f, 20f)
        plan.input(json("""{"t":"touch","a":"down","id":0,"x":0.5,"y":0.8}"""), upright, 0)
        val moved = plan.input(json("""{"t":"touch","a":"move","id":0,"x":0.5,"y":0.6}"""), upright, 16).single() as Step.Touch
        val stroke = moved.strokes.single()
        assertTrue(stroke.carries && stroke.stays)
        near(1920f, stroke.from.y)
        near(1440f, stroke.to.y)
        assertEquals(16, moved.ms)
        // The same place again moves nothing.
        assertTrue(plan.input(json("""{"t":"touch","a":"move","id":0,"x":0.5,"y":0.6}"""), upright, 30).isEmpty())
        // A long pause before letting go is held at most a moment, still enough not to fling.
        val up = plan.input(json("""{"t":"touch","a":"up","id":0,"x":0.5,"y":0.6}"""), upright, 2000).single() as Step.Touch
        assertEquals(ControlPlan.MAX_PART_MS, up.ms)
        assertTrue(up.ms > 40)
    }

    @Test
    fun `two fingers move in one gesture, each carried on`() {
        val plan = ControlPlan(100f, 20f)
        plan.input(json("""{"t":"touch","a":"down","id":0,"x":0.4,"y":0.5}"""), upright, 0)
        val second = plan.input(json("""{"t":"touch","a":"down","id":1,"x":0.6,"y":0.5}"""), upright, 10).single() as Step.Touch
        assertEquals(listOf(true, false), second.strokes.map { it.carries })
        val pinch = plan.input(json("""{"t":"touch","a":"move","id":1,"x":0.7,"y":0.5}"""), upright, 20).single() as Step.Touch
        assertEquals(2, pinch.strokes.size)
        assertTrue(pinch.strokes.all { it.carries && it.stays })
        assertEquals(pinch.strokes[0].from, pinch.strokes[0].to, "the other finger rests")
        val oneUp = plan.input(json("""{"t":"touch","a":"up","id":0,"x":0.4,"y":0.5}"""), upright, 30).single() as Step.Touch
        assertEquals(listOf(false, true), oneUp.strokes.map { it.stays })
    }

    @Test
    fun `a touch on a bar beside the screen does nothing, and a finger never seen going down isn't moved`() {
        val plan = ControlPlan(100f, 20f)
        val turned = ScreenMap(1080, 2400, 2400, 1080)
        assertTrue(plan.input(json("""{"t":"touch","a":"down","id":0,"x":0.5,"y":0.05}"""), turned, 0).isEmpty())
        assertTrue(plan.input(json("""{"t":"touch","a":"move","id":0,"x":0.5,"y":0.5}"""), turned, 10).isEmpty())
        assertTrue(plan.input(json("""{"t":"touch","a":"up","id":3,"x":0.5,"y":0.5}"""), turned, 20).isEmpty())
    }

    @Test
    fun `the mouse's left button is a finger, right is Back and middle is Home`() {
        val plan = ControlPlan(100f, 20f)
        assertTrue(plan.input(json("""{"t":"mouse","a":"move","x":0.5,"y":0.5}"""), upright, 0).isEmpty(), "moving with no button pressed")
        val down = plan.input(json("""{"t":"mouse","a":"down","b":"left","x":0.5,"y":0.5}"""), upright, 0).single() as Step.Touch
        assertEquals(ControlPlan.MOUSE, down.strokes.single().finger)
        assertEquals(listOf(Step.Press(PhoneKey.BACK)), plan.input(json("""{"t":"mouse","a":"down","b":"right","x":0.5,"y":0.5}"""), upright, 5))
        assertEquals(listOf(Step.Press(PhoneKey.HOME)), plan.input(json("""{"t":"mouse","a":"down","b":"middle"}"""), upright, 6))
        assertTrue(plan.input(json("""{"t":"mouse","a":"up","b":"right"}"""), upright, 7).isEmpty())
        // A computer's relative mouse means nothing here.
        assertTrue(plan.input(json("""{"t":"mouse","a":"move","dx":4,"dy":2}"""), upright, 8).isEmpty())
    }

    @Test
    fun `a cancel lets every finger go after resting`() {
        val plan = ControlPlan(100f, 20f)
        plan.input(json("""{"t":"touch","a":"down","id":0,"x":0.5,"y":0.5}"""), upright, 0)
        val lift = plan.input(json("""{"t":"touch","a":"cancel"}"""), upright, 5).single() as Step.Touch
        assertEquals(ControlPlan.REST_MS, lift.ms)
        assertTrue(lift.strokes.none { it.stays })
        assertTrue(!plan.anyDown)
    }

    // ---- Scrolling

    @Test
    fun `scrolling is a drag the other way, which starts only past the slop, and rests before it lifts`() {
        val plan = ControlPlan(linePx = 10f, slopPx = 20f)
        // Down a line, then another: 20 pixels, not yet past twice the slop.
        assertTrue(plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":1}"""), upright, 0).isEmpty())
        assertTrue(plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":1}"""), upright, 10).isEmpty())
        val start = plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":3}"""), upright, 20).single() as Step.Touch
        val stroke = start.strokes.single()
        assertEquals(ControlPlan.SCROLL, stroke.finger)
        assertEquals(false, stroke.carries)
        // Scrolling down moves the finger up, by all of it so far.
        near(1200f, stroke.from.y)
        near(1150f, stroke.to.y)
        val more = plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":-2}"""), upright, 36).single() as Step.Touch
        assertTrue(more.strokes.single().carries)
        near(1170f, more.strokes.single().to.y)
        assertTrue(plan.quiet(100).isEmpty(), "not stopped yet")
        val lift = plan.quiet(36 + ControlPlan.QUIET_MS).single() as Step.Touch
        assertEquals(ControlPlan.REST_MS, lift.ms)
        assertEquals(false, lift.strokes.single().stays)
        assertTrue(!plan.anyDown)
    }

    @Test
    fun `scrolling that reaches an edge lets go and goes on from where it began`() {
        val plan = ControlPlan(linePx = 100f, slopPx = 20f)
        // 30 lines down in one go: 3000 pixels, more than the screen.
        val steps = plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":30}"""), upright, 0)
        assertEquals(2, steps.size)
        val drag = (steps[0] as Step.Touch).strokes.single()
        val rest = (steps[1] as Step.Touch).strokes.single()
        // Kept off the edge, where a finger would pull down the shade.
        assertTrue(drag.to.y >= 2400 * 0.12f - 1)
        assertEquals(false, rest.stays)
        assertTrue(!plan.anyDown)
        // The next scroll starts again from the middle.
        val again = (plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":1}"""), upright, 50).first() as Step.Touch).strokes.single()
        near(1200f, again.from.y)
    }

    @Test
    fun `a touch while scrolling ends the scroll first`() {
        val plan = ControlPlan(linePx = 100f, slopPx = 20f)
        plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":1}"""), upright, 0)
        val steps = plan.input(json("""{"t":"touch","a":"down","id":0,"x":0.2,"y":0.2}"""), upright, 10)
        assertEquals(2, steps.size)
        assertEquals(ControlPlan.SCROLL, (steps[0] as Step.Touch).strokes.single().finger)
        assertEquals(0L, (steps[1] as Step.Touch).strokes.single().finger)
        // And scrolling waits while a finger is down.
        assertTrue(plan.input(json("""{"t":"scroll","x":0.5,"y":0.5,"dx":0,"dy":5}"""), upright, 20).isEmpty())
    }

    // ---- Keys and text

    @Test
    fun `keys type as a US keyboard does, with shift and caps lock`() {
        val plan = ControlPlan(100f, 20f)
        fun key(code: String, mods: String = "[]") = plan.input(json("""{"t":"key","a":"down","code":"$code","mods":$mods}"""), upright, 0)
        assertEquals(listOf(Step.Type("a")), key("KeyA"))
        assertEquals(listOf(Step.Type("A")), key("KeyA", """["shift"]"""))
        assertEquals(listOf(Step.Type("!")), key("Digit1", """["shift"]"""))
        assertEquals(listOf(Step.Type(" ")), key("Space"))
        assertEquals(listOf(Step.Type("?")), key("Slash", "\"shift\""))
        key("CapsLock")
        assertEquals(listOf(Step.Type("A")), key("KeyA"))
        assertEquals(listOf(Step.Type("a")), key("KeyA", """["shift"]"""))
        assertEquals(listOf(Step.Type("1")), key("Digit1"), "caps lock is letters only")
        // Letting go types nothing; nor does a key that types nothing, or an Alt shortcut.
        assertTrue(plan.input(json("""{"t":"key","a":"up","code":"KeyA"}"""), upright, 0).isEmpty())
        assertTrue(key("F5").isEmpty())
        assertTrue(key("KeyA", """["alt"]""").isEmpty())
    }

    @Test
    fun `editing keys, shortcuts and the phone's own keys`() {
        val plan = ControlPlan(100f, 20f)
        fun key(code: String, mods: String = "[]") = plan.input(json("""{"t":"key","a":"down","code":"$code","mods":$mods}"""), upright, 0)
        assertEquals(listOf(Step.Edit(EditKey.BACKSPACE)), key("Backspace"))
        assertEquals(listOf(Step.Edit(EditKey.ENTER)), key("Enter"))
        assertEquals(listOf(Step.Edit(EditKey.LEFT, shift = true)), key("ArrowLeft", """["shift"]"""))
        assertEquals(listOf(Step.Press(PhoneKey.UP)), key("ArrowUp"))
        assertEquals(listOf(Step.Press(PhoneKey.BACK)), key("Escape"))
        assertEquals(listOf(Step.Edit(EditKey.PASTE)), key("KeyV", """["ctrl"]"""))
        assertEquals(listOf(Step.Edit(EditKey.SELECT_ALL)), key("KeyA", """["meta"]"""))
        assertTrue(key("KeyZ", """["ctrl"]""").isEmpty(), "no undo through accessibility")
        assertEquals(listOf(Step.Media(MediaKey.VOLUME_UP)), key("AudioVolumeUp"))
        assertEquals(listOf(Step.Type("héllo")), plan.input(json("""{"t":"text","s":"héllo"}"""), upright, 0))
        assertTrue(plan.input(json("""{"t":"text","s":""}"""), upright, 0).isEmpty())
        assertEquals(listOf(Step.Press(PhoneKey.RECENTS)), plan.input(json("""{"t":"nav","k":"recents"}"""), upright, 0))
        assertEquals(listOf(Step.Press(PhoneKey.LOCK)), plan.input(json("""{"t":"nav","k":"power"}"""), upright, 0))
        assertEquals(listOf(Step.Media(MediaKey.VOLUME_DOWN)), plan.input(json("""{"t":"nav","k":"volume_down"}"""), upright, 0))
        assertTrue(plan.input(json("""{"t":"something new"}"""), upright, 0).isEmpty())
    }

    @Test
    fun `typing goes in at the cursor, in place of a selection, keeping the rest`() {
        assertEquals(Field("hello world", 11, 11), Field("hello", 5, 5).type(" world"))
        assertEquals(Field("hey there", 3, 3), Field("hello there", 1, 5).type("ey"))
        assertEquals(Field("ab-c", 3, 3), Field("abc", 2, 2).type("-"))
        // A selection made backwards is the same selection.
        assertEquals(Field("aXd", 2, 2), Field("abcd", 3, 1).type("X"))
    }

    @Test
    fun `backspace and delete take one character, or the selection, whole emoji included`() {
        assertEquals(Field("helo", 3, 3), Field("hello", 4, 4).edit(EditKey.BACKSPACE))
        assertEquals(Field("hello", 0, 0), Field("hello", 0, 0).edit(EditKey.BACKSPACE))
        assertEquals(Field("ho", 1, 1), Field("hello", 1, 4).edit(EditKey.BACKSPACE))
        assertEquals(Field("hllo", 1, 1), Field("hello", 1, 1).edit(EditKey.DELETE))
        assertEquals(Field("hello", 5, 5), Field("hello", 5, 5).edit(EditKey.DELETE))
        val smile = "a😀b"
        assertEquals(Field("ab", 1, 1), Field(smile, 3, 3).edit(EditKey.BACKSPACE))
        assertEquals(Field("ab", 1, 1), Field(smile, 1, 1).edit(EditKey.DELETE))
    }

    @Test
    fun `the arrows move the cursor, and with shift move one end of the selection`() {
        assertEquals(Field("hello", 1, 1), Field("hello", 2, 2).edit(EditKey.LEFT))
        assertEquals(Field("hello", 1, 1), Field("hello", 1, 4).edit(EditKey.LEFT), "a selection collapses to its start")
        assertEquals(Field("hello", 4, 4), Field("hello", 1, 4).edit(EditKey.RIGHT))
        assertEquals(Field("hello", 2, 1), Field("hello", 2, 2).edit(EditKey.LEFT, shift = true))
        assertEquals(Field("hello", 2, 0), Field("hello", 2, 1).edit(EditKey.LEFT, shift = true))
        assertEquals(Field("hello", 2, 5), Field("hello", 2, 2).edit(EditKey.END, shift = true))
        assertEquals(Field("hello", 0, 0), Field("hello", 3, 3).edit(EditKey.HOME))
        assertEquals(Field("hello", 0, 5), Field("hello", 3, 3).edit(EditKey.SELECT_ALL))
        assertNull(Field("hello", 3, 3).edit(EditKey.ENTER))
    }

    @Test
    fun `a field as read, an unknown cursor is the end, and the last selection set says which end moves`() {
        assertEquals(Field("hello", 5, 5), Field.read("hello", -1, -1))
        assertEquals(Field("hello", 5, 5), Field.read("hello", 9, 12))
        // Set as 0 to 2 (Android takes it lowest first), it was made from 2 backwards.
        assertEquals(Field("hello", 2, 0), Field.read("hello", 0, 2, known = 2 to 0))
        assertEquals(Field("hello", 1, 3), Field.read("hello", 1, 3, known = 2 to 0), "since changed on the phone")
    }
}
