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

package dev.opengarden.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.DeviceRecord
import dev.opengarden.core.Member
import dev.opengarden.core.Qr
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.activity.ActivityWords
import dev.opengarden.core.activity.Doing
import dev.opengarden.core.live.Kind
import dev.opengarden.core.live.Request
import dev.opengarden.core.live.Session
import dev.opengarden.core.pages.Access
import dev.opengarden.core.pages.Category
import dev.opengarden.core.pages.Photo
import dev.opengarden.core.pages.RcsState
import dev.opengarden.core.pages.Root
import dev.opengarden.core.pages.Transfer
import dev.opengarden.ui.ConfirmSheet
import dev.opengarden.ui.DevicePageScreen
import dev.opengarden.ui.FakeDevicePages
import dev.opengarden.ui.FakeDevicePages.Role
import dev.opengarden.ui.FakeLive
import dev.opengarden.ui.FakeSharing
import dev.opengarden.ui.Lines
import dev.opengarden.ui.LiveAsk
import dev.opengarden.ui.LocalDevicePages
import dev.opengarden.ui.LocalLive
import dev.opengarden.ui.LocalPageHost
import dev.opengarden.ui.PageHost
import dev.opengarden.ui.LocalSharedFolders
import dev.opengarden.ui.LocalSharing
import dev.opengarden.ui.PageNavigation
import dev.opengarden.ui.pageNavigation
import dev.opengarden.ui.Icon
import dev.opengarden.ui.Icons
import dev.opengarden.ui.Palette
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.ClipboardSetupScreen
import dev.opengarden.ui.HelperStep
import dev.opengarden.ui.Step
import dev.opengarden.ui.WelcomeScreen
import org.jetbrains.skia.EncodedImageFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.ZoneId

/**
 * Draws screens to pictures without opening a window: for looking at a change, and for holding
 * the built screens up against the agreed design. Run with ./gradlew :mac:snapshots or
 * :windows:snapshots; the second argument says which computer's screens ("mac", "windows"), or
 * "case" for the phone's case card (./gradlew :mac:snapshots --args="<folder> case").
 */
fun main(args: Array<String>) {
    val folder = File(args.firstOrNull() ?: "snapshots").apply { mkdirs() }
    // The phone's case card animation, which is drawn by shared code, so it can be looked at here.
    if (args.getOrNull(1) == "case") return CaseSnapshots.draw(folder)
    val windows = args.getOrNull(1) == "windows"
    val desktop = if (windows) Desktop.Windows else Desktop.Mac
    fun render(width: Int, height: Int, scale: Float, dark: Boolean = false, pointer: Offset? = null, content: @Composable () -> Unit): ByteArray {
        val scene = ImageComposeScene((width * scale).toInt(), (height * scale).toInt(), Density(scale)) { DesktopLook(dark, desktop = desktop) { content() } }
        // Twice: pictures and fonts load on the first pass.
        scene.render()
        // A device's page asks for its lists and thumbnails as it draws, and decodes them on
        // other threads: frames, a moment apart, until a few in a row change nothing.
        var frame = 0L
        var still = 0
        while (frame < 80 && still < 4) {
            Thread.sleep(15)
            frame++
            if (scene.hasInvalidations()) still = 0 else still++
            scene.render(frame * 16_000_000L)
        }
        // With the pointer resting somewhere, to see what being pointed at looks like.
        if (pointer != null) {
            // As a window does it: the pointer comes in, then moves to where it rests.
            scene.sendPointerEvent(PointerEventType.Enter, pointer * scale)
            scene.sendPointerEvent(PointerEventType.Move, pointer * scale)
            for (more in 1..32) scene.render((frame + more) * 16_000_000L)
        }
        val picture = scene.render(1_000_000_000L)
        return picture.encodeToData(EncodedImageFormat.PNG)!!.bytes.also { scene.close() }
    }
    val samples = if (windows) Samples.windows() else Samples.mac()
    for (it in samples) {
        File(folder, "${it.name}.png").writeBytes(render(it.width, it.height, 2f, it.dark, it.pointer, it.content))
        println("drew ${it.name}")
    }
    if (windows) {
        // The app's icon as Windows wants it, every size in one file, each drawn at its own size.
        val sizes = listOf(16, 20, 24, 32, 40, 48, 64, 128, 256)
        File(folder, "icon.ico").writeBytes(ico(sizes.map { side -> side to render(512, 512, side / 512f) { WindowsIcon() } }))
        println("drew icon.ico")
    }
}

/** An icon file: one PNG for each size (Windows Vista and later read PNGs inside icons). */
private fun ico(pictures: List<Pair<Int, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    val head = ByteBuffer.allocate(6 + 16 * pictures.size).order(ByteOrder.LITTLE_ENDIAN)
    head.putShort(0).putShort(1).putShort(pictures.size.toShort())
    var offset = 6 + 16 * pictures.size
    for ((side, png) in pictures) {
        head.put((if (side >= 256) 0 else side).toByte()).put((if (side >= 256) 0 else side).toByte()).put(0).put(0)
        head.putShort(1).putShort(32).putInt(png.size).putInt(offset)
        offset += png.size
    }
    out.write(head.array())
    for ((_, png) in pictures) out.write(png)
    return out.toByteArray()
}

/** A screen to draw, with made-up contents. */
class Sample(val name: String, val width: Int, val height: Int, val dark: Boolean = false, val pointer: Offset? = null, val content: @Composable () -> Unit)

object Samples {
    private const val MAC = "00000000000000000000000000000001"
    private const val PRO = "00000000000000000000000000000002"
    private const val SIX = "00000000000000000000000000000003"
    private const val PC = "00000000000000000000000000000004"
    private val now = System.currentTimeMillis()

    private val macRecord = DeviceRecord(MAC, DeviceKind.MAC, "Jeff’s MacBook Pro", model = "Mac15,6", system = "macOS 27", details = mapOf("joined" to now.toString()))
    private val phones = listOf(
        DeviceRecord(PRO, DeviceKind.PHONE, "Pixel 10 Pro", model = "Pixel 10 Pro", system = "Android 17", details = mapOf("joined" to now.toString())),
        DeviceRecord(SIX, DeviceKind.PHONE, "Pixel 6a", model = "Pixel 6a", system = "Android 17", details = mapOf("joined" to (now - 86_400_000L * 3).toString())),
    )
    private val earbuds = listOf(
        DeviceRecord("AA:BB:CC:DD:EE:01", DeviceKind.EARBUDS, "AirPods Pro", model = "AirPods Pro 3", updatedBy = PRO),
        DeviceRecord("AA:BB:CC:DD:EE:02", DeviceKind.EARBUDS, "Pixel Buds Pro 2", model = "Pixel Buds Pro 2", updatedBy = SIX),
    )

    /** A garden like the one in the design: this Mac, a phone nearby, a phone away, two pairs of earbuds. */
    private val garden = Member.State(
        inGarden = true,
        selfId = MAC,
        devices = listOf(macRecord) + phones + earbuds,
        linked = setOf(PRO),
        lastHere = mapOf(SIX to now - 86_400_000L),
    )

    /** The same garden seen from a Windows laptop that joined it, with the Mac nearby too. */
    private val pcGarden = Member.State(
        inGarden = true,
        selfId = PC,
        devices = listOf(
            DeviceRecord(PC, DeviceKind.PC, "Jeff’s Zephyrus", model = "ROG Zephyrus G14", system = "Windows 11", details = mapOf("joined" to now.toString(), "form" to "laptop")),
            macRecord,
        ) + phones + earbuds,
        linked = setOf(PRO, MAC),
        lastHere = mapOf(SIX to now - 86_400_000L),
    )
    private val code = Qr.encode("OGJ1." + "A".repeat(134))
    private val noAdd = DesktopAdd(null, null, null)

    // ---- Device pages, drawn from made-up data like the drawings' ----

    private fun today(hour: Int, minute: Int) = LocalDate.now().atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val zephyrus = DeviceRecord(PC, DeviceKind.PC, "Jeff’s Zephyrus", model = "ROG Zephyrus G14", system = "Windows 11", details = mapOf("joined" to (now - 86_400_000L * 11).toString(), "form" to "laptop"))
    private val roles = mapOf(PRO to Role.PIXEL_10_PRO, SIX to Role.PIXEL_6A, MAC to Role.MACBOOK, PC to Role.ZEPHYRUS)

    /** The garden on this Mac as the pages show it: Pixel 10 Pro and the PC here, Pixel 6a away since 14:05. */
    private val pagesGarden = Member.State(
        inGarden = true,
        selfId = MAC,
        devices = listOf(macRecord, zephyrus) + phones + earbuds,
        linked = setOf(PRO, PC),
        lastHere = mapOf(SIX to today(14, 5)),
    )

    /** The same garden from Pixel 10 Pro, with the Mac and the 6a both here. */
    private val phoneGarden = pagesGarden.copy(selfId = PRO, linked = setOf(MAC, SIX, PC))

    /** The same garden from the PC. */
    private val pcPagesGarden = pagesGarden.copy(selfId = PC, linked = setOf(PRO, MAC))

    private val looked = listOf(
        Access(PRO, Category.PHOTOS, today(14, 2)),
        Access(PC, Category.FILES, today(11, 40)),
        Access(SIX, Category.MESSAGES, now - 86_400_000L),
    )

    /**
     * A device's page with [fake] behind it, opened on [tab] as [nav] says. [nav] runs once, before
     * the page draws, on the page's own navigation.
     */
    @Composable
    private fun Page(fake: FakeDevicePages, device: String, tab: Category, sharing: FakeSharing = FakeSharing(looked = looked), live: FakeLive? = null, nav: PageNavigation.() -> Unit = {}, content: @Composable () -> Unit) {
        remember {
            pageNavigation(device).apply {
                this.tab = tab
                conversation = null; pairing = false; viewing = null; folder = emptyList(); album = null; contact = null; hovering = null
                stopSelecting()
                nav()
            }
        }
        CompositionLocalProvider(LocalDevicePages provides fake, LocalSharing provides sharing, LocalPageHost provides DesktopPageHost(LocalDesktop.current), LocalLive provides live) {
            content()
        }
    }

    private fun pages(
        loading: Set<Category> = emptySet(),
        failing: Map<Category, String> = emptyMap(),
        permission: Set<Category> = emptySet(),
        away: Set<String> = setOf(SIX),
        rcs: RcsState = RcsState.OFF,
        transfers: List<Transfer> = emptyList(),
    ) = FakeDevicePages(roles, loading, failing, permission, away, rcs, transfers)

    private val sendingPhotos = (1..3).map { Transfer("send-$it", PRO, true, "IMG_2026111$it.jpg", 6_000_000, done = 4_000_000, state = Transfer.State.RUNNING) }
    private val copiedHere = listOf(Transfer("got", PRO, false, "boarding-pass.pdf", 284_000, done = 284_000, state = Transfer.State.DONE, local = File(System.getProperty("java.io.tmpdir"), "boarding-pass.pdf")))
    private val waitingForSix = listOf("lease-renewal.docx", "notes.txt").map { Transfer("wait-$it", SIX, true, it, 100_000, state = Transfer.State.WAITING_FOR_DEVICE) }

    private fun macPage(name: String, device: String, tab: Category, fake: FakeDevicePages, width: Int = 1200, height: Int = 780, dark: Boolean = false, pointer: Offset? = null, live: FakeLive? = null, nav: PageNavigation.() -> Unit = {}) =
        Sample(name, width, height, dark, pointer) {
            Page(fake, device, tab, live = live, nav = nav) { DesktopGardenScreen(pagesGarden, Place.Device(device), {}, noAdd, {}, airPods = airPodsElsewhere) }
        }

    /** A page on a phone: Pixel 10 Pro looking, unless it is the one looked at (then the 6a looks). */
    private fun phonePage(name: String, device: String, tab: Category, fake: FakeDevicePages, dark: Boolean = false, live: FakeLive? = null, nav: PageNavigation.() -> Unit = {}) =
        Sample(name, 390, 844, dark) {
            val garden = if (device == PRO) phoneGarden.copy(selfId = SIX, linked = setOf(PRO, MAC, PC)) else phoneGarden
            Page(fake, device, tab, live = live, nav = nav) {
                val record = garden.devices.first { it.id == device }
                OnPhone { DevicePageScreen(Lines.memberPage(record, garden), {}, {}, {}) }
            }
        }

    /** A phone's screen: the page host calls this device "this phone", as the phone's own does. */
    @Composable
    private fun OnPhone(content: @Composable () -> Unit) {
        val desktop = LocalPageHost.current ?: DesktopPageHost(LocalDesktop.current)
        val phone = remember(desktop) {
            object : PageHost {
                override val here: String get() = "this phone"
                override fun image(bytes: ByteArray) = desktop.image(bytes)
                override val canPick: Boolean get() = true
            }
        }
        CompositionLocalProvider(LocalPageHost provides phone, content = content)
    }

    /** Every device page and state, on the Mac and on a phone. */
    private fun devicePages(): List<Sample> = listOf(
        macPage("mac-page-photos", PRO, Category.PHOTOS, pages(transfers = sendingPhotos)),
        macPage("mac-page-messages", PRO, Category.MESSAGES, pages()),
        macPage("mac-page-files-drop", PRO, Category.FILES, pages(transfers = copiedHere)) {
            folder = listOf(Root("/storage/emulated/0/Download", "Download"))
            hovering = 2
        },
        macPage("mac-page-rcs", PRO, Category.MESSAGES, pages(rcs = RcsState.PAIRING)) { pairing = true },
        macPage("mac-page-rcs-on", PRO, Category.MESSAGES, pages(rcs = RcsState.ON)),
        macPage("mac-page-pc", PC, Category.OVERVIEW, pages()),
        macPage("mac-page-away", SIX, Category.PHOTOS, pages(transfers = waitingForSix)),
        macPage("mac-page-permission", PRO, Category.CONTACTS, pages(permission = setOf(Category.CONTACTS))),
        macPage("mac-page-contacts", PRO, Category.CONTACTS, pages()),
        macPage("mac-page-notifications", PRO, Category.NOTIFICATIONS, pages()),
        macPage("mac-page-overview", PRO, Category.OVERVIEW, pages()),
        macPage("mac-page-loading", PRO, Category.PHOTOS, pages(loading = setOf(Category.PHOTOS))),
        macPage("mac-page-error", PRO, Category.FILES, pages(failing = mapOf(Category.FILES to "Pixel 10 Pro couldn’t read Download. Unlock it and try again."))),
        macPage("mac-page-viewer", PRO, Category.PHOTOS, pages()) { viewing = Photo("today-1", taken = today(13, 20), width = 4000, height = 3000, size = 3_100_000, name = "PXL_20261114_132000.jpg") },
        macPage("mac-page-select", PRO, Category.PHOTOS, pages()) { selecting = true; selected.addAll(listOf("today-0", "today-1", "today-4")) },
        macPage("mac-page-narrow", PRO, Category.PHOTOS, pages(transfers = sendingPhotos), width = 920, height = 700),
        macPage("mac-page-messages-dark", PRO, Category.MESSAGES, pages(), dark = true),
        macPage("mac-page-pc-dark", PC, Category.OVERVIEW, pages(), dark = true),
        macPage("mac-page-mine", MAC, Category.OVERVIEW, pages()),
        // The pointer over a device in the rail: it says it can be pressed.
        macPage("mac-page-pointer-on-rail", PRO, Category.PHOTOS, pages(), pointer = Offset(38f, 312f)),
        phonePage("phone-page-mac-files", MAC, Category.FILES, pages()),
        phonePage("phone-page-mac-messages", MAC, Category.MESSAGES, pages()) { conversation = "sam" },
        phonePage("phone-page-phone-photos", SIX, Category.PHOTOS, pages(away = emptySet())) { selecting = true; selected.addAll(listOf("six-today-0", "six-today-1", "six-today-3")) },
        phonePage("phone-page-mac-overview", MAC, Category.OVERVIEW, pages()),
        phonePage("phone-page-mac-folder", MAC, Category.FILES, pages()) { folder = listOf(Root("~/Desktop", "Desktop")) },
        phonePage("phone-page-messages-list", MAC, Category.MESSAGES, pages()),
        phonePage("phone-page-rcs", PRO, Category.MESSAGES, pages(rcs = RcsState.PAIRING)) { pairing = true },
        phonePage("phone-page-away-dark", SIX, Category.PHOTOS, pages(), dark = true),
        Sample("phone-page-own", 390, 844) {
            Page(pages(), PRO, Category.OVERVIEW, sharing = FakeSharing(looked = listOf(Access(MAC, Category.PHOTOS, today(14, 2))) + looked.drop(1))) {
                val record = phoneGarden.devices.first { it.id == PRO }
                DevicePageScreen(Lines.memberPage(record, phoneGarden), {}, {}, {})
            }
        },
        // The Play build's phone: Files shares only the folders chosen there, listed under its switch.
        Sample("phone-page-own-folders", 390, 1600) {
            Page(pages(), PRO, Category.OVERVIEW) {
                CompositionLocalProvider(LocalSharedFolders provides ChosenFolders(listOf("Documents", "Camera", "Scans (2)"))) {
                    val record = phoneGarden.devices.first { it.id == PRO }
                    DevicePageScreen(Lines.memberPage(record, phoneGarden), {}, {}, {})
                }
            }
        },
        Sample("phone-page-own-no-folders-dark", 390, 1600, dark = true) {
            Page(pages(), PRO, Category.OVERVIEW) {
                CompositionLocalProvider(LocalSharedFolders provides ChosenFolders(emptyList())) {
                    val record = phoneGarden.devices.first { it.id == PRO }
                    DevicePageScreen(Lines.memberPage(record, phoneGarden), {}, {}, {})
                }
            }
        },
        Sample("phone-share-messages", 390, 844) {
            Page(pages(), PRO, Category.OVERVIEW) {
                ConfirmSheet(
                    title = "Let your other devices read and send your messages?",
                    body = "They can read the conversations on this phone and send messages from it, as if typed here. You can switch this off again at any time.",
                    yes = "Share messages",
                    onYes = {},
                    onNo = {},
                    danger = false,
                )
            }
        },
    )
    // ---- Live sessions: a phone's screen and what it plays on the Mac, the Mac's screen on a phone ----

    /** Live sessions as [self] sees them, made up like the pages. */
    private fun live(self: Role, needing: Map<Role, Set<Kind>> = emptyMap(), sessions: List<Session> = emptyList(), separate: Boolean = true, separateAllowed: Boolean = false, screen: Boolean = true) =
        FakeLive(roles, self, needing, separate, sessions, screen = screen, separateAllowed = separateAllowed)

    /** A session this device watches from [device], started a few minutes ago. */
    private fun watching(device: String, request: Request) = Session("watch-$device-${request.kind}", device, request.kind, sending = false, request = request, since = now - 240_000)

    /** The garden as the panel's drawing has it: this Mac, and both phones here. */
    private val panelGarden = pagesGarden.copy(devices = pagesGarden.devices.filter { it.id != PC }, linked = setOf(PRO, SIX))

    /** The menu bar panel with [live] behind it, worked out as the app does. [said] stands for a press that said why. */
    private fun livePanel(
        name: String,
        live: FakeLive,
        dark: Boolean = false,
        full: Boolean = false,
        said: Map<String, String> = emptyMap(),
        // The phones this Mac can be shown on: the 6a alone, as most gardens have one such phone.
        phones: List<MenuPhone> = panelGarden.devices.filter { it.id == SIX }.map { MenuPhone(it.id, it.name) },
    ) = Sample(name, 380, 660, dark) {
        CompositionLocalProvider(LocalLive provides live) {
            val quick = MenuGarden.quick(pages(away = emptySet()), panelGarden, null, {}, live = live, here = LocalDesktop.current.self, said = said)
            MenuPanel(
                panelGarden,
                airPodsElsewhere.takeIf { full },
                DesktopClipboardView(true, "Shared with Pixel 10 Pro", "An image, 2 minutes ago, from this Mac").takeIf { full },
                {}, {}, {}, {},
                quick,
                showOn = phones,
                onShowHere = {},
            )
        }
    }

    /** The screen buttons on the panel and the pages, sessions running, the Screen switches. */
    private fun liveScreens(): List<Sample> = listOf(
        // The panel as drawn: a screen button on each phone, Play here and With the picture, this Mac on a phone.
        livePanel("mac-menu-screens", live(Role.MACBOOK)),
        // Two phones that can show this Mac: each has its own Choose.
        livePanel("mac-menu-screens-dark", live(Role.MACBOOK), dark = true, full = true, phones = panelGarden.devices.filter { it.id == PRO || it.id == SIX }.sortedBy { it.name.lowercase() }.map { MenuPhone(it.id, it.name) }),
        // Pixel 10 Pro's screen showing here; the 6a not set up yet, pressed to say why.
        livePanel(
            "mac-menu-session",
            live(Role.MACBOOK, needing = mapOf(Role.PIXEL_6A to setOf(Kind.SCREEN, Kind.APP)), sessions = listOf(watching(PRO, LiveAsk.screen()))),
            said = mapOf(SIX to "Pixel 6a needs its one-time Clipboard step first, done on the phone"),
        ),
        // Its sound playing here, and this Mac's screen on the 6a.
        livePanel(
            "mac-menu-playing-here-dark",
            live(
                Role.MACBOOK,
                sessions = listOf(
                    watching(PRO, LiveAsk.playHere()),
                    Session("send-six", SIX, Kind.COMPUTER, sending = true, request = Request(Kind.COMPUTER), since = now - 60_000),
                ),
            ),
            dark = true,
        ),
        // A phone's page on the Mac: Show its screen and Apps on this Mac under its actions.
        macPage("mac-page-screen", PRO, Category.OVERVIEW, pages(), live = live(Role.MACBOOK)),
        macPage("mac-page-screen-showing", PRO, Category.PHOTOS, pages(), live = live(Role.MACBOOK, sessions = listOf(watching(PRO, LiveAsk.screen())))),
        macPage("mac-page-screen-needs-dark", PRO, Category.OVERVIEW, pages(), dark = true, live = live(Role.MACBOOK, needing = mapOf(Role.PIXEL_10_PRO to setOf(Kind.SCREEN, Kind.APP)))),
        macPage("mac-page-screen-narrow", PRO, Category.OVERVIEW, pages(), width = 920, height = 700, live = live(Role.MACBOOK)),
        // This Mac's own page: the Screen switch, and what it waits for.
        macPage("mac-page-mine-screen", MAC, Category.OVERVIEW, pages(), live = live(Role.MACBOOK)),
        macPage("mac-page-mine-screen-needs-dark", MAC, Category.OVERVIEW, pages(), dark = true, live = live(Role.MACBOOK, needing = mapOf(Role.MACBOOK to setOf(Kind.COMPUTER)))),
        // The phone's own page: Screen, and letting its computers open apps there.
        Sample("phone-page-own-screen", 390, 844) {
            Page(pages(), PRO, Category.OVERVIEW, live = live(Role.PIXEL_10_PRO)) {
                val record = phoneGarden.devices.first { it.id == PRO }
                DevicePageScreen(Lines.memberPage(record, phoneGarden), {}, {}, {})
            }
        },
        Sample("phone-page-own-screen-dark", 390, 844, dark = true) {
            Page(pages(), PRO, Category.OVERVIEW, live = live(Role.PIXEL_10_PRO, separateAllowed = true)) {
                val record = phoneGarden.devices.first { it.id == PRO }
                DevicePageScreen(Lines.memberPage(record, phoneGarden), {}, {}, {})
            }
        },
        // A Mac's page on the phone: Show its screen, then the phone's own viewer opens.
        phonePage("phone-page-mac-screen", MAC, Category.OVERVIEW, pages(), live = live(Role.PIXEL_10_PRO)),
        phonePage("phone-page-mac-screen-needs", MAC, Category.OVERVIEW, pages(), live = live(Role.PIXEL_10_PRO, needing = mapOf(Role.MACBOOK to setOf(Kind.COMPUTER)))),
        phonePage("phone-page-mac-screen-showing-dark", MAC, Category.OVERVIEW, pages(), dark = true, live = live(Role.PIXEL_10_PRO, sessions = listOf(watching(MAC, Request(Kind.COMPUTER, display = "1"))))),
    )

    // ---- What other devices are doing with this computer: the panel's "Happening here" ----

    /** Made-up activities, as the feed would have them on [here]: Pixel 10 Pro showing and using it, the 6a's files and looks. */
    private fun activities(here: String, more: Boolean = false): List<Activity> = listOfNotNull(
        Activity("live:1", PRO, "Pixel 10 Pro", Doing.CONTROL, ActivityWords.showing("Pixel 10 Pro", here, control = true), null, ongoing = true, stoppable = true, at = now - 4 * 60_000),
        Activity("live:2", SIX, "Pixel 6a", Doing.CAMERA, ActivityWords.camera("Pixel 6a", here), null, ongoing = true, stoppable = true, at = now - 60_000).takeIf { more },
        Activity("sent:$SIX", SIX, "Pixel 6a", Doing.SENT_FILES, ActivityWords.sentFiles("Pixel 6a", 3), "PXL_20261116_181502.jpg and 2 more", placed = listOf("/Downloads/a.jpg"), at = now - 2 * 60_000),
        Activity("looked:$PRO", PRO, "Pixel 10 Pro", Doing.LOOKED, ActivityWords.looked("Pixel 10 Pro"), "Opened your photos and your messages", quiet = true, at = now - 25 * 60_000),
        Activity("text:$PRO:1", PRO, "Pixel 10 Pro", Doing.SENT_TEXT, ActivityWords.sentText("Pixel 10 Pro", imessage = true), "To Sam", at = now - 3 * 3_600_000).takeIf { more },
        Activity("answered:$SIX", SIX, "Pixel 6a", Doing.ANSWERED_NOTIFICATION, ActivityWords.answered("Pixel 6a", replied = true), "Messages", quiet = true, at = now - 5 * 3_600_000).takeIf { more },
        Activity("taking:$PRO", PRO, "Pixel 10 Pro", Doing.TAKING_FILES, ActivityWords.taking("Pixel 10 Pro", 2), null, ongoing = true, at = now - 20_000).takeIf { more },
        Activity("sent:old", PRO, "Pixel 10 Pro", Doing.SENT_FILES, ActivityWords.sentFiles("Pixel 10 Pro", 1), "notes.txt", placed = listOf("/Downloads/notes.txt"), at = now - 26 * 3_600_000).takeIf { more },
    )

    /** The card's view of [activities], files shown as still there. */
    private fun happening(activities: List<Activity>) = MenuHappening(activities, "Show in Finder", { true }, {}, {}, {}, now)

    /** The panel with "Happening here" on top, over the garden as the panel's drawing has it. */
    private fun happeningPanel(name: String, more: Boolean = false, dark: Boolean = false, windows: Boolean = false) = Sample(name, 380, 660, dark) {
        val self = LocalDesktop.current.self
        val view = happening(activities(self, more)).let { if (windows) MenuHappening(it.activities, "Show in Explorer", it.canShow, {}, {}, {}, now) else it }
        MenuPanel(
            if (windows) pcGarden else garden,
            airPodsElsewhere,
            DesktopClipboardView(true, "Shared with Pixel 10 Pro", "An image, 2 minutes ago, from ${self}"),
            {}, {}, {}, {},
            menuQuick(),
            happening = view,
        )
    }

    private val airPodsElsewhere = DesktopEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On Pixel 10 Pro · Playing", live = true, here = false, choices = listOf(true, true, true))

    fun mac(): List<Sample> = listOf(
        Sample("mac-join", 1080, 700) { DesktopJoinScreen(code, null) {} },
        Sample("mac-join-no-wifi", 1080, 700) { DesktopJoinScreen(null, "Connect this Mac to Wi-Fi. The phone and the Mac need to be on the same network.") {} },
        Sample("mac-garden", 1080, 700) {
            DesktopGardenScreen(
                garden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with Pixel 10 Pro", "An image, 2 minutes ago, from this Mac"), {},
                airPodsElsewhere,
            )
        },
        // A phone that is nearby but hasn't done its one-time clipboard step: the card says so.
        Sample("mac-garden-not-sharing", 1080, 700) {
            DesktopGardenScreen(
                garden, Place.Garden, {}, noAdd, {},
                DesktopClipboardView(true, "Not shared with anyone yet", null, waiting = "Pixel 6a isn’t sharing yet: set up Clipboard on its own page"), {},
            )
        },
        // The pointer over a device's tile, and over a button: each says it can be pressed.
        Sample("mac-garden-pointer-on-tile", 1080, 700, pointer = Offset(672f, 473f)) { DesktopGardenScreen(garden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-button", 1080, 700, dark = true, pointer = Offset(132f, 661f)) { DesktopGardenScreen(garden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-row", 1080, 700, pointer = Offset(132f, 385f)) { DesktopGardenScreen(garden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-switch", 1080, 700, pointer = Offset(618f, 164f)) { DesktopGardenScreen(garden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-pointer-on-tile-dark", 1080, 700, dark = true, pointer = Offset(672f, 473f)) { DesktopGardenScreen(garden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with Pixel 10 Pro", null)) },
        Sample("mac-garden-dark", 1080, 700, dark = true) {
            DesktopGardenScreen(garden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(false, "", null))
        },
        Sample("mac-device", 1080, 700) { DesktopGardenScreen(garden, Place.Device(PRO), {}, noAdd, {}) },
        Sample("mac-airpods", 1080, 700) {
            DesktopGardenScreen(
                garden, Place.Device("AA:BB:CC:DD:EE:01"), {}, noAdd, {}, null, {},
                DesktopEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On this Mac", live = true, here = true, choices = listOf(true, true, false)),
            )
        },
        Sample("mac-this-mac", 1080, 700) { DesktopGardenScreen(garden, Place.Device(MAC), {}, noAdd, {}) },
        Sample("mac-add", 1080, 700) { DesktopGardenScreen(garden, Place.Add, {}, DesktopAdd(code, null, "Pixel 10 Pro"), {}) },
        Sample("mac-menu", 380, 660) {
            MenuPanel(garden, airPodsElsewhere, DesktopClipboardView(true, "Shared with Pixel 10 Pro", "An image, 2 minutes ago, from this Mac"), {}, {}, {}, {}, menuQuick())
        },
        Sample("mac-menu-dark", 380, 660, dark = true) {
            MenuPanel(garden, airPodsElsewhere, DesktopClipboardView(true, "Shared with Pixel 10 Pro", "An image, 2 minutes ago, from this Mac"), {}, {}, {}, {}, menuQuick(sending = true))
        },
        Sample("phone-welcome", 390, 844) { WelcomeScreen({}, {}) },
        Sample("phone-clipboard-setup", 390, 844) { ClipboardSetupScreen(Step(3, 3), HelperStep.ToDo, {}, {}, {}, {}) },
        Sample("phone-clipboard-waiting", 390, 844, dark = true) { ClipboardSetupScreen(Step(3, 3), HelperStep.Problem("That code wasn’t accepted. Open “Pair device with pairing code” again and type the new code."), {}, {}, {}, {}) },
        // The app's icon, on a clear ground: mac/bundle.sh makes OpenGarden.icns from this.
        Sample("icon", 512, 512) { AppIcon() },
        // What other devices are doing with this Mac: a phone using it, files and looks lately.
        happeningPanel("mac-menu-happening"),
        // Everything at once, more than the card lists, in the dark.
        happeningPanel("mac-menu-happening-dark", more = true, dark = true),
        // The pointer on a row's Stop.
        Sample("mac-menu-happening-pointer-on-stop", 380, 660, pointer = Offset(328f, 128f)) {
            MenuPanel(garden, null, null, {}, {}, {}, {}, menuQuick(), happening = happening(activities(LocalDesktop.current.self)))
        },
    ) + devicePages() + liveScreens() + CameraSamples.mac() + ArtSamples.all()

    /** The menu bar panel's controls with made-up devices, a song playing on the phone and, if asked, photos on their way. */
    private fun menuQuick(sending: Boolean = false) = MenuQuick(
        devices = listOf(
            MenuDevice("p10", "Pixel 10 Pro", live = true, line = "78% · Charging · Wi-Fi", canRing = true, canSend = true, sending = MenuSending("Sending two photos", 0.62f).takeIf { sending }),
            MenuDevice("pc", "Desktop", live = true, line = "Connected · Wi-Fi", canRing = false, canSend = true),
            MenuDevice("6a", "Pixel 6a", live = false, line = "Last here yesterday", canRing = false, canSend = true, sending = MenuSending("report.pdf, when it’s back", null).takeIf { sending }),
        ),
        playing = dev.opengarden.desktop.MenuPlaying("p10", "Playing on Pixel 10 Pro", "Midnight City", "M83 · YouTube Music", playing = true).takeIf { !sending },
        ring = {}, send = {}, drop = { _, _ -> }, open = {}, media = { _, _ -> },
    )

    fun windows(): List<Sample> = listOf(
        Sample("pc-join", 1080, 700) { DesktopJoinScreen(code, null) {} },
        Sample("pc-join-no-wifi", 1080, 700) { DesktopJoinScreen(null, "Connect this PC to Wi-Fi. The phone and the PC need to be on the same network.") {} },
        Sample("pc-garden", 1080, 700) {
            DesktopGardenScreen(
                pcGarden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with two devices", "An image, 2 minutes ago, from this PC"), {},
                airPodsElsewhere,
            )
        },
        Sample("pc-garden-dark", 1080, 700, dark = true) {
            DesktopGardenScreen(pcGarden, Place.Garden, {}, noAdd, {}, DesktopClipboardView(true, "Shared with two devices", null), {}, airPodsElsewhere)
        },
        Sample("pc-mac", 1080, 700) { DesktopGardenScreen(pcGarden, Place.Device(MAC), {}, noAdd, {}) },
        Sample("pc-airpods", 1080, 700) {
            DesktopGardenScreen(
                pcGarden, Place.Device("AA:BB:CC:DD:EE:01"), {}, noAdd, {}, null, {},
                DesktopEarbudsView("AA:BB:CC:DD:EE:01", "AirPods Pro", PictureOf(DeviceKind.EARBUDS, "AirPods Pro 3"), "On this PC", live = true, here = true, choices = listOf(true, true, false)),
            )
        },
        Sample("pc-this-pc", 1080, 700) { DesktopGardenScreen(pcGarden, Place.Device(PC), {}, noAdd, {}, atLogin = true) },
        Sample("pc-add", 1080, 700) { DesktopGardenScreen(pcGarden, Place.Add, {}, DesktopAdd(code, null, "Pixel 10 Pro"), {}) },
        Sample("pc-menu", 380, 660) {
            MenuPanel(pcGarden, airPodsElsewhere, DesktopClipboardView(true, "Shared with two devices", "Text, just now, from Pixel 10 Pro"), {}, {}, {}, {}, menuQuick())
        },
        Sample("pc-menu-dark", 380, 660, dark = true) {
            MenuPanel(pcGarden, airPodsElsewhere, DesktopClipboardView(true, "Shared with two devices", "Text, just now, from Pixel 10 Pro"), {}, {}, {}, {}, menuQuick(sending = true))
        },
        Sample("icon-windows", 512, 512) { WindowsIcon() },
        // What other devices are doing with this PC.
        happeningPanel("pc-menu-happening", more = true, windows = true),
        // Device pages on the PC: the Mac's iMessage, and a phone's files.
        Sample("pc-page-mac-messages", 1200, 780) {
            Page(pages(), MAC, Category.MESSAGES) { DesktopGardenScreen(pcPagesGarden, Place.Device(MAC), {}, noAdd, {}) }
        },
        Sample("pc-page-phone-files", 1200, 780) {
            Page(pages(), PRO, Category.FILES) { DesktopGardenScreen(pcPagesGarden, Place.Device(PRO), {}, noAdd, {}) }
        },
        // A Mac's files from the PC: its Desktop asks there first, so its places show, nothing opened.
        Sample("pc-page-mac-files", 1200, 780) {
            Page(pages(), MAC, Category.FILES) { DesktopGardenScreen(pcPagesGarden, Place.Device(MAC), {}, noAdd, {}) }
        },
        Sample("pc-this-pc-page", 1200, 780) {
            Page(pages(), PC, Category.OVERVIEW) { DesktopGardenScreen(pcPagesGarden, Place.Device(PC), {}, noAdd, {}, atLogin = true) }
        },
    )
}

/** OpenGarden's icon in the shape macOS gives app icons: the mark on the accent, with room around it. */
@Composable
fun AppIcon() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize(0.805f).clip(RoundedCornerShape(percent = 22)).background(Palette.Light.accent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Mark, Color.White, 310.dp)
        }
    }
}

/** OpenGarden's icon as Windows shows app icons: the mark on the accent, filling the square, its corners gently rounded. */
@Composable
fun WindowsIcon() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize(0.94f).clip(RoundedCornerShape(percent = 18)).background(Palette.Light.accent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Mark, Color.White, 360.dp)
        }
    }
}

/** Folders chosen on a phone from Google Play, for its own page. */
private class ChosenFolders(override val names: List<String>) : dev.opengarden.ui.SharedFolders {
    override fun add() {}
    override fun remove(name: String) {}
}
