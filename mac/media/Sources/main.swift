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

// OpenGarden Media: the small app inside OpenGarden.app that shows and sends live sessions. A
// phone's screen in a window of its own, an app's sound, this Mac's screen to a phone. It is its
// own process so a decoder's trouble never stalls the clipboard, the AirPods or the device pages,
// and its own app (OpenGarden.app/Contents/Helpers/OpenGarden Media.app) so a mirror window gets
// a Dock icon, the app switcher and full screen while it is open. The JVM starts it (not
// LaunchServices), so macOS still counts what it does as OpenGarden's. It makes no decisions:
// the app says what to watch and send; the picture, sound and input go over each session's own
// connection, never through the app.

import AppKit
import Foundation
import UniformTypeIdentifiers

if CommandLine.arguments.contains("--self-test") {
    exit(SelfTest.run(CommandLine.arguments) ? 0 : 1)
}

LiveChannel.app = "OpenGarden Media " + ((Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "")

Bridge.on("hello") { _, answer in
    answer(["version": 1, "pid": ProcessInfo.processInfo.processIdentifier])
}

/// What this Mac can do for live sessions now, for the app's offer.
Bridge.on("status") { _, answer in
    answer([
        "screenRecording": Permissions.screenRecording,
        "accessibility": Permissions.accessibility,
        "displays": Displays.list(),
        "decodes": ["h264", "h265", "opus", "aac", "pcm"],
        "encodes": SoundEncoder(codec: "opus") != nil ? ["h264", "opus", "pcm"] : ["h264", "pcm"],
        "outputs": ["window", "preview", "none", "webcam"].filter(Outputs.available),
    ])
}

/// Shows and plays a session a source granted: {session, hosts, port, key, kind, output, video,
/// audio, divert, control, separate, title, via}.
Bridge.on("watch") { ask, answer in
    guard let session = WatchSession(ask) else {
        answer(["error": "failed"])
        return
    }
    WatchSession.all[session.id]?.finish(why: nil, tellApp: false, tellSource: true)
    if let error = session.start() { answer(["error": error]) } else { answer([:]) }
}

/// Sends this Mac's screen: {session, key, request, choice?}. `choice` is what "pick" answered,
/// for a session the person chose before it was asked for; without it, and without a display,
/// the picker opens now. Answers the port to give the watcher and the codecs chosen; the watcher
/// may connect for 30 seconds.
Bridge.on("send") { ask, answer in
    guard let id = ask.string("session"), let session = LiveWire.sessionBytes(id),
          let key = ask.string("key").flatMap(Base64URL.decode), key.count == 32, let request = ask.object("request") else {
        answer(["error": "failed"])
        return
    }
    guard request.string("kind") == "computer" else {
        answer(["error": "not-offered"])
        return
    }
    if request.string("display") != nil && !Permissions.screenRecording {
        answer(["error": "screen-recording"])
        return
    }
    let codecs = SendSession.codecs(request)
    guard let video = codecs.video else {
        answer(["error": "codec"])
        return
    }
    do {
        let sending = try SendSession(id: id, session: session, key: key, request: request, video: video, audio: codecs.audio,
                                      choice: ask.string("choice"), watcher: ask.string("watcher") ?? "The phone")
        sending.start()
        var said: Message = ["port": sending.port, "video": video.rawValue]
        if let audio = codecs.audio { said["audio"] = audio }
        answer(said)
    } catch {
        Bridge.note("couldn't listen for a session: \(error)")
        answer(["error": "failed"])
    }
}

/// Ends a session either way, quietly: the app already knows.
Bridge.on("end") { ask, answer in
    let id = ask.string("session") ?? ""
    let why = ask.string("why")
    WatchSession.all[id]?.finish(why: why, tellApp: false, tellSource: true)
    SendSession.all[id]?.finish(why: why, tellApp: false)
    answer([:])
}

/// "Show this Mac on a phone": the person chooses the screen or a window in macOS's picker first,
/// and the session that follows sends it. Answers once they have chosen ({choice}, to give "send")
/// or cancelled.
Bridge.on("pick") { _, answer in
    Picker.shared.pick { filter, why in
        if let filter {
            answer(["picked": true, "choice": Picker.keep(filter)])
        } else {
            answer(["error": why ?? "failed"])
        }
    }
}

/// "Open on Mac": a link in the default browser, a video where the phone was up to.
Bridge.on("open") { ask, answer in
    guard let text = ask.string("url"), var url = URL(string: text), let scheme = url.scheme?.lowercased(), ["http", "https"].contains(scheme) else {
        answer(["error": "failed"])
        return
    }
    if let at = ask.double("at"), at > 0, let host = url.host?.lowercased(), host.hasSuffix("youtube.com") || host == "youtu.be",
       var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) {
        parts.queryItems = (parts.queryItems ?? []).filter { $0.name != "t" } + [URLQueryItem(name: "t", value: "\(Int(at))s")]
        url = parts.url ?? url
    }
    answer(["opened": NSWorkspace.shared.open(url)])
}

/// "Open on Mac" for a file the phone sent: {name}, in Downloads (the newest of that name, if the
/// Mac renamed it as it came). Pictures, films, sound, PDFs, text and documents open in their own
/// apps; anything that could run (an app, a script, an installer) is only shown in Finder, since
/// it came from another device and nobody at this Mac chose to run it.
Bridge.on("open.download") { ask, answer in
    guard let name = ask.string("name").map({ ($0 as NSString).lastPathComponent }), !name.isEmpty, name != "..", name != "." else {
        answer(["error": "failed"])
        return
    }
    let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
    let stem = (name as NSString).deletingPathExtension
    let ext = (name as NSString).pathExtension
    let found = ((try? FileManager.default.contentsOfDirectory(at: downloads, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [])
        .filter { url in
            let other = url.deletingPathExtension().lastPathComponent
            return url.lastPathComponent == name || (url.pathExtension == ext && other.hasPrefix(stem + " ") && other.count <= stem.count + 5)
        }
        .max { a, b in
            let one = (try? a.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
            let two = (try? b.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
            return one < two
        }
    guard let file = found else {
        answer(["error": "missing"])
        return
    }
    let type = (try? file.resourceValues(forKeys: [.contentTypeKey]))?.contentType
    let runs: [UTType] = [.executable, .application, .applicationBundle, .script, .shellScript, .unixExecutable, .package, .diskImage, UTType("com.apple.installer-package-archive") ?? .package]
    let opens: [UTType] = [.image, .movie, .audio, .pdf, .plainText, .presentation, .spreadsheet, .rtf]
    if let type, !runs.contains(where: type.conforms), opens.contains(where: type.conforms) {
        answer(["opened": NSWorkspace.shared.open(file)])
    } else {
        NSWorkspace.shared.activateFileViewerSelecting([file])
        answer(["shown": true])
    }
}

/// Asks macOS for Screen Recording ("screen") or Accessibility ("accessibility"): only when the
/// person pressed a button saying so.
Bridge.on("permission.ask") { ask, answer in
    answer(["given": Permissions.ask(ask.string("what") ?? "")])
}

Bridge.on("settings.open") { ask, answer in
    answer(["opened": Permissions.openSettings(ask.string("what") ?? "")])
}

/// A control message from the app's screens, {session, message}, sent as it is on the session's
/// control track (the Camera tab's camera.zoom, a switch). Either way round.
Bridge.on("session.control") { ask, answer in
    let id = ask.string("session") ?? ""
    guard let message = ask.object("message"), let name = message.string("t") else {
        answer(["error": "failed"])
        return
    }
    var fields = message
    fields["t"] = nil
    if let watching = WatchSession.all[id] {
        watching.control(name, fields)
    } else if let sending = SendSession.all[id] {
        sending.say(name, fields)
    } else {
        answer(["error": "missing"])
        return
    }
    answer([:])
}

TestPeer.register()

/// Media's own menus, seen while a window is open. The phone's keys are here so they can be found.
final class Delegate: NSObject, NSApplicationDelegate {
    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        // ⌘Q closes the windows (ending what they show) and leaves Media for the app to use.
        closeAll(nil)
        return .terminateCancel
    }

    @objc func closeAll(_ sender: Any?) {
        for mirror in MirrorWindow.open { mirror.window.performClose(nil) }
    }

    @objc func actualSize(_ sender: Any?) {
        guard let mirror = MirrorWindow.forKey(), let format = mirror.view.format else { return }
        mirror.view.format = format
        mirror.window.setContentSize(NSSize(width: CGFloat(format.upright.width) / mirror.window.backingScaleFactor + 32,
                                            height: CGFloat(format.upright.height) / mirror.window.backingScaleFactor + 80))
    }

    @objc func phonesScreen(_ sender: Any?) { MirrorWindow.forKey()?.selectTab(0) }
    @objc func appsOnThisMac(_ sender: Any?) { MirrorWindow.forKey()?.selectTab(1) }
    @objc func soundHere(_ sender: Any?) { MirrorWindow.forKey()?.toggleSound() }

    static func menus() -> NSMenu {
        let bar = NSMenu()
        func menu(_ title: String, _ items: [NSMenuItem]) {
            let holder = NSMenuItem(title: title, action: nil, keyEquivalent: "")
            let menu = NSMenu(title: title)
            items.forEach(menu.addItem)
            holder.submenu = menu
            bar.addItem(holder)
        }
        func item(_ title: String, _ action: Selector, _ key: String, _ mods: NSEvent.ModifierFlags = .command) -> NSMenuItem {
            let made = NSMenuItem(title: title, action: action, keyEquivalent: key)
            made.keyEquivalentModifierMask = mods
            return made
        }
        menu("OpenGarden Media", [
            item("Hide OpenGarden Media", #selector(NSApplication.hide(_:)), "h"),
            .separator(),
            item("Stop All and Close", #selector(Delegate.closeAll(_:)), "q"),
        ])
        menu("Edit", [
            item("Copy on the Phone", #selector(MirrorView.copy(_:)), "c"),
            item("Cut on the Phone", #selector(MirrorView.cut(_:)), "x"),
            item("Paste on the Phone", #selector(MirrorView.paste(_:)), "v"),
            item("Select All on the Phone", #selector(MirrorView.selectAll(_:)), "a"),
            .separator(),
            item("Undo on the Phone", #selector(MirrorView.undo(_:)), "z"),
            item("Redo on the Phone", #selector(MirrorView.redo(_:)), "z", [.command, .shift]),
        ])
        menu("Phone", [
            item("Back", #selector(MirrorView.phoneBack(_:)), "["),
            item("Home", #selector(MirrorView.phoneHome(_:)), "h", [.command, .shift]),
            item("Recent Apps", #selector(MirrorView.phoneRecents(_:)), "r", [.command, .shift]),
            item("Notifications", #selector(MirrorView.phoneNotifications(_:)), "n", [.command, .shift]),
            .separator(),
            item("Volume Up", #selector(MirrorView.phoneVolumeUp(_:)), String(Character(UnicodeScalar(NSUpArrowFunctionKey)!))),
            item("Volume Down", #selector(MirrorView.phoneVolumeDown(_:)), String(Character(UnicodeScalar(NSDownArrowFunctionKey)!))),
            item("Power Button", #selector(MirrorView.phonePower(_:)), "p", [.command, .shift]),
            .separator(),
            item("The Phone's Screen", #selector(Delegate.phonesScreen(_:)), "1"),
            item("Apps on This Mac", #selector(Delegate.appsOnThisMac(_:)), "2"),
            item("Sound Here", #selector(Delegate.soundHere(_:)), "s", [.command, .shift]),
        ])
        menu("View", [
            item("Actual Size", #selector(Delegate.actualSize(_:)), "0"),
            item("Enter Full Screen", #selector(NSWindow.toggleFullScreen(_:)), "f", [.command, .control]),
        ])
        menu("Window", [
            item("Minimize", #selector(NSWindow.performMiniaturize(_:)), "m"),
            item("Close", #selector(NSWindow.performClose(_:)), "w"),
        ])
        return bar
    }
}

let app = NSApplication.shared
let delegate = Delegate()
app.delegate = delegate
app.mainMenu = Delegate.menus()
// No Dock icon until a window opens (see MirrorWindow.policy).
app.setActivationPolicy(.accessory)
// Never ended by macOS for having no windows: the app may ask for one at any time.
ProcessInfo.processInfo.disableAutomaticTermination("OpenGarden may show a live session at any time")
ProcessInfo.processInfo.disableSuddenTermination()
Permissions.watch()

// The app has gone: end every session, telling the other ends, then stop.
Bridge.listen {
    for session in WatchSession.all.values { session.finish(why: nil, tellApp: false, tellSource: true) }
    for session in SendSession.all.values { session.finish(why: "OpenGarden stopped", tellApp: false) }
    Thread.sleep(forTimeInterval: 0.4)
}
app.run()
