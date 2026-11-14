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

package dev.opengarden.mac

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
import dev.opengarden.core.Member
import dev.opengarden.core.PictureShare
import dev.opengarden.core.Qr
import dev.opengarden.ui.ConfirmSheet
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

fun main(args: Array<String>) {
    // Lets the black mark in the menu bar turn white on a dark menu bar, like the system's own.
    System.setProperty("apple.awt.enableTemplateImages", "true")
    // What only Apple's frameworks can do. Without it the garden still works; the features that need it don't.
    val native = Native.start()
    // Bluetooth has a native process to itself. macOS stops a process that touches Bluetooth
    // without the person's leave (or, run outside the app, without the words that ask for it),
    // and that must never take the clipboard and finding other members down with it.
    val radio = if (System.getProperty("opengarden.handoff") == "off") null else Native.start()
    val platform = MacPlatform(native)
    // macOS's picture of this Mac, cut close: what this Mac shows of itself and gives the garden.
    val ownImage = runCatching { platform.picture()?.let(::trimmed) }.getOrNull()
    val ownPicture: Painter? = ownImage?.let { BitmapPainter(it.toComposeImageBitmap()) }

    val settings = MacSettings(platform.folder)

    application {
        var state by remember { mutableStateOf(Member.State()) }
        val member = remember { Member(platform) { state = it } }
        var lastShared by remember { mutableStateOf<ClipboardSync.Shared?>(null) }
        // Who really shares their clipboard, which is not everyone who is nearby.
        var sharingWith by remember { mutableStateOf(emptySet<String>()) }
        var sharing by remember { mutableStateOf(settings.clipboard) }
        var airPods by remember { mutableStateOf<MacHandoff.Status?>(null) }
        var choices by remember { mutableStateOf(listOf(settings.handoff, settings.takeFromBusy, settings.follow)) }
        val handoff = remember {
            radio?.let { MacHandoff(it, member, settings) }?.also { h -> h.onChange = { airPods = h.status } }
        }
        val clipboard = remember {
            native?.let { MacClipboard(it, member, platform.folder) }?.also { board ->
                board.sync.enabled = settings.clipboard
                board.sync.onShared = { lastShared = it }
                board.sync.onSharingWith = { sharingWith = board.sync.sharingWith() }
            }
        }
        // Pictures of the garden's devices, as their owners drew them: this Mac's, and those other Macs gave.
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
        LaunchedEffect(state.selfId) {
            if (state.selfId.isEmpty() || ownImage == null) return@LaunchedEffect
            val png = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(ownImage, "png", it) }.toByteArray()
            thread { runCatching { pictures.own(png) } }
        }
        // Opened at login, it starts in the menu bar with no window.
        var shown by remember { mutableStateOf("--hidden" !in args) }
        var atLogin by remember { mutableStateOf(settings.openAtLogin) }

        // "2 minutes ago" has to keep up with the clock.
        val now by produceState(System.currentTimeMillis()) {
            while (true) {
                delay(20_000)
                value = System.currentTimeMillis()
            }
        }
        fun name(id: String) = state.devices.firstOrNull { it.id == id }?.name
        val clipboardView = clipboard?.let {
            MacClipboardView(
                on = sharing,
                // "Nobody nearby" would be wrong when a device is nearby and only isn't sharing.
                with = state.linked.filter { it in sharingWith }.mapNotNull(::name).sorted().let { names ->
                    if (names.isEmpty() && state.linked.isNotEmpty()) "Not shared with anyone yet" else Wording.sharedWith(names)
                },
                waiting = Wording.notSharing(state.devices.filter { it.id in state.linked && it.id !in sharingWith && it.kind != DeviceKind.EARBUDS }),
                last = lastShared?.let { shared -> Wording.lastShared(shared.clip, shared.from?.let { from -> name(from) ?: "another device" }, shared.at, here = "this Mac", now = now) },
            )
        }
        val airPodsView = airPods?.let { seen ->
            val record = state.devices.firstOrNull { it.id == seen.address }
            MacEarbudsView(
                id = seen.address,
                name = record?.name ?: seen.name,
                picture = record?.let { PictureOf(it) } ?: PictureOf(DeviceKind.EARBUDS),
                line = when {
                    seen.here -> "On this Mac" + if (seen.playing) " · Playing" else ""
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
            thread { runCatching { member.close() } }
            exitApplication()
        }
        val dark = isSystemInDarkTheme()

        // Closing the window leaves OpenGarden in the menu bar, still linked to the garden. A click
        // on its mark there drops the panel down.
        var panelAt by remember { mutableStateOf<java.awt.Point?>(null) }
        DisposableEffect(Unit) {
            // A click on the app in the Dock (or opening it again) brings the window back.
            runCatching {
                java.awt.Desktop.getDesktop().addAppEventListener(java.awt.desktop.AppReopenedListener { shown = true })
            }
            val icon = runCatching {
                java.awt.TrayIcon(menuBarMark(), "OpenGarden").apply {
                    isImageAutoSize = true
                    addActionListener { shown = true }
                    addMouseListener(object : java.awt.event.MouseAdapter() {
                        override fun mousePressed(event: java.awt.event.MouseEvent) {
                            panelAt = if (panelAt == null) java.awt.Point(event.xOnScreen, event.yOnScreen) else null
                        }
                    })
                }.also { java.awt.SystemTray.getSystemTray().add(it) }
            }.getOrNull()
            onDispose { icon?.let { java.awt.SystemTray.getSystemTray().remove(it) } }
        }
        panelAt?.let { at ->
            val screen = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
                .map { it.defaultConfiguration }.firstOrNull { it.bounds.contains(at) } ?: java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
            val top = screen.bounds.y + java.awt.Toolkit.getDefaultToolkit().getScreenInsets(screen).top
            val left = (at.x - 190).coerceIn(screen.bounds.x + 8, screen.bounds.x + screen.bounds.width - 388)
            Window(
                onCloseRequest = { panelAt = null },
                title = "OpenGarden",
                undecorated = true,
                transparent = true,
                resizable = false,
                alwaysOnTop = true,
                state = rememberWindowState(size = DpSize(380.dp, 560.dp), position = WindowPosition(left.dp, (top + 6).dp)),
            ) {
                // It goes away when the person clicks anywhere else.
                DisposableEffect(Unit) {
                    val watch = object : java.awt.event.WindowFocusListener {
                        override fun windowGainedFocus(event: java.awt.event.WindowEvent) {}
                        override fun windowLostFocus(event: java.awt.event.WindowEvent) { panelAt = null }
                    }
                    window.addWindowFocusListener(watch)
                    window.toFront()
                    window.requestFocus()
                    onDispose { window.removeWindowFocusListener(watch) }
                }
                MacLook(dark = dark, ownPicture = ownPicture, ownModel = platform.model, shared = shared) {
                    MenuPanel(
                        state = state,
                        airPods = airPodsView,
                        clipboard = clipboardView,
                        onBring = onBring,
                        onClipboard = onClipboard,
                        onOpen = {
                            shown = true
                            panelAt = null
                        },
                        onQuit = quit,
                    )
                }
            }
        }

        if (shown) {
            Window(
                onCloseRequest = { shown = false },
                title = "OpenGarden",
                state = rememberWindowState(size = DpSize(1080.dp, 700.dp), position = WindowPosition.Aligned(Alignment.Center)),
            ) {
                DisposableEffect(Unit) {
                    // The screens draw right to the top of the window, under its three buttons.
                    window.rootPane.putClientProperty("apple.awt.fullWindowContent", true)
                    window.rootPane.putClientProperty("apple.awt.transparentTitleBar", true)
                    window.rootPane.putClientProperty("apple.awt.windowTitleVisible", false)
                    window.minimumSize = Dimension(920, 620)
                    onDispose {}
                }
                if (debug) {
                    // For tests: writes the window's own picture to window.png when a file named "snap" appears beside the garden.
                    LaunchedEffect(Unit) {
                        while (true) {
                            delay(500)
                            val ask = java.io.File(platform.folder, "snap")
                            if (!ask.exists()) continue
                            ask.delete()
                            runCatching {
                                fun find(c: java.awt.Component): org.jetbrains.skiko.SkiaLayer? =
                                    c as? org.jetbrains.skiko.SkiaLayer ?: (c as? java.awt.Container)?.components?.firstNotNullOfOrNull(::find)
                                find(window)?.screenshot()?.let { java.io.File(platform.folder, "window.png").writeBytes(Image.makeFromBitmap(it).encodeToData()!!.bytes) }
                            }.onFailure { println("SNAP-FAILED " + it) }
                        }
                    }
                }
                MacLook(dark = dark, ownPicture = ownPicture, ownModel = platform.model, shared = shared) {
                    when (state.inGarden) {
                        null -> Box(Modifier.fillMaxSize().background(LocalLook.current.colors.ground))
                        false -> Joining(member)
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
                            atLogin = atLogin.takeIf { settings.app != null },
                            onAtLogin = { on ->
                                settings.openAtLogin = on
                                atLogin = settings.openAtLogin
                            },
                        )
                    }
                }
            }
        }
    }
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

/** OpenGarden's mark for the menu bar: black on clear, which macOS turns white on a dark menu bar. */
private fun menuBarMark(): java.awt.image.BufferedImage {
    val side = 88
    val image = java.awt.image.BufferedImage(side, side, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY)
    g.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE)
    g.color = java.awt.Color.BLACK
    val u = side / 100.0
    g.stroke = java.awt.BasicStroke((9.4 * u).toFloat(), java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
    // Open courtyard ring matching Icons.Mark (center 48.495, 51.505; radius 30; +12° to -102° clockwise).
    val cx = 48.495 * u
    val cy = 51.505 * u
    val r = 30.0 * u
    g.draw(java.awt.geom.Arc2D.Double(cx - r, cy - r, 2 * r, 2 * r, -12.0, -246.0, java.awt.geom.Arc2D.OPEN))
    // Emerging leaf with rounded inner stem slit matching Icons.Mark.
    val leaf = java.awt.geom.Path2D.Double().apply {
        moveTo(47.02 * u, 49.44 * u)
        lineTo(62.79 * u, 33.67 * u)
        curveTo(63.768 * u, 32.692 * u, 65.352 * u, 32.692 * u, 66.33 * u, 33.67 * u)
        curveTo(67.308 * u, 34.648 * u, 67.308 * u, 36.232 * u, 66.33 * u, 37.21 * u)
        lineTo(50.56 * u, 52.98 * u)
        curveTo(49.00 * u, 54.53 * u, 50.49 * u, 56.30 * u, 54.02 * u, 57.01 * u)
        curveTo(59.26 * u, 58.00 * u, 67.39 * u, 55.24 * u, 73.54 * u, 47.96 * u)
        curveTo(80.40 * u, 39.96 * u, 83.65 * u, 26.95 * u, 84.36 * u, 15.64 * u)
        curveTo(73.05 * u, 16.35 * u, 60.04 * u, 19.60 * u, 52.04 * u, 26.46 * u)
        curveTo(44.76 * u, 32.61 * u, 42.00 * u, 40.74 * u, 42.99 * u, 45.98 * u)
        curveTo(43.70 * u, 49.51 * u, 45.47 * u, 51.00 * u, 47.02 * u, 49.44 * u)
        closePath()
    }
    g.fill(leaf)
    g.dispose()
    return image
}

/** Not in a garden yet: show a code and wait for a phone to scan it. */
@Composable
private fun Joining(member: Member) {
    val scope = rememberCoroutineScope()
    // Null until asked once; empty when this Mac has no address to put in a code.
    var code by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        var madeFor: List<String>? = null
        while (true) {
            // The code holds this Mac's address, so a change of network needs a new one.
            val addresses = Member.localAddresses()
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
    MacJoinScreen(
        code = remember(code) { code?.takeIf { it.isNotEmpty() }?.let(Qr::encode) },
        problem = "Connect this Mac to Wi-Fi. The phone and the Mac need to be on the same network.".takeIf { code == "" },
        onStart = { scope.launch(Dispatchers.IO) { member.start() } },
    )
}

@Composable
private fun InGarden(
    member: Member,
    state: Member.State,
    clipboard: MacClipboardView?,
    onClipboard: (Boolean) -> Unit,
    airPods: MacEarbudsView?,
    onBring: (Boolean) -> Unit,
    onChoice: (Int, Boolean) -> Unit,
    atLogin: Boolean?,
    onAtLogin: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var place by remember { mutableStateOf<Place>(Place.Garden) }
    var removing by remember { mutableStateOf<String?>(null) }

    // A device that is no longer in the garden has no page to show.
    val shown = place
    if (shown is Place.Device && state.devices.none { it.id == shown.id }) place = Place.Garden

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

    MacGardenScreen(
        state = state,
        place = place,
        onPlace = { place = it },
        add = MacAdd(
            code = remember(invite) { invite?.takeIf { it.isNotEmpty() }?.let(Qr::encode) },
            problem = "Connect this Mac to Wi-Fi to add a device. The two need to be on the same network.".takeIf { invite == "" },
            joined = joined,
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

    val id = removing
    val record = state.devices.firstOrNull { it.id == id }
    if (id != null && record != null) {
        if (id == state.selfId) {
            ConfirmSheet(
                title = "Leave your garden?",
                body = "This Mac forgets the garden, and your other devices stop seeing it. You can join again with one scan.",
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
                body = "It leaves your garden the next time it’s nearby, and stops sharing with your other devices. It can join again with one scan.",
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
