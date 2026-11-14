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
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.opengarden.core.ClipboardSync
import dev.opengarden.core.DeviceKind
import dev.opengarden.core.Member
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
    val platform = MacPlatform(native)
    val ownPicture: Painter? = runCatching { platform.picture()?.let(::trimmed) }.getOrNull()

    val settings = MacSettings(platform.folder)

    application {
        var state by remember { mutableStateOf(Member.State()) }
        val member = remember { Member(platform) { state = it } }
        var lastShared by remember { mutableStateOf<ClipboardSync.Shared?>(null) }
        var sharing by remember { mutableStateOf(settings.clipboard) }
        var airPods by remember { mutableStateOf<MacHandoff.Status?>(null) }
        var choices by remember { mutableStateOf(listOf(settings.handoff, settings.takeFromBusy, settings.follow)) }
        val handoff = remember {
            native?.let { MacHandoff(it, member, settings) }?.also { h -> h.onChange = { airPods = h.status } }
        }
        val clipboard = remember {
            native?.let { MacClipboard(it, member, platform.folder) }?.also { board ->
                board.sync.enabled = settings.clipboard
                board.sync.onShared = { lastShared = it }
            }
        }
        // Opened at login, it starts in the menu bar with no window.
        var shown by remember { mutableStateOf("--hidden" !in args) }
        var atLogin by remember { mutableStateOf(settings.openAtLogin) }

        // Closing the window leaves OpenGarden in the menu bar, still linked to the garden.
        Tray(
            icon = MenuBarMark,
            tooltip = "OpenGarden",
            onAction = { shown = true },
            menu = {
                Item("Open OpenGarden", onClick = { shown = true })
                Item("Quit OpenGarden", onClick = {
                    thread { runCatching { member.close() } }
                    exitApplication()
                })
            },
        )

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
                MacLook(dark = isSystemInDarkTheme(), ownPicture = ownPicture, ownModel = platform.model) {
                    when (state.inGarden) {
                        null -> Box(Modifier.fillMaxSize().background(LocalLook.current.colors.ground))
                        false -> Joining(member)
                        true -> InGarden(
                            member,
                            state,
                            clipboard = clipboard?.let { ClipboardNow(sharing, lastShared) },
                            onClipboard = { on ->
                                sharing = on
                                settings.clipboard = on
                                clipboard?.sync?.enabled = on
                            },
                            airPods = airPods,
                            atLogin = atLogin.takeIf { settings.app != null },
                            onAtLogin = { on ->
                                settings.openAtLogin = on
                                atLogin = settings.openAtLogin
                            },
                            choices = choices,
                            onBring = { here -> if (here) handoff?.bringHere() else handoff?.letGo() },
                            onChoice = { which, on ->
                                when (which) {
                                    0 -> settings.handoff = on
                                    1 -> settings.takeFromBusy = on
                                    else -> settings.follow = on
                                }
                                choices = listOf(settings.handoff, settings.takeFromBusy, settings.follow)
                                handoff?.settingsChanged()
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
private fun trimmed(file: java.io.File): Painter {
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
    val shown = if (right < left) image else image.getSubimage(left, top, right - left + 1, bottom - top + 1)
    return BitmapPainter(shown.toComposeImageBitmap())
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

/** What the app knows of the shared clipboard at this moment. */
private class ClipboardNow(val on: Boolean, val last: ClipboardSync.Shared?)

@Composable
private fun InGarden(
    member: Member,
    state: Member.State,
    clipboard: ClipboardNow?,
    onClipboard: (Boolean) -> Unit,
    airPods: MacHandoff.Status?,
    atLogin: Boolean?,
    onAtLogin: (Boolean) -> Unit,
    choices: List<Boolean>,
    onBring: (Boolean) -> Unit,
    onChoice: (Int, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // "2 minutes ago" has to keep up with the clock.
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(20_000)
            value = System.currentTimeMillis()
        }
    }
    fun name(id: String) = state.devices.firstOrNull { it.id == id }?.name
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
        clipboard = clipboard?.let { board ->
            MacClipboardView(
                on = board.on,
                with = Wording.sharedWith(state.linked.mapNotNull(::name).sorted()),
                last = board.last?.let { Wording.lastShared(it.clip, it.from?.let(::name) ?: it.from?.let { "another device" }, it.at, here = "this Mac", now = now) },
            )
        },
        onClipboard = onClipboard,
        airPods = airPods?.let { now ->
            val record = state.devices.firstOrNull { it.id == now.address }
            val line = when {
                now.here -> "On this Mac" + if (now.playing) " · Playing" else ""
                now.holder != null -> "On ${name(now.holder) ?: "another device"}" + if (now.holderPlaying) " · Playing" else ""
                now.nearby -> "Nearby"
                else -> "Not nearby"
            }
            MacEarbudsView(
                id = now.address,
                name = record?.name ?: now.name,
                picture = record?.let { PictureOf(it) } ?: PictureOf(DeviceKind.EARBUDS),
                line = line,
                live = now.here || now.holder != null,
                here = now.here,
                choices = choices,
            )
        },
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
