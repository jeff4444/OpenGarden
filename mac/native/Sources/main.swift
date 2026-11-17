// OpenGarden's native layer for macOS.
//
// The Mac app is Kotlin; this is the part that has to be Swift, because only Apple's own
// frameworks can do it: the pasteboard, Bluetooth, the sound output, what is playing. It makes
// no decisions. The app starts it, tells it what to do one line at a time, and it answers and
// reports what it sees, one line at a time. Every line is one JSON object:
//
//   app  -> here:  {"id": 7, "do": "pasteboard.write", ...}     do something
//   here -> app:   {"re": 7, "ok": true, ...}                   the answer to 7
//   here -> app:   {"on": "pasteboard.changed", ...}            something happened
//
// It stops when the app closes its end (or dies), so it never outlives the app.

import AppKit
import Foundation

/// What a command is given and how it answers.
typealias Message = [String: Any]
typealias Command = (_ ask: Message, _ answer: @escaping (Message) -> Void) -> Void

enum Bridge {
    private static var commands: [String: Command] = [:]
    private static let out = FileHandle.standardOutput
    private static let writing = DispatchQueue(label: "opengarden.native.out")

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
        guard let data = try? JSONSerialization.data(withJSONObject: line, options: [.withoutEscapingSlashes]) else { return }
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

Pasteboard.register()
Bonjour.register()
Earbuds.register()
// What this Mac shows on its device page in the rest of the garden.
Facts.register()
Thumbnails.register()
PhotoLibrary.register()
AddressBook.register()
Database.register()
Watch.register()
MessagesApp.register()
SystemSettings.register()
// When apps open OpenGarden Camera, so the app starts the phone that feeds it.
CameraWatch.register()
// OpenGarden's notifications: what other devices are doing with this Mac.
Notices.register()

// A helper with no window of its own: never in the Dock or the app switcher, so nobody quits it
// by mistake. (Using Photos made macOS treat it as an app of its own, named "opengarden-native",
// and quitting that left the Mac's device page without Photos, Contacts or Messages.) macOS's
// questions about Photos and Contacts are still asked, in OpenGarden's name.
NSApplication.shared.setActivationPolicy(.accessory)
// And never ended by macOS for having no windows: AppKit's automatic termination ended it about
// half a minute after it started serving Photos, and the app was left waiting for answers.
ProcessInfo.processInfo.disableAutomaticTermination("OpenGarden needs this helper while it runs")
ProcessInfo.processInfo.disableSuddenTermination()

Bridge.listen()
// Frameworks such as the pasteboard and Bluetooth deliver on the main run loop.
RunLoop.main.run()
