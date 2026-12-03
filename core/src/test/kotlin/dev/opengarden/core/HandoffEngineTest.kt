package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HandoffEngineTest {
    private val IDLE = 0x04
    private val PLAYING = 0x05
    private val CALL = 0x06

    /** One device, with time under the test's control. Everything the engine asks for is written down. */
    private inner class Device(kind: DeviceKind = DeviceKind.MAC, settings: Handoff.Settings = Handoff.Settings()) : HandoffEngine.Hands {
        val did = ArrayList<String>()
        var now = 1_000_000L
        var here = false
        var worn = true
        var host = IDLE
        var playing = false
        var touchedAt = 0L
        var callHere = false
        var heardEarbuds = true
        /** What plays is media (a song, a video), as a phone or a Mac knows; false for a chime. */
        var media = true
        /** Who the earbuds' broadcast says has them ([HandoffEngine.Seen.holder]); null if unread. */
        var holder: String? = null
        /** The platform knows [holder] is this device (a Mac or a PC); null if it can't tell. */
        var holderIsMe: Boolean? = null
        var linkUp: Boolean? = null
        var audioUp: Boolean? = null
        /** The platform tells a press (a click, a key) from moving the pointer, as a Mac and a PC do. */
        var tellsPresses = false
        var pressedAt = Long.MIN_VALUE / 4
        val engine = HandoffEngine(kind, this, settings)

        override fun take() { did += "take" }
        override fun takeForSound() { did += "for a sound"; take() }
        override fun release() { did += "release"; here = false }
        override fun pause() { did += "pause"; playing = false }
        override fun resume() { did += "resume"; playing = true }
        override fun quiet(on: Boolean) { did += if (on) "quiet" else "unquiet" }
        override fun say(state: Beacon.State?) { did += "say ${state ?: "nothing"}" }

        /** Lets [ms] pass, the platform reporting ten times a second as it does. */
        fun pass(ms: Long, during: () -> Unit = {}) {
            repeat((ms / 100).toInt()) {
                now += 100
                during()
                engine.tick(HandoffEngine.Seen(here, if (heardEarbuds) 100 else null, worn, host, playing, now - touchedAt, callHere, media = playing && media, holder = holder, linkUp = linkUp, audioUp = audioUp, holderIsMe = holderIsMe,
                    sincePressed = if (tellsPresses) now - pressedAt else null), now)
            }
        }
        fun touch() { touchedAt = now }
        /** A click or a key: touching too. */
        fun press() { pressedAt = now; touchedAt = now }
        fun play() { playing = true }
        fun connected() { here = true; engine.takeEnded(true) }
        fun holderSays(state: Beacon.State?, kind: DeviceKind = DeviceKind.PHONE) = engine.heard("other", kind, state, now)
        fun took() = "take" in did
    }

    @Test
    fun `after the garden moves to a new key, what the device says is said again, and nothing when it says nothing`() = with(Device()) {
        engine.sayAgain()
        assertTrue(did.none { it.startsWith("say") })
        here = true
        touch(); play()
        pass(500)
        assertEquals("say BUSY", did.last { it.startsWith("say") })
        val said = did.size
        engine.sayAgain()
        assertEquals(listOf("say BUSY"), did.drop(said))
    }

    @Test
    fun `a song the person just started brings idle earbuds over at once, quietly`() = with(Device()) {
        pass(1_000)
        touch(); play()
        pass(100)
        assertEquals(listOf("quiet"), did.filter { it == "quiet" || it == "take" })
        pass(200)
        assertTrue(took())
        connected()
        pass(200)
        assertTrue("unquiet" in did)
        assertEquals("say BUSY", did.last { it.startsWith("say") })
    }

    @Test
    fun `a notification chiming while the person types never moves them`() = with(Device()) {
        // A Mac, 17 Nov: Jeff was typing, a notification chimed for 0.2 s, and the AirPods came
        // over from the phone that had just gone idle. The chime isn't media, so typing doesn't
        // make it the person's: it would have to keep going, and chimes don't.
        media = false
        pass(1_000)
        touch(); play()
        pass(200)
        playing = false
        pass(2_000)
        assertFalse(took())
    }

    @Test
    fun `a short sound nobody asked for never moves them, a long one does`() {
        with(Device()) {
            pass(60_000) // nobody has touched this device for a minute
            play()
            pass(1_000, during = {})
            playing = false
            pass(1_000)
            assertFalse(took())
            assertEquals(did.count { it == "quiet" }, did.count { it == "unquiet" })
        }
        with(Device()) {
            pass(60_000)
            play()
            pass(1_400)
            assertFalse(took())
            pass(300)
            assertTrue(took())
        }
    }

    @Test
    fun `nothing is taken from a call, or when they are in nobody's ears, or when they are out of reach`() {
        with(Device()) { host = CALL; pass(500); touch(); play(); pass(5_000); assertFalse(took()) }
        with(Device()) { worn = false; pass(500); touch(); play(); pass(5_000); assertFalse(took()) }
        with(Device()) { heardEarbuds = false; pass(500); touch(); play(); pass(5_000); assertFalse(took()) }
    }

    @Test
    fun `the newest play wins over a playing device after a moment, and says so first`() = with(Device()) {
        host = PLAYING
        pass(500, during = { holderSays(Beacon.State.BUSY) })
        touch(); play()
        pass(1_400, during = { holderSays(Beacon.State.BUSY) })
        assertFalse(took())
        pass(300, during = { holderSays(Beacon.State.BUSY) })
        assertTrue(took())
        assertTrue(did.indexOf("say TAKING") in 0 until did.indexOf("take"))
    }

    @Test
    fun `a video that plays when the pointer rests on it doesn't take them from a playing device`() = with(Device()) {
        // mbp, 3 Dec 12:20: Jeff opened YouTube while the 10 Pro played music; a video's preview
        // played under the moving pointer, read as him starting it ("touched 0 s ago"), and the
        // Mac took the AirPods mid-song.
        tellsPresses = true
        host = PLAYING
        pass(500, during = { holderSays(Beacon.State.BUSY) })
        press() // opens the page
        pass(3_000, during = { touch(); holderSays(Beacon.State.BUSY) })
        play() // the preview, the pointer resting on it and moving on
        pass(10_000, during = { touch(); holderSays(Beacon.State.BUSY) })
        assertFalse(took())
        assertFalse("say TAKING" in did)
    }

    @Test
    fun `pressing play still takes them from a playing device, and so does a press a moment after the sound is first seen`() {
        with(Device()) {
            tellsPresses = true
            host = PLAYING
            pass(500, during = { holderSays(Beacon.State.BUSY) })
            press()
            pass(1_200, during = { touch(); holderSays(Beacon.State.BUSY) }) // a video page opening
            play()
            pass(1_400, during = { touch(); holderSays(Beacon.State.BUSY) })
            assertFalse(took())
            pass(300, during = { holderSays(Beacon.State.BUSY) })
            assertTrue(took())
            assertTrue(did.indexOf("say TAKING") in 0 until did.indexOf("take"))
        }
        with(Device()) {
            tellsPresses = true
            host = PLAYING
            pass(500, during = { holderSays(Beacon.State.BUSY) })
            play()
            pass(300, during = { holderSays(Beacon.State.BUSY) })
            press() // seen pressed only at the next look after the sound began
            pass(2_000, during = { holderSays(Beacon.State.BUSY) })
            assertTrue(took())
        }
    }

    @Test
    fun `a press long after the sound began doesn't let it interrupt a playing device`() = with(Device()) {
        // A preview playing, then a click on its menu ("Watch later") while it plays.
        tellsPresses = true
        host = PLAYING
        pass(500, during = { holderSays(Beacon.State.BUSY) })
        play()
        pass(4_000, during = { touch(); holderSays(Beacon.State.BUSY) })
        press()
        pass(5_000, during = { holderSays(Beacon.State.BUSY) })
        assertFalse(took())
    }

    @Test
    fun `a playing device keeps them when the sound here wasn't started by the person, or the setting is off`() {
        with(Device()) {
            host = PLAYING
            pass(60_000, during = { holderSays(Beacon.State.BUSY) })
            play() // a video starting by itself
            pass(5_000, during = { holderSays(Beacon.State.BUSY) })
            assertFalse(took())
        }
        with(Device(settings = Handoff.Settings(takeFromBusy = false))) {
            host = PLAYING
            pass(500, during = { holderSays(Beacon.State.BUSY) })
            touch(); play()
            pass(5_000, during = { holderSays(Beacon.State.BUSY) })
            assertFalse(took())
        }
    }

    @Test
    fun `a device that says it has gone idle is believed before the earbuds catch up`() = with(Device()) {
        // The phone paused a moment ago; the earbuds still say "playing" and will for seconds.
        host = PLAYING
        pass(300, during = { holderSays(Beacon.State.IDLE) })
        touch(); play()
        pass(400, during = { holderSays(Beacon.State.IDLE) })
        assertTrue(took())
        assertFalse("say TAKING" in did)
    }

    @Test
    fun `taken straight back mid-song, a device stops taking from playing devices for a while`() = with(Device()) {
        host = PLAYING
        pass(300, during = { holderSays(Beacon.State.BUSY) })
        touch(); play()
        pass(1_800, during = { holderSays(Beacon.State.BUSY) })
        assertTrue(took())
        connected()
        pass(3_000)
        // The other device plays again and takes them back.
        here = false
        playing = true
        pass(1_000, during = { holderSays(Beacon.State.BUSY) })
        did.clear()
        playing = false
        pass(1_000, during = { holderSays(Beacon.State.BUSY) })
        touch(); play()
        pass(10_000, during = { holderSays(Beacon.State.BUSY) })
        assertFalse(took())
        // Idle earbuds are still taken.
        playing = false
        host = IDLE
        pass(1_000, during = { holderSays(Beacon.State.IDLE) })
        touch(); play()
        pass(500, during = { holderSays(Beacon.State.IDLE) })
        assertTrue(took())
    }

    @Test
    fun `it gives way to a device that says it is taking, and losing them unasked doesn't blast the speakers`() {
        with(Device()) {
            here = true; playing = true
            pass(1_000)
            did.clear()
            pass(300, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.TAKING, now) })
            // Paused at once, but the connection kept until the taker has them: let go first, and
            // the earbuds are free for a moment, when macOS's auto-connect grabs them.
            assertEquals(listOf("pause"), did.filter { it == "pause" || it == "release" || it == "quiet" })
            pass(300, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now) })
            assertEquals(listOf("pause", "release"), did.filter { it == "pause" || it == "release" || it == "quiet" })
        }
        with(Device()) {
            here = true; playing = true
            pass(1_000)
            did.clear()
            here = false // taken without warning
            pass(200)
            assertEquals(listOf("pause", "quiet"), did.filter { it == "pause" || it == "quiet" })
            pass(1_000)
            assertTrue("unquiet" in did)
        }
    }

    @Test
    fun `the device that has them says how busy it is`() = with(Device()) {
        here = true
        touch(); play()
        pass(500)
        assertEquals("say BUSY", did.last())
        playing = false
        pass(500)
        assertEquals("say IDLE", did.last())
        pass(61_000) // untouched and silent for a minute
        assertEquals("say AWAY", did.last())
        here = false
        pass(200)
        assertEquals("say nothing", did.last())
    }

    @Test
    fun `by default they stay on the device that has them while nothing needs them`() = with(Device(DeviceKind.PHONE)) {
        // Jeff, 1 Dec: on a device of the garden they stay put until another needs them (a call,
        // media started there); this phone merely being used is no reason to move them.
        pass(500, during = { holderSays(Beacon.State.AWAY, DeviceKind.MAC) })
        touch()
        pass(5_000, during = { holderSays(Beacon.State.AWAY, DeviceKind.MAC); touch() })
        assertFalse(took())
        // Music started here still takes them.
        touch(); play()
        pass(500, during = { holderSays(Beacon.State.AWAY, DeviceKind.MAC) })
        assertTrue(took())
    }

    @Test
    fun `with nothing playing they follow the device in use, but not back and forth`() = with(Device(settings = Handoff.Settings(follow = true))) {
        pass(500, during = { holderSays(Beacon.State.AWAY) })
        touch()
        pass(300, during = { holderSays(Beacon.State.AWAY); touch() })
        assertTrue(took())
        connected()
        pass(1_000)
        here = false
        did.clear()
        pass(10_000, during = { holderSays(Beacon.State.AWAY); touch() })
        assertFalse(took())
        pass(11_000, during = { holderSays(Beacon.State.AWAY); touch() })
        assertTrue(took())
    }

    @Test
    fun `they never follow away from a device this one can't hear`() = with(Device(DeviceKind.PHONE, settings = Handoff.Settings(follow = true))) {
        // 17 Nov: the PC (which this phone couldn't hear) played the AirPods; the AirPods' own
        // "playing" flag stayed off (Windows doesn't set it); the only member heard was a Mac with
        // a link, saying "away". The phone took them mid-song to follow its own use.
        holder = "f2a706" // the PC, which hasn't told this phone anything
        val linkedMac = { engine.heard("mac linked", DeviceKind.MAC, Beacon.State.AWAY, now, tag = "0cc519") }
        pass(500, during = { linkedMac() })
        touch()
        pass(3_000, during = { linkedMac(); touch() })
        assertFalse(took(), "a holder it can't hear is never free")
        // When the AirPods name the Mac, and it says nobody's using it, they follow as before.
        holder = "0cc519"
        pass(500, during = { linkedMac(); touch() })
        assertTrue(took())
    }

    @Test
    fun `pressing play here still takes them from a device this one can't hear`() = with(Device(DeviceKind.PHONE)) {
        holder = "f2a706"
        pass(500)
        touch(); play()
        // As from a playing device: the person started it, and it lasts.
        pass(1_000, during = { touch() })
        assertFalse(took())
        pass(700, during = { touch() })
        assertTrue(took())
    }

    @Test
    fun `a device learns what the earbuds call it, and says so at once`() = with(Device(DeviceKind.PHONE)) {
        here = true
        holder = "3ca723"
        pass(500)
        val said = did.count { it.startsWith("say") }
        assertTrue(said > 0)
        pass(2_000)
        assertEquals("3ca723", engine.ownTag)
        // Its tag reaches the garden only with what it says: said again now, not at its next change.
        assertTrue(did.count { it.startsWith("say") } > said)
    }

    @Test
    fun `a PC that knows its own address learns its tag from them before their sound comes`() {
        val did = ArrayList<String>()
        val hands = object : HandoffEngine.Hands {
            override fun take() {}
            override fun release() {}
            override fun pause() {}
            override fun quiet(on: Boolean) {}
            override fun say(state: Beacon.State?) { did += "say ${state ?: "nothing"}" }
            override fun note(text: String) { did += text }
        }
        val engine = HandoffEngine(DeviceKind.PC, hands)
        // Linked by a take whose sound never came: they name this PC, and it knows its own address.
        engine.tick(HandoffEngine.Seen(here = false, heardEarbudsAgo = 100, worn = true, hostState = IDLE, playing = false, sinceTouched = 60_000,
            holder = "f2a706", linkUp = true, audioUp = false, outputHere = false, holderIsMe = true), 1_000_000L)
        assertEquals("f2a706", engine.ownTag)
        // One that only might be it learns nothing without its sound.
        val other = HandoffEngine(DeviceKind.PC, hands)
        other.tick(HandoffEngine.Seen(here = false, heardEarbudsAgo = 100, worn = true, hostState = IDLE, playing = false, sinceTouched = 60_000,
            holder = "f2a706", linkUp = true, audioUp = false, outputHere = false), 1_000_000L)
        assertEquals(null, other.ownTag)
    }

    @Test
    fun `a device still linked as they move to another never learns that one's tag`() = with(Device(DeviceKind.PHONE)) {
        here = true
        holder = "3ca723"
        pass(2_500)
        assertEquals("3ca723", engine.ownTag)
        // The PC takes them: it says its tag, and for a few seconds this phone is still linked while they name the PC.
        engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now, tag = "f2a706")
        holder = "f2a706"
        pass(3_000, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now, tag = "f2a706") })
        assertEquals("3ca723", engine.ownTag)
    }

    @Test
    fun `a device the PC takes from never learns its tag, though the PC has said nothing since it last had them`() = with(Device(DeviceKind.PHONE)) {
        here = true
        holder = "3ca723"
        pass(2_500)
        assertEquals("3ca723", engine.ownTag)
        // The PC had them earlier and said so, then fell silent: long past [HandoffEngine.HEARD_FOR].
        engine.heard("pc", DeviceKind.PC, Beacon.State.BUSY, now, tag = "f2a706")
        engine.heard("pc", DeviceKind.PC, null, now)
        pass(60_000)
        // Now it takes them without a word, and this phone stays linked for a few seconds while they name it.
        holder = "f2a706"
        pass(3_000)
        assertEquals("3ca723", engine.ownTag)
    }

    @Test
    fun `a tag another member said last goes to that member alone`() = with(Device(DeviceKind.PHONE)) {
        engine.me = "phone"
        // The 6a once claimed the PC's tag by mistake; then the PC said it.
        engine.heard("6a", DeviceKind.PHONE, Beacon.State.IDLE, now, tag = "f2a706")
        engine.heard("pc", DeviceKind.PC, Beacon.State.BUSY, now, tag = "f2a706")
        engine.heard("6a", DeviceKind.PHONE, Beacon.State.IDLE, now, tag = "3ca723")
        // This phone's own tag is neither: it still learns its own.
        here = true
        holder = "d68f93"
        pass(2_500)
        assertEquals("d68f93", engine.ownTag)
    }

    @Test
    fun `a PC sure of its tag by its address keeps it when another member claims it`() {
        val hands = object : HandoffEngine.Hands {
            override fun take() {}
            override fun release() {}
            override fun pause() {}
            override fun quiet(on: Boolean) {}
            override fun say(state: Beacon.State?) {}
        }
        val engine = HandoffEngine(DeviceKind.PC, hands)
        engine.me = "pc"
        engine.tick(HandoffEngine.Seen(here = false, heardEarbudsAgo = 100, worn = true, hostState = IDLE, playing = false, sinceTouched = 60_000,
            holder = "f2a706", linkUp = true, audioUp = false, outputHere = false, holderIsMe = true), 1_000_000L)
        engine.heard("phone", DeviceKind.PHONE, Beacon.State.IDLE, 1_000_100L, tag = "f2a706")
        assertEquals("f2a706", engine.ownTag)
    }

    @Test
    fun `a Mac leaves them to macOS while another Mac plays them, a phone does not`() {
        with(Device(DeviceKind.MAC)) {
            pass(500, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
            touch(); play()
            pass(5_000, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
            assertFalse(took())
        }
        with(Device(DeviceKind.PHONE)) {
            pass(500, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            touch(); play()
            pass(500, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            assertTrue(took())
        }
    }

    @Test
    fun `a Mac with only a link takes them from the idle Mac the broadcast names`() = with(Device(DeviceKind.MAC)) {
        // The rig, 2 Dec 14:38: both MacBooks listed the AirPods as their output (each had a link),
        // the broadcast named the other one, and this one counted them as here: its own tone never
        // took them.
        here = true
        holder = "256e84"
        val otherMac = { engine.heard("other mac", DeviceKind.MAC, Beacon.State.IDLE, now, tag = "256e84") }
        pass(10_000, during = otherMac)
        play()
        pass(2_500, during = otherMac)
        assertTrue(took(), "its sound takes them from the Mac they play from")
    }

    @Test
    fun `a Mac takes them from an idle Mac, as macOS doesn't`() {
        // The rig, 2 Dec 13:37, 13:42 and 14:19: a 30 s tone on one MacBook never brought the
        // AirPods from the other, idle, MacBook; macOS skipped it ("source activity low").
        with(Device(DeviceKind.MAC)) {
            pass(500, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            play()
            pass(1_000, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            assertFalse(took(), "a short sound doesn't")
            pass(1_000, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            assertTrue(took(), "a sound that lasts does")
        }
    }

    @Test
    fun `a Mac taking them from an idle Mac says so, and the idle Mac lets go at once`() {
        // The rig, 2 Dec 15:07: a MacBook's take connected in 0.9 s, but their broadcast went on
        // naming the idle MacBook, which never let go; the take was given up.
        with(Device(DeviceKind.MAC)) {
            pass(500, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            play()
            pass(3_000, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            assertTrue(took())
            assertTrue("say TAKING" in did, "it says it is taking them")
        }
        with(Device(DeviceKind.MAC)) {
            connected()
            pass(2_000)
            pass(500, during = { engine.heard("mac", DeviceKind.MAC, Beacon.State.TAKING, now) })
            assertTrue("release" in did, "it lets go without waiting for the other to have them")
        }
        // A phone or a PC taking them: let go only once it has them (macOS grabs free earbuds).
        with(Device(DeviceKind.MAC)) {
            connected()
            pass(2_000)
            pass(500, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
            assertFalse("release" in did)
            pass(500, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.BUSY, now) })
            assertTrue("release" in did)
        }
    }

    @Test
    fun `a call here takes them at once, except from another call`() {
        with(Device(DeviceKind.PHONE)) { host = PLAYING; pass(60_000); callHere = true; pass(200); assertTrue(took()) }
        with(Device(DeviceKind.PHONE)) { host = CALL; pass(500); callHere = true; pass(2_000); assertFalse(took()) }
    }

    @Test
    fun `a Mac on a call takes them from an idle phone the AirPods went back to by themselves`() {
        // Jeff, 1 Dec: out of the case, the AirPods reconnected to the 6a (the last device they
        // were with) while his other MacBook was on a Google Meet call, and stayed there: the Mac
        // never said it was on a call.
        with(Device(DeviceKind.MAC)) {
            host = IDLE
            holder = "3ca723"
            pass(1_000, during = { holderSays(Beacon.State.IDLE, DeviceKind.PHONE) })
            assertFalse(took())
            callHere = true
            pass(200, during = { holderSays(Beacon.State.IDLE, DeviceKind.PHONE) })
            assertTrue(took())
        }
        // From another Mac too: macOS leaves the AirPods with an idle Mac through a call on this one.
        with(Device(DeviceKind.MAC)) {
            host = IDLE
            holder = "0cc519"
            callHere = true
            pass(500, during = { holderSays(Beacon.State.IDLE, DeviceKind.MAC) })
            assertTrue(took())
        }
        // From a Mac that's playing them, anything but a call is still macOS's to decide.
        with(Device(DeviceKind.MAC)) {
            host = PLAYING
            holder = "0cc519"
            pass(500, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
            touch(); play()
            pass(3_000, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
            assertFalse(took())
        }
        // But not from a phone the person brought them to by hand during the call: they meant it.
        with(Device(DeviceKind.MAC)) {
            host = IDLE
            holder = "3ca723"
            callHere = true
            pass(2_000, during = { engine.heard("other", DeviceKind.PHONE, Beacon.State.IDLE, now, chosen = true) })
            assertFalse(took())
        }
        // Out of the case with nobody holding them, the device on a call goes first, before a phone
        // that is merely in use.
        with(Device(DeviceKind.MAC)) {
            host = 0
            callHere = true
            pass(3_000)
            assertTrue(took())
        }
    }

    @Test
    fun `asking for them by hand takes them whatever the rules say`() = with(Device()) {
        host = PLAYING
        pass(500)
        engine.takeNow(now)
        assertTrue(took())
    }

    @Test
    fun `when they don't come, the song isn't held again a moment later, but the person can still ask`() = with(Device(DeviceKind.PHONE)) {
        pass(1_000)
        touch(); play()
        pass(300)
        assertEquals(1, did.count { it == "take" })
        // A phone holds the song while it takes them; they never arrive, and the song carries on from the phone.
        playing = false
        engine.takeEnded(false)
        pass(200)
        touch(); play()
        pass(5_000)
        assertEquals(1, did.count { it == "take" }, "no second try straight away")
        assertEquals(did.count { it == "quiet" }, did.count { it == "unquiet" }, "and the song is left to sound")
        engine.takeNow(now)
        assertEquals(2, did.count { it == "take" })
        engine.takeEnded(false)
        // A minute on, a new song tries again.
        playing = false
        pass(HandoffEngine.RETRY_AFTER)
        touch(); play()
        pass(300)
        assertEquals(3, did.count { it == "take" })
    }

    @Test
    fun `a call isn't held off by a take for a sound that failed a moment ago`() = with(Device(DeviceKind.PC)) {
        // The rig, 2 Dec 13:08: a take for the PC's tone failed, and a call on the PC 50 s later
        // never asked for them: the minute after a failed take held it off like another song.
        host = PLAYING
        engine.heard("phone", DeviceKind.PHONE, Beacon.State.IDLE, now)
        pass(1_000)
        touch(); play()
        pass(2_000)
        assertEquals(1, did.count { it == "take" })
        engine.takeEnded(false, "they stayed with another device")
        playing = false
        pass(20_000)
        play(); callHere = true
        pass(2_000)
        assertEquals(2, did.count { it == "take" }, "the call asks for them at once")
    }

    @Test
    fun `a silent call is taken as a call, and a called-off take isn't asked for again on the next tick`() = with(Device(DeviceKind.PC)) {
        // The rig, 2 Dec 13:30: a call on the PC with nobody talking was taken as a take for a
        // sound. The PC found no sound and called it off at once, and core asked again on every
        // tick for 24 s (268 takes).
        host = PLAYING
        val phonePlays = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now) }
        pass(1_000, during = phonePlays)
        callHere = true
        pass(500, during = phonePlays)
        assertEquals(1, did.count { it == "take" })
        assertFalse("for a sound" in did, "a call is a call, with or without sound")
        engine.takeCalledOff("the sound here had stopped")
        pass(1_500, during = phonePlays)
        assertEquals(1, did.count { it == "take" }, "not again on the next tick")
        pass(1_000, during = phonePlays)
        assertEquals(2, did.count { it == "take" }, "but again a moment later")
    }

    @Test
    fun `a leftover link dropping after they left a silent device doesn't hold off its next sound`() = with(Device(DeviceKind.PC)) {
        // The rig, 2 Dec 13:40: the 6a took them from the quiet PC; the PC's leftover link
        // dropped 17 s later and read as them leaving again, and the PC's 30 s tone 4.5 s after
        // that never took them (the aftermath of a loss held it off).
        connected()
        pass(10_000)
        here = false
        holderSays(Beacon.State.BUSY)
        pass(2_000, during = { holderSays(Beacon.State.BUSY) })
        here = true
        pass(15_000, during = { holderSays(Beacon.State.IDLE) })
        here = false
        did.clear()
        pass(4_500, during = { holderSays(Beacon.State.IDLE) })
        play()
        pass(3_000, during = { holderSays(Beacon.State.IDLE) })
        assertTrue(took(), "the PC's own sound takes them")
    }

    @Test
    fun `sound that bursts out just after they leave mid-song doesn't take them back`() = with(Device(DeviceKind.PC)) {
        // The device that took them plays (one that does nothing with them gives them back).
        connected()
        play()
        pass(10_000)
        here = false
        holderSays(Beacon.State.BUSY)
        pass(1_000, during = { holderSays(Beacon.State.BUSY) })
        did.clear()
        // The browser opens its paused output again on the speakers.
        play()
        pass(3_000, during = { holderSays(Beacon.State.BUSY) })
        assertFalse(took())
    }

    @Test
    fun `a failed bring-over ahead of time doesn't make the person's own play wait`() = with(Device(DeviceKind.PC, settings = Handoff.Settings(follow = true))) {
        // A PC, 17 Nov: it tried to bring the AirPods over while Jeff used it (nothing playing),
        // that failed, and his press of play a moment later was told "didn't come" for a minute.
        engine.heard("phone", DeviceKind.PHONE, Beacon.State.AWAY, now)
        pass(1_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.AWAY, now); touch() })
        val follows = did.count { it == "take" }
        assertTrue(follows >= 1, "it brought them over ahead of time")
        engine.takeEnded(false, "no sound output")
        // No second follow straight away...
        pass(25_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.AWAY, now); touch() })
        assertEquals(follows, did.count { it == "take" })
        // ...but pressing play takes them at once.
        touch(); play()
        pass(300, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.AWAY, now) })
        assertEquals(follows + 1, did.count { it == "take" })
    }

    @Test
    fun `a Mac that only has a link to them can't make them look free while another device plays them`() = with(Device(DeviceKind.PHONE)) {
        // AirPods stay linked to every Mac on the account: the one playing says busy, the other away.
        host = PLAYING
        val busyMac = { engine.heard("mac playing", DeviceKind.MAC, Beacon.State.BUSY, now) }
        val linkedMac = { engine.heard("mac linked", DeviceKind.MAC, Beacon.State.AWAY, now) }
        pass(3_000, during = { busyMac(); linkedMac() })
        // This phone is being used, with nothing playing: following would take them. It mustn't.
        touch()
        pass(30_000, during = { busyMac(); linkedMac(); touch() })
        assertFalse(took())
        assertEquals("mac playing" to Beacon.State.BUSY, engine.holding(now))
    }

    @Test
    fun `nor while another device that has them is in use`() = with(Device(DeviceKind.PHONE)) {
        host = IDLE
        pass(3_000, during = { engine.heard("mac in use", DeviceKind.MAC, Beacon.State.IDLE, now); engine.heard("mac linked", DeviceKind.MAC, Beacon.State.AWAY, now) })
        touch()
        pass(30_000, during = { engine.heard("mac in use", DeviceKind.MAC, Beacon.State.IDLE, now); engine.heard("mac linked", DeviceKind.MAC, Beacon.State.AWAY, now); touch() })
        assertFalse(took())
    }

    @Test
    fun `when everyone that has them says nobody is using them, they follow the device in use`() = with(Device(DeviceKind.PHONE, settings = Handoff.Settings(follow = true))) {
        host = IDLE
        pass(3_000, during = { engine.heard("mac a", DeviceKind.MAC, Beacon.State.AWAY, now); engine.heard("mac b", DeviceKind.MAC, Beacon.State.AWAY, now) })
        touch()
        pass(1_000, during = { engine.heard("mac a", DeviceKind.MAC, Beacon.State.AWAY, now); engine.heard("mac b", DeviceKind.MAC, Beacon.State.AWAY, now); touch() })
        assertTrue(took())
    }

    @Test
    fun `a device that gave way doesn't take them straight back while its song winds down`() = with(Device()) {
        // Seen between the 6a and a Mac: the Mac gave way to the phone, then took them back a tenth
        // of a second later, because its own song (paused, but not yet stopped) still counted as a
        // fresh reason to take.
        here = true; touch(); play()
        pass(1_000, during = { touch() })
        did.clear()
        pass(300, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.TAKING, now); playing = true })
        pass(2_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now); playing = true })
        assertTrue("release" in did)
        assertFalse(took())
        // Played again by the person, once the moment has passed, it is a new reason.
        playing = false
        pass(5_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now) })
        touch(); play()
        pass(2_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now) })
        assertTrue(took())
    }

    @Test
    fun `a device in the middle of taking them doesn't give way`() = with(Device(DeviceKind.PHONE)) {
        host = PLAYING
        pass(1_000, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
        touch(); play()
        pass(2_000, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
        assertTrue(took())
        did.clear()
        here = true // their link is up before the take has finished
        pass(500, during = { holderSays(Beacon.State.TAKING, DeviceKind.MAC) })
        assertFalse("release" in did)
    }

    @Test
    fun `a sound just after they left isn't a reason to take them back, even with the person at this device`() {
        // Seen on the Mac: after giving way, Chrome opened its (paused) output again on the
        // speakers, which looks like playing; after 1.5 s that "sound" took the earbuds back.
        with(Device()) {
            here = true; play()
            pass(30_000)
            did.clear()
            pass(300, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.TAKING, now) })
            pass(300, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.IDLE, now) })
            assertTrue("release" in did)
            play()
            pass(3_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.IDLE, now) })
            assertFalse(took())
        }
        // The person typing on this Mac all along (seen too): touching it proves nothing about the sound.
        with(Device()) {
            here = true; play()
            pass(30_000, during = { touch() })
            pass(300, during = { touch(); engine.heard("phone", DeviceKind.PHONE, Beacon.State.TAKING, now) })
            pass(500, during = { touch(); engine.heard("phone", DeviceKind.PHONE, Beacon.State.TAKING, now) })
            play()
            pass(3_000, during = { touch(); engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now) })
            assertFalse(took())
            // Played again later, it is a reason again.
            playing = false
            pass(3_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now) })
            touch(); play()
            pass(2_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.BUSY, now) })
            assertTrue(took())
        }
    }

    @Test
    fun `taking them from a playing device, it says so until it has, then busy while its song comes back`() = with(Device(DeviceKind.PHONE)) {
        host = PLAYING
        pass(1_000, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
        touch(); play()
        pass(2_000, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
        assertTrue(took())
        pass(5_000, during = { playing = false }) // the song is held for the take, which is slow
        assertEquals("say TAKING", did.last { it.startsWith("say") })
        connected()
        pass(500) // here, the song not yet going again
        assertEquals("say BUSY", did.last { it.startsWith("say") })
    }

    @Test
    fun `nobody starts a take while another device is in the middle of one`() = with(Device(DeviceKind.PHONE)) {
        host = PLAYING
        pass(1_000, during = { holderSays(Beacon.State.BUSY, DeviceKind.MAC) })
        touch(); play()
        pass(3_000, during = { touch(); engine.heard("mac b", DeviceKind.MAC, Beacon.State.TAKING, now) })
        assertFalse(took())
    }

    @Test
    fun `giving way, it keeps them if the device taking them never gets them`() = with(Device()) {
        here = true; playing = true
        pass(1_000)
        did.clear()
        pass(11_000, during = { engine.heard("phone", DeviceKind.PHONE, Beacon.State.TAKING, now) })
        assertTrue("pause" in did)
        assertFalse("release" in did)
        // The taker stops saying anything: still here, still not let go.
        pass(2_000)
        assertFalse("release" in did)
        assertTrue(here)
    }

    @Test
    fun `a PC's take has longer, and a device giving way to a PC waits as long`() {
        // The rig's PC, 2 Dec (AMD Bluetooth audio offload): Windows connects the sound 31–36 s
        // after the link, 20 s after it swaps in its offload endpoint, whatever the app asks.
        with(Device(DeviceKind.PC)) {
            pass(1_000)
            touch(); play()
            pass(300)
            assertTrue(took())
            pass(36_000)
            assertFalse("take ended" in engine.last)
            connected()
            assertEquals("Connected", engine.last)
        }
        with(Device(DeviceKind.PC)) {
            pass(1_000)
            touch(); play()
            pass(300)
            assertTrue(took())
            pass(41_000)
            assertNotEquals("Couldn't connect", engine.last)
            pass(2_000)
            assertEquals("Couldn't connect", engine.last)
        }
        with(Device(DeviceKind.PHONE)) {
            here = true; playing = true
            pass(1_000)
            pass(36_000, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
            assertFalse("release" in did)
            assertFalse("resume" in did, "a phone giving way to a PC keeps its song paused while Windows connects")
            pass(500, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.BUSY, now) })
            assertTrue("release" in did)
        }
    }

    @Test
    fun `a PC's take whose earbuds come late waits for their sound from when they come, up to a minute`() {
        // The rig, 2 Dec 14:47: the earbuds dropped the PC's new link and came back 13.5 s into
        // its take; Windows brought their sound up 30 s after that, 5 s after the take gave up.
        val pcTakes = { device: Device ->
            with(device) {
                pass(1_000)
                touch(); play()
                pass(300)
                assertTrue(took())
                linkUp = true; audioUp = false
            }
        }
        val named = { device: Device -> with(device) { holder = "f2a706"; holderIsMe = true } }
        with(Device(DeviceKind.PC)) {
            pcTakes(this)
            pass(13_000)
            named(this)
            pass(30_000)
            assertNotEquals("Couldn't connect", engine.last, "43 s in, 30 s after they came")
            pass(9_000)
            assertEquals("Couldn't connect", engine.last, "38 s after they came")
        }
        with(Device(DeviceKind.PC)) {
            pcTakes(this)
            pass(30_000)
            named(this)
            pass(29_000)
            assertNotEquals("Couldn't connect", engine.last)
            pass(2_000)
            assertEquals("Couldn't connect", engine.last, "a minute at most")
        }
        with(Device(DeviceKind.PC)) {
            pcTakes(this)
            named(this)
            pass(41_000)
            assertNotEquals("Couldn't connect", engine.last)
            pass(2_000)
            assertEquals("Couldn't connect", engine.last, "named at once: the usual 42 s")
        }
        // A phone giving way waits while the PC still says it's taking, and not once it has gone quiet.
        with(Device(DeviceKind.PHONE)) {
            here = true; playing = true
            pass(1_000)
            pass(55_000, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
            assertFalse("resume" in did)
            pass(500, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.BUSY, now) })
            assertTrue("release" in did)
        }
        with(Device(DeviceKind.PHONE)) {
            here = true; playing = true
            pass(1_000)
            pass(42_000, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
            pass(5_000)
            assertTrue("resume" in did, "a PC that has stopped saying it's taking has given up")
            assertFalse("release" in did)
        }
    }

    @Test
    fun `a PC whose link they don't take from a phone says it is taking them, and an idle phone lets go at once`() {
        // The rig, 2 Dec 17:31: the 6a's hands-free came up as the PC began its take; the earbuds
        // stayed with the idle 6a 28 s after the PC's link, and the take took 41 s.
        val pcTakesFrom = { device: Device, kind: DeviceKind, tag: String ->
            with(device) {
                holder = tag; holderIsMe = false; linkUp = false
                val holderIdle = { engine.heard("holder", kind, Beacon.State.IDLE, now, tag = tag) }
                pass(1_000, during = holderIdle)
                touch(); play()
                pass(2_000, during = holderIdle)
                assertTrue(took())
                assertFalse("say TAKING" in did, "from an idle device, not said at first")
                holderIdle
            }
        }
        with(Device(DeviceKind.PC)) {
            val phoneIdle = pcTakesFrom(this, DeviceKind.PHONE, "3ca723")
            pass(3_000, during = phoneIdle)
            linkUp = true
            pass(4_900, during = phoneIdle)
            assertFalse("say TAKING" in did, "counted from its link, not the take")
            pass(300, during = phoneIdle)
            assertTrue("say TAKING" in did, "their broadcast still names the phone 5 s after the link")
        }
        // Named this PC by then: nothing to say.
        with(Device(DeviceKind.PC)) {
            val phoneIdle = pcTakesFrom(this, DeviceKind.PHONE, "3ca723")
            linkUp = true
            pass(2_000, during = phoneIdle)
            holder = "f2a706"; holderIsMe = true
            pass(10_000, during = phoneIdle)
            assertFalse("say TAKING" in did)
        }
        // From a Mac: the earbuds leave it for the PC's link by themselves.
        with(Device(DeviceKind.PC)) {
            val macIdle = pcTakesFrom(this, DeviceKind.MAC, "256e84")
            linkUp = true
            pass(20_000, during = macIdle)
            assertFalse("say TAKING" in did)
        }
        // The phone: idle, it lets go as soon as the PC says so.
        with(Device(DeviceKind.PHONE)) {
            here = true
            pass(1_000)
            pass(300, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
            assertTrue("release" in did)
            assertFalse("pause" in did)
        }
        // Playing, it pauses, and lets go only once the PC has them.
        with(Device(DeviceKind.PHONE)) {
            here = true; playing = true
            pass(1_000)
            pass(5_000, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
            assertTrue("pause" in did)
            assertFalse("release" in did)
        }
        // On a call it doesn't give way at all (a device on a call never does).
        with(Device(DeviceKind.PHONE)) {
            here = true; callHere = true
            pass(1_000)
            pass(5_000, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
            assertFalse("release" in did)
        }
    }

    @Test
    fun `a flicker of here during its own take isn't them being taken mid-song`() = with(Device(DeviceKind.PC)) {
        // The rig, 2 Dec 15:15: during a PC's take, its leftover endpoint and one broadcast naming
        // it read as here for half a second, then as them leaving while its sound played.
        pass(1_000)
        touch(); play()
        pass(300)
        assertTrue(took())
        pass(10_000)
        here = true
        pass(500)
        here = false
        pass(2_000)
        assertFalse("pause" in did, "its own sound plays on")
        assertTrue(playing)
    }

    @Test
    fun `a call the earbuds report is believed unless the device they're with says it isn't on one`() {
        // The rig, 2 Dec: WhatsApp for Mac brings their hands-free sound up for anything that plays,
        // so the other MacBook's test tones read as a call, and the PC never took them.
        val mac = { call: Boolean? -> { engine: HandoffEngine, now: Long -> engine.heard("mac", DeviceKind.MAC, Beacon.State.BUSY, now, call = call) } }
        with(Device(DeviceKind.PC)) {
            host = CALL
            val says = mac(false)
            pass(500, during = { says(engine, now) })
            touch(); play()
            pass(3_000, during = { says(engine, now); touch() })
            assertTrue(took(), "a Mac that says it isn't on a call is only playing")
        }
        for (call in listOf(true, null)) with(Device(DeviceKind.PC)) {
            host = CALL
            val says = mac(call)
            pass(500, during = { says(engine, now) })
            touch(); play()
            pass(3_000, during = { says(engine, now); touch() })
            assertFalse(took(), "call = $call")
        }
    }

    @Test
    fun `a device holding them for a call says so, and not for a song`() = with(Device()) {
        here = true
        touch(); play()
        pass(500)
        assertFalse(engine.onCall)
        callHere = true
        pass(500)
        assertTrue(engine.onCall)
        callHere = false
        pass(500)
        assertFalse(engine.onCall)
    }

    @Test
    fun `a take called off because its sound had stopped doesn't hold off the next one`() = with(Device(DeviceKind.PC)) {
        // The rig, 2 Dec: a PC began a take a second after its sound stopped; with the take called
        // off, the next sound must still take them at once.
        pass(60_000)
        play()
        pass(1_700)
        assertEquals(1, did.count { it == "take" })
        engine.takeCalledOff("the sound here had stopped before the take began")
        playing = false
        pass(1_000)
        play()
        pass(1_700)
        assertEquals(2, did.count { it == "take" })
    }

    @Test
    fun `a device on a call never gives way to another device taking them`() = with(Device(DeviceKind.PHONE)) {
        // The rig, 2 Dec: the 6a, on a call, gave them to a PC whose take was failing, three times in 6 s.
        here = true
        callHere = true
        touch()
        pass(1_000)
        pass(6_000, during = { engine.heard("pc", DeviceKind.PC, Beacon.State.TAKING, now) })
        assertFalse("release" in did)
        assertFalse("pause" in did)
    }
}
