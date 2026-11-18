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

package dev.opengarden.windows

import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.sun.jna.Library
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.ptr.IntByReference
import dev.opengarden.core.activity.Activity
import dev.opengarden.core.live.LiveHost
import dev.opengarden.core.pages.DeviceServices
import dev.opengarden.core.pages.Sources
import dev.opengarden.desktop.ActivityAnswers
import dev.opengarden.desktop.ActivityNotices
import dev.opengarden.desktop.AtLogin
import dev.opengarden.desktop.Desktop
import dev.opengarden.desktop.DesktopActivities
import dev.opengarden.desktop.DesktopPlatform
import dev.opengarden.desktop.Host
import dev.opengarden.desktop.Native
import dev.opengarden.desktop.desktopApp
import dev.opengarden.desktop.drawMark
import dev.opengarden.ui.Palette
import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import kotlin.concurrent.thread

fun main(args: Array<String>) {
    // For trying the device-page sources on the PC (see PagesCheck): no window, no garden.
    args.firstOrNull { it.startsWith("--check-pages") }?.let { kotlin.system.exitProcess(PagesCheck.run(write = it == "--check-pages=write")) }
    WindowsHost.args = args.toList()
    // The app ID its notifications go under, which the Start menu shortcut is given too (see
    // WindowsNotifications): this process carries it as well, so the taskbar keeps its window with
    // that shortcut, pinned or not.
    runCatching { com.sun.jna.platform.win32.Shell32.INSTANCE.SetCurrentProcessExplicitAppUserModelID(com.sun.jna.WString(WindowsNotifications.APP_ID)) }
    desktopApp(WindowsHost, args)
}

/** What the desktop app needs of a Windows PC. */
object WindowsHost : Host {
    override val desktop = Desktop.Windows

    /**
     * The native layer: where the build says it is when run from the source, otherwise beside the
     * app's other resources in the installed app.
     */
    override fun startNative(): Native? = Native.start(
        System.getProperty("opengarden.native")?.let(::File)
            ?: System.getProperty("compose.application.resources.dir")?.let { File(it, "opengarden-native.exe") },
    )

    override fun platform(native: Native?): DesktopPlatform {
        notifications = native?.let { WindowsNotifications(it, gardenFolder(), WindowsAtLogin.app, ::icon, ::answered) }
        return WindowsPlatform(native)
    }

    /** Windows' own notifications, for what other devices do with this PC; once the native layer runs. */
    @Volatile internal var notifications: WindowsNotifications? = null

    /** This PC's sources for its device page, kept to tell them where to say what changed. */
    @Volatile private var pages: WindowsSources? = null

    /** Its overview, the person's own folders and their pictures. A PC offers no contacts, notifications or messages. */
    override fun sources(native: Native?, platform: DesktopPlatform): Sources =
        WindowsSources(native, platform as? WindowsPlatform ?: WindowsPlatform(native)).also { pages = it }.sources

    /**
     * Once the device's services run: where the sources say what changed, and where copies
     * fetched here go (the PC's real Downloads, wherever the person moved it).
     */
    override fun serving(services: DeviceServices) {
        pages?.serving(services.changes)
        pages?.downloads?.let { services.downloads = it }
    }

    /** This PC's part in live sessions, once made: the screens use it for "Show this PC on a phone". */
    @Volatile var live: WindowsLive? = null

    /** Where the garden's own files are, once known: OpenGarden Camera's choice and notes go there. */
    @Volatile private var folder: File? = null

    /** Its screen to a phone, sent by OpenGarden Media for Windows, started now so its encoder is warm. */
    override fun live(native: Native?, platform: DesktopPlatform): LiveHost =
        WindowsLive(WindowsLive.mediaBinary(), File(platform.folder, "media.log")) { (platform as? WindowsPlatform)?.name ?: "this PC" }
            .also { live = it; folder = platform.folder }

    /** OpenGarden Camera, fed by another device's camera while an app on this PC reads it (WindowsWebcam). */
    override fun webcam(live: dev.opengarden.core.live.Live): dev.opengarden.ui.Webcam? {
        // Only a copy of OpenGarden that carries OpenGarden Camera has one to offer; otherwise the switch is hidden.
        val pc = this.live?.takeIf { it.carriesCamera } ?: return null
        val folder = folder ?: return null
        val log = File(folder, "webcam.log")
        return WindowsWebcam(live, pc, File(folder, "webcam.txt"), note = { what ->
            runCatching { log.appendText("${java.time.LocalTime.now().withNano(0)} $what\n") }
        })
    }

    override fun showHere(): ((phone: String) -> Unit)? = live?.let { pc -> { phone -> pc.showThisPC(phone) } }

    override fun nameDevices(names: (String) -> String?) {
        live?.names = names
    }

    override fun atLogin(): AtLogin? = WindowsAtLogin.takeIf { it.app != null }

    /** The mark on the accent, as the notification area shows apps: each size drawn, and the one that fits the screen's scale picked. */
    override fun trayImage(): java.awt.Image = BaseMultiResolutionImage(*listOf(16, 20, 24, 32, 40, 48, 64).map(::icon).toTypedArray())

    /** While another device is doing something here that goes on (showing the screen, using the camera), the mark has a dot. */
    override fun trayImage(busy: Boolean): java.awt.Image =
        if (!busy) trayImage() else BaseMultiResolutionImage(*listOf(16, 20, 24, 32, 40, 48, 64).map(::busyIcon).toTypedArray())

    override fun windowIcon(): Painter = BitmapPainter(icon(256).toComposeImageBitmap())

    /** The title bar takes the window's own ground colour, in light and in dark, so the screens run to the top as on a Mac. */
    override fun decorate(window: ComposeWindow, dark: Boolean) {
        fun apply() = runCatching {
            val dwm = Dwm.api ?: return@runCatching
            val handle = com.sun.jna.Native.getWindowPointer(window)
            val palette = if (dark) Palette.Dark else Palette.Light
            fun set(attribute: Int, value: Int) = dwm.DwmSetWindowAttribute(handle, attribute, IntByReference(value), 4)
            set(DWMWA_USE_IMMERSIVE_DARK_MODE, if (dark) 1 else 0)
            // Windows 11 only; Windows 10 keeps its own colours, which is fine.
            set(DWMWA_CAPTION_COLOR, colorRef(palette.ground.toArgb()))
            set(DWMWA_TEXT_COLOR, colorRef(palette.text.toArgb()))
        }
        if (window.isDisplayable) apply() else window.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowOpened(event: java.awt.event.WindowEvent) {
                apply()
            }
        })
    }

    private var lock: FileLock? = null

    /**
     * One copy at a time, for each garden folder: a second copy would be a second this-PC, fighting
     * the first for the network port and the clipboard. A later copy asks the running one, over
     * this PC's own loopback, to show its window, and stops.
     *
     * Any program on the PC, another person's too, can connect to a loopback port, so the running
     * copy takes only what starts with the secret it wrote beside the port, in the person's own
     * folder, which nobody else can read (security #18): a stranger's `send` can't make it send
     * the person's files.
     */
    override fun claim(show: () -> Unit): Boolean {
        val folder = gardenFolder().apply { mkdirs() }
        val portFile = File(folder, "running.port")
        val channel = FileChannel.open(File(folder, "running.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        lock = runCatching { channel.tryLock() }.getOrNull()
        if (lock == null) {
            // Send to: the files go to the copy that runs, which sends them; otherwise it shows its window.
            val asked = WindowsSendTo.asked(args)
            val line = if (asked != null) (listOf("send", asked.first) + asked.second.map { it.absolutePath }).joinToString("\t") else "show"
            runCatching {
                val (port, secret) = portFile.readText().trim().split(' ').let { it[0].toInt() to it.getOrElse(1) { "" } }
                Socket(InetAddress.getLoopbackAddress(), port).use { it.getOutputStream().write("$secret\t$line\n".toByteArray(Charsets.UTF_8)) }
            }
            return false
        }
        val secret = java.util.HexFormat.of().formatHex(ByteArray(32).also(java.security.SecureRandom()::nextBytes))
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        portFile.writeText("${server.localPort} $secret")
        thread(name = "show-again", isDaemon = true) {
            while (true) {
                runCatching {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val said = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                        val line = said.substringAfter('\t', "")
                        if (!java.security.MessageDigest.isEqual(said.substringBefore('\t').toByteArray(), secret.toByteArray())) return@use
                        when {
                            line == "show" -> show()
                            line.startsWith("send\t") -> line.split('\t').let { parts -> if (parts.size >= 3) sendHere(parts[1], parts.drop(2).map(::File)) }
                        }
                    }
                }
            }
        }
        return true
    }

    /** Where a notification's Stop, Show in Explorer, a press on it and its clearing go; given once the activities run. */
    @Volatile private var answers: ActivityAnswers? = null

    /** Which of the activities' changes are shown as notifications: as on a Mac ([ActivityNotices]). */
    private val notices = ActivityNotices(post = ::post, remove = { key -> notifications?.remove(key) })

    /** What another device does with this PC, or that it is over (null): Windows' notifications say so. */
    override fun notify(key: String, activity: Activity?) = notices.changed(key, activity)

    private fun post(activity: Activity, again: Boolean) {
        val shown = notifications ?: return
        // Files sent here: Show in Explorer opens their folder with the first chosen (the native
        // layer does it, as it is pressed; the answers' own show would open it behind everything).
        val file = DesktopActivities.files(activity).firstOrNull()
        // Low priority (looked at): only in the notification centre. Shown again in the place of
        // the first (more files): no sound a second time.
        shown.show(activity.key, activity.title, activity.text.orEmpty(), quiet = activity.quiet, silent = again, stoppable = activity.stoppable, file = file, stopLabel = activity.stopLabel)
    }

    override fun activityAnswers(answers: ActivityAnswers) {
        this.answers = answers
    }

    /** A press on one of the notifications, or its clearing, as the native layer heard it. */
    private fun answered(action: String, key: String) {
        val answers = answers ?: return
        thread(name = "notification-answer", isDaemon = true) {
            runCatching {
                when (action) {
                    "stop" -> answers.stop(key)
                    // Explorer has the file already; nothing else to do.
                    "shown" -> {}
                    "show" -> answers.show(key)
                    "open" -> answers.open(key)
                    "cleared" -> answers.cleared(key)
                }
            }
        }
    }

    /** What this copy was started with: Send to's `--send-to <device> <files…>`, among others. */
    @Volatile var args: List<String> = emptyList()

    @Volatile private var share: dev.opengarden.desktop.DesktopShare? = null

    /** Files from Send to, for a device: sent through the garden's transfers. */
    private fun sendHere(device: String, files: List<File>) {
        val share = share ?: return
        thread(name = "send-to-send", isDaemon = true) { runCatching { share.send(device, files) } }
    }

    /** Files and photos dragged out of a page into Explorer: virtual files, through the app's own library. */
    override fun dragOut(): dev.opengarden.desktop.DragOutPlatform? = WindowsDragOut.takeIf { it.ready }

    /**
     * Explorer's Send to: an entry for each device that takes files ([WindowsSendTo]), made only
     * by the installed app. When Send to started this copy (OpenGarden wasn't running), it sends
     * those files once the garden knows the device.
     */
    override fun shareMenu(share: dev.opengarden.desktop.DesktopShare) {
        this.share = share
        val app = WindowsAtLogin.app
        if (app != null) WindowsSendTo(share, app, gardenFolder()).start()
        val (device, files) = WindowsSendTo.asked(args) ?: return
        thread(name = "send-to-first", isDaemon = true) {
            // Just started: the device is known once the garden is read (its catalogue is kept from before).
            repeat(40) {
                if (share.targets().any { it.id == device }) {
                    runCatching { share.send(device, files) }
                    return@thread
                }
                Thread.sleep(500)
            }
        }
    }

    /** OpenGarden's icon drawn at [side] pixels: the mark on the accent, its corners gently rounded. */
    internal fun icon(side: Int): BufferedImage {
        val image = BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val inset = side * 0.03
        val box = side - 2 * inset
        g.color = Color(Palette.Light.accent.toArgb(), true)
        g.fill(RoundRectangle2D.Double(inset, inset, box, box, box * 0.36, box * 0.36))
        g.color = Color.WHITE
        val mark = box * 0.78
        drawMark(g, mark, inset + (box - mark) / 2, inset + (box - mark) / 2)
        g.dispose()
        return image
    }

    /** The icon with a dot in its corner, a clear ring round it so it stands apart at any size. */
    internal fun busyIcon(side: Int): BufferedImage {
        val image = icon(side)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val dot = side * 0.42
        val gap = side * 0.08
        val x = side - dot
        val y = side - dot
        g.composite = java.awt.AlphaComposite.Clear
        g.fill(java.awt.geom.Ellipse2D.Double(x - gap, y - gap, dot + 2 * gap, dot + 2 * gap))
        g.composite = java.awt.AlphaComposite.SrcOver
        g.color = Color(Palette.Light.danger.toArgb(), true)
        g.fill(java.awt.geom.Ellipse2D.Double(x, y, dot, dot))
        g.dispose()
        return image
    }

    private fun colorRef(argb: Int): Int = ((argb and 0xFF) shl 16) or (argb and 0xFF00) or ((argb shr 16) and 0xFF)

    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_CAPTION_COLOR = 35
    private const val DWMWA_TEXT_COLOR = 36
}

/** The one call into Windows' window manager the title bar needs. */
@Suppress("FunctionName")
private interface Dwm : Library {
    fun DwmSetWindowAttribute(window: Pointer, attribute: Int, value: IntByReference, size: Int): Int

    companion object {
        val api: Dwm? by lazy { runCatching { com.sun.jna.Native.load("dwmapi", Dwm::class.java) }.getOrNull() }
    }
}

/**
 * Whether OpenGarden opens when the person signs in to Windows, as its mark in the notification
 * area with no window: an entry in the person's own Run list, which Windows reads at sign-in.
 */
private object WindowsAtLogin : AtLogin {
    private const val RUN = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val NAME = "OpenGarden"

    /** OpenGarden.exe, when this is the installed app and not a run from the source: only that can open at sign-in. */
    val app: File? = ProcessHandle.current().info().command().orElse(null)?.let(::File)?.takeIf { it.name.equals("OpenGarden.exe", ignoreCase = true) }

    override var on: Boolean
        get() = runCatching { Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN, NAME) }.getOrDefault(false)
        set(value) {
            runCatching {
                val app = app
                if (value && app != null) Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, RUN, NAME, "\"${app.absolutePath}\" --hidden")
                else if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN, NAME)) Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, RUN, NAME)
            }
        }
}
