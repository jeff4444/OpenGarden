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
import CoreMedia
import CoreVideo
import Foundation
import os

/// For the app's tests (mac/src/test, MediaChannelTest): this end of a session with made-up
/// frames, no screen and no window, so core's Kotlin LiveChannel can be checked against Media's
/// Swift one byte for byte. Every frame heard is reported as "test.heard", by its size and kind.
enum TestPeer {
    /// The frames a test source sends, the same every time.
    static func frames(_ count: Int) -> [LiveWire.Frame] {
        var out: [LiveWire.Frame] = []
        out.append(.init(track: LiveWire.Track.video, flags: LiveWire.Flags.config, pts: 0, payload: Data([0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE])))
        for i in 0..<count {
            let size = i == 0 ? 200_000 : 1_000 + i * 37
            let payload = Data((0..<size).map { UInt8(truncatingIfNeeded: $0 &* 31 &+ i) })
            out.append(.init(track: LiveWire.Track.video, flags: i == 0 ? LiveWire.Flags.key : 0, pts: Int64(i) * 16_667, payload: payload))
            out.append(.init(track: LiveWire.Track.audio, flags: 0, pts: Int64(i) * 20_000, payload: Data(repeating: UInt8(i & 0xFF), count: 3_840)))
        }
        return out
    }

    private static func report(_ frame: LiveWire.Frame) {
        var heard: Message = ["track": Int(frame.track), "flags": Int(frame.flags), "pts": frame.pts, "size": frame.payload.count,
                              "sum": frame.payload.reduce(0) { ($0 &* 31 &+ Int($1)) & 0xFFFFFF }]
        if frame.track == LiveWire.Track.control || frame.track == LiveWire.Track.input, let json = LiveChannel.json(frame) { heard["message"] = json }
        Bridge.say("test.heard", heard)
    }

    /// The test sources' connections, for "test.close".
    private static let open = OSAllocatedUnfairLock<[LiveChannel]>(initialState: [])

    /// `count` pictures of grey, a little lighter each time, at 30 a second.
    private static func picture(_ channel: LiveChannel, _ count: Int, _ size: (Int, Int)) {
        let (width, height) = size
        guard let encoder = try? VideoEncoder(width: width, height: height, fps: 30, bitrate: 1_000_000, deliver: { unit in
            if let config = unit.config { try? channel.send(track: LiveWire.Track.video, flags: LiveWire.Flags.config, pts: unit.pts, payload: config) }
            try? channel.send(track: LiveWire.Track.video, flags: unit.key ? LiveWire.Flags.key : 0, pts: unit.pts, payload: unit.data)
        }) else { return }
        try? channel.send(json: LiveWire.Track.control, "format", ["width": width, "height": height, "rotation": 0, "mirrored": false, "codec": "h264", "fps": 30])
        // Silence with it, 20 ms at a time, as a phone's PCM comes.
        try? channel.send(json: LiveWire.Track.control, "audio", ["codec": "pcm", "rate": 48_000, "channels": 2])
        for i in 0..<count {
            if i % 2 == 0 {
                for half in 0..<3 { try? channel.send(track: LiveWire.Track.audio, pts: Int64(i * 33_333 + half * 20_000), payload: Data(count: 3_840)) }
            }
            var made: CVPixelBuffer?
            CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                [kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary] as CFDictionary, &made)
            guard let made else { continue }
            CVPixelBufferLockBaseAddress(made, [])
            for plane in 0..<2 {
                memset(CVPixelBufferGetBaseAddressOfPlane(made, plane)!, Int32(plane == 0 ? 40 + (i * 3) % 180 : 128),
                       CVPixelBufferGetHeightOfPlane(made, plane) * CVPixelBufferGetBytesPerRowOfPlane(made, plane))
            }
            CVPixelBufferUnlockBaseAddress(made, [])
            encoder.encode(made, pts: CMTime(value: CMTimeValue(i), timescale: 30))
            Thread.sleep(forTimeInterval: 1.0 / 30)
        }
        encoder.flush()
        encoder.close()
    }

    private static func listen(_ channel: LiveChannel) {
        while let frame = try? channel.receive() { report(frame) }
        Bridge.say("test.closed")
    }

    static func register() {
        /// Every window of this app on screen, and the mirror windows it knows: for checking that
        /// a session's window goes when the session does.
        Bridge.on("test.windows") { _, answer in
            let shown = NSApp.windows.filter(\.isVisible).map { "\($0.title) \($0.frame)" }
            // What the window server shows, which a stalled animation can leave behind when AppKit says it's gone.
            let server = MirrorWindow.windowsOnScreen().map { "\($0.number): \($0.frame)" }
            answer(["visible": shown, "server": server, "mirrors": MirrorWindow.open.count, "watching": WatchSession.all.count, "active": NSApp.isActive,
                    "policy": NSApp.activationPolicy() == .regular ? "regular" : "accessory"])
        }

        /// The test sources' connections close, as a phone's does when it stops.
        Bridge.on("test.close") { _, answer in
            open.withLockUnchecked { channels in
                channels.forEach { $0.close() }
                channels.removeAll()
            }
            answer([:])
        }

        /// As if the person pressed Stop in the newest mirror window.
        Bridge.on("test.stop") { _, answer in
            guard let mirror = MirrorWindow.open.last else {
                answer(["error": "missing"])
                return
            }
            mirror.window.performClose(nil)
            answer([:])
        }

        /// The newest mirror window's layout, and a picture of its controls (not the video, which
        /// the system draws) to {path}: for checking the window without anyone looking.
        Bridge.on("test.window") { ask, answer in
            guard let mirror = MirrorWindow.open.last, let content = mirror.window.contentView else {
                answer(["error": "missing"])
                return
            }
            var said: Message = ["title": mirror.window.title, "frame": "\(mirror.window.frame)", "content": "\(content.frame)",
                                 "video": "\(mirror.view.frame)", "layer": "\(mirror.output.layer.frame)",
                                 "policy": NSApp.activationPolicy() == .regular ? "regular" : "accessory"]
            if let format = mirror.view.format { said["format"] = "\(format.width)x\(format.height)" }
            said["soundPackets"] = WatchSession.all.values.map(\.soundPackets).reduce(0, +)
            said["pictures"] = mirror.output.shown
            func tree(_ view: NSView, _ depth: Int) -> [String] {
                let name = (view as? NSTextField)?.stringValue ?? (view as? NSButton)?.title ?? ""
                let own = String(repeating: " ", count: depth) + "\(type(of: view)) \(view.frame) \(view.isHidden ? "hidden" : "") \(name)"
                return [own] + view.subviews.flatMap { tree($0, depth + 1) }
            }
            said["views"] = tree(content, 0)
            if let path = ask.string("path"), let bitmap = content.bitmapImageRepForCachingDisplay(in: content.bounds) {
                content.cacheDisplay(in: content.bounds, to: bitmap)
                said["saved"] = (try? bitmap.representation(using: .png, properties: [:])?.write(to: URL(fileURLWithPath: path))) != nil
            }
            answer(said)
        }

        /// A source: {session, key, frames}. Answers the port; once a watcher is in it sends a
        /// format, the frames, and an input it expects to come back, then reports what it hears.
        Bridge.on("test.serve") { ask, answer in
            guard let id = ask.string("session"), let session = LiveWire.sessionBytes(id),
                  let key = ask.string("key").flatMap(Base64URL.decode), let listener = try? LiveChannel.Listener(session: session, key: key) else {
                answer(["error": "failed"])
                return
            }
            let count = ask.int("frames") ?? 10
            let real = ask.bool("real") ?? false
            // How a real source ends after its pictures: "said" (ended, then it closes), "closed" (the
            // connection only), or nil (it goes on until the watcher leaves).
            let end = ask.string("end")
            let size = (ask.int("width") ?? 480, ask.int("height") ?? 800)
            answer(["port": listener.port])
            Thread.detachNewThread {
                guard let channel = try? listener.accept(timeoutMs: 15_000) else {
                    Bridge.say("test.closed", ["why": "no watcher"])
                    return
                }
                Bridge.say("test.in", ["peer": channel.peer])
                if real {
                    // A real picture: the Mac's encoder, as a phone's would come. Kept going until the watcher leaves.
                    open.withLockUnchecked { $0.append(channel) }
                    Thread.detachNewThread { listen(channel) }
                    picture(channel, count, size)
                    if end == "said" { try? channel.send(json: LiveWire.Track.control, "ended", ["why": "The test source stopped"]) }
                    if end != nil { channel.close() }
                    return
                }
                try? channel.send(json: LiveWire.Track.control, "format", ["width": 1080, "height": 2400, "rotation": 0, "mirrored": false, "codec": "h264", "fps": 60])
                for frame in frames(count) { try? channel.send(track: frame.track, flags: frame.flags, pts: frame.pts, payload: frame.payload) }
                try? channel.send(json: LiveWire.Track.control, "ended", ["why": "test"])
                listen(channel)
            }
        }

        /// A watcher: {hosts, port, session, key}. Sends a key frame request and a touch, then reports what it hears.
        Bridge.on("test.connect") { ask, answer in
            guard let id = ask.string("session"), let session = LiveWire.sessionBytes(id), let port = ask.int("port"),
                  let key = ask.string("key").flatMap(Base64URL.decode) else {
                answer(["error": "failed"])
                return
            }
            let hosts = ask.strings("hosts")
            Thread.detachNewThread {
                do {
                    let channel = try LiveChannel.connect(hosts: hosts, port: port, session: session, key: key)
                    answer(["peer": channel.peer])
                    try channel.send(json: LiveWire.Track.control, "keyframe")
                    try channel.send(json: LiveWire.Track.input, "touch", ["a": "down", "id": 0, "x": 0.25, "y": 0.75])
                    for frame in frames(3) { try channel.send(track: frame.track, flags: frame.flags, pts: frame.pts, payload: frame.payload) }
                    listen(channel)
                } catch {
                    answer(["error": "\(error)"])
                }
            }
        }
    }
}
