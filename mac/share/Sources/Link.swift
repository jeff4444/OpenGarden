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

import Darwin
import Foundation

/// A device the app offers, as it said.
struct Device {
    let id: String
    let name: String
    let kind: String
    let here: Bool
    let line: String
    let takesFiles: Bool
    let picture: Data?
}

/// What went wrong talking to the app, in words to show.
struct Trouble: Error {
    let words: String
    /// The app isn't running (nothing answered): offer to open it.
    var notRunning = false
}

/**
 * The extension's way to the app: a connection over this Mac's loopback (the sandbox lets an
 * extension connect out, and nothing else of the app's is in reach). It says the secret it keeps
 * in its own container first; the app reads the same file and answers nobody else. One line of
 * JSON each way; what is sent follows `send` as raw bytes. Blocking: call it off the main thread.
 */
final class Link {
    /** Where the app listens: the first is almost always free (MacShareMenu.PORTS). */
    static let ports: [UInt16] = [47827, 47837, 47847]

    private let socket: Int32
    private var buffer = Data()

    private init(socket: Int32) { self.socket = socket }

    deinit { close(socket) }

    /// Connects and says the secret. Throws when the app isn't there or doesn't know this extension.
    static func open() throws -> Link {
        let secret = try Secret.value()
        var refused = true
        for port in ports {
            guard let fd = connect(port: port) else { continue }
            refused = false
            let link = Link(socket: fd)
            try link.say(["hello": 1, "secret": secret])
            let answer = try link.hear()
            if answer["ok"] as? Bool == true { return link }
            // Another program on that port, or the app couldn't read the secret: try the next.
            if let words = answer["words"] as? String, port == ports.last { throw Trouble(words: words) }
        }
        throw Trouble(words: refused ? "OpenGarden isn’t open." : "OpenGarden didn’t answer. Open it, then share again.", notRunning: refused)
    }

    private static func connect(port: UInt16) -> Int32? {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        var timeout = timeval(tv_sec: 60, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
        var noSigPipe: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
        let done = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        if done != 0 {
            close(fd)
            return nil
        }
        return fd
    }

    /// The devices that take files, with pictures in the look asked for.
    func devices(dark: Bool) throws -> (inGarden: Bool, devices: [Device], choose: String?) {
        try say(["op": "devices", "dark": dark ? "true" : "false"])
        let answer = try hear()
        let list = (answer["devices"] as? [[String: Any]] ?? []).compactMap { item -> Device? in
            guard let id = item["id"] as? String, let name = item["name"] as? String else { return nil }
            return Device(
                id: id,
                name: name,
                kind: item["kind"] as? String ?? "",
                here: item["here"] as? Bool ?? false,
                line: item["line"] as? String ?? "",
                takesFiles: item["takesFiles"] as? Bool ?? true,
                picture: (item["picture"] as? String).flatMap { Data(base64Encoded: $0) }
            )
        }
        return (answer["inGarden"] as? Bool ?? false, list, answer["choose"] as? String)
    }

    /// Tests only: hands the app a picture of the sheet (the app keeps it only in a test run).
    func snapshot(_ png: Data, name: String) throws {
        try say(["op": "snapshot", "name": name, "png": png.base64EncodedString()])
        _ = try hear()
    }

    /// Hands [files] to the app for [device]; [progress] hears the share of bytes gone (0 to 1). Returns the app's words.
    func send(to device: String, files: [Shared], progress: (Double) -> Void) throws -> (ok: Bool, words: String) {
        try say(["op": "send", "to": device, "files": files.map { ["name": $0.name, "size": $0.size] }])
        let total = max(1, files.reduce(Int64(0)) { $0 + $1.size })
        var gone: Int64 = 0
        for file in files {
            let accessing = file.url.startAccessingSecurityScopedResource()
            defer { if accessing { file.url.stopAccessingSecurityScopedResource() } }
            guard let handle = try? FileHandle(forReadingFrom: file.url) else { throw Trouble(words: "Couldn’t read \(file.name).") }
            defer { try? handle.close() }
            var left = file.size
            while left > 0 {
                let chunk = try handle.read(upToCount: Int(min(Int64(256 * 1024), left))) ?? Data()
                if chunk.isEmpty { throw Trouble(words: "\(file.name) changed while it was being sent. Share it again.") }
                try write(chunk)
                left -= Int64(chunk.count)
                gone += Int64(chunk.count)
                progress(Double(gone) / Double(total))
            }
        }
        let answer = try hear()
        return (answer["ok"] as? Bool ?? false, answer["words"] as? String ?? "")
    }

    private func say(_ message: [String: Any]) throws {
        var data = try JSONSerialization.data(withJSONObject: message)
        data.append(0x0A)
        try write(data)
    }

    private func write(_ data: Data) throws {
        try data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            var at = 0
            while at < raw.count {
                let n = Darwin.write(socket, raw.baseAddress! + at, raw.count - at)
                if n <= 0 { throw Trouble(words: "OpenGarden stopped answering. Share again.") }
                at += n
            }
        }
    }

    private func hear() throws -> [String: Any] {
        while true {
            if let end = buffer.firstIndex(of: 0x0A) {
                let line = buffer[buffer.startIndex..<end]
                buffer = Data(buffer[(end + 1)...])
                guard let object = try JSONSerialization.jsonObject(with: line) as? [String: Any] else { throw Trouble(words: "OpenGarden’s answer made no sense. Update it.") }
                return object
            }
            var chunk = [UInt8](repeating: 0, count: 64 * 1024)
            let n = read(socket, &chunk, chunk.count)
            if n <= 0 { throw Trouble(words: "OpenGarden stopped answering. Share again.") }
            buffer.append(contentsOf: chunk[0..<n])
        }
    }
}

/// The secret this extension and the app share: kept in the extension's own container, which other sandboxed apps can't reach.
enum Secret {
    static func value() throws -> String {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("OpenGarden", isDirectory: true)
        let file = support.appendingPathComponent("secret")
        if let held = try? String(contentsOf: file, encoding: .utf8), held.count >= 32 { return held.trimmingCharacters(in: .whitespacesAndNewlines) }
        try FileManager.default.createDirectory(at: support, withIntermediateDirectories: true)
        var bytes = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else { throw Trouble(words: "Couldn’t get ready to send.") }
        let value = bytes.map { String(format: "%02x", $0) }.joined()
        try value.write(to: file, atomically: true, encoding: .utf8)
        return value
    }
}
