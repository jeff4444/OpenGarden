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

import androidx.compose.ui.awt.ComposeWindow
import dev.opengarden.core.activity.Activity
import dev.opengarden.desktop.ActivityAnswers
import dev.opengarden.desktop.ActivityNotices
import dev.opengarden.desktop.AtLogin
import dev.opengarden.desktop.DesktopActivities
import dev.opengarden.desktop.Desktop
import dev.opengarden.desktop.DesktopPlatform
import dev.opengarden.desktop.Host
import dev.opengarden.desktop.Native
import dev.opengarden.desktop.desktopApp
import dev.opengarden.desktop.drawMark
import dev.opengarden.core.pages.DeviceServices
import dev.opengarden.core.pages.Sources
import dev.opengarden.core.live.LiveHost
import dev.opengarden.mac.pages.MacPages
import dev.opengarden.mac.pages.NativeLayer
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.io.File

fun main(args: Array<String>) = desktopApp(MacHost, args)

/** What the desktop app needs of a Mac. */
object MacHost : Host {
    override val desktop = Desktop.Mac

    override fun prepare() {
        // Lets the black mark in the menu bar turn white on a dark menu bar, like the system's own.
        System.setProperty("apple.awt.enableTemplateImages", "true")
    }

    /** The app's native layer (the clipboard's, hand-off's), and this Mac's own: kept for OpenGarden Camera. */
    @Volatile private var native: Native? = null
    @Volatile private var platform: DesktopPlatform? = null

    override fun startNative(): Native? = Native.start().also {
        native = it
        if (notices == null) notices = it
    }

    /** The first native layer started, the clipboard's, which lasts as long as the app: it posts the notifications. */
    @Volatile private var notices: Native? = null

    private val noticing = ActivityNotices(post = ::post, remove = { key -> notices?.tell("notice.remove") { put("key", key) } })

    /**
     * What other devices do with this Mac, as OpenGarden's own notifications (the native layer's
     * Notices, which asks the person the first time): each one once as it starts, Stop on the
     * ones that can be stopped, Show in Finder on files sent here, quiet ones without sound or
     * banner. macOS keeps no notification on screen while something goes on: the panel does.
     */
    override fun notify(key: String, activity: Activity?) = noticing.changed(key, activity)

    private fun post(activity: Activity, again: Boolean) {
        val layer = notices ?: return
        layer.tell("notice.post") {
            put("key", activity.key)
            put("title", activity.title)
            activity.text?.let { put("body", it) }
            put("quiet", activity.quiet)
            // In the place of the one shown (more files): it says so without ringing again.
            put("silent", again)
            put("thread", "device:" + activity.device)
            when {
                activity.stoppable -> {
                    put("button", "stop")
                    put("buttonTitle", "Stop")
                }
                DesktopActivities.files(activity).isNotEmpty() -> {
                    put("button", "show")
                    put("buttonTitle", "Show in Finder")
                }
            }
        }
    }

    /** What the person does with a notification goes back to the app; why one couldn't be shown goes to notices.log. */
    override fun activityAnswers(answers: ActivityAnswers) {
        val layer = notices ?: return
        layer.on("notice.answered") { said ->
            val key = said["key"]?.jsonPrimitive?.content ?: return@on
            when (said["action"]?.jsonPrimitive?.content) {
                "stop" -> answers.stop(key)
                "show" -> answers.show(key)
                "open" -> answers.open(key)
                "dismissed" -> answers.cleared(key)
            }
        }
        layer.on("notice.trouble") { said ->
            val folder = platform?.folder ?: return@on
            val why = said["why"]?.jsonPrimitive?.content ?: return@on
            runCatching { File(folder, "notices.log").appendText("${java.time.LocalDateTime.now().withNano(0)} $why\n") }
        }
    }

    override fun platform(native: Native?): DesktopPlatform = MacPlatform(native).also { platform = it }

    /** This Mac's sources for its device page, once made. */
    @Volatile var pages: MacPages? = null
        private set

    /**
     * What this Mac shows the garden on its device page. Photos, contacts and the Messages
     * database are read by a native layer of their own, so a large library or a slow database
     * never holds up the clipboard and finding the garden's members.
     */
    override fun sources(native: Native?, platform: DesktopPlatform): Sources {
        // What the pages' layer says went wrong goes beside the pages' own log, for finding out why.
        fun startOwn() = Native.startNoting(File(platform.folder, "pages-native.log"))?.also { started -> Runtime.getRuntime().addShutdownHook(Thread { started.close() }) }
        val own = startOwn() ?: native
        // For trying the pages out on made-up files and a made-up Messages database:
        // -Dopengarden.pages.home=<folder>. Never set in a build people use.
        val home = System.getProperty("opengarden.pages.home")?.let(::File) ?: File(System.getProperty("user.home"))
        val made = MacPages(
            // Started again if it stops, so the pages don't lose Photos, Contacts and Messages until the app restarts.
            layer = own?.let { NativeLayer(start = ::startOwn, first = it, log = File(platform.folder, "pages.log")) },
            home = home,
            folder = platform.folder,
            name = computerName(platform),
        )
        pages = made
        return made.sources
    }

    /**
     * Hands the sources the device services' [Changes], so other devices' open pages hear what
     * changes here. Becomes `override` once desktop's Host has `serving` (pages-screens).
     */
    override fun serving(services: DeviceServices) {
        pages?.changes = services.changes
        // Tests only (-Dopengarden.debug=true -Dopengarden.dragTest=DEVICE ID): once linked, the first
        // file in that device's first folder is "dropped" in the app's folder, dragged/.
        val device = System.getProperty("opengarden.dragTest")
        if (System.getProperty("opengarden.debug") == "true" && device != null) kotlin.concurrent.thread(name = "drag-test", isDaemon = true) {
            runCatching { dragTest(services.pages, device) }.onFailure { System.err.println("drag test: ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    private fun dragTest(pages: dev.opengarden.core.pages.DevicePages, device: String) {
        val folder = File(platform?.folder ?: return, "dragged").apply { mkdirs() }
        var entry: dev.opengarden.core.pages.FileEntry? = null
        repeat(60) {
            if (entry != null) return@repeat
            Thread.sleep(1_000)
            val root = runCatching { pages.roots(device).get(20, java.util.concurrent.TimeUnit.SECONDS).firstOrNull() }.getOrNull() ?: return@repeat
            entry = runCatching { pages.list(device, root.path).get(20, java.util.concurrent.TimeUnit.SECONDS).items.firstOrNull { !it.folder } }.getOrNull()
        }
        val file = entry ?: return System.err.println("drag test: nothing to drag")
        val fetcher = dev.opengarden.desktop.DragFetch(pages)
        val item = dev.opengarden.ui.DragItem(device, dev.opengarden.core.pages.Remote.FileAt(file.path), file.name, file.size)
        System.err.println("drag test: dropping ${file.name} (${file.size} bytes)")
        MacDragOut.test(listOf(file.name), folder) { _, into, done -> fetcher.fetch(item, into, done) }
    }

    /** This Mac's part in live sessions, once made: the screens use it for "Show this Mac on a phone". */
    @Volatile var live: MacLive? = null
        private set

    /** A phone's screen in a window here, this Mac's screen on a phone: OpenGarden Media does both. */
    override fun live(native: Native?, platform: DesktopPlatform): LiveHost =
        MacLive(MacLive.mediaBinary(), File(platform.folder, "media.log"), computerName(platform)).also { live = it }

    /** Media's sharing picker, then the phone is invited; what goes wrong lands in media.log. */
    override fun showHere(): ((phone: String) -> Unit)? = live?.let { mac -> { phone -> mac.showThisMac(phone) } }

    override fun nameDevices(names: (String) -> String?) {
        live?.names = names
    }

    /** What this Mac is called, read once ("Jeff's MacBook Pro"). */
    private fun computerName(platform: DesktopPlatform): () -> String {
        val name by lazy { runCatching { platform.describe("", 0).name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "this Mac" }
        return { name }
    }

    override fun atLogin(): AtLogin? = MacAtLogin.takeIf { it.app != null }

    /** OpenGarden Camera, fed by another device's camera while an app reads it (MacWebcam). */
    override fun webcam(live: dev.opengarden.core.live.Live): dev.opengarden.ui.Webcam? {
        // Only an app that carries OpenGarden Camera has one to offer: mac/sign.sh leaves it out
        // without the Developer ID profiles macOS needs to load it, and then the switch is hidden.
        val program = MacWebcam.program() ?: return null
        val contents = program.parentFile?.parentFile ?: return null
        if (!File(contents, "Library/SystemExtensions/dev.opengarden.mac.camera.systemextension").isDirectory) return null
        val folder = platform?.folder ?: return null
        val log = File(folder, "webcam.log")
        return MacWebcam(live, native, File(folder, "webcam.txt"), MacWebcam.program(), note = { what ->
            runCatching { log.appendText("${java.time.LocalTime.now().withNano(0)} $what\n") }
        })
    }

    @Volatile private var shareMenu: MacShareMenu? = null

    /**
     * OpenGarden in the Share menu: the Share extension asks the app over this Mac's loopback.
     * macOS lists a new extension only once it is switched on, so the app switches its own on
     * the first time it runs with one, and never again, so turning it off in System Settings stays.
     */
    override fun shareMenu(share: dev.opengarden.desktop.DesktopShare) {
        val folder = platform?.folder
        shareMenu = MacShareMenu(share, debugFolder = folder?.takeIf { System.getProperty("opengarden.debug") == "true" })
        val app = MacAtLogin.app ?: return
        folder ?: return
        kotlin.concurrent.thread(name = "share-extension", isDaemon = true) { MacShareMenu.register(app, folder) }
    }

    /** Files and photos dragged out of a page into Finder: file promises, through the app's own library. */
    override fun dragOut(): dev.opengarden.desktop.DragOutPlatform? = MacDragOut.takeIf { it.ready }

    override fun windowShown(shown: Boolean) = AppKit.dockIcon(shown)

    override fun comeForward() = AppKit.comeForward()

    override fun pointerHeld(): Boolean = AppKit.pointerHeld()

    /** OpenGarden's mark for the menu bar: black on clear, which macOS turns white on a dark menu bar. */
    override fun trayImage(): BufferedImage = trayImage(busy = false)

    /**
     * The mark, and while another device is doing something with this Mac that goes on, a dot at
     * its foot, cut clear of the ring. All one colour, as the menu bar's own marks are.
     */
    override fun trayImage(busy: Boolean): BufferedImage {
        val side = 88
        val image = BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.color = java.awt.Color.BLACK
        drawMark(g, side.toDouble())
        if (busy) {
            val dot = 30.0
            val gap = 7.0
            val x = side - dot
            val y = side - dot
            g.composite = java.awt.AlphaComposite.Clear
            g.fill(java.awt.geom.Ellipse2D.Double(x - gap, y - gap, dot + 2 * gap, dot + 2 * gap))
            g.composite = java.awt.AlphaComposite.SrcOver
            g.fill(java.awt.geom.Ellipse2D.Double(x, y, dot, dot))
        }
        g.dispose()
        return image
    }

    override fun decorate(window: ComposeWindow, dark: Boolean) {
        // The screens draw right to the top of the window, under its three buttons.
        window.rootPane.putClientProperty("apple.awt.fullWindowContent", true)
        window.rootPane.putClientProperty("apple.awt.transparentTitleBar", true)
        window.rootPane.putClientProperty("apple.awt.windowTitleVisible", false)
    }
}

/**
 * Whether OpenGarden opens when the person logs in, in the menu bar with no window. macOS does
 * the opening: this only leaves it the instruction, or takes it away.
 */
private object MacAtLogin : AtLogin {
    /**
     * The app this is running from, if it is a real app (OpenGarden.app) and not a run from the
     * source: only a real app can be opened at login.
     */
    val app: File? = System.getProperty("opengarden.native")?.let(::File)?.parentFile?.parentFile?.parentFile?.takeIf { it.name.endsWith(".app") }

    private val file = File(System.getProperty("user.home"), "Library/LaunchAgents/dev.opengarden.mac.plist")

    override var on: Boolean
        get() = file.exists()
        set(value) {
            val app = app
            if (!value || app == null) {
                file.delete()
                return
            }
            file.parentFile.mkdirs()
            file.writeText(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                    <key>Label</key><string>dev.opengarden.mac</string>
                    <key>ProgramArguments</key>
                    <array>
                        <string>/usr/bin/open</string>
                        <string>-g</string>
                        <string>${app.absolutePath.replace("&", "&amp;").replace("<", "&lt;")}</string>
                        <string>--args</string>
                        <string>--hidden</string>
                    </array>
                    <key>RunAtLoad</key><true/>
                </dict>
                </plist>
                """.trimIndent() + "\n",
            )
        }
}
