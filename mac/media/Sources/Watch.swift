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
import Foundation

/// One session this Mac watches: a phone's screen, an app's sound and picture, another computer's
/// screen, a camera. Connects to the source, decodes, and sends the pictures to its output (a
/// window, small previews for the app, the Camera feature's webcam, or nowhere) and the sound to
/// the Mac's output. The person's mouse and keys go straight back to the source.
final class WatchSession: MirrorDelegate {
    let id: String
    let kind: String
    let outputName: String
    private let ask: Message
    private let hosts: [String]
    private let port: Int
    private let session: Data
    private let key: Data
    private let title: String
    private var channel: LiveChannel?
    private var output: VideoOutput?
    private var mirror: MirrorWindow?
    private var player: SoundPlayer?
    private var ended = false
    /// Input and control go out on a queue of their own, so a slow network never holds up the window.
    private let outgoing = DispatchQueue(label: "opengarden.media.watch.out", qos: .userInteractive)

    /// Sound packets heard, for the app's tests.
    var soundPackets: Int { player?.packets ?? 0 }

    /// Every session watched now, by id. Main thread.
    static var all: [String: WatchSession] = [:]

    init?(_ ask: Message) {
        guard let id = ask.string("session"), let port = ask.int("port"), let session = LiveWire.sessionBytes(id),
              let key = ask.string("key").flatMap(Base64URL.decode), key.count == 32 else { return nil }
        self.id = id
        self.ask = ask
        self.port = port
        self.session = session
        self.key = key
        hosts = ask.strings("hosts")
        kind = ask.string("kind") ?? "screen"
        outputName = ask.string("output") ?? "window"
        title = ask.string("title") ?? "Live"
    }

    /// Main thread. Opens the output at once (the window says "Connecting…"), then connects.
    func start() -> String? {
        let audio = ask.string("audio")
        let video = ask.string("video")
        let divert = ask.bool("divert") ?? true
        if let audio {
            // A screen plays its sound as soon as it can; an app's media smoothly, its picture held back to match.
            let made = SoundPlayer(codec: audio, targetMs: kind == "app" ? 200 : 50)
            made.muted = !divert
            player = made
        }
        if video != nil {
            switch outputName {
            case "window":
                let window = MirrorWindow(title: title, kind: kind, delegate: self, sound: audio == nil ? nil : divert,
                                          separate: ask.bool("separate") ?? false, control: ask.bool("control") ?? false, via: ask.string("via"),
                                          display: ask.object("request")?.string("display"))
                window.output.wantKeyFrame = { [weak self] in self?.control("keyframe", [:]) }
                window.hidden = ask.bool("hidden") ?? false
                if kind == "app", let player { window.output.holdBack { player.latency } }
                window.show()
                mirror = window
                output = window.output
            case "preview":
                output = PreviewOutput(session: id)
            case "none":
                output = nil
            default:
                let context = OutputContext(session: id, request: ask, kind: kind,
                                            control: { [weak self] name, fields in self?.control(name, fields) },
                                            end: { [weak self] why in DispatchQueue.main.async { self?.finish(why: why, tellApp: true, tellSource: true) } })
                // "missing" when this copy has no such output; else why it couldn't start ("off", "refused").
                guard let plugged = Outputs.plugin(outputName, context) else { return Outputs.available(outputName) ? Outputs.failure ?? "failed" : "missing" }
                output = plugged
            }
        }
        WatchSession.all[id] = self
        // A picture in a window keeps the screen on (the window does that); sound alone, a preview
        // or a webcam keeps only the process lively.
        Awake.hold(id, screen: false)
        Thread.detachNewThread { [self] in run(video: video) }
        return nil
    }

    private func run(video: String?) {
        let channel: LiveChannel
        do {
            channel = try LiveChannel.connect(hosts: hosts, port: port, session: session, key: key)
        } catch {
            Bridge.note("couldn't connect to a session: \(error)")
            DispatchQueue.main.async { self.finish(why: "\(self.title) didn't answer", tellApp: true, tellSource: false) }
            return
        }
        var stop = false
        DispatchQueue.main.sync {
            if ended { stop = true } else { self.channel = channel }
        }
        if stop {
            channel.close()
            return
        }
        Bridge.say("watching", ["session": id])
        // A fresh key frame now the output is ready.
        control("keyframe", [:])
        var decoder: VideoDecoder?
        if let output, let codec = VideoCodec(rawValue: video ?? "h264") {
            decoder = VideoDecoder(codec: codec, output: output) { [weak self] in self?.control("keyframe", [:]) }
        }
        var why: String?
        do {
            while true {
                let frame = try channel.receive()
                switch frame.track {
                case LiveWire.Track.video:
                    decoder?.feed(frame.payload, flags: frame.flags, pts: frame.pts)
                case LiveWire.Track.audio:
                    player?.feed(frame.payload, flags: frame.flags)
                case LiveWire.Track.control:
                    guard let message = LiveChannel.json(frame) else { continue }
                    switch message.string("t") {
                    case "hello":
                        break
                    case "format":
                        guard let format = PictureFormat(message) else { continue }
                        if let codec = VideoCodec(rawValue: format.codec) { decoder?.use(codec) }
                        output?.format(format)
                        // And to the app, whose screens show the real size and rate (the Camera tab).
                        Bridge.say("control", ["session": id, "message": message])
                    case "audio":
                        player?.configure(codec: message.string("codec") ?? "pcm", rate: message.int("rate"), channels: message.int("channels"))
                    case "ended":
                        why = message.string("why") ?? ""
                        throw SocketError("ended")
                    default:
                        // camera.state, camera.taken and whatever comes later: the output's, and the app's.
                        output?.control(message)
                        Bridge.say("control", ["session": id, "message": message])
                    }
                default:
                    continue
                }
            }
        } catch {
            if why == nil { why = "The connection to \(title) was lost" }
        }
        decoder?.reset()
        let said = why
        DispatchQueue.main.async {
            self.player?.stop()
            self.finish(why: said?.isEmpty == true ? nil : said, tellApp: true, tellSource: false)
        }
    }

    // MARK: MirrorDelegate

    func input(_ name: String, _ fields: Message) {
        send(LiveWire.Track.input, name, fields)
    }

    func control(_ name: String, _ fields: Message) {
        if name == "divert" { player?.muted = !(fields.bool("on") ?? true) }
        send(LiveWire.Track.control, name, fields)
    }

    private func send(_ track: UInt8, _ name: String, _ fields: Message) {
        outgoing.async { [weak self] in
            guard let channel = self?.channel else { return }
            try? channel.send(json: track, name, fields)
        }
    }

    func stopped() {
        finish(why: nil, tellApp: true, tellSource: true, byPerson: true)
    }

    /// Main thread. Ends it: tells the source (when it wasn't the one that ended it) and the app (when
    /// the app didn't ask), and lets everything go. Safe to call twice.
    func finish(why: String?, tellApp: Bool, tellSource: Bool, byPerson: Bool = false) {
        guard !ended else { return }
        ended = true
        let channel = self.channel
        outgoing.async {
            if tellSource { try? channel?.send(json: LiveWire.Track.control, "stop") }
            channel?.close()
        }
        if channel == nil { player?.stop() }
        output?.close()
        if let mirror {
            if let why, !byPerson {
                // Say why for a moment before the window goes.
                mirror.say(why)
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { mirror.close() }
            } else {
                mirror.close()
            }
        }
        WatchSession.all[id] = nil
        Awake.release(id)
        if tellApp {
            var said: Message = ["session": id]
            if let why { said["why"] = why }
            if byPerson { said["by"] = "person" }
            Bridge.say("ended", said)
        }
    }
}
