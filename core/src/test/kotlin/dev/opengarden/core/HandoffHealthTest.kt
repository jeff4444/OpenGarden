package dev.opengarden.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The self-checks that run beside the hand-off rules (see [HandoffEngine], [HealthCheck]). */
class HandoffHealthTest {
    private val NONE = 0x00
    private val IDLE = 0x04
    private val PLAYING = 0x05

    private class Clock(var now: Long = 1_000_000L)

    /**
     * One device, with time under the test's control (shared, in a [World]). Everything the engine
     * asks for is written down; what it says is passed to the other devices of its world, once a
     * look, as the garden's channel repeats it.
     */
    private inner class Device(
        val id: String,
        val kind: DeviceKind = DeviceKind.PHONE,
        val clock: Clock = Clock(),
        settings: Handoff.Settings = Handoff.Settings(),
        /** How the earbuds name this device when it has them. */
        val tag: String = id.hashCode().toString(16).padStart(6, '0').takeLast(6),
    ) : HandoffEngine.Hands {
        val did = ArrayList<String>()
        var here = false
        var worn = true
        var host = IDLE
        var playing = false
        var media = true
        var touchedAt = 0L
        var callHere = false
        var heard = true
        var holder: String? = null
        var linkUp: Boolean? = null
        var audioUp: Boolean? = null
        var outputHere: Boolean? = null
        var controlUp: Boolean? = null
        var quieted: Boolean? = null
        var holderIsMe: Boolean? = null
        var trouble: Trouble? = null
        var saying: Beacon.State? = null
        val others = ArrayList<Device>()
        val engine = HandoffEngine(kind, this, settings).also { it.me = id }
        val now get() = clock.now

        override fun take() { did += "take" }
        override fun release() { did += "release"; here = false }
        override fun pause() { did += "pause"; playing = false }
        override fun quiet(on: Boolean) {
            did += if (on) "quiet" else "unquiet"
            if (quieted != null) quieted = on
        }
        override fun say(state: Beacon.State?) {
            did += "say ${state ?: "nothing"}"
            saying = state
            if (state == null) others.forEach { it.engine.heard(id, kind, null, now) }
        }
        override fun repair(what: Repair) { did += "repair $what" }
        override fun resume() { did += "resume"; playing = true }
        val notes = ArrayList<String>()
        override fun note(text: String) { notes += text }
        override fun trouble(trouble: Trouble?) {
            this.trouble = trouble
            did += "trouble ${trouble?.kind ?: "none"}"
        }

        /** What this device says, to the others, as the channel repeats it each second. */
        fun relay() {
            saying?.let { state -> others.forEach { it.engine.heard(id, kind, state, now, engine.ownTag, engine.chosen) } }
        }

        fun look() = engine.tick(
            HandoffEngine.Seen(
                here, if (heard) 100 else null, worn, host, playing, now - touchedAt, callHere, media = playing && media, holder = holder,
                linkUp = linkUp, audioUp = audioUp, outputHere = outputHere, controlUp = controlUp, quieted = quieted, holderIsMe = holderIsMe,
            ),
            now,
        )

        /** Lets [ms] pass, the platform reporting ten times a second. */
        fun pass(ms: Long, during: () -> Unit = {}) {
            repeat((ms / 100).toInt()) {
                clock.now += 100
                during()
                look()
            }
        }

        fun touch() { touchedAt = now }
        fun play() { playing = true }
        fun connected() {
            here = true
            engine.takeEnded(true)
        }
        fun took() = did.count { it == "take" }
        fun repairs(what: Repair) = did.count { it == "repair $what" }
        fun lastSay() = did.last { it.startsWith("say") }
        fun says(member: String, state: Beacon.State?, kind: DeviceKind = DeviceKind.MAC, tag: String? = null, chosen: Boolean? = null) =
            engine.heard(member, kind, state, now, tag, chosen)
    }

    /** Devices sharing a clock and a garden: each hears what the others say. */
    private inner class World(vararg val devices: Device) {
        init {
            devices.forEach { d -> d.others += devices.filter { it !== d } }
        }

        fun pass(ms: Long, during: () -> Unit = {}) {
            val clock = devices.first().clock
            repeat((ms / 100).toInt()) {
                clock.now += 100
                during()
                devices.forEach { it.relay() }
                devices.forEach { it.look() }
            }
        }

        /** The earbuds connect to [device]: it has them, and their broadcast says so to everyone. */
        fun connect(device: Device) {
            devices.forEach {
                it.host = IDLE
                it.holder = device.tag
                it.holderIsMe = null
            }
            device.connected()
        }

        fun takes() = devices.sumOf { it.took() }
    }

    // ---- 2. Worn, and no device has them ----

    @Test
    fun `worn with no device holding them, a lone phone in a pocket connects them`() = with(Device("phone-1")) {
        // 1 Dec 2026, a 10 Pro: AirPods out of the case and in the ears, connected to nothing, nothing
        // playing. No rule ever connected them: following needs a holder that says "away".
        host = NONE
        worn = false
        pass(60_000) // the person last touched the phone a minute ago
        worn = true
        pass(2_500)
        assertEquals(0, took(), "never at once: they may be on their way to a device by themselves")
        pass(6_000)
        assertEquals(1, took())
        assertTrue(did.indexOf("say TAKING") in 0 until did.indexOf("take"), "says it is taking them first, so no other device does")
    }

    @Test
    fun `worn with no device holding them, exactly one device connects them, the one in use first`() {
        Clock().let { clock ->
            val phone = Device("phone-1", clock = clock)
            val mac = Device("mac-1", DeviceKind.MAC, clock = clock)
            with(World(phone, mac)) {
                listOf(phone, mac).forEach { it.host = NONE }
                pass(12_000)
                assertEquals(1, takes(), "exactly one")
                assertEquals(1, phone.took(), "with nobody using anything, a phone goes first")
                connect(phone)
                pass(30_000)
                assertEquals(1, takes())
            }
        }
        val clock = Clock()
        val phone = Device("phone-1", clock = clock)
        val mac = Device("mac-1", DeviceKind.MAC, clock = clock)
        with(World(phone, mac)) {
            listOf(phone, mac).forEach { it.host = NONE }
            pass(1_000)
            // The person is at the Mac.
            pass(9_000, during = { mac.touch() })
            assertEquals(1, takes(), "exactly one")
            assertEquals(1, mac.took(), "the device in use goes first")
            connect(mac)
            pass(30_000, during = { mac.touch() })
            assertEquals(1, takes(), "and once it has them, nobody else tries")
        }
    }

    @Test
    fun `a device that failed to connect free earbuds leaves the next turn to another`() {
        val clock = Clock()
        val phone = Device("phone-1", clock = clock)
        val mac = Device("mac-1", DeviceKind.MAC, clock = clock)
        with(World(phone, mac)) {
            listOf(phone, mac).forEach { it.host = NONE }
            pass(9_000)
            assertEquals(1, phone.took())
            phone.engine.takeEnded(false, "no answer")
            pass(12_000)
            assertEquals(1, mac.took(), "its turn came once the phone stopped saying it was taking them")
        }
    }

    @Test
    fun `free earbuds aren't connected when the setting is off, or by a device the person just sent them away from`() {
        with(Device("phone-1", settings = Handoff.Settings(connectWhenFree = false))) {
            host = NONE
            pass(30_000)
            assertEquals(0, took())
        }
        with(Device("phone-1")) {
            here = true
            pass(1_000)
            engine.releaseNow(now)
            host = NONE
            pass(60_000)
            assertEquals(0, took())
        }
    }

    @Test
    fun `a bud out of the case seen by two phones, one connects, the other stands down, and takes its turn if the first fails`() {
        // 25 Nov, the 6a's log: both phones saw a bud leave the case and both connected at once
        // ("a bud left the case, and they aren't with another device: connecting"); the AirPods went
        // to whichever won, and the other was left with a link and no sound.
        val clock = Clock()
        val sixA = Device("6a-0001", clock = clock)
        val tenPro = Device("10pro-02", clock = clock)
        with(World(sixA, tenPro)) {
            devices.forEach { it.host = NONE; it.worn = false }
            pass(60_000)
            devices.forEach { it.engine.outOfCase(clock.now) }
            pass(12_000)
            assertEquals(1, takes(), "exactly one")
            val first = devices.first { it.took() == 1 }
            val other = devices.first { it !== first }
            assertTrue(other.notes.any { it.contains("standing down") }, "the other says it stood down")
            assertTrue(first.notes.any { it.contains("this device's turn") })
            first.engine.takeEnded(false, "no answer")
            pass(12_000)
            assertEquals(1, other.took(), "the next in turn tries")
            connect(other)
            pass(3_000)
            assertTrue(first.notes.any { it.contains("they went to") }, "and where they went is noted")
            pass(60_000)
            assertEquals(2, takes())
        }
    }

    @Test
    fun `out of the case and not worn, nothing is connected once the moment has passed`() = with(Device("phone-1")) {
        host = NONE; worn = false
        pass(10_000)
        engine.outOfCase(now - HandoffEngine.OUT_OF_CASE_FOR - 1_000)
        pass(30_000)
        assertEquals(0, took())
    }

    @Test
    fun `a device that learnt another's name for itself forgets it when that device says it`() = with(Device("6a-0001")) {
        // The 6a's log: "earbuds say host 0c (this device)" while the 10 Pro said it was playing.
        here = true; holder = "8a0c11"
        pass(2_500)
        assertEquals("8a0c11", engine.ownTag, "learnt it, with a platform that can't tell link from sound")
        here = false
        pass(1_000)
        says("10pro-02", Beacon.State.BUSY, DeviceKind.PHONE, tag = "8a0c11")
        assertNull(engine.ownTag)
    }

    // ---- 3. The holder is real ----

    @Test
    fun `counted as here while the broadcast names another device, it stops claiming them, and a sound here still takes them`() = with(Device("phone-1")) {
        here = true
        holder = "3ca723"
        audioUp = true
        outputHere = true
        pass(2_500)
        assertEquals("3ca723", engine.ownTag)
        // The Mac took their sound; this phone kept only a link.
        holder = "0cc519"
        audioUp = false
        outputHere = false
        pass(2_000, during = { says("mac-1", Beacon.State.BUSY, tag = "0cc519") })
        assertFalse(lastSay() == "say nothing")
        assertEquals(0, repairs(Repair.AUDIO), "their sound is the Mac's: not this phone's to connect")
        pass(1_500, during = { says("mac-1", Beacon.State.BUSY, tag = "0cc519") })
        assertEquals("say nothing", lastSay())
        // Before, "here" meant the rules never took them for a sound: it does now.
        pass(6_000, during = { says("mac-1", Beacon.State.BUSY, tag = "0cc519") })
        touch(); play()
        pass(2_000, during = { says("mac-1", Beacon.State.BUSY, tag = "0cc519"); touch() })
        assertEquals(1, took())
        assertEquals(0, repairs(Repair.AUDIO))
    }

    @Test
    fun `a device with only a link never learns the other device's name as its own`() = with(Device("phone-1")) {
        here = true
        audioUp = false
        outputHere = false
        holder = "0cc519"
        pass(5_000)
        assertNull(engine.ownTag)
    }

    @Test
    fun `named by the broadcast though not connected as far as the platform knows, it counts them as here`() = with(Device("mac-1", DeviceKind.MAC)) {
        holder = tag
        holderIsMe = true
        pass(2_500)
        assertFalse(did.any { it == "say IDLE" || it == "say AWAY" })
        pass(1_000)
        assertTrue(did.any { it == "say IDLE" || it == "say AWAY" })
    }

    // ---- 1. Connected means fully connected ----

    @Test
    fun `here and worn with the link up but no sound, it connects their sound, backing off, then says so`() = with(Device("phone-1")) {
        // The phone took their sound down with both buds in the case; they went in, and nothing
        // brought it back (the island showed, the sound never came).
        here = true; linkUp = true; controlUp = true; audioUp = false; outputHere = false
        pass(3_500)
        assertEquals(0, repairs(Repair.AUDIO), "never at once")
        pass(1_000)
        assertEquals(1, repairs(Repair.AUDIO))
        pass(9_000)
        assertEquals(1, repairs(Repair.AUDIO), "then waits")
        pass(1_500)
        assertEquals(2, repairs(Repair.AUDIO))
        pass(30_000)
        assertEquals(3, repairs(Repair.AUDIO))
        assertNull(trouble)
        pass(60_000)
        assertEquals(3, repairs(Repair.AUDIO), "a few tries at most")
        assertEquals(Trouble.Kind.NOT_PLAYING_HERE, trouble?.kind, "then the person is told")
        assertEquals("Your AirPods are connected but not playing here", trouble?.title(DeviceKind.PHONE))
        audioUp = true; outputHere = true
        pass(2_000)
        assertNull(trouble, "and untold once it's right")
    }

    @Test
    fun `nothing is connected for earbuds out of the ears, left alone, or whose sound is another device's`() {
        with(Device("phone-1")) { here = true; linkUp = true; audioUp = false; worn = false; pass(30_000); assertEquals(0, repairs(Repair.AUDIO)) }
        with(Device("phone-1")) { here = true; linkUp = true; audioUp = false; heard = false; pass(30_000); assertEquals(0, repairs(Repair.AUDIO)) }
        with(Device("phone-1")) {
            here = true; linkUp = true; audioUp = false
            pass(30_000, during = { says("mac-1", Beacon.State.BUSY) })
            assertEquals(0, repairs(Repair.AUDIO))
        }
    }

    @Test
    fun `a moment's gap is never acted on, and a long one only once in its first wait`() = with(Device("phone-1")) {
        here = true; linkUp = true; audioUp = true; outputHere = true
        pass(5_000)
        audioUp = false
        pass(2_000)
        audioUp = true
        pass(5_000)
        assertEquals(0, repairs(Repair.AUDIO))
        // Flickering for a minute: on, off, on...
        var flip = 0
        pass(60_000, during = { flip++; audioUp = (flip / 3) % 2 == 0 })
        assertTrue(repairs(Repair.AUDIO) <= 3, "at most one try per wait, however it flickers")
    }

    @Test
    fun `counted as connected with the link down, the stale connection is dropped, and worn free earbuds come back here`() = with(Device("phone-1")) {
        here = true; linkUp = true; audioUp = true; outputHere = true; controlUp = true; holder = tag
        pass(3_000)
        // The link dropped without a word (the control channel's socket still looks open).
        linkUp = false; audioUp = false; outputHere = false; host = NONE; holder = null
        pass(2_500)
        assertEquals(0, repairs(Repair.FORGET))
        pass(1_000)
        assertEquals(1, repairs(Repair.FORGET))
        here = false // the platform dropped it
        pass(7_000)
        assertEquals(1, took(), "it had them last: its turn comes before anyone else's")
    }

    @Test
    fun `just after they came, their sound connected but not the output is made the output, and later left to the person`() = with(Device("phone-1")) {
        here = true; linkUp = true; audioUp = true; outputHere = false
        pass(2_500)
        assertEquals(0, repairs(Repair.ROUTE))
        pass(1_000)
        assertEquals(1, repairs(Repair.ROUTE))
        outputHere = true
        pass(HandoffEngine.ROUTE_WINDOW)
        // The person chose the speaker on purpose, long after.
        outputHere = false
        pass(20_000)
        assertEquals(1, repairs(Repair.ROUTE))
    }

    @Test
    fun `the link up without the AirPods' control channel, it is opened`() = with(Device("phone-1")) {
        here = true; linkUp = true; audioUp = true; outputHere = true; controlUp = false
        pass(4_500)
        assertEquals(0, repairs(Repair.CONTROL))
        pass(1_000)
        assertEquals(1, repairs(Repair.CONTROL))
        controlUp = true
        pass(60_000)
        assertEquals(1, repairs(Repair.CONTROL))
    }

    // ---- 4. The right device has them ----

    @Test
    fun `taken mid-song by a device that then does nothing, the one that was playing takes them back and plays on`() = with(Device("phone-1")) {
        here = true; holder = tag
        touch(); play()
        pass(2_000)
        // The Mac grabbed them on waking, without a word first, and is idle.
        here = false; holder = "0cc519"
        pass(2_000, during = { says("mac-1", Beacon.State.IDLE, tag = "0cc519") })
        assertTrue("pause" in did, "paused at once, as before")
        assertEquals(0, took(), "not at once")
        pass(1_500, during = { says("mac-1", Beacon.State.IDLE, tag = "0cc519") })
        assertEquals(1, took())
        assertTrue(did.indexOf("say TAKING") in 0 until did.lastIndexOf("take"))
        connected()
        assertTrue("resume" in did, "and what was paused plays on")
    }

    @Test
    fun `not taken back from a device the person chose, or one that plays, or after being taken straight back`() {
        with(Device("phone-1")) {
            here = true; play(); pass(2_000)
            here = false; holder = "0cc519"
            pass(10_000, during = { says("mac-1", Beacon.State.IDLE, tag = "0cc519", chosen = true) })
            assertEquals(0, took(), "chose it by hand")
        }
        with(Device("phone-1")) {
            here = true; play(); pass(2_000)
            here = false; holder = "0cc519"; host = PLAYING
            pass(10_000, during = { says("mac-1", Beacon.State.BUSY, tag = "0cc519") })
            assertEquals(0, took(), "it's playing")
        }
        with(Device("phone-1")) {
            // This phone took them from the playing Mac, and the Mac took them straight back.
            host = PLAYING; holder = "0cc519"
            pass(1_000, during = { says("mac-1", Beacon.State.BUSY, tag = "0cc519") })
            touch(); play()
            pass(2_000, during = { says("mac-1", Beacon.State.BUSY, tag = "0cc519") })
            assertEquals(1, took())
            connected(); holder = tag; host = PLAYING
            pass(2_000)
            here = false; holder = "0cc519"; host = IDLE; playing = true
            pass(20_000, during = { says("mac-1", Beacon.State.IDLE, tag = "0cc519") })
            assertEquals(1, took(), "the overrule: the person meant it")
        }
    }

    @Test
    fun `taken back once, not again and again`() = with(Device("phone-1")) {
        here = true; holder = tag; play()
        pass(2_000)
        repeat(4) {
            here = false; holder = "0cc519"; playing = true
            pass(5_000, during = { says("mac-1", Beacon.State.IDLE, tag = "0cc519") })
            if ("take" in did) {
                connected(); holder = tag
                pass(1_000)
            }
        }
        assertEquals(1, took(), "taken back from the same device mid-song again: the person meant it")
    }

    // ---- 5. Every take is checked ----

    @Test
    fun `a take that says it worked but the broadcast never names this device is tried once more, then given up`() = with(Device("mac-1", DeviceKind.MAC)) {
        holder = "f2a706"; holderIsMe = false // a device that isn't in the garden
        pass(1_000)
        touch(); play()
        pass(2_000, during = { touch() })
        assertEquals(1, took())
        connected() // "it worked"; the broadcast still names the other device
        pass(5_500)
        assertEquals(1, took())
        pass(1_000)
        assertEquals(2, took(), "tried once more")
        connected()
        pass(7_000)
        assertEquals(2, took(), "then not again")
        assertEquals(Trouble.Kind.NOT_CONNECTED, trouble?.kind)
        assertEquals("Couldn't connect your AirPods to this Mac", trouble?.title(DeviceKind.MAC))
        // The person asks to try again.
        engine.tryAgain(now)
        assertNull(trouble)
        assertEquals(3, took())
    }

    @Test
    fun `a take that landed is believed`() = with(Device("phone-1")) {
        host = NONE
        pass(1_000)
        touch(); play()
        pass(500)
        assertEquals(1, took())
        connected(); holder = tag; host = PLAYING; audioUp = true; outputHere = true
        pass(20_000)
        assertEquals(1, took())
        assertNull(trouble)
    }

    @Test
    fun `a take for a sound that fails is told, and untold once they're here`() = with(Device("phone-1")) {
        host = NONE
        pass(1_000)
        touch(); play()
        pass(500)
        engine.takeEnded(false, "no answer")
        assertEquals(Trouble.Kind.NOT_CONNECTED, trouble?.kind)
        connected()
        pass(500)
        assertNull(trouble)
    }

    // ---- 6. No stuck states ----

    @Test
    fun `speakers left silent with nothing to wait for are let sound`() = with(Device("mac-1", DeviceKind.MAC)) {
        quieted = false
        pass(1_000)
        quieted = true // left so: the app went away mid-take, say
        pass(3_500)
        assertFalse("unquiet" in did)
        pass(1_000)
        assertEquals(1, did.count { it == "unquiet" })
        pass(30_000)
        assertEquals(1, did.count { it == "unquiet" })
    }

    @Test
    fun `a device that says it is taking them for longer than any take is no longer waited on`() = with(Device("mac-1", DeviceKind.MAC)) {
        pass(1_000, during = { says("phone-1", Beacon.State.TAKING, DeviceKind.PHONE) })
        touch(); play()
        pass(5_000, during = { says("phone-1", Beacon.State.TAKING, DeviceKind.PHONE); touch() })
        assertEquals(0, took())
        pass(15_000, during = { says("phone-1", Beacon.State.TAKING, DeviceKind.PHONE); touch() })
        assertEquals(1, took())
    }

    @Test
    fun `nor given way to again and again`() = with(Device("mac-1", DeviceKind.MAC)) {
        here = true; play()
        pass(1_000)
        pass(40_000, during = { says("phone-1", Beacon.State.TAKING, DeviceKind.PHONE); playing = true })
        assertTrue(did.count { it == "pause" } <= 3, "gave way ${did.count { it == "pause" }} times")
    }

    @Test
    fun `a song paused to give way plays on when the other device never takes them`() = with(Device("mac-1", DeviceKind.MAC)) {
        here = true; play()
        pass(1_000)
        pass(11_000, during = { says("phone-1", Beacon.State.TAKING, DeviceKind.PHONE) })
        assertTrue("pause" in did)
        assertTrue("resume" in did)
        assertFalse("release" in did)
    }

    @Test
    fun `speakers silent since they left, while something keeps playing, sound again after a while`() = with(Device("mac-1", DeviceKind.MAC)) {
        here = true; play()
        pass(1_000)
        here = false
        pass(1_000, during = { playing = true }) // the pause didn't take
        assertTrue("quiet" in did)
        assertFalse("unquiet" in did)
        pass(20_000, during = { playing = true })
        assertTrue("unquiet" in did)
    }

    @Test
    fun `when the clock goes back, nothing waits for the old time`() = with(Device("phone-1")) {
        pass(1_000)
        touch(); play()
        pass(300)
        assertEquals(1, took())
        playing = false
        engine.takeEnded(false)
        pass(1_000)
        clock.now -= 3_600_000 // an hour back
        pass(1_000)
        touch(); play()
        pass(300)
        assertEquals(2, took())
    }

    @Test
    fun `asking for them by hand says so, so the device that has them doesn't take them back`() = with(Device("mac-1", DeviceKind.MAC)) {
        engine.takeNow(now)
        assertEquals(1, took())
        assertTrue("say TAKING" in did)
        connected(); holder = tag; holderIsMe = true
        pass(500)
        assertTrue(engine.chosen)
        here = false
        pass(500)
        assertFalse(engine.chosen)
    }

    @Test
    fun `a check waits, tries with growing waits, gives up, and forgives`() {
        val check = HealthCheck(listOf(1_000L, 2_000L))
        var now = 0L
        fun run(bad: Boolean?, ms: Long): List<HealthCheck.Step> = (1..ms / 100).map { now += 100; check.step(bad, now, 500) }.filter { it != HealthCheck.Step.NONE }
        assertEquals(listOf(HealthCheck.Step.ACT, HealthCheck.Step.ACT), run(true, 1_600))
        assertEquals(listOf(HealthCheck.Step.GIVE_UP), run(true, 3_000))
        assertEquals(emptyList(), run(true, 10_000))
        assertEquals(listOf(HealthCheck.Step.FIXED), run(false, 2_000))
        assertEquals(emptyList(), run(false, HealthCheck.FORGIVE_AFTER))
        assertEquals(listOf(HealthCheck.Step.ACT), run(true, 600))
    }

    @Test
    fun `a failed take's leftover link is let go once nothing plays here, not filled with sound`() = with(Device("pc-1", DeviceKind.PC)) {
        // The rig, 2 Dec: a PC's take for a sound linked them but got no sound output. 4 s after it
        // gave up, the check connected their sound, though the PC's sound was over and a Mac was
        // playing, and the Mac never got them back.
        pass(60_000)
        play()
        pass(2_000)
        assertEquals(1, took())
        here = true; linkUp = true; audioUp = false; outputHere = false
        playing = false
        engine.takeEnded(false, "no sound output appeared")
        pass(10_000)
        assertEquals(0, repairs(Repair.AUDIO))
        assertTrue("release" in did)
    }

    @Test
    fun `a failed take's link still gets its sound while the sound here goes on`() = with(Device("pc-1", DeviceKind.PC)) {
        pass(60_000)
        play()
        pass(2_000)
        here = true; linkUp = true; audioUp = false; outputHere = false
        engine.takeEnded(false, "no sound output appeared")
        pass(10_000)
        assertTrue(repairs(Repair.AUDIO) >= 1, "$did\n${notes.joinToString("\n")}")
        assertFalse("release" in did)
    }
}
