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

import AppKit
import CoreImage
import CoreMedia
import CoreVideo
import CryptoKit
import Foundation
import VideoToolbox

/// `OpenGarden Media --self-test [--vectors docs/live-vectors.json]`: checks this end of the
/// session's connection against docs/PROTOCOL.md (the greeting, the keys, the frames, a real
/// connection over the loopback), against core's test vectors when the file is there, and that
/// what the Mac's encoder makes its decoder shows. No window, no permission, nothing on the network.
enum SelfTest {
    private static var failures = 0

    private static func check(_ ok: Bool, _ what: String) {
        if ok {
            print("ok: \(what)")
        } else {
            failures += 1
            print("FAILED: \(what)")
        }
    }

    static func hex(_ text: String) -> Data {
        var out = Data()
        var index = text.startIndex
        while index < text.endIndex, let next = text.index(index, offsetBy: 2, limitedBy: text.endIndex) {
            if let byte = UInt8(text[index..<next], radix: 16) { out.append(byte) }
            index = next
        }
        return out
    }

    static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }

    static func run(_ arguments: [String]) -> Bool {
        crypto()
        greeting()
        frames()
        loopback()
        units()
        for codec in [VideoCodec.h264, .h265] { video(codec) }
        sound()
        if let at = arguments.firstIndex(of: "--vectors"), at + 1 < arguments.count {
            vectors(arguments[at + 1])
        }
        print(failures == 0 ? "all passed" : "\(failures) failed")
        return failures == 0
    }

    /// HKDF as RFC 5869 has it (its test case 1), so the keys are the ones core makes.
    private static func crypto() {
        let okm = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: Data(repeating: 0x0B, count: 22)),
                                         salt: hex("000102030405060708090a0b0c"), info: hex("f0f1f2f3f4f5f6f7f8f9"), outputByteCount: 42)
        check(okm.withUnsafeBytes { Data($0) } == hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), "HKDF-SHA256 matches RFC 5869")

        let key = Data((0..<32).map { UInt8($0) })
        let watcher = Data(repeating: 1, count: 16)
        let source = Data(repeating: 2, count: 16)
        let keys = LiveWire.keys(sessionKey: key, watcherNonce: watcher, sourceNonce: source)
        let byHand = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: key), salt: watcher + source,
                                            info: Data("opengarden live w2s".utf8), outputByteCount: 32).withUnsafeBytes { Data($0) }
        check(keys.w2s == byHand, "w2s key: HKDF(session key, watcher nonce || source nonce, \"opengarden live w2s\")")
        check(keys.w2s != keys.s2w && keys.w2s.count == 32 && keys.s2w.count == 32, "a key each way, 32 bytes")
        check(LiveWire.keys(sessionKey: key, watcherNonce: source, sourceNonce: watcher).w2s != keys.w2s, "the nonces' order counts")

        check(LiveWire.nonce(0) == Data(count: 12), "nonce 0 is twelve zero bytes")
        check(LiveWire.nonce(0x0102030405060708) == hex("000000000102030405060708"), "nonce: 4 zero bytes, then the counter big endian")

        let sealKey = SymmetricKey(data: keys.w2s)
        let plain = Data("hello".utf8)
        if let sealed = try? LiveWire.seal(key: sealKey, counter: 7, plain: plain) {
            check(sealed.count == plain.count + 16, "sealed: the bytes and a 16-byte tag")
            check((try? LiveWire.open(key: sealKey, counter: 7, sealed: sealed)) == plain, "opens with the same key and counter")
            check((try? LiveWire.open(key: sealKey, counter: 8, sealed: sealed)) == nil, "doesn't open with another counter")
            check((try? LiveWire.open(key: SymmetricKey(data: keys.s2w), counter: 7, sealed: sealed)) == nil, "doesn't open with the other direction's key")
            // The same as AES-GCM made by hand with that nonce and no added data.
            let box = try? AES.GCM.seal(plain, using: sealKey, nonce: AES.GCM.Nonce(data: hex("000000000000000000000007")))
            check(box.map { $0.ciphertext + $0.tag } == sealed, "AES-256-GCM, no added data")
        } else {
            check(false, "sealing")
        }
    }

    private static func greeting() {
        let session = Data((0..<16).map { UInt8(0xA0 + $0) })
        let nonce = Data((0..<16).map { UInt8($0) })
        let bytes = LiveWire.greeting(.init(role: .watcher, session: session, nonce: nonce))
        check(bytes.count == 40, "greeting is 40 bytes")
        check(bytes.prefix(8) == Data([0x4F, 0x47, 0x4C, 0x56, 1, 1, 0, 0]), "greeting starts OGLV, version 1, role 1 (watcher), two zero bytes")
        check(bytes.subdata(in: 8..<24) == session && bytes.suffix(16) == nonce, "then the session id and the nonce")
        check(LiveWire.readGreeting(bytes) == .init(role: .watcher, session: session, nonce: nonce), "reads back")
        var other = bytes
        other[4] = 2
        check(LiveWire.readGreeting(other) == nil, "another version isn't read")
        other = bytes
        other[0] = 0x58
        check(LiveWire.readGreeting(other) == nil, "another magic isn't read")
        check(LiveWire.greeting(.init(role: .source, session: session, nonce: nonce))[5] == 2, "role 2 is the source")
        check(LiveWire.sessionBytes(Base64URL.encode(session)) == session, "a session id is base64url of 16 bytes")
    }

    private static func frames() {
        let plain = LiveWire.plain(track: 1, flags: 3, pts: 0x0102030405060708, payload: Data([9, 9]))
        check(plain == Data([1, 3, 1, 2, 3, 4, 5, 6, 7, 8, 9, 9]), "frame inside: track, flags, pts big endian, payload")
        let frame = LiveWire.frame(plain)
        check(frame?.track == 1 && frame?.flags == 3 && frame?.pts == 0x0102030405060708 && frame?.payload == Data([9, 9]), "reads back")
        check(LiveWire.frame(LiveWire.plain(track: 0, flags: 0, pts: -5, payload: Data()))?.pts == -5, "pts is signed")
    }

    /// Both ends over the loopback: the greeting, the hello, frames each way, and strangers refused.
    private static func loopback() {
        let session = LiveWire.random(16)
        let key = LiveWire.random(32)
        guard let listener = try? LiveChannel.Listener(session: session, key: key) else {
            check(false, "listening")
            return
        }
        let port = listener.port
        var source: LiveChannel?
        let accepted = DispatchSemaphore(value: 0)
        Thread.detachNewThread {
            source = try? listener.accept(timeoutMs: 10_000)
            accepted.signal()
        }
        // Someone with another session id: hung up on, and the source waits on.
        let wrongSession = (try? LiveChannel.connect(hosts: ["127.0.0.1"], port: port, session: LiveWire.random(16), key: key, timeoutMs: 2_000)) == nil
        check(wrongSession, "a watcher with another session id is hung up on")
        let watcher = try? LiveChannel.connect(hosts: ["10.255.255.1", "::1"], port: port, session: session, key: key, timeoutMs: 3_000)
        accepted.wait()
        guard let watcher, let source else {
            check(false, "the watcher connects after the strangers (over IPv6, past an address that doesn't answer)")
            return
        }
        check(true, "the watcher connects after the strangers (over IPv6, past an address that doesn't answer)")
        check(watcher.peer.string("t") == "hello" && watcher.peer.string("role") == "source", "the source says hello {role: source}")
        check(source.peer.string("role") == "watcher" && source.peer.string("app") != nil, "the watcher says hello {role: watcher, app}")

        let big = Data((0..<1_500_000).map { UInt8(truncatingIfNeeded: $0 &* 7) })
        do {
            // Sent from another thread: 1.5 MB is more than the sockets hold while nobody reads.
            Thread.detachNewThread {
                try? source.send(track: LiveWire.Track.video, flags: LiveWire.Flags.key, pts: 123_456, payload: big)
                try? source.send(json: LiveWire.Track.control, "format", ["width": 1080, "height": 2400])
            }
            let first = try watcher.receive()
            check(first.track == 1 && first.flags == 1 && first.pts == 123_456 && first.payload == big, "a 1.5 MB key frame arrives whole")
            let second = try watcher.receive()
            check(LiveChannel.json(second)?.string("t") == "format" && LiveChannel.json(second)?.int("width") == 1080, "control is JSON with its name in t")
            try watcher.send(json: LiveWire.Track.input, "touch", ["a": "down", "id": 0, "x": 0.5, "y": 0.25])
            let input = try source.receive()
            check(input.track == 3 && LiveChannel.json(input)?.double("y") == 0.25, "input goes back")
            check((try? watcher.send(track: 1, payload: Data(count: LiveWire.maxFrame + 1))) == nil, "a frame over 8 MiB isn't sent")
        } catch {
            check(false, "frames over the loopback: \(error)")
        }
        source.close()
        check((try? watcher.receive()) == nil, "a closed connection ends receive")

        // Someone with the session's id but not its key: refused, and the session is over.
        if let other = try? LiveChannel.Listener(session: session, key: key) {
            var ended = false
            let done = DispatchSemaphore(value: 0)
            Thread.detachNewThread {
                ended = (try? other.accept(timeoutMs: 5_000)) == nil
                done.signal()
            }
            let refused = (try? LiveChannel.connect(hosts: ["127.0.0.1"], port: other.port, session: session, key: LiveWire.random(32), timeoutMs: 2_000)) == nil
            done.wait()
            check(refused && ended, "a watcher without the key is refused, and the source stops listening")
        }
    }

    private static func units() {
        let annexB = Data([0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 4, 5, 6, 0])
        let units = NAL.units(annexB)
        check(units == [Data([0x67, 1, 2]), Data([0x68, 3]), Data([0x65, 4, 5, 6])], "Annex-B splits at 3- and 4-byte start codes")
        check(NAL.lengthPrefixed(units) == Data([0, 0, 0, 3, 0x67, 1, 2, 0, 0, 0, 2, 0x68, 3, 0, 0, 0, 4, 0x65, 4, 5, 6]), "and becomes 4-byte lengths")
        check(NAL.fromLengthPrefixed(NAL.lengthPrefixed(units)) == units, "and back")
        check(NAL.parameterSet(units[0], .h264) == 1 && NAL.parameterSet(units[1], .h264) == 2 && NAL.isKey(units[2], .h264), "H.264 SPS, PPS, IDR")
        check(NAL.parameterSet(Data([0x40, 1]), .h265) == 0 && NAL.parameterSet(Data([0x42, 1]), .h265) == 1 && NAL.isKey(Data([0x26, 1]), .h265), "H.265 VPS, SPS, IDR")
    }

    /// Collects decoded pictures.
    private final class Collect: VideoOutput {
        var pictures: [CVPixelBuffer] = []
        var wants: PixelWant { want }
        var want = PixelWant()
        func format(_ format: PictureFormat) {}
        func show(_ picture: CVPixelBuffer, pts: Int64) { pictures.append(picture) }
        func close() {}
    }

    /// A picture of one grey, NV12, as ScreenCaptureKit gives them.
    private static func picture(width: Int, height: Int, luma: UInt8) -> CVPixelBuffer? {
        var made: CVPixelBuffer?
        CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                            [kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary] as CFDictionary, &made)
        guard let made else { return nil }
        CVPixelBufferLockBaseAddress(made, [])
        for plane in 0..<2 {
            let base = CVPixelBufferGetBaseAddressOfPlane(made, plane)!
            let rows = CVPixelBufferGetHeightOfPlane(made, plane)
            let stride = CVPixelBufferGetBytesPerRowOfPlane(made, plane)
            memset(base, Int32(plane == 0 ? luma : 128), rows * stride)
        }
        CVPixelBufferUnlockBaseAddress(made, [])
        return made
    }

    private static func meanLuma(_ picture: CVPixelBuffer) -> Double {
        CVPixelBufferLockBaseAddress(picture, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(picture, .readOnly) }
        guard CVPixelBufferGetPlaneCount(picture) > 0, let base = CVPixelBufferGetBaseAddressOfPlane(picture, 0) else { return -1 }
        let width = CVPixelBufferGetWidthOfPlane(picture, 0)
        let height = CVPixelBufferGetHeightOfPlane(picture, 0)
        let stride = CVPixelBufferGetBytesPerRowOfPlane(picture, 0)
        var sum = 0
        let bytes = base.assumingMemoryBound(to: UInt8.self)
        for y in Swift.stride(from: 0, to: height, by: 8) { for x in Swift.stride(from: 0, to: width, by: 8) { sum += Int(bytes[y * stride + x]) } }
        return Double(sum) / Double(((height + 7) / 8) * ((width + 7) / 8))
    }

    /// The Mac's encoder makes a short stream; the decoder shows it, as a phone's would come.
    private static func video(_ codec: VideoCodec) {
        let width = 640, height = 360
        var units: [VideoEncoder.Unit] = []
        let lock = NSLock()
        guard let encoder = try? VideoEncoder(codec: codec, width: width, height: height, fps: 30, bitrate: 2_000_000, deliver: { unit in
            lock.withLock { units.append(unit) }
        }) else {
            check(false, "\(codec.rawValue): an encoder")
            return
        }
        for i in 0..<30 {
            if i == 20 { encoder.keyFrame() }
            guard let picture = picture(width: width, height: height, luma: UInt8(40 + i * 5)) else { continue }
            encoder.encode(picture, pts: CMTime(value: CMTimeValue(i), timescale: 30))
        }
        encoder.flush()
        encoder.close()
        let made = lock.withLock { units }
        check(made.count == 30, "\(codec.rawValue): 30 pictures encoded (low-latency rate control: \(encoder.lowLatency))")
        check(made.first?.key == true && made.first?.config != nil, "\(codec.rawValue): the first is a key frame, with its parameter sets")
        check(made.count > 20 && made[20].key && made.filter(\.key).count == 2, "\(codec.rawValue): a key frame when asked, and only then")
        let sets = made.first?.config.map(NAL.units) ?? []
        check(sets.count == (codec == .h264 ? 2 : 3) && sets.allSatisfy { NAL.parameterSet($0, codec) != nil }, "\(codec.rawValue): the setup is \(codec == .h264 ? "SPS and PPS" : "VPS, SPS and PPS"), Annex-B")
        check(made.allSatisfy { NAL.units($0.data).allSatisfy { NAL.parameterSet($0, codec) == nil } }, "\(codec.rawValue): pictures carry no parameter sets")

        // As a session would bring them: the setup alone (flags 2), then each picture.
        let collect = Collect()
        var asked = 0
        let decoder = VideoDecoder(codec: codec, output: collect) { asked += 1 }
        // A picture that isn't a key frame: H.264 type 1, H.265 TRAIL_R.
        decoder.feed(codec == .h264 ? Data([0, 0, 0, 1, 0x41, 0x9A]) : Data([0, 0, 0, 1, 0x02, 0x01, 0xD0]), flags: 0, pts: 0)
        check(collect.pictures.isEmpty && asked == 1, "\(codec.rawValue): a picture before any key frame is dropped, and a key frame asked for")
        for unit in made {
            if let config = unit.config { decoder.feed(config, flags: LiveWire.Flags.config, pts: unit.pts) }
            decoder.feed(unit.data, flags: unit.key ? LiveWire.Flags.key : 0, pts: unit.pts)
        }
        check(collect.pictures.count == 30 && decoder.failures == 0, "\(codec.rawValue): all 30 decoded (\(collect.pictures.count), \(decoder.failures) failures)")
        if let last = collect.pictures.last {
            check(CVPixelBufferGetWidth(last) == width && CVPixelBufferGetHeight(last) == height, "\(codec.rawValue): at 640 by 360")
            check(CVPixelBufferGetPixelFormatType(last) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange && CVPixelBufferGetIOSurface(last) != nil,
                  "\(codec.rawValue): NV12 on an IOSurface")
            let luma = meanLuma(last)
            check(abs(luma - Double(40 + 29 * 5)) < 12, "\(codec.rawValue): the picture is the one sent (grey \(Int(luma)), sent \(40 + 29 * 5))")
            if codec == .h264, let jpeg = PreviewOutput.jpeg(last, PictureFormat(width: width, height: height, rotation: 90), CIContext()),
               let image = NSBitmapImageRep(data: jpeg) {
                check(image.pixelsWide == 360 && image.pixelsHigh == 640, "preview: a JPEG, turned upright")
            }
        }

        // An output that wants another size gets the decoder to scale (a webcam's chosen format).
        let scaled = Collect()
        scaled.want = PixelWant(width: 320, height: 180)
        let second = VideoDecoder(codec: codec, output: scaled) {}
        for unit in made {
            if let config = unit.config { second.feed(config, flags: LiveWire.Flags.config, pts: unit.pts) }
            second.feed(unit.data, flags: unit.key ? LiveWire.Flags.key : 0, pts: unit.pts)
        }
        check(scaled.pictures.last.map { CVPixelBufferGetWidth($0) == 320 && CVPixelBufferGetHeight($0) == 180 } ?? false, "\(codec.rawValue): decoded to an output's own size")
    }

    private static func sound() {
        // 20 ms of a 440 Hz tone, Opus there and back.
        var tone = [Float](repeating: 0, count: 960 * 2 * 10)
        for i in 0..<(960 * 10) {
            let value = Float(sin(Double(i) * 2 * .pi * 440 / 48_000)) * 0.5
            tone[i * 2] = value
            tone[i * 2 + 1] = value
        }
        if let encoder = SoundEncoder(codec: "opus") {
            var packets: [Data] = []
            encoder.encode(tone, pts: 0) { packet, _ in packets.append(packet) }
            check(packets.count >= 8, "opus: about one packet per 20 ms (\(packets.count) for 200 ms)")
            check(encoder.header.map { $0.count == 19 && $0.prefix(8) == Data("OpusHead".utf8) } ?? false, "opus: an OpusHead to send first")
            if let decoder = Converter(from: Converter.opus(), to: Converter.float()) {
                var frames = 0
                var energy: Float = 0
                for packet in packets {
                    let pcm = decoder.decode(packet)
                    pcm.withUnsafeBytes { raw in
                        let floats = raw.bindMemory(to: Float.self)
                        frames += floats.count / 2
                        for value in floats { energy += value * value }
                    }
                }
                // Less the decoder's own start (Opus's pre-skip), at most 312 frames.
                check(frames <= packets.count * 960 && frames >= packets.count * 960 - 312, "opus: 960 frames a packet, less the decoder's start (\(frames) from \(packets.count))")
                check(energy / Float(max(1, frames * 2)) > 0.05, "opus: the tone comes back")
            } else {
                check(false, "opus: a decoder")
            }
        } else {
            print("note: this Mac can't encode Opus; PCM only")
        }
        if let pcm = SoundEncoder(codec: "pcm") {
            var packets: [Data] = []
            pcm.encode(tone, pts: 0) { packet, _ in packets.append(packet) }
            check(packets.count == 10 && packets.allSatisfy { $0.count == 3_840 }, "pcm: 20 ms packets, 16-bit stereo")
        }
        // The ring keeps its target, plays silence until it has it, and never grows without end.
        let ring = SoundRing(channels: 2, rate: 48_000, targetMs: 50)
        let list = AudioBufferList.allocate(maximumBuffers: 2)
        var left = [Float](repeating: 1, count: 480)
        var right = [Float](repeating: 1, count: 480)
        left.withUnsafeMutableBytes { l in right.withUnsafeMutableBytes { r in
            list[0] = AudioBuffer(mNumberChannels: 1, mDataByteSize: 480 * 4, mData: l.baseAddress)
            list[1] = AudioBuffer(mNumberChannels: 1, mDataByteSize: 480 * 4, mData: r.baseAddress)
            tone.withUnsafeBufferPointer { ring.write(UnsafeBufferPointer(rebasing: $0[0..<(960 * 2)])) }
            ring.read(into: list, frames: 480)
            let silent = l.bindMemory(to: Float.self).allSatisfy { $0 == 0 }
            check(silent && ring.frames == 960, "sound waits, silent, until 50 ms is kept")
            for _ in 0..<2 { tone.withUnsafeBufferPointer { ring.write(UnsafeBufferPointer(rebasing: $0[0..<(960 * 2)])) } }
            ring.read(into: list, frames: 480)
            check(!l.bindMemory(to: Float.self).allSatisfy { $0 == 0 }, "then plays")
            for _ in 0..<20 { tone.withUnsafeBufferPointer { ring.write(UnsafeBufferPointer(rebasing: $0[0..<(960 * 2)])) } }
            check(ring.frames <= 2_400 * 3, "far behind, it starts again from the target (\(ring.frames) frames kept)")
        } }
        free(list.unsafeMutablePointer)
    }

    // MARK: Core's test vectors

    /// docs/live-vectors.json, from core (LiveVectorsTest checks the Kotlin end against the same
    /// file): the greetings, the keys, and the first frames each way, byte for byte.
    private static func vectors(_ path: String) {
        guard FileManager.default.fileExists(atPath: path) else {
            check(false, "vectors: \(path) is there")
            return
        }
        guard let data = FileManager.default.contents(atPath: path), let root = (try? JSONSerialization.jsonObject(with: data)) as? Message,
              let sessionKey = root.string("sessionKey").map(hex), let watcherNonce = root.string("watcherNonce").map(hex),
              let sourceNonce = root.string("sourceNonce").map(hex), let sessionText = root.string("session") else {
            check(false, "vectors: \(path) has sessionKey, session, watcherNonce and sourceNonce")
            return
        }
        guard let session = LiveWire.sessionBytes(sessionText) else {
            check(false, "vectors: the session id reads as 16 bytes")
            return
        }
        check(root.string("sessionHex").map(hex) == session, "vectors: the session id is base64url of its 16 bytes")
        let watcherGreeting = LiveWire.greeting(.init(role: .watcher, session: session, nonce: watcherNonce))
        let sourceGreeting = LiveWire.greeting(.init(role: .source, session: session, nonce: sourceNonce))
        check(root.string("watcherGreeting").map(hex) == watcherGreeting, "vectors: the watcher's greeting")
        check(root.string("sourceGreeting").map(hex) == sourceGreeting, "vectors: the source's greeting")
        let keys = LiveWire.keys(sessionKey: sessionKey, watcherNonce: watcherNonce, sourceNonce: sourceNonce)
        check(root.string("salt").map(hex) == watcherNonce + sourceNonce, "vectors: the salt")
        check(root.string("w2s").map(hex) == keys.w2s, "vectors: the w2s key")
        check(root.string("s2w").map(hex) == keys.s2w, "vectors: the s2w key")

        for (side, key, greeting) in [("watcher", keys.w2s, watcherGreeting), ("source", keys.s2w, sourceGreeting)] {
            let frames = (root["\(side)Frames"] as? [Message]) ?? []
            check(!frames.isEmpty, "vectors: the \(side)'s frames")
            var stream = greeting
            for (i, frame) in frames.enumerated() {
                guard let counter = frame.int("counter"), let payload = frame.string("payload").map(hex), let want = frame.string("wire").map(hex) else { continue }
                let track = UInt8(frame.int("track") ?? 0)
                let flags = UInt8(frame.int("flags") ?? 0)
                let pts = (frame["pts"] as? NSNumber)?.int64Value ?? 0
                check(frame.string("nonce").map(hex) == LiveWire.nonce(UInt64(counter)), "vectors: the \(side)'s frame \(i) nonce")
                guard let sealed = try? LiveWire.seal(key: SymmetricKey(data: key), counter: UInt64(counter),
                                                      plain: LiveWire.plain(track: track, flags: flags, pts: pts, payload: payload)) else { continue }
                var wire = Data()
                withUnsafeBytes(of: UInt32(sealed.count).bigEndian) { wire.append(contentsOf: $0) }
                wire.append(sealed)
                check(wire == want, "vectors: the \(side)'s frame \(i) (track \(track)), byte for byte")
                stream.append(want)
            }
            check(root.string("\(side)Stream").map(hex) == stream, "vectors: the \(side)'s whole stream")
        }

        // The source's stream, after its greeting, read by this end's own channel as a watcher would.
        if let sourceStream = root.string("sourceStream").map(hex), let (near, far) = Socket.pair() {
            let watcher = LiveChannel.over(near, sendKey: keys.w2s, receiveKey: keys.s2w)
            try? far.write(sourceStream.dropFirst(LiveWire.greetingSize))
            let hello = try? watcher.receive()
            check(hello.flatMap(LiveChannel.json)?.string("t") == "hello" && hello.flatMap(LiveChannel.json)?.string("role") == "source", "vectors: the source's hello reads")
            let picture = try? watcher.receive()
            check(picture?.track == LiveWire.Track.video && picture?.flags == LiveWire.Flags.key && picture?.pts == 33_333, "vectors: then its key frame")
            // And what this end sends first, as a watcher, is what the vectors say a watcher sends.
            if let first = (root["watcherFrames"] as? [Message])?.first?.string("payload").map(hex) {
                _ = try? watcher.send(track: LiveWire.Track.control, payload: first)
                let heard = try? far.read(4 + first.count + LiveWire.headerSize + LiveWire.tagSize)
                check(heard == (root["watcherFrames"] as? [Message])?.first?.string("wire").map(hex), "vectors: this end seals the watcher's hello the same")
            }
            near.close()
            far.close()
        }
    }
}
