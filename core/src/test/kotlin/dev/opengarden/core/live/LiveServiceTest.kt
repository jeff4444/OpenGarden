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

package dev.opengarden.core.live

import dev.opengarden.core.activity.follow
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Invite
import dev.opengarden.core.Member
import dev.opengarden.core.base64UrlToBytes
import dev.opengarden.core.live.LiveChannel.Companion.Flags
import dev.opengarden.core.live.LiveChannel.Companion.Track
import dev.opengarden.core.pages.Proxy
import dev.opengarden.core.pages.TestDevice
import dev.opengarden.core.pages.await
import dev.opengarden.core.pages.eventually
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Live sessions between real members on this machine's loopback: a Mac watching a phone. The
 * platforms are made up (LiveFakes.kt) but use real [LiveChannel]s; the links, the messages on
 * channel 17 and the sessions' connections are the real thing.
 */
class LiveServiceTest {
    private val closing = ArrayList<Closeable>()
    private val homes = ArrayList<TestDevice>()

    @AfterTest
    fun stop() {
        closing.reversed().forEach { runCatching { it.close() } }
        homes.forEach { it.home.deleteRecursively() }
    }

    private val phoneOffers = Offer(
        sends = setOf(Kind.SCREEN, Kind.APP),
        shows = setOf(Kind.COMPUTER),
        displays = listOf(Display(Request.MAIN_DISPLAY, "Screen", 1080, 2424)),
        cameras = listOf(Camera("0", "Back", Facing.BACK, "wide", zoom = listOf(0.6f, 7f), torch = true, focus = true)),
        encodes = setOf(Codec.H264, Codec.H265, Codec.OPUS),
        decodes = setOf(Codec.H264, Codec.H265, Codec.OPUS),
        control = true,
        separate = true,
        needs = mapOf(Kind.CAMERA to "The camera needs a permission on Pixel 10 Pro."),
    )

    private val macOffers = Offer(
        sends = setOf(Kind.COMPUTER),
        shows = setOf(Kind.SCREEN, Kind.APP, Kind.CAMERA),
        displays = listOf(Display("1", "Built-in Retina Display", 3024, 1964)),
        encodes = setOf(Codec.H264, Codec.H265),
        decodes = setOf(Codec.H264, Codec.H265, Codec.OPUS, Codec.AAC),
    )

    /** A device; with [yes], a person at it who says yes to every question as it is put. */
    private fun device(name: String, kind: DeviceKind, host: FakeHost?, yes: Boolean = true) =
        LiveDevice(name, kind, host).also { closing += it; homes += it.device }.open().also { device ->
            if (yes) closing += device.live.listen(object : LiveListener {
                override fun questionsChanged(questions: List<Question>) {
                    for (question in questions) device.live.answer(question.id, true)
                }
            })
        }

    private fun mac(host: FakeHost? = FakeHost(macOffers), yes: Boolean = true) = device("Jeff's MacBook Pro", DeviceKind.MAC, host, yes).also { it.member.start() }
    private fun phone(host: FakeHost? = FakeHost(phoneOffers), yes: Boolean = true) = device("Pixel 10 Pro", DeviceKind.PHONE, host, yes)

    /** [joiner] joins [first]'s garden, through a proxy that can cut the link if asked, and they hear each other's offer. */
    private fun join(joiner: LiveDevice, first: LiveDevice, proxied: Boolean = false): Proxy? {
        joiner.member.join(Invite.decode(first.member.invite()!!)!!)
        eventually("${joiner.name} is linked to ${first.name}") { first.id in joiner.member.state.linked && joiner.id in first.member.state.linked }
        // From here on the joiner reaches the first only through a proxy in front of its node.
        val proxy = if (proxied) Proxy(first.device.port).also { closing += it } else null
        if (proxy != null) {
            joiner.close()
            eventually("${first.name} sees ${joiner.name} go") { joiner.id !in first.member.state.linked }
            joiner.open()
            // The person there says yes again, as before it was opened again.
            closing += joiner.live.listen(object : LiveListener {
                override fun questionsChanged(questions: List<Question>) {
                    for (question in questions) joiner.live.answer(question.id, true)
                }
            })
            joiner.device.reach(first.device, proxy.port)
            eventually("${joiner.name} is linked to ${first.name} through the proxy") { first.id in joiner.member.state.linked && joiner.id in first.member.state.linked }
        }
        eventually("they hear each other's offer") { first.live.offer(joiner.id) != null && joiner.live.offer(first.id) != null }
        return proxy
    }

    private fun heard(device: LiveDevice) = Heard().also { closing += device.live.listen(it) }

    private fun <T> CompletableFuture<T>.refused(): LiveError {
        val error = try {
            get(10, TimeUnit.SECONDS)
            null
        } catch (e: ExecutionException) {
            e.cause
        }
        return error as? LiveError ?: throw AssertionError("expected a LiveError, got ${error ?: "an answer"}")
    }

    /** A Mac watching a phone's screen, both ends connected. */
    private fun watching(mac: LiveDevice, phone: LiveDevice, request: Request = Request(Kind.SCREEN, display = Request.MAIN_DISPLAY)): String {
        val id = mac.live.start(phone.id, request).await()
        eventually("both ends are connected") { phone.host!!.sending[id] != null && mac.host!!.watching[id] != null }
        return id
    }

    // ---- Offers -----------------------------------------------------------------------------------

    @Test
    fun `devices hear what each other offers as they link, and again as it changes`() {
        val mac = mac()
        val phone = phone()
        val macHeard = heard(mac)
        join(phone, mac)

        // The camera is off until the person switches it on, and a separate screen isn't allowed.
        val offer = mac.live.offer(phone.id)!!
        assertEquals(setOf(Kind.SCREEN, Kind.APP), offer.sends)
        assertEquals(emptyMap(), offer.needs)
        assertFalse(offer.separate)
        assertEquals(phoneOffers.displays, offer.displays)
        assertEquals(phoneOffers.cameras, offer.cameras)
        assertEquals(Offer.VERSION, offer.version)
        assertEquals(macOffers.shows, phone.live.offer(mac.id)!!.shows)
        assertEquals(offer, phone.live.ownOffer())
        assertTrue(macHeard.offers.any { it.first == phone.id && it.second == offer })

        phone.live.share(Kind.CAMERA, true)
        eventually("the Mac hears the camera needs a permission") { mac.live.offer(phone.id)!!.needs[Kind.CAMERA] == "The camera needs a permission on Pixel 10 Pro." }
        phone.live.separateAllowed = true
        eventually("the Mac hears a separate screen may be made") { mac.live.offer(phone.id)!!.separate }
        phone.host!!.now = phoneOffers.copy(sends = phoneOffers.sends + Kind.CAMERA, needs = emptyMap())
        phone.live.offerChanged()
        eventually("the Mac hears the camera is ready") { Kind.CAMERA in mac.live.offer(phone.id)!!.sends }
        phone.live.share(Kind.SCREEN, false)
        eventually("the Mac hears the screen is off") { mac.live.offer(phone.id)!!.sends == setOf(Kind.APP, Kind.CAMERA) }
        eventually("and its listener heard each") { macHeard.offers.last().second == mac.live.offer(phone.id) }

        // The switches are kept.
        phone.close()
        val again = LiveService(Member(phone.device).also { closing += it }, FakeHost(phoneOffers), java.io.File(phone.device.home, "live")).also { closing += it }
        assertTrue(again.sharing(Kind.CAMERA))
        assertFalse(again.sharing(Kind.SCREEN))
        assertTrue(again.sharing(Kind.APP))
        assertTrue(again.sharing(Kind.COMPUTER))
        assertTrue(again.separateAllowed)
    }

    @Test
    fun `a new install's Screen switch can start off, and an install with switches keeps them`() {
        val fresh = LiveDevice("Pixel 10 Pro", DeviceKind.PHONE, FakeHost(phoneOffers)).also { closing += it; homes += it.device }
        val folder = java.io.File(fresh.device.home, "live")
        LiveService.startOff(folder, setOf(Kind.SCREEN, Kind.APP, Kind.COMPUTER))
        fresh.open()
        assertFalse(fresh.live.sharing(Kind.SCREEN))
        assertFalse(fresh.live.sharing(Kind.APP))
        assertFalse(fresh.live.sharing(Kind.CAMERA))
        assertEquals(emptySet(), fresh.live.ownOffer().sends)

        // Switched on by the person: a later startOff (the app opened again) changes nothing.
        fresh.live.share(Kind.SCREEN, true)
        fresh.close()
        LiveService.startOff(folder, setOf(Kind.SCREEN))
        fresh.open()
        assertTrue(fresh.live.sharing(Kind.SCREEN))
        assertFalse(fresh.live.sharing(Kind.APP))

        // An install from before, with its own switches, keeps the Screen switch on.
        val older = phone()
        older.live.share(Kind.CAMERA, true)
        older.close()
        LiveService.startOff(java.io.File(older.device.home, "live"), setOf(Kind.SCREEN, Kind.APP, Kind.COMPUTER))
        older.open()
        assertTrue(older.live.sharing(Kind.SCREEN))
        assertTrue(older.live.sharing(Kind.CAMERA))
    }

    @Test
    fun `an offer from a newer version is read for what this one knows`() {
        val newer = """{"version":2,"sends":["screen","hologram"],"shows":["app"],"encodes":["h264","h266"],"needs":{"hologram":"Later.","camera":"A permission."},
            |"cameras":[{"id":"0","name":"Back","facing":"back"},{"id":"9","name":"Under","facing":"below"}],"later":true}""".trimMargin()
        val offer = LiveService.readOffer(newer)!!
        assertEquals(2, offer.version)
        assertEquals(setOf(Kind.SCREEN), offer.sends)
        assertEquals(setOf(Codec.H264), offer.encodes)
        assertEquals(mapOf(Kind.CAMERA to "A permission."), offer.needs)
        assertEquals(listOf("0"), offer.cameras.map { it.id })
    }

    @Test
    fun `a device without live sessions offers nothing, and an older app is never asked`() {
        val mac = mac(host = null)
        val phone = phone()
        join(phone, mac)
        assertEquals(Offer(), phone.live.offer(mac.id))
        assertEquals(Offer(), mac.live.ownOffer())
        val cant = mac.live.start(phone.id, Request(Kind.SCREEN)).refused()
        assertEquals(LiveError.Code.NOT_OFFERED, cant.code)
        assertEquals("Jeff's MacBook Pro can't show a screen from another device.", cant.words)
        val sends = phone.live.start(mac.id, Request(Kind.COMPUTER)).refused()
        assertEquals(LiveError.Code.NOT_OFFERED, sends.code)
        assertEquals("Jeff's MacBook Pro can't send its screen.", sends.words)
        val opens = phone.live.open(mac.id, "https://example.com/").refused()
        assertEquals("Jeff's MacBook Pro can't open links.", opens.words)

        // An older app: it has no channel 17 feature that speaks, only one that listens.
        val old = TestDevice("Old PC", DeviceKind.PC).also { closing += it; homes += it }.open()
        val said = CopyOnWriteArrayList<Int>()
        old.member.add(object : Member.Feature {
            override val channel = LiveService.CHANNEL
            override fun received(member: String, body: ByteArray) {
                said += body[0].toInt()
            }
        })
        old.member.join(Invite.decode(phone.member.invite()!!)!!)
        eventually("the old PC is linked") { old.id in phone.member.state.linked }
        eventually("it hears the phone's offer") { 1 in said }
        assertNull(phone.live.offer(old.id))
        val older = phone.live.start(old.id, Request(Kind.COMPUTER)).refused()
        assertEquals(LiveError.Code.NOT_OFFERED, older.code)
        assertEquals("Old PC needs a newer OpenGarden for this.", older.words)
        assertEquals(LiveError.Code.NOT_OFFERED, phone.live.open(old.id, "https://example.com/").refused().code)
        Thread.sleep(300)
        assertEquals(setOf(1), said.toSet())
    }

    // ---- Sessions ---------------------------------------------------------------------------------

    @Test
    fun `a session is granted, connects, and carries frames both ways on all four tracks`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val macHeard = heard(mac)
        val phoneHeard = heard(phone)
        phone.live.controlAllowed = true
        val request = Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)
        val id = mac.live.start(phone.id, request, Output.PREVIEW).await()
        // What the Mac asks for: its own codecs only, so PCM is cut from the sound.
        val asked = request.copy(audio = request.audio!!.copy(codecs = listOf(Codec.OPUS)))
        eventually("both ends are connected") { phone.host!!.sending[id] != null && mac.host!!.watching[id] != null }

        // The grant: the phone's address on its link to the Mac first, a fresh key, the codecs chosen.
        val grant = mac.host!!.grants[id]!!
        assertEquals(id, grant.session)
        assertEquals("127.0.0.1", grant.hosts.first())
        assertEquals(16, grant.session.base64UrlToBytes().size)
        assertEquals(32, grant.key.base64UrlToBytes().size)
        assertEquals(Codec.H264, grant.video)
        assertEquals(Codec.OPUS, grant.audio)
        assertEquals(asked, phone.host!!.requests[id])
        assertEquals(Output.PREVIEW, mac.host!!.outputs[id])

        val watched = mac.live.sessions.single()
        assertEquals(id, watched.id)
        assertEquals(phone.id, watched.peer)
        assertFalse(watched.sending)
        assertEquals(Output.PREVIEW, watched.output)
        assertEquals(asked, watched.request)
        val sent = phone.live.sessions.single()
        assertEquals(id, sent.id)
        assertEquals(mac.id, sent.peer)
        assertTrue(sent.sending)
        eventually("each end's screens heard of it") { macHeard.sessions.lastOrNull()?.size == 1 && phoneHeard.sessions.lastOrNull()?.size == 1 }

        val source = phone.host!!.sending[id]!!
        val watcher = mac.host!!.watching[id]!!
        val payloads = listOf("""{"t":"format","width":1080,"height":2424,"rotation":0}""".toByteArray(), byteArrayOf(0, 0, 0, 1, 0x65, 1, 2), byteArrayOf(9, 9), """{"t":"camera.state","zoom":2.0}""".toByteArray())
        for (track in 0..3) source.send(track, if (track == Track.VIDEO) Flags.KEY else 0, track * 1000L, payloads[track])
        for (track in 0..3) watcher.send(track, 0, 0, payloads[3 - track])
        eventually("the Mac has the phone's four frames") { mac.host.heard[id]?.size == 4 }
        eventually("the phone has the Mac's four") { phone.host.heard[id]?.size == 4 }
        mac.host.heard[id]!!.forEachIndexed { track, frame ->
            assertEquals(track, frame.track)
            assertEquals(track * 1000L, frame.pts)
            assertContentEquals(payloads[track], frame.payload)
        }
        assertEquals(Flags.KEY, mac.host.heard[id]!![Track.VIDEO].flags)
        phone.host.heard[id]!!.forEachIndexed { track, frame -> assertContentEquals(payloads[3 - track], frame.payload) }

        // The preview comes from the host.
        val pictures = CopyOnWriteArrayList<ByteArray>()
        mac.live.preview(id) { pictures += it }.close()
        assertEquals(1, pictures.size)
    }

    @Test
    fun `a device refuses in words what it doesn't send now`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)

        fun refusal(request: Request) = mac.live.start(phone.id, request).refused()

        val camera = refusal(Request(Kind.CAMERA, camera = "0"))
        assertEquals(LiveError.Code.NOT_OFFERED, camera.code)
        assertEquals("The camera is switched off on Pixel 10 Pro.", camera.words)

        phone.live.share(Kind.CAMERA, true)
        val permission = refusal(Request(Kind.CAMERA, camera = "0"))
        assertEquals(LiveError.Code.NEEDS_PERMISSION, permission.code)
        assertEquals("The camera needs a permission on Pixel 10 Pro.", permission.words)

        val computer = refusal(Request(Kind.COMPUTER))
        assertEquals(LiveError.Code.NOT_OFFERED, computer.code)
        assertEquals("Pixel 10 Pro can't send its screen.", computer.words)

        val separate = refusal(Request(Kind.SCREEN, display = Request.NEW_DISPLAY))
        assertEquals("Separate screens are switched off on Pixel 10 Pro.", separate.words)

        phone.host!!.refusal = LiveError(LiveError.Code.BUSY, "Pixel 10 Pro is already sending its screen.")
        val busy = refusal(Request(Kind.SCREEN))
        assertEquals(LiveError.Code.BUSY, busy.code)
        assertEquals("Pixel 10 Pro is already sending its screen.", busy.words)

        phone.host.refusal = IllegalStateException("encoder: 0x80001001")
        val failed = refusal(Request(Kind.APP))
        assertEquals(LiveError.Code.FAILED, failed.code)
        assertEquals("Pixel 10 Pro couldn't send an app's sound.", failed.words)

        phone.host.refusal = null
        phone.live.share(Kind.SCREEN, false)
        val off = refusal(Request(Kind.SCREEN))
        assertEquals(LiveError.Code.NOT_OFFERED, off.code)
        assertEquals("Screen sharing is switched off on Pixel 10 Pro.", off.words)

        // Nothing was left running at the phone, nor at the Mac.
        assertEquals(emptyList(), phone.live.sessions)
        assertEquals(emptyList(), mac.live.sessions)
        assertTrue(phone.host.sending.isEmpty())
    }

    @Test
    fun `a device that doesn't answer is given up on, in words`() {
        val mac = mac()
        val pc = TestDevice("Quiet PC", DeviceKind.PC).also { closing += it; homes += it }.open()
        // It says it offers something, then never answers anything.
        pc.member.add(object : Member.Feature {
            override val channel = LiveService.CHANNEL
            override fun linked(member: String) {
                pc.member.send(member, LiveService.CHANNEL, byteArrayOf(1) + """{"sends":["computer"]}""".toByteArray())
            }
            override fun received(member: String, body: ByteArray) {}
        })
        pc.member.join(Invite.decode(mac.member.invite()!!)!!)
        eventually("the Mac hears the PC's offer") { mac.live.offer(pc.id) != null }
        mac.live.answerMs = 300
        val silent = mac.live.start(pc.id, Request(Kind.COMPUTER)).refused()
        assertEquals(LiveError.Code.FAILED, silent.code)
        assertEquals("Quiet PC didn't answer.", silent.words)
        assertEquals("Quiet PC didn't answer.", mac.live.open(pc.id, "https://example.com/").refused().words)
    }

    @Test
    fun `either end can stop a session, and the other hears why`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val macHeard = heard(mac)
        val phoneHeard = heard(phone)

        // The phone stops it.
        val first = watching(mac, phone)
        phone.live.stop(first)
        eventually("the Mac hears it end") { macHeard.ended.contains(first to null) }
        eventually("and its host ended it") { mac.host!!.ends.contains(first to null) && phone.host!!.ends.contains(first to null) }
        assertEquals(emptyList(), mac.live.sessions)
        assertEquals(emptyList(), phone.live.sessions)
        assertTrue(phoneHeard.ended.contains(first to null))

        // The Mac stops one.
        val second = watching(mac, phone)
        mac.live.stop(second)
        eventually("the phone hears it end") { phoneHeard.ended.contains(second to null) && phone.host!!.ends.contains(second to null) }
        assertEquals(emptyList(), phone.live.sessions)

        // It ends at the phone's own end: the Mac hears why.
        val third = watching(mac, phone)
        phone.live.ended(third, "The phone's screen turned off.")
        eventually("the Mac hears why") { macHeard.ended.contains(third to "The phone's screen turned off.") }
        eventually("and its host ends it") { mac.host!!.ends.contains(third to "The phone's screen turned off.") }
        assertFalse(phone.host!!.ends.any { it.first == third }, "the phone's host ended it itself")

        // The Screen switch going off ends what the phone was sending.
        val fourth = watching(mac, phone)
        phone.live.share(Kind.SCREEN, false)
        eventually("the Mac hears it switched off") { macHeard.ended.contains(fourth to "Screen sharing is switched off on Pixel 10 Pro.") }
        eventually("the connection is closed") { mac.host!!.watching[fourth] == null && phone.host!!.sending[fourth] == null }
    }

    @Test
    fun `sessions end at both ends when the link drops`() {
        val mac = mac()
        val phone = phone()
        val proxy = join(phone, mac, proxied = true)!!
        val macHeard = heard(mac)
        val phoneHeard = heard(phone)
        val id = watching(mac, phone)
        proxy.cut()
        eventually("the Mac ends it") { macHeard.ended.contains(id to "Pixel 10 Pro is away.") }
        eventually("the phone ends it") { phoneHeard.ended.contains(id to "Jeff's MacBook Pro is away.") }
        eventually("both hosts close it") { mac.host!!.ends.any { it.first == id } && phone.host!!.ends.any { it.first == id } }
        assertEquals(emptyList(), mac.live.sessions)
        assertEquals(emptyList(), phone.live.sessions)
        val away = mac.live.start(phone.id, Request(Kind.SCREEN)).refused()
        assertEquals(LiveError.Code.AWAY, away.code)
        assertEquals("Pixel 10 Pro is away.", away.words)
    }

    @Test
    fun `a session nobody comes to watch ends after a while`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val macHeard = heard(mac)
        mac.host!!.idle = true
        phone.host!!.acceptMs = 500
        val id = mac.live.start(phone.id, Request(Kind.SCREEN)).await()
        assertEquals(1, phone.live.sessions.size)
        eventually("the Mac hears nobody came") { macHeard.ended.contains(id to "Nobody came to watch.") }
        assertEquals(emptyList(), phone.live.sessions)
        assertEquals(emptyList(), mac.live.sessions)
    }

    // ---- Open on another device -------------------------------------------------------------------

    @Test
    fun `a device asks another to open a web link there`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val macHeard = heard(mac)
        // Several links one after another, on purpose (how often is tested below).
        mac.live.openEveryMs = 0
        phone.live.open(mac.id, "https://www.youtube.com/watch?v=x", 42.5).await()
        assertEquals(listOf(Triple("https://www.youtube.com/watch?v=x", 42.5, phone.id)), mac.host!!.opened.toList())
        eventually("the Mac's screens hear it was opened") { macHeard.opened.toList() == listOf(phone.id to "https://www.youtube.com/watch?v=x") }
        phone.live.open(mac.id, "http://example.com/a").await()
        assertEquals(null, mac.host.opened.last().second)
        // OpenGarden's own links go to the app there, which handles them itself.
        phone.live.open(mac.id, "opengarden://downloads/Report.pdf").await()
        assertEquals("opengarden://downloads/Report.pdf", mac.host.opened.last().first)

        // Only web links: never a file, another app's scheme or a script.
        for (url in listOf("file:///etc/hosts", "javascript:alert(1)", "smb://server/share", "x-apple.systempreferences:")) {
            val error = phone.live.open(mac.id, url).refused()
            assertEquals(LiveError.Code.NOT_OFFERED, error.code)
            assertEquals("Only web links can be opened on Jeff's MacBook Pro.", error.words)
        }
        assertEquals(3, mac.host.opened.size)
    }

    // ---- Invited to watch -------------------------------------------------------------------------

    @Test
    fun `links, invitations and the system's questions can't be put to the person one after another`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        phone.live.open(mac.id, "https://example.com/1").await()
        assertEquals(LiveError.Code.BUSY, phone.live.open(mac.id, "https://example.com/2").refused().code)
        assertEquals(1, mac.host!!.opened.size)
        // The system's question for what a kind needs: once a day, however often it is asked.
        repeat(3) { phone.live.askToAllow(mac.id, Kind.COMPUTER).await() }
        Thread.sleep(500)
        assertEquals(listOf(Kind.COMPUTER), mac.host.allowAsked.toList())
    }

    @Test
    fun `a source invites a device to watch it, and the session starts from there`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        // Several invitations one after another, on purpose (a minute apart, else).
        mac.live.inviteEveryMs = 0
        // Sound alone, as the phone's "Play on" tile asks: it goes nowhere but the speakers.
        val sound = Request(Kind.APP, video = null, audio = AudioWant(divert = true))
        phone.live.invite(mac.id, sound).await()
        eventually("the Mac asked back and the phone granted it") { mac.live.sessions.size == 1 && phone.live.sessions.size == 1 }
        val watched = mac.live.sessions.single()
        assertFalse(watched.sending)
        assertEquals(phone.id, watched.peer)
        // The Mac asks back with the codecs it plays: PCM, which it doesn't, is cut.
        assertEquals(sound.copy(audio = sound.audio!!.copy(codecs = listOf(Codec.OPUS))), watched.request)
        assertEquals(Output.NONE, watched.output)
        assertTrue(phone.live.sessions.single().sending)

        // A picture opens a window.
        val screen = Request(Kind.SCREEN, display = Request.MAIN_DISPLAY)
        phone.live.invite(mac.id, screen).await()
        eventually("a second session, in a window") { mac.live.sessions.size == 2 }
        assertEquals(Output.WINDOW, mac.live.sessions.single { it.request.kind == Kind.SCREEN }.output)

        // What the inviter has switched off is refused in words before anything is asked.
        phone.live.share(Kind.SCREEN, false)
        assertEquals(LiveError.Code.NOT_OFFERED, phone.live.invite(mac.id, screen).refused().code)
    }

    @Test
    fun `the screens send control messages through the host, and hear the other end's`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val macHeard = heard(mac)
        val id = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY)).await()
        val zoom = kotlinx.serialization.json.buildJsonObject { put("t", kotlinx.serialization.json.JsonPrimitive("camera.zoom")); put("ratio", kotlinx.serialization.json.JsonPrimitive(2.0)) }
        mac.live.control(id, zoom)
        eventually("the Mac's host was handed it") { mac.host!!.controls.toList() == listOf(id to zoom) }

        // What the phone's camera says back reaches the Mac's screens, through its host.
        val state = kotlinx.serialization.json.buildJsonObject { put("t", kotlinx.serialization.json.JsonPrimitive("camera.state")); put("zoom", kotlinx.serialization.json.JsonPrimitive(2.0)) }
        mac.live.controlled(id, state)
        eventually("the screens heard it") { macHeard.controls.toList() == listOf(id to state) }

        // Not for a session that has gone.
        mac.live.stop(id)
        eventually("stopped") { mac.live.sessions.isEmpty() }
        mac.live.control(id, zoom)
        mac.live.controlled(id, state)
        Thread.sleep(200)
        assertEquals(1, mac.host!!.controls.size)
        assertEquals(1, macHeard.controls.size)
    }

    @Test
    fun `a device asks only for the codecs it can play`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        // A watcher that plays H.264 and PCM only (a PC without the H.265 extension).
        mac.host!!.now = mac.host.now.copy(decodes = setOf(Codec.H264, Codec.PCM))
        mac.live.offerChanged()
        val id = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY)).await()
        val asked = phone.host!!.requests[id]!!
        assertEquals(listOf(Codec.H264), asked.video!!.codecs)
        assertEquals(listOf(Codec.PCM), asked.audio!!.codecs)
    }

    // ---- Asking the person first (security #6) ----------------------------------------------------

    /** Questions put to the person at [device], as they arrive, and a way to answer the next one. */
    private class Person(val device: LiveDevice) : LiveListener {
        val asked = CopyOnWriteArrayList<Question>()
        override fun questionsChanged(questions: List<Question>) {
            for (question in questions) if (asked.none { it.id == question.id }) asked += question
        }
        fun answer(allow: Boolean): Question {
            eventually("${device.name} is asked") { device.live.questions.isNotEmpty() }
            val question = device.live.questions.first()
            device.live.answer(question.id, allow)
            return question
        }
    }

    private fun person(device: LiveDevice) = Person(device).also { closing += device.live.listen(it) }

    @Test
    fun `the person isn't asked for what the device couldn't send after a yes`() {
        val mac = mac()
        val phone = phone(yes = false)
        join(phone, mac)
        val person = person(phone)
        phone.host!!.refusedFirst = LiveError(LiveError.Code.NEEDS_PERMISSION, "Screen Recording is off on Pixel 10 Pro.")
        val refused = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY)).refused()
        assertEquals(LiveError.Code.NEEDS_PERMISSION, refused.code)
        assertEquals("Screen Recording is off on Pixel 10 Pro.", refused.words)
        assertTrue(person.asked.isEmpty())
        assertTrue(phone.host.sending.isEmpty())

        // Once it can, the person is asked as before.
        phone.host.refusedFirst = null
        val asking = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY))
        person.answer(true)
        asking.await()
    }

    @Test
    fun `nobody sees a screen until the person at it says yes, and a no is said in words`() {
        val mac = mac()
        val phone = phone(yes = false)
        join(phone, mac)
        val person = person(phone)
        // The Mac's ask waits for the person longer than an ordinary answer takes.
        mac.live.answerMs = 300
        val asking = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY))
        Thread.sleep(800)
        assertFalse(asking.isDone)
        assertTrue(phone.host!!.sending.isEmpty())
        val question = person.answer(false)
        assertEquals(mac.id, question.device)
        assertEquals("Jeff's MacBook Pro", question.name)
        assertEquals(Kind.SCREEN, question.kind)
        assertFalse(question.control)
        assertTrue(question.remember)
        assertEquals("Pixel 10 Pro didn't allow it.", asking.refused().words)
        assertTrue(phone.host!!.sending.isEmpty())
        // Asked again at once: refused without a question, so a device can't put question after question.
        assertEquals(LiveError.Code.BUSY, mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY)).refused().code)
        assertEquals(1, person.asked.size)
    }

    @Test
    fun `an ask nobody answers in time isn't taken for a no, and may be asked again at once`() {
        val mac = mac()
        val phone = phone(yes = false)
        join(phone, mac)
        val person = person(phone)
        phone.live.askedMs = 400
        mac.live.answerMs = 300
        val asking = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY))
        eventually("Pixel 10 Pro is asked") { person.asked.isNotEmpty() }
        assertEquals("Pixel 10 Pro didn't answer in time. Start again and allow it there.", asking.refused().words)
        eventually("the ask is gone") { phone.live.questions.isEmpty() }
        assertTrue(phone.host!!.sending.isEmpty())
        // No quiet time after it, as after a no: asking again puts a new question.
        val again = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY))
        eventually("asked again") { person.asked.size == 2 }
        assertFalse(again.isDone)
    }

    @Test
    fun `a yes is remembered for that device, unless the person asks to be asked every time`() {
        val mac = mac()
        val phone = phone(yes = false)
        join(phone, mac)
        val person = person(phone)
        val first = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY))
        person.answer(true)
        mac.live.stop(first.await())
        assertEquals(setOf("see"), phone.live.allowedDevices()[mac.id])
        // Again: no question.
        mac.live.stop(watching(mac, phone))
        assertEquals(1, person.asked.size)
        // Every time, now: asked again, and the yes isn't remembered.
        phone.live.askEveryTime = true
        val again = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY))
        assertFalse(person.answer(true).remember)
        mac.live.stop(again.await())
        assertEquals(2, person.asked.size)
        // Forgotten: asked again even when asked only once.
        phone.live.askEveryTime = false
        phone.live.forget(mac.id)
        assertTrue(phone.live.allowedDevices().isEmpty())
        val third = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY))
        person.answer(true)
        third.await()
        assertEquals(3, person.asked.size)
    }

    @Test
    fun `a screen is used only where that is switched on and the person allowed it, else only watched`() {
        val mac = mac()
        val phone = phone(yes = false)
        join(phone, mac)
        val person = person(phone)
        val wantsControl = Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)
        // Switched off (as at first): watched only, and the Mac is told so.
        val watched = mac.live.start(phone.id, wantsControl)
        assertFalse(person.answer(true).control)
        val id = watched.await()
        assertEquals(false, phone.host!!.requests[id]!!.control)
        assertEquals(false, mac.host!!.grants[id]!!.control)
        mac.live.stop(id)
        // Switched on: the person is asked about using it too, even though watching was allowed.
        phone.live.controlAllowed = true
        val used = mac.live.start(phone.id, wantsControl)
        assertTrue(person.answer(true).control)
        val usedId = used.await()
        assertEquals(true, phone.host!!.requests[usedId]!!.control)
        assertEquals(true, mac.host!!.grants[usedId]!!.control)
        assertEquals(setOf("see", "use"), phone.live.allowedDevices()[mac.id])
        // Switched off while it is used: that session ends.
        phone.live.controlAllowed = false
        eventually("the session ends") { phone.live.sessions.isEmpty() && mac.live.sessions.isEmpty() }
    }

    @Test
    fun `a device that can't be used now is only watched, and says what to do there`() {
        val words = "To use it from here, turn on “Let my devices use it” on Pixel 10 Pro."
        // Its system doesn't let it be used now (a phone without its helper or accessibility service).
        val mac = mac()
        val phone = phone(FakeHost(phoneOffers.copy(control = false, controlNeeds = words)), yes = false)
        join(phone, mac)
        val person = person(phone)
        phone.live.controlAllowed = true
        eventually("the Mac hears what the phone needs") { mac.live.offer(phone.id)?.controlNeeds == words }
        val wantsControl = Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)
        val watched = mac.live.start(phone.id, wantsControl)
        // Asked about seeing only, granted without control, and the Mac's window is told so.
        assertFalse(person.answer(true).control)
        val id = watched.await()
        assertEquals(false, phone.host!!.requests[id]!!.control)
        assertEquals(false, mac.host!!.grants[id]!!.control)
        assertEquals(false, mac.host!!.watched[id]!!.control)
        assertEquals(false, mac.live.sessions.single { it.id == id }.request.control)
        mac.live.stop(id)
        eventually("the session ends") { phone.live.sessions.isEmpty() && mac.live.sessions.isEmpty() }
        // Invited with control, as the phone's own "Show this phone on" does: still only watched.
        phone.live.invite(mac.id, wantsControl).await()
        eventually("the Mac watches the phone") { phone.live.sessions.size == 1 && mac.live.sessions.size == 1 }
        assertEquals(false, phone.host!!.requests[phone.live.sessions.single().id]!!.control)
        assertEquals(false, mac.live.sessions.single().request.control)
    }

    @Test
    fun `a watcher hears that using a device is switched off there, until it is switched on`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        // Off at first: the Mac can say what to do on the phone.
        assertEquals("To use it from here, turn on “Let my devices use it” on Pixel 10 Pro.", mac.live.offer(phone.id)?.controlNeeds)
        phone.live.controlAllowed = true
        eventually("the Mac hears it was switched on") { mac.live.offer(phone.id)?.let { it.control && it.controlNeeds == null } == true }
        val id = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)).await()
        assertEquals(true, mac.host!!.watched[id]!!.control)
        phone.live.controlAllowed = false
        eventually("the Mac hears it was switched off") { mac.live.offer(phone.id)?.controlNeeds != null }
    }

    @Test
    fun `what the person here chose to show, by inviting a device, isn't asked about again`() {
        val mac = mac(yes = false)
        val phone = phone(yes = false)
        join(phone, mac)
        val person = person(phone)
        // With control, as "Show the picture too" asks: the person chose it, so the switch doesn't take it away.
        phone.live.invite(mac.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)).await()
        eventually("the Mac watches the phone") { phone.live.sessions.size == 1 && mac.live.sessions.size == 1 }
        assertTrue(person.asked.isEmpty())
        assertEquals(true, phone.host!!.requests[phone.live.sessions.single().id]!!.control)
    }

    @Test
    fun `a phone asks a Mac to allow being used, and the person at the Mac is asked`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        phone.live.askToAllow(mac.id, Kind.COMPUTER).await()
        eventually("the Mac's host was asked") { mac.host!!.allowAsked.toList() == listOf(Kind.COMPUTER) }
        // Asked here, by a button: the same question.
        assertFalse(mac.live.allowHere(Kind.COMPUTER))
        assertEquals(listOf(Kind.COMPUTER, Kind.COMPUTER), mac.host!!.allowAsked.toList())
    }

    @Test
    fun `what a device sends shows in its activities while it lasts, and Stop there ends it`() {
        val mac = mac()
        val phone = phone()
        join(phone, mac)
        val activities = dev.opengarden.core.activity.Activities()
        val names = mapOf(mac.id to "Jeff's MacBook Pro")
        val following = activities.follow(phone.live, "this phone") { names[it] }
        phone.live.controlAllowed = true
        val id = mac.live.start(phone.id, Request(Kind.SCREEN, display = Request.MAIN_DISPLAY, control = true)).await()
        eventually("the phone shows it") { activities.current.any { it.key == "live:$id" } }
        val shown = activities.current.single { it.key == "live:$id" }
        assertEquals(dev.opengarden.core.activity.Doing.CONTROL, shown.doing)
        assertEquals("Jeff's MacBook Pro is showing and using this phone", shown.title)
        assertTrue(shown.ongoing && shown.stoppable)
        // The Mac watches: nothing for it to be told.
        val macActivities = dev.opengarden.core.activity.Activities()
        macActivities.follow(mac.live, "this Mac") { null }.use { assertTrue(macActivities.current.isEmpty()) }
        activities.stop("live:$id")
        eventually("the session ended at both ends") { mac.live.sessions.isEmpty() && phone.live.sessions.isEmpty() }
        assertTrue(activities.current.isEmpty())
        following.close()
    }
}
