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

// OpenGarden Notices: the small app inside OpenGarden.app (Contents/Helpers/OpenGarden
// Notices.app) that posts OpenGarden's notifications, and does nothing else. It is an app of its
// own, dev.opengarden.mac.notices, called OpenGarden and with its icon, because macOS won't take
// them from the app itself: see Notices.swift. The app starts it the first time it has something
// to say, and talks to it as it talks to opengarden-native, one JSON object per line on standard
// input and output:
//
//   app  -> here:  {"id": 7, "do": "notice.post", ...}     do something
//   here -> app:   {"re": 7, "ok": true, ...}              the answer to 7
//   here -> app:   {"on": "notice.answered", ...}          something happened
//
// It stops when the app closes its end (or dies), so it never outlives the app.

import AppKit
import Foundation

typealias Message = [String: Any]
typealias Command = (_ ask: Message, _ answer: @escaping (Message) -> Void) -> Void

enum Bridge {
    private static var commands: [String: Command] = [:]
    private static let out = FileHandle.standardOutput
    private static let writing = DispatchQueue(label: "opengarden.notices.out")

    /// Makes `name` something the app can ask for. Commands run on the main thread.
    static func on(_ name: String, _ command: @escaping Command) {
        commands[name] = command
    }

    /// Tells the app something happened.
    static func say(_ event: String, _ more: Message = [:]) {
        var line = more
        line["on"] = event
        send(line)
    }

    static func send(_ line: Message) {
        guard JSONSerialization.isValidJSONObject(line),
              let data = try? JSONSerialization.data(withJSONObject: line, options: [.withoutEscapingSlashes]) else { return }
        writing.async {
            out.write(data)
            out.write(Data([0x0A]))
        }
    }

    /// Reads the app's lines until it closes its end, then exits.
    static func listen() {
        Thread.detachNewThread {
            while let text = readLine(strippingNewline: true) {
                guard let data = text.data(using: .utf8),
                      let ask = (try? JSONSerialization.jsonObject(with: data)) as? Message,
                      let name = ask["do"] as? String else { continue }
                let id = ask["id"]
                DispatchQueue.main.async {
                    guard let command = commands[name] else {
                        if let id { send(["re": id, "ok": false, "why": "no such command: \(name)"]) }
                        return
                    }
                    command(ask) { answer in
                        guard let id else { return }
                        var line = answer
                        line["re"] = id
                        if line["ok"] == nil { line["ok"] = true }
                        send(line)
                    }
                }
            }
            // The app has gone. Finish what was already asked, say it, and stop.
            DispatchQueue.main.async {
                writing.sync {}
                exit(0)
            }
        }
    }
}

Bridge.on("hello") { _, answer in
    answer(["version": 1, "pid": ProcessInfo.processInfo.processIdentifier])
}
Notices.register()

// An app with no window, never in the Dock or the app switcher: a notification pressed brings
// it to the front only to hand the front to OpenGarden (Notices.yieldToApp).
let app = NSApplication.shared
app.setActivationPolicy(.accessory)
// Never ended by macOS for having no windows: the app may have something to say at any time.
ProcessInfo.processInfo.disableAutomaticTermination("OpenGarden may have something to say at any time")
ProcessInfo.processInfo.disableSuddenTermination()

Bridge.listen()
app.run()
