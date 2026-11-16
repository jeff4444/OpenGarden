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

import Foundation

// The app talks to OpenGarden Media as it talks to opengarden-native: one JSON object per line on
// standard input and output.
//
//   app  -> here:  {"id": 7, "do": "watch", ...}      do something
//   here -> app:   {"re": 7, "ok": true, ...}         the answer to 7
//   here -> app:   {"on": "ended", ...}               something happened
//
// Only the asking goes through here. The picture, the sound and input go over each session's own
// connection, never through the app.

typealias Message = [String: Any]
typealias Command = (_ ask: Message, _ answer: @escaping (Message) -> Void) -> Void

enum Bridge {
    private static var commands: [String: Command] = [:]
    private static let out = FileHandle.standardOutput
    private static let writing = DispatchQueue(label: "opengarden.media.out")

    /// Makes `name` something the app can ask for. Commands run on the main thread: answer from
    /// anywhere, once.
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

    /// Reads the app's lines until it closes its end, then calls `gone` on the main thread.
    static func listen(gone: @escaping () -> Void) {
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
            DispatchQueue.main.async {
                gone()
                writing.sync {}
                exit(0)
            }
        }
    }

    /// Says something went wrong, for media.log beside the app's own logs: never what a session carried.
    static func note(_ what: String) {
        FileHandle.standardError.write(Data("\(Date()) media: \(what)\n".utf8))
    }
}

/// Reading what the app sent.
extension Dictionary where Key == String, Value == Any {
    func string(_ key: String) -> String? { self[key] as? String }
    func int(_ key: String) -> Int? { (self[key] as? NSNumber)?.intValue }
    func double(_ key: String) -> Double? { (self[key] as? NSNumber)?.doubleValue }
    func bool(_ key: String) -> Bool? { (self[key] as? NSNumber)?.boolValue }
    func object(_ key: String) -> Message? { self[key] as? Message }
    func strings(_ key: String) -> [String] { (self[key] as? [Any])?.compactMap { $0 as? String } ?? [] }
}

/// Base64url without padding, as the garden writes keys.
enum Base64URL {
    static func decode(_ text: String) -> Data? {
        var s = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while s.count % 4 != 0 { s += "=" }
        return Data(base64Encoded: s)
    }

    static func encode(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}
