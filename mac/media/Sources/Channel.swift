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

import CryptoKit
import Security
import Foundation

/// The bytes of a live session's own connection, as docs/PROTOCOL.md has them under "The
/// session's connection": the greeting, the keys, and the sealed frames. Kept apart from the
/// socket so the self-test can check each against the spec and core's test vectors.
enum LiveWire {
    static let magic = Data("OGLV".utf8)
    static let version: UInt8 = 1
    static let greetingSize = 40
    static let tagSize = 16
    /// track (1) | flags (1) | pts (8)
    static let headerSize = 10
    static let maxFrame = 8 * 1024 * 1024

    enum Role: UInt8 {
        case watcher = 1
        case source = 2
    }

    enum Track {
        static let control: UInt8 = 0
        static let video: UInt8 = 1
        static let audio: UInt8 = 2
        static let input: UInt8 = 3
    }

    enum Flags {
        /// A video frame that starts a picture afresh.
        static let key: UInt8 = 1
        /// Codec setup: SPS/PPS(/VPS), or the Opus or AAC header.
        static let config: UInt8 = 2
    }

    struct Greeting: Equatable {
        let role: Role
        let session: Data
        let nonce: Data
    }

    struct Frame {
        let track: UInt8
        let flags: UInt8
        let pts: Int64
        let payload: Data
    }

    /// "OGLV" | version | role | 2 zero bytes | session id (16) | nonce (16)
    static func greeting(_ greeting: Greeting) -> Data {
        var out = magic
        out.append(version)
        out.append(greeting.role.rawValue)
        out.append(contentsOf: [0, 0])
        out.append(greeting.session)
        out.append(greeting.nonce)
        return out
    }

    /// Nil for anything that isn't a version 1 greeting.
    static func readGreeting(_ data: Data) -> Greeting? {
        let bytes = [UInt8](data)
        guard bytes.count == greetingSize, Data(bytes[0..<4]) == magic, bytes[4] == version,
              let role = Role(rawValue: bytes[5]) else { return nil }
        return Greeting(role: role, session: Data(bytes[8..<24]), nonce: Data(bytes[24..<40]))
    }

    /// One key per direction: watcher to source, and source to watcher.
    static func keys(sessionKey: Data, watcherNonce: Data, sourceNonce: Data) -> (w2s: Data, s2w: Data) {
        let salt = watcherNonce + sourceNonce
        func derive(_ info: String) -> Data {
            HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: sessionKey), salt: salt, info: Data(info.utf8), outputByteCount: 32)
                .withUnsafeBytes { Data($0) }
        }
        return (derive("opengarden live w2s"), derive("opengarden live s2w"))
    }

    /// 4 zero bytes and the counter, big endian.
    static func nonce(_ counter: UInt64) -> Data {
        var out = Data(count: 4)
        withUnsafeBytes(of: counter.bigEndian) { out.append(contentsOf: $0) }
        return out
    }

    static func plain(track: UInt8, flags: UInt8, pts: Int64, payload: Data) -> Data {
        var out = Data(capacity: headerSize + payload.count)
        out.append(track)
        out.append(flags)
        withUnsafeBytes(of: pts.bigEndian) { out.append(contentsOf: $0) }
        out.append(payload)
        return out
    }

    static func frame(_ plain: Data) -> Frame? {
        guard plain.count >= headerSize else { return nil }
        let bytes = plain.startIndex
        var pts: Int64 = 0
        for i in 0..<8 { pts = (pts << 8) | Int64(plain[bytes + 2 + i]) }
        return Frame(track: plain[bytes], flags: plain[bytes + 1], pts: pts, payload: plain.subdata(in: (bytes + headerSize)..<plain.endIndex))
    }

    /// AES-256-GCM: what is sent after the length, the sealed bytes and the tag.
    static func seal(key: SymmetricKey, counter: UInt64, plain: Data) throws -> Data {
        let box = try AES.GCM.seal(plain, using: key, nonce: AES.GCM.Nonce(data: nonce(counter)))
        return box.ciphertext + box.tag
    }

    /// Throws if `sealed` wasn't made with this key and counter.
    static func open(key: SymmetricKey, counter: UInt64, sealed: Data) throws -> Data {
        guard sealed.count >= tagSize else { throw SocketError("a frame too short to open") }
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonce(counter)),
                                        ciphertext: sealed.prefix(sealed.count - tagSize), tag: sealed.suffix(tagSize))
        return try AES.GCM.open(box, using: key)
    }

    /// A session id as the garden writes it (base64url of 16 bytes), or as hex.
    static func sessionBytes(_ text: String) -> Data? {
        if let data = Base64URL.decode(text), data.count == 16 { return data }
        if text.count == 32 {
            var out = Data()
            var index = text.startIndex
            while index < text.endIndex {
                let next = text.index(index, offsetBy: 2)
                guard let byte = UInt8(text[index..<next], radix: 16) else { return nil }
                out.append(byte)
                index = next
            }
            return out
        }
        return nil
    }

    static func random(_ count: Int) -> Data {
        var out = Data(count: count)
        out.withUnsafeMutableBytes { _ = SecRandomCopyBytes(kSecRandomDefault, count, $0.baseAddress!) }
        return out
    }
}

/// One live session's connection, either end. `send` may be called from any thread (frames go
/// out whole, in the order sent); `receive` from one.
final class LiveChannel {
    let socket: Socket
    private let sendKey: SymmetricKey
    private let receiveKey: SymmetricKey
    private var sent: UInt64 = 0
    private var received: UInt64 = 0
    private let sending = NSLock()
    /// What the other end said in its hello.
    private(set) var peer: Message = [:]

    private init(socket: Socket, sendKey: Data, receiveKey: Data) {
        self.socket = socket
        self.sendKey = SymmetricKey(data: sendKey)
        self.receiveKey = SymmetricKey(data: receiveKey)
    }

    /// A channel over a connection whose greetings are done, with these keys: for the self-test,
    /// which replays core's test vectors through it.
    static func over(_ socket: Socket, sendKey: Data, receiveKey: Data) -> LiveChannel {
        LiveChannel(socket: socket, sendKey: sendKey, receiveKey: receiveKey)
    }

    /// The name this end gives in its hello.
    static var app = "OpenGarden Media"

    func send(track: UInt8, flags: UInt8 = 0, pts: Int64 = 0, payload: Data) throws {
        guard payload.count <= LiveWire.maxFrame else { throw SocketError("a frame too large: \(payload.count) bytes") }
        sending.lock()
        defer { sending.unlock() }
        let sealed = try LiveWire.seal(key: sendKey, counter: sent, plain: LiveWire.plain(track: track, flags: flags, pts: pts, payload: payload))
        sent += 1
        var out = Data(capacity: 4 + sealed.count)
        withUnsafeBytes(of: UInt32(sealed.count).bigEndian) { out.append(contentsOf: $0) }
        out.append(sealed)
        try socket.write(out)
    }

    /// A control or input message: one JSON object, its name in "t".
    func send(json track: UInt8, _ name: String, _ fields: Message = [:]) throws {
        var message = fields
        message["t"] = name
        let data = try JSONSerialization.data(withJSONObject: message, options: [.withoutEscapingSlashes])
        try send(track: track, payload: data)
    }

    /// The next frame; throws when the connection ends or a frame doesn't open.
    func receive() throws -> LiveWire.Frame {
        let head = try socket.read(4)
        let length = Int(head.withUnsafeBytes { $0.loadUnaligned(as: UInt32.self) }.bigEndian)
        guard length >= LiveWire.headerSize + LiveWire.tagSize, length <= LiveWire.maxFrame + LiveWire.headerSize + LiveWire.tagSize else {
            throw SocketError("a frame of \(length) bytes")
        }
        let sealed = try socket.read(length)
        let plain: Data
        do {
            plain = try LiveWire.open(key: receiveKey, counter: received, sealed: sealed)
        } catch {
            throw SocketError("a frame didn't open with the session's key")
        }
        received += 1
        guard let frame = LiveWire.frame(plain) else { throw SocketError("a frame too short") }
        return frame
    }

    /// Bytes written to the socket but not yet sent: for dropping late frames.
    var queued: Int { socket.unsent }

    func close() { socket.close() }

    /// Reads a control message's JSON; nil for anything else.
    static func json(_ frame: LiveWire.Frame) -> Message? {
        (try? JSONSerialization.jsonObject(with: frame.payload)) as? Message
    }

    /// Both ends' greetings are in: the keys, then each end's hello, which only the key opens.
    private static func begin(_ socket: Socket, role: LiveWire.Role, sessionKey: Data, mine: LiveWire.Greeting, theirs: LiveWire.Greeting) throws -> LiveChannel {
        let watcherNonce = role == .watcher ? mine.nonce : theirs.nonce
        let sourceNonce = role == .watcher ? theirs.nonce : mine.nonce
        let keys = LiveWire.keys(sessionKey: sessionKey, watcherNonce: watcherNonce, sourceNonce: sourceNonce)
        let channel = role == .watcher
            ? LiveChannel(socket: socket, sendKey: keys.w2s, receiveKey: keys.s2w)
            : LiveChannel(socket: socket, sendKey: keys.s2w, receiveKey: keys.w2s)
        try channel.send(json: LiveWire.Track.control, "hello", ["role": role == .watcher ? "watcher" : "source", "app": app])
        let first: LiveWire.Frame
        do {
            first = try channel.receive()
        } catch {
            throw SocketError("the other end hasn't the session's key")
        }
        guard first.track == LiveWire.Track.control, let hello = json(first), hello.string("t") == "hello" else {
            throw SocketError("the other end didn't say hello")
        }
        channel.peer = hello
        socket.readTimeout(0)
        return channel
    }

    /// The watcher's end: connects to the first of `hosts` that answers.
    static func connect(hosts: [String], port: Int, session: Data, key: Data, timeoutMs: Int = 5_000) throws -> LiveChannel {
        let socket = try Socket.connect(hosts: hosts, port: port, timeoutMs: timeoutMs)
        do {
            socket.readTimeout(Double(timeoutMs) / 1000)
            let mine = LiveWire.Greeting(role: .watcher, session: session, nonce: LiveWire.random(16))
            try socket.write(LiveWire.greeting(mine))
            guard let theirs = LiveWire.readGreeting(try socket.read(LiveWire.greetingSize)), theirs.role == .source, theirs.session == session else {
                throw SocketError("the other end isn't this session's source")
            }
            return try begin(socket, role: .watcher, sessionKey: key, mine: mine, theirs: theirs)
        } catch {
            socket.close()
            throw error
        }
    }

    /// A source's listening end for one session: one watcher, once, under the session's key.
    final class Listener {
        private let listening: ListeningSocket
        private let session: Data
        private let key: Data
        var port: Int { listening.port }

        init(session: Data, key: Data) throws {
            self.listening = try ListeningSocket()
            self.session = session
            self.key = key
        }

        /// Who got in, and how many are being greeted now: shared by the threads that greet.
        private final class Door: @unchecked Sendable {
            let lock = NSLock()
            let came = DispatchSemaphore(value: 0)
            var watcher: LiveChannel?
            var greeting = 0
            /// The wait is over: one greeted after this is let go.
            var over = false
        }

        /// Waits for the watcher, until `timeoutMs`. Connections are greeted side by side, a few
        /// at a time, and the first to prove it holds the key is the watcher (security #21): one
        /// that says nothing, greets for another session (or not as a watcher), or whose hello
        /// doesn't open (it hasn't the key) is hung up on, and holds up nobody else.
        func accept(timeoutMs: Int = 30_000) throws -> LiveChannel {
            let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000)
            let door = Door()
            let listening = self.listening, session = self.session, key = self.key
            Thread.detachNewThread {
                while let socket = listening.accept(until: deadline) {
                    door.lock.lock()
                    let done = door.watcher != nil
                    let full = door.greeting >= 8
                    if !done && !full { door.greeting += 1 }
                    door.lock.unlock()
                    if done || full {
                        socket.close()
                        if done { break } else { continue }
                    }
                    Thread.detachNewThread {
                        defer {
                            door.lock.lock()
                            door.greeting -= 1
                            door.lock.unlock()
                        }
                        socket.readTimeout(5)
                        guard let heard = try? socket.read(LiveWire.greetingSize), let theirs = LiveWire.readGreeting(heard),
                              theirs.role == .watcher, theirs.session == session else {
                            socket.close()
                            return
                        }
                        do {
                            let mine = LiveWire.Greeting(role: .source, session: session, nonce: LiveWire.random(16))
                            try socket.write(LiveWire.greeting(mine))
                            let channel = try LiveChannel.begin(socket, role: .source, sessionKey: key, mine: mine, theirs: theirs)
                            door.lock.lock()
                            let first = door.watcher == nil && !door.over
                            if first { door.watcher = channel }
                            door.lock.unlock()
                            if first { door.came.signal() } else { channel.close() }
                        } catch {
                            socket.close()
                        }
                    }
                }
            }
            _ = door.came.wait(timeout: .now() + max(0, deadline.timeIntervalSinceNow))
            listening.close()
            door.lock.lock()
            door.over = true
            let watcher = door.watcher
            door.lock.unlock()
            guard let watcher else { throw SocketError("no watcher came") }
            return watcher
        }

        func close() { listening.close() }
    }
}
