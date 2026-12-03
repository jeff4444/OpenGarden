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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.opengarden.core.ClipboardSync
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.HandoffLog
import dev.opengarden.core.Member
import dev.opengarden.core.PictureShare
import dev.opengarden.core.Qr
import dev.opengarden.core.live.LiveService
import dev.opengarden.ui.ConfirmSheet
import dev.opengarden.ui.MergeWords
import dev.opengarden.ui.LocalLook
import dev.opengarden.ui.PictureOf
import dev.opengarden.ui.Wording
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import java.awt.Dimension
import kotlin.concurrent.thread

/** Set with -Dopengarden.debug=true: prints pairing codes as they are shown, for tests to read. Never set in a build people use. */
private val debug = System.getProperty("opengarden.debug") == "true"

/**
 * The desktop app, the same on a Mac and on Windows: the garden window, the panel that opens from
 * the app's mark in the menu bar or the notification area, the shared clipboard, hand-off and the
 * pictures of devices. What differs between the two comes from [host].
 */
fun desktopApp(host: Host, args: Array<String>) {
    val desktop = host.desktop
    // Opened at login, it starts with no window, as just its mark; so too when started to send files (Windows' Send to).
    val shownState = mutableStateOf("--hidden" !in args && "--send-to" !in args)
    // Each time the window is asked for again, so it comes to the front even when already open.
    val askedFor = mutableStateOf(0)
    // Each time the panel is asked for from elsewhere (a notification pressed): it opens where the pointer is.
    val panelAskedFor = mutableStateOf(0)
    // Opened again while it runs: the copy already running shows its window, and this one stops.
    if (!host.claim {
            shownState.value = true
            askedFor.value++
        }
    ) return
    host.prepare()
    // What only the system's own frameworks can do. Without it the garden still works; the features that need it don't.
    val native = host.startNative()
    // Bluetooth has a native process to itself. macOS stops a process that touches Bluetooth
    // without the person's leave (or, run outside the app, without the words that ask for it),
    // and that must never take the clipboard and finding other members down with it.
    val radio = if (System.getProperty("opengarden.handoff") == "off") null else host.startNative()
    val platform = host.platform(native)
    // The system's picture of this computer, cut close: what it shows of itself and gives the garden.
    val ownImage = runCatching { platform.picture()?.let(::trimmed) }.getOrNull()
    val ownPicture: Painter? = ownImage?.let { BitmapPainter(it.toComposeImageBitmap()) }

    val settings = Settings(platform.folder)
    val login = host.atLogin()

    application {
        var state by remember { mutableStateOf(Member.State()) }
        val member = remember { Member(platform) { state = it } }
        var lastShared by remember { mutableStateOf<ClipboardSync.Shared?>(null) }
        // Who really shares their clipboard, which is not everyone who is nearby.
        var sharingWith by remember { mutableStateOf(emptySet<String>()) }
        var sharing by remember { mutableStateOf(settings.clipboard) }
        var airPods by remember { mutableStateOf<DesktopHandoff.Status?>(null) }
        var choices by remember { mutableStateOf(listOf(settings.handoff, settings.takeFromBusy, settings.follow)) }
        val handoff = remember {
            radio?.let { DesktopHandoff(it, member, settings, desktop.kind, describe = desktop.kind == DeviceKind.PC, log = HandoffLog(java.io.File(platform.folder, "handoff.log"))) }?.also { h -> h.onChange = { airPods = h.status } }
        }
        val clipboard = remember {
            native?.let { DesktopClipboard(it, member, platform.folder) }?.also { board ->
                board.sync.enabled = settings.clipboard
                board.sync.onShared = { lastShared = it }
                board.sync.onSharingWith = { sharingWith = board.sync.sharingWith() }
            }
        }
        // Pictures of the garden's devices, as their owners drew them: this computer's, and those other computers gave.
        val shared = remember { mutableStateMapOf<String, Painter>() }
        val pictures = remember {
            val folder = java.io.File(platform.folder, "pictures")
            fun show(device: String, file: java.io.File?) {
                val painter = runCatching { file?.let { BitmapPainter(javax.imageio.ImageIO.read(it).toComposeImageBitmap()) } }.getOrNull()
                if (painter != null) shared[device] = painter else shared.remove(device)
            }
            PictureShare(member, folder).also { share ->
                for (file in folder.listFiles().orEmpty()) if (file.name.endsWith(".png")) show(file.name.removeSuffix(".png"), file)
                share.onPicture = { device -> show(device, share.file(device)) }
                member.add(share)
            }
        }
        // Device pages: this computer serves what its sources hold, and looks at the other devices'.
        val services = remember {
            dev.opengarden.core.pages.DeviceServices(member, host.sources(native, platform), java.io.File(platform.folder, "pages"))
                .also { member.add(it) }
                .also { host.serving(it) }
        }
        // The system's share menus (the Mac's Share menu, Windows' Send to): the garden's devices
        // that take files, each with its picture, and sending to one in a single step.
        remember {
            DesktopShare(member, services.pages, platform.folder) { of, dark ->
                drawPicture(of, dark) { DesktopLook(dark = dark, ownPicture = ownPicture, ownModel = platform.model, shared = shared, desktop = desktop) { it() } }
            }.also { host.shareMenu(it) }
        }
        // Live sessions: a phone's screen and what it plays, here; this computer's screen on a
        // phone. Made even where the platform has no part in them yet (host.live is null), so this
        // computer tells the garden it offers nothing and isn't asked.
        val live = remember {
            LiveService(member, host.live(native, platform), java.io.File(platform.folder, "live")).also {
                member.add(it)
                host.nameDevices { id -> member.state.devices.firstOrNull { device -> device.id == id }?.name }
            }
        }
        val webcam = remember(live) { host.webcam(live) }
        // What other devices are doing with this computer: the panel's card and the system's notifications.
        val activities = remember {
            DesktopActivities(host, reveal = { file -> DesktopPageHost(desktop).reveal(file) }, opened = { panelAskedFor.value++ }).also { made ->
                made.start(services, live, desktop.self, member) { id -> member.state.devices.firstOrNull { it.id == id }?.name }
                if (debug) made.debug(platform.folder, desktop.self)
            }
        }
        var happening by remember { mutableStateOf(activities.feed.current) }
        DisposableEffect(activities) {
            val listening = activities.feed.listen { _, _ -> happening = activities.feed.current }
            onDispose { listening.close() }
        }
        // "Show this Mac on a phone" in the panel: each linked phone that can show a computer's
        // screen, by name, for the person to choose; then the platform's picker and the session.
        // Hidden where there's none.
        val showOn = remember(live) { host.showHere() }
        val showPhones = state.devices
            .filter { it.kind == DeviceKind.PHONE && it.id in state.linked && live.offer(it.id)?.shows?.contains(dev.opengarden.core.live.Kind.COMPUTER) == true }
            .sortedBy { it.name.lowercase() }
            .map { MenuPhone(it.id, it.name) }
        LaunchedEffect(state.selfId) {
            if (state.selfId.isEmpty() || ownImage == null) return@LaunchedEffect
            val png = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(ownImage, "png", it) }.toByteArray()
            thread { runCatching { pictures.own(png) } }
        }
        var shown by shownState
        var atLogin by remember { mutableStateOf(login?.on) }
        var place by remember { mutableStateOf<Place>(Place.Garden) }
        // A Mac shows the app in the Dock only while the window is open: closed, it lives in the menu bar.
        // The window appears once that is done: opened while the app was in the menu bar only, it
        // could land on another app's full-screen Space and stay there, out of sight (finding 24).
        var ready by remember { mutableStateOf(false) }
        LaunchedEffect(shown) {
            if (!shown) ready = false
            withContext(Dispatchers.IO) { host.windowShown(shown) }
            ready = shown
        }

        // "2 minutes ago" has to keep up with the clock.
        val now by produceState(System.currentTimeMillis()) {
            while (true) {
                delay(20_000)
                value = System.currentTimeMillis()
            }
        }
        fun name(id: String) = state.devices.firstOrNull { it.id == id }?.name
        val clipboardView = clipboard?.let {
            DesktopClipboardView(
                on = sharing,
                // "Nobody connected" would be wrong when a device is connected and only isn't sharing.
                with = state.linked.filter { it in sharingWith }.mapNotNull(::name).sorted().let { names ->
                    if (names.isEmpty() && state.linked.isNotEmpty()) "Not shared with anyone yet" else Wording.sharedWith(names)
                },
                waiting = Wording.notSharing(state.devices.filter { it.id in state.linked && it.id !in sharingWith && it.kind != DeviceKind.EARBUDS }),
                last = lastShared?.let { shared -> Wording.lastShared(shared.clip, shared.from?.let { from -> name(from) ?: "another device" }, shared.at, here = desktop.self, now = now) },
            )
        }
        val airPodsView = airPods?.let { seen ->
            val record = state.devices.firstOrNull { it.id == seen.address }
            DesktopEarbudsView(
                id = seen.address,
                name = record?.name ?: seen.name,
                picture = record?.let { PictureOf(it) } ?: PictureOf(DeviceKind.EARBUDS),
                line = when {
                    // What hand-off couldn't put right by itself; "Bring them here" tries again.
                    seen.trouble != null -> seen.trouble
                    seen.here -> "On ${desktop.self}" + if (seen.playing) " · Playing" else ""
                    seen.holder != null -> "On ${name(seen.holder) ?: "another device"}" + if (seen.holderPlaying) " · Playing" else ""
                    seen.nearby -> "Nearby"
                    else -> "Not nearby"
                },
                live = seen.here || seen.holder != null,
                here = seen.here,
                choices = choices,
            )
        }
        val onClipboard: (Boolean) -> Unit = { on ->
            sharing = on
            settings.clipboard = on
            clipboard?.sync?.enabled = on
        }
        val onBring: (Boolean) -> Unit = { here -> if (here) handoff?.bringHere() else handoff?.letGo() }
        val quit = {
            thread {
                // Sessions end first, while the links can still tell the other ends.
                runCatching { live?.close() }
                runCatching { member.close() }
                // Their goodbyes: the native layers undo what must not outlast the app.
                runCatching { native?.close() }
                runCatching { radio?.close() }
            }
            exitApplication()
        }
        val dark = isSystemInDarkTheme()

        // Closing the window leaves OpenGarden as its mark (in the menu bar, or the notification
        // area), still linked to the garden. A click on the mark opens the panel.
        var panelAt by remember { mutableStateOf<java.awt.Point?>(null) }
        // A click on the mark while the panel is open reaches the mark after the panel has closed
        // itself, having lost the focus to it: that click must not open it again.
        var panelClosedAt by remember { mutableStateOf(0L) }
        // Asked for by a notification: it opens by the pointer, which is on the notification, in
        // the corner of the screen where the system shows them.
        LaunchedEffect(panelAskedFor.value) {
            if (panelAskedFor.value == 0 || panelAt != null) return@LaunchedEffect
            panelAt = runCatching { java.awt.MouseInfo.getPointerInfo().location }.getOrNull() ?: java.awt.Point(Int.MAX_VALUE / 2, 0)
        }
        var trayIcon by remember { mutableStateOf<java.awt.TrayIcon?>(null) }
        // The mark has a dot while another device is doing something with this computer that goes on.
        val busy = happening.any { it.ongoing }
        LaunchedEffect(trayIcon, busy) {
            val icon = trayIcon ?: return@LaunchedEffect
            runCatching { icon.image = host.trayImage(busy) }
        }
        DisposableEffect(Unit) {
            // A click on the app in the Dock (or opening it again) brings the window back.
            runCatching {
                java.awt.Desktop.getDesktop().addAppEventListener(java.awt.desktop.AppReopenedListener { shown = true; askedFor.value++ })
            }
            val icon = runCatching {
                java.awt.TrayIcon(host.trayImage(), "OpenGarden").apply {
                    isImageAutoSize = true
                    addActionListener { shown = true; askedFor.value++ }
                    addMouseListener(object : java.awt.event.MouseAdapter() {
                        override fun mousePressed(event: java.awt.event.MouseEvent) {
                            val reopening = System.currentTimeMillis() - panelClosedAt < 300
                            panelAt = if (panelAt == null && !reopening) java.awt.Point(event.xOnScreen, event.yOnScreen) else null
                        }
                    })
                }.also { java.awt.SystemTray.getSystemTray().add(it) }
            }.getOrNull()
            trayIcon = icon
            onDispose { icon?.let { java.awt.SystemTray.getSystemTray().remove(it) } }
        }
        panelAt?.let { at ->
            val size = DpSize(380.dp, 660.dp)
            val where = panelPosition(at, size.width.value.toInt(), size.height.value.toInt())
            Window(
                onCloseRequest = { panelAt = null },
                title = "OpenGarden",
                undecorated = true,
                transparent = true,
                resizable = false,
                alwaysOnTop = true,
                state = rememberWindowState(size = size, position = WindowPosition(where.x.dp, where.y.dp)),
            ) {
                // When files were last dropped on it: it stays open to show them going.
                var droppedAt by remember { mutableStateOf(0L) }
                // It goes away when the person clicks anywhere else. Dragging files from Finder
                // takes the focus too, as the drag starts: while a button is held it stays open for
                // the drop, and goes once the button is up if nothing was dropped on it.
                DisposableEffect(Unit) {
                    fun close() {
                        if (panelAt !== at) return
                        panelAt = null
                        panelClosedAt = System.currentTimeMillis()
                    }
                    val watch = object : java.awt.event.WindowFocusListener {
                        override fun windowGainedFocus(event: java.awt.event.WindowEvent) {}
                        override fun windowLostFocus(event: java.awt.event.WindowEvent) {
                            if (!host.pointerHeld()) return close()
                            thread(name = "panel-drag", isDaemon = true) {
                                val until = System.currentTimeMillis() + 120_000
                                while (host.pointerHeld() && System.currentTimeMillis() < until) Thread.sleep(40)
                                Thread.sleep(400)
                                java.awt.EventQueue.invokeLater {
                                    if (!window.isFocused && System.currentTimeMillis() - droppedAt > 2_000) close()
                                }
                            }
                        }
                    }
                    window.addWindowFocusListener(watch)
                    onDispose { window.removeWindowFocusListener(watch) }
                }
                if (debug) {
                    // For tests: writes the panel's own picture to panel.png, and closes it, when a file named "snap-panel" appears.
                    LaunchedEffect(Unit) {
                        while (true) {
                            delay(500)
                            val ask = java.io.File(platform.folder, "snap-panel")
                            if (!ask.exists()) continue
                            ask.delete()
                            snap(window, java.io.File(platform.folder, "panel.png"))
                            if (panelAt === at) panelAt = null
                        }
                    }
                }
                // With no window open the app is in the menu bar only: it comes forward first, so the panel gets the focus.
                LaunchedEffect(Unit) {
                    host.comeForward()
                    delay(60)
                    window.toFront()
                    window.requestFocus()
                }
                val quick = rememberMenuQuick(
                    services.pages,
                    state,
                    host,
                    open = { id ->
                        place = Place.Device(id)
                        shown = true
                        askedFor.value++
                        panelAt = null
                    },
                    dropped = {
                        droppedAt = System.currentTimeMillis()
                        // Back in front, so the next click elsewhere closes it as usual.
                        host.comeForward()
                        java.awt.EventQueue.invokeLater {
                            window.toFront()
                            window.requestFocus()
                        }
                    },
                    live = live,
                )
                DesktopLook(dark = dark, ownPicture = ownPicture, ownModel = platform.model, shared = shared, desktop = desktop) {
                  androidx.compose.runtime.CompositionLocalProvider(dev.opengarden.ui.LocalLive provides live, dev.opengarden.ui.LocalWebcam provides webcam) {
                    MenuPanel(
                        state = state,
                        airPods = airPodsView,
                        clipboard = clipboardView,
                        onBring = onBring,
                        onClipboard = onClipboard,
                        onOpen = {
                            shown = true
                            askedFor.value++
                            panelAt = null
                        },
                        onQuit = quit,
                        quick = quick,
                        showOn = showPhones,
                        onShowHere = showOn?.let { show ->
                            { phone ->
                                panelAt = null
                                show(phone)
                            }
                        },
                        happening = MenuHappening(
                            activities = happening,
                            reveal = DesktopPageHost(desktop).reveal,
                            canShow = { DesktopActivities.files(it).isNotEmpty() },
                            stop = activities::stop,
                            show = activities::show,
                            clear = activities::cleared,
                            now = now,
                        ),
                    )
                  }
                }
            }
        }

        if (shown) {
            Window(
                onCloseRequest = { shown = false },
                title = "OpenGarden",
                icon = remember { host.windowIcon() },
                visible = ready,
                state = rememberWindowState(size = DpSize(1080.dp, 700.dp), position = WindowPosition.Aligned(Alignment.Center)),
            ) {
                DisposableEffect(Unit) {
                    window.minimumSize = Dimension(920, 620)
                    onDispose {}
                }
                // How the window's top looks, which follows light and dark.
                DisposableEffect(dark) {
                    host.decorate(window, dark)
                    onDispose {}
                }
                // Asked for again (opening the app again, the Dock, the panel's "Open OpenGarden"), it
                // comes to the Space the person is on and to the front, even if it was left elsewhere.
                LaunchedEffect(askedFor.value, ready) {
                    if (!ready) return@LaunchedEffect
                    if (askedFor.value > 0) {
                        host.bringHere()
                        delay(80)
                    }
                    window.toFront()
                }
                // Just opened from another app's full-screen Space, the window lands there, and macOS
                // then takes the person to the desktop without it: for two seconds it follows them.
                LaunchedEffect(ready) {
                    if (!ready) return@LaunchedEffect
                    repeat(20) {
                        delay(100)
                        host.bringHere()
                    }
                }
                if (debug) {
                    // For tests: writes the window's own picture to window.png when a file named "snap" appears beside the garden.
                    LaunchedEffect(Unit) {
                        while (true) {
                            delay(500)
                            val ask = java.io.File(platform.folder, "snap")
                            if (!ask.exists()) continue
                            ask.delete()
                            snap(window, java.io.File(platform.folder, "window.png"))
                        }
                    }
                }
                DesktopLook(dark = dark, ownPicture = ownPicture, ownModel = platform.model, shared = shared, desktop = desktop) {
                  androidx.compose.runtime.CompositionLocalProvider(
                      dev.opengarden.ui.LocalDevicePages provides services.pages,
                      dev.opengarden.ui.LocalSharing provides services.sharing,
                      dev.opengarden.ui.LocalLive provides live,
                      dev.opengarden.ui.LocalWebcam provides webcam,
                      dev.opengarden.ui.LocalPageHost provides remember { DesktopPageHost(desktop, host.dragOut()?.let { it to DragFetch(services.pages) }) },
                  ) {
                    when (state.inGarden) {
                        null -> Box(Modifier.fillMaxSize().background(LocalLook.current.colors.ground))
                        false -> Joining(member, platform)
                        true -> InGarden(
                            member,
                            state,
                            clipboard = clipboardView,
                            onClipboard = onClipboard,
                            airPods = airPodsView,
                            onBring = onBring,
                            onChoice = { which, on ->
                                when (which) {
                                    0 -> settings.handoff = on
                                    1 -> settings.takeFromBusy = on
                                    else -> settings.follow = on
                                }
                                choices = listOf(settings.handoff, settings.takeFromBusy, settings.follow)
                                handoff?.settingsChanged()
                            },
                            atLogin = atLogin,
                            onAtLogin = { on ->
                                login?.on = on
                                atLogin = login?.on
                            },
                            place = place,
                            onPlace = { place = it },
                        )
                    }
                  }
                }
            }
        }

        // Another device wants to see or use this computer: the person here is asked first, in a
        // small window of its own above everything else (security #6). Closing it is a no; no
        // answer at all is a no after a minute.
        var asking by remember { mutableStateOf(live.questions) }
        DisposableEffect(live) {
            val listening = live.listen(object : dev.opengarden.core.live.LiveListener {
                override fun questionsChanged(questions: List<dev.opengarden.core.live.Question>) {
                    java.awt.EventQueue.invokeLater { asking = questions }
                }
            })
            onDispose { listening.close() }
        }
        asking.firstOrNull()?.let { question ->
            androidx.compose.runtime.key(question.id) {
                Window(
                    onCloseRequest = { live.answer(question.id, false) },
                    title = "OpenGarden",
                    icon = remember { host.windowIcon() },
                    resizable = false,
                    alwaysOnTop = true,
                    state = rememberWindowState(size = DpSize(440.dp, 200.dp), position = WindowPosition.Aligned(Alignment.Center)),
                ) {
                    LaunchedEffect(Unit) {
                        window.toFront()
                        window.requestFocus()
                    }
                    DesktopLook(dark = dark, ownPicture = ownPicture, ownModel = platform.model, shared = shared, desktop = desktop) {
                        Box(Modifier.fillMaxSize().background(LocalLook.current.colors.ground)) {
                            dev.opengarden.ui.LiveQuestion(question, desktop.self) { allow -> live.answer(question.id, allow) }
                        }
                    }
                }
            }
        }
    }
}

/** For tests: writes [window]'s own picture to [file]. */
private fun snap(window: java.awt.Window, file: java.io.File) {
    runCatching {
        fun find(c: java.awt.Component): org.jetbrains.skiko.SkiaLayer? =
            c as? org.jetbrains.skiko.SkiaLayer ?: (c as? java.awt.Container)?.components?.firstNotNullOfOrNull(::find)
        find(window)?.screenshot()?.let { file.writeBytes(Image.makeFromBitmap(it).encodeToData()!!.bytes) }
    }.onFailure { println("SNAP-FAILED " + it) }
}

/**
 * Where the panel opens for a click at [at] on the app's mark: under it when the mark is at the
 * top of the screen (a Mac's menu bar), above it when it is at the bottom (Windows' taskbar),
 * centred on the click and kept on the screen.
 */
private fun panelPosition(at: java.awt.Point, width: Int, height: Int): java.awt.Point {
    val environment = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
    val screen = environment.screenDevices.map { it.defaultConfiguration }.firstOrNull { it.bounds.contains(at) } ?: environment.defaultScreenDevice.defaultConfiguration
    val bounds = screen.bounds
    val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(screen)
    val left = (at.x - width / 2).coerceIn(bounds.x + 8, bounds.x + bounds.width - width - 8)
    val top = if (at.y < bounds.y + bounds.height / 2) bounds.y + insets.top + 6 else bounds.y + bounds.height - insets.bottom - height - 12
    return java.awt.Point(left, top)
}

/**
 * A picture without the clear space around what it shows. macOS's picture of a Mac leaves a wide
 * margin, which would make the Mac look small beside devices whose pictures fill their frame.
 */
private fun trimmed(file: java.io.File): java.awt.image.BufferedImage {
    val image = javax.imageio.ImageIO.read(file)
    var left = image.width; var top = image.height; var right = -1; var bottom = -1
    for (y in 0 until image.height) for (x in 0 until image.width) {
        if ((image.getRGB(x, y) ushr 24) > 8) {
            if (x < left) left = x
            if (x > right) right = x
            if (y < top) top = y
            if (y > bottom) bottom = y
        }
    }
    return if (right < left) image else image.getSubimage(left, top, right - left + 1, bottom - top + 1)
}

/**
 * OpenGarden's mark, drawn with [g]'s colour into the square of [side] pixels at ([x], [y]): for the
 * menu bar (black, which macOS turns white on a dark one) and the notification area.
 */
fun drawMark(g: java.awt.Graphics2D, side: Double, x: Double = 0.0, y: Double = 0.0) {
    g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY)
    g.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE)
    val u = side / 100.0
    fun h(value: Double) = x + value * u
    fun v(value: Double) = y + value * u
    g.stroke = java.awt.BasicStroke((9.4 * u).toFloat(), java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
    // Open courtyard ring matching Icons.Mark (center 48.495, 51.505; radius 30; +12° to -102° clockwise).
    val r = 30.0 * u
    g.draw(java.awt.geom.Arc2D.Double(h(48.495) - r, v(51.505) - r, 2 * r, 2 * r, -12.0, -246.0, java.awt.geom.Arc2D.OPEN))
    // Emerging leaf with rounded inner stem slit matching Icons.Mark.
    val leaf = java.awt.geom.Path2D.Double().apply {
        moveTo(h(47.02), v(49.44))
        lineTo(h(62.79), v(33.67))
        curveTo(h(63.768), v(32.692), h(65.352), v(32.692), h(66.33), v(33.67))
        curveTo(h(67.308), v(34.648), h(67.308), v(36.232), h(66.33), v(37.21))
        lineTo(h(50.56), v(52.98))
        curveTo(h(49.00), v(54.53), h(50.49), v(56.30), h(54.02), v(57.01))
        curveTo(h(59.26), v(58.00), h(67.39), v(55.24), h(73.54), v(47.96))
        curveTo(h(80.40), v(39.96), h(83.65), v(26.95), h(84.36), v(15.64))
        curveTo(h(73.05), v(16.35), h(60.04), v(19.60), h(52.04), v(26.46))
        curveTo(h(44.76), v(32.61), h(42.00), v(40.74), h(42.99), v(45.98))
        curveTo(h(43.70), v(49.51), h(45.47), v(51.00), h(47.02), v(49.44))
        closePath()
    }
    g.fill(leaf)
}

/** Not in a garden yet: show a code and wait for a phone to scan it. */
@Composable
private fun Joining(member: Member, platform: Member.Platform) {
    val desktop = LocalDesktop.current
    val scope = rememberCoroutineScope()
    // Null until asked once; empty when this computer has no address to put in a code.
    var code by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        var madeFor: List<String>? = null
        while (true) {
            // The code holds this computer's address, so a change of network needs a new one.
            val addresses = withContext(Dispatchers.IO) { platform.addresses() }
            if (addresses != madeFor) {
                madeFor = addresses
                code = withContext(Dispatchers.IO) {
                    if (addresses.isEmpty()) "".also { member.stopRequest() } else runCatching { member.request() }.getOrDefault("")
                }
                if (debug && !code.isNullOrEmpty()) println("JOIN-CODE $code")
            }
            delay(3_000)
        }
    }
    DisposableEffect(Unit) {
        onDispose { thread { runCatching { member.stopRequest() } } }
    }
    DesktopJoinScreen(
        code = remember(code) { code?.takeIf { it.isNotEmpty() }?.let(Qr::encode) },
        problem = "Connect ${desktop.self} to Wi-Fi. The phone and the ${desktop.name} need to be on the same network.".takeIf { code == "" },
        onStart = { scope.launch(Dispatchers.IO) { member.start() } },
    )
}

@Composable
private fun InGarden(
    member: Member,
    state: Member.State,
    clipboard: DesktopClipboardView?,
    onClipboard: (Boolean) -> Unit,
    airPods: DesktopEarbudsView?,
    onBring: (Boolean) -> Unit,
    onChoice: (Int, Boolean) -> Unit,
    atLogin: Boolean?,
    onAtLogin: (Boolean) -> Unit,
    place: Place,
    onPlace: (Place) -> Unit,
) {
    val desktop = LocalDesktop.current
    val scope = rememberCoroutineScope()
    var removing by remember { mutableStateOf<String?>(null) }

    // A device that is no longer in the garden has no page to show.
    val shown = place
    if (shown is Place.Device && state.devices.none { it.id == shown.id }) onPlace(Place.Garden)

    // The invite is only made, and only kept, while the add-a-device pane is open.
    var invite by remember { mutableStateOf<String?>(null) }
    var before by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(place == Place.Add) {
        invite = null
        if (place != Place.Add) return@LaunchedEffect
        before = state.devices.map { it.id }.toSet()
        while (true) {
            invite = withContext(Dispatchers.IO) { member.invite() } ?: ""
            if (debug && !invite.isNullOrEmpty()) println("INVITE $invite")
            delay(3_000)
        }
    }
    val joined = state.devices.firstOrNull { it.id !in before && it.kind != DeviceKind.EARBUDS }?.name.takeIf { place == Place.Add }

    // Merging another garden with this one: asked first, then a code is shown while the pane is open.
    var askingMerge by remember { mutableStateOf(false) }
    var merging by remember { mutableStateOf(false) }
    var mergeCode by remember { mutableStateOf<String?>(null) }
    var mergedFrom by remember { mutableStateOf<String?>(null) }
    val gardenNow = member.gardenId
    LaunchedEffect(merging, place == Place.Add) {
        mergeCode = null
        if (!merging || place != Place.Add) return@LaunchedEffect
        val from = gardenNow
        var madeFor: List<String>? = null
        while (member.gardenId == from) {
            val addresses = withContext(Dispatchers.IO) { runCatching { member.addresses() }.getOrDefault(emptyList()) }
            if (addresses != madeFor) {
                madeFor = addresses
                mergeCode = withContext(Dispatchers.IO) { runCatching { member.requestMerge() }.getOrNull() }
                if (debug && mergeCode != null) println("MERGE-CODE $mergeCode")
            }
            delay(1_000)
        }
        // The two are one.
        mergedFrom = from
        merging = false
    }
    DisposableEffect(merging) {
        onDispose { if (merging) thread { runCatching { member.stopRequest() } } }
    }

    DesktopGardenScreen(
        state = state,
        place = place,
        onPlace = onPlace,
        add = DesktopAdd(
            code = remember(invite) { invite?.takeIf { it.isNotEmpty() }?.let(Qr::encode) },
            problem = "Connect ${desktop.self} to Wi-Fi to add a device. The two need to be on the same network.".takeIf { invite == "" },
            joined = joined,
            mergeCode = remember(mergeCode) { mergeCode?.let(Qr::encode) }.takeIf { merging },
            onMerge = { askingMerge = true },
            onStopMerge = {
                merging = false
                thread { runCatching { member.stopRequest() } }
            },
            merged = mergedFrom != null && mergedFrom != gardenNow,
        ),
        onRemove = { removing = it },
        clipboard = clipboard,
        onClipboard = onClipboard,
        airPods = airPods,
        onBring = onBring,
        onChoice = onChoice,
        atLogin = atLogin,
        onAtLogin = onAtLogin,
    )

    if (askingMerge) {
        ConfirmSheet(
            title = MergeWords.TITLE,
            body = listOfNotNull(MergeWords.howHere(desktop.self), MergeWords.leftBehind(MergeWords.behind(state.devices, state.selfId))).joinToString("\n\n"),
            yes = "Show the code",
            onYes = {
                askingMerge = false
                merging = true
            },
            onNo = { askingMerge = false },
            danger = false,
        )
    }

    val id = removing
    val record = state.devices.firstOrNull { it.id == id }
    if (id != null && record != null) {
        if (id == state.selfId) {
            ConfirmSheet(
                title = "Leave your garden?",
                body = "${desktop.self.replaceFirstChar { it.uppercase() }} forgets the garden, and your other devices stop seeing it. You can join again with one scan.",
                yes = "Leave",
                onYes = {
                    removing = null
                    scope.launch(Dispatchers.IO) { member.leave() }
                },
                onNo = { removing = null },
            )
        } else {
            ConfirmSheet(
                title = "Remove ${record.name}?",
                body = "It leaves your garden the next time it’s connected, and stops sharing with your other devices. It can join again with one scan.",
                yes = "Remove",
                onYes = {
                    removing = null
                    scope.launch(Dispatchers.IO) { member.remove(id) }
                },
                onNo = { removing = null },
            )
        }
    }
}
