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
import ScreenCaptureKit

/// Frames waiting to go out on a session's connection, and the rule for when the network can't
/// keep up: never queue pictures as delay. Once more than a few are waiting, pictures are dropped
/// until the queue has drained, then a key frame starts the picture afresh. Sound and control
/// always go.
final class Outbox {
    struct Item {
        let track: UInt8
        let flags: UInt8
        let pts: Int64
        let payload: Data
        var video: Bool { track == LiveWire.Track.video }
        var key: Bool { flags & LiveWire.Flags.key != 0 }
        var config: Bool { flags & LiveWire.Flags.config != 0 }
    }

    private var items: [Item] = []
    private let condition = NSCondition()
    private var dropping = false
    private var closed = false
    private(set) var droppedPictures = 0
    /// The queue has drained after a drop: a key frame is wanted.
    var wantKey: (() -> Void)?
    /// More than this many pictures waiting is falling behind.
    static let behind = 3

    /// A picture and what goes with it (a key frame's setup), as one.
    func put(_ group: [Item]) {
        condition.lock()
        defer { condition.unlock() }
        guard !closed else { return }
        if let picture = group.first(where: { $0.video && !$0.config }) {
            if picture.key {
                // A key frame makes the pictures before it moot.
                items.removeAll { $0.video && !$0.config }
                dropping = false
            } else if dropping || items.filter({ $0.video && !$0.config }).count >= Self.behind {
                dropping = true
                droppedPictures += 1
                return
            }
        }
        items.append(contentsOf: group)
        condition.signal()
    }

    /// The next to send; nil once closed.
    func take(unsent: () -> Int) -> Item? {
        condition.lock()
        defer { condition.unlock() }
        while items.isEmpty && !closed {
            if dropping && unsent() < 64 * 1024 {
                dropping = false
                let want = wantKey
                DispatchQueue.global().async { want?() }
            }
            condition.wait(until: Date().addingTimeInterval(0.05))
        }
        return closed ? nil : items.removeFirst()
    }

    func close() {
        condition.lock()
        closed = true
        condition.broadcast()
        condition.unlock()
    }
}

/// macOS's own sharing picker: the person at the Mac chooses the whole screen or one window, and
/// that choice is the permission (no Screen Recording, no monthly reminder).
final class Picker: NSObject, SCContentSharingPickerObserver {
    static let shared = Picker()
    private var waiting: ((SCContentFilter?, String?) -> Void)?
    private var added = false
    /// Choices made before the session asked for them ("Show this Mac on a phone": chosen, the
    /// phone invited, then its request sent), by the name "pick" answered with. Kept ten minutes.
    static var chosen: [String: (filter: SCContentFilter, at: Date)] = [:]

    static func keep(_ filter: SCContentFilter) -> String {
        chosen = chosen.filter { Date().timeIntervalSince($0.value.at) < 600 }
        let name = UUID().uuidString
        chosen[name] = (filter, Date())
        return name
    }

    static let ours = ["dev.opengarden.mac", "dev.opengarden.mac.media"]

    static var configuration: SCContentSharingPickerConfiguration {
        var configuration = SCContentSharingPickerConfiguration()
        configuration.allowedPickerModes = [.singleDisplay, .singleWindow]
        configuration.excludedBundleIDs = ours
        configuration.allowsChangingSelectedContent = true
        return configuration
    }

    /// Main thread. `done` gets the choice, or nil and why ("cancelled", "failed").
    func pick(_ done: @escaping (SCContentFilter?, String?) -> Void) {
        let picker = SCContentSharingPicker.shared
        if !added {
            picker.add(self)
            added = true
        }
        waiting?(nil, "cancelled")
        waiting = done
        picker.defaultConfiguration = Picker.configuration
        picker.isActive = true
        NSApp.activate()
        picker.present()
    }

    private func finish(_ filter: SCContentFilter?, _ why: String?) {
        DispatchQueue.main.async {
            let done = self.waiting
            self.waiting = nil
            done?(filter, why)
        }
    }

    func contentSharingPicker(_ picker: SCContentSharingPicker, didUpdateWith filter: SCContentFilter, for stream: SCStream?) {
        if let stream {
            // The person chose something else from the menu bar while it was being sent.
            DispatchQueue.main.async { SendSession.all.values.first { $0.owns(stream) }?.update(filter) }
            return
        }
        finish(filter, nil)
    }

    func contentSharingPicker(_ picker: SCContentSharingPicker, didCancelFor stream: SCStream?) {
        if stream == nil { finish(nil, "cancelled") }
    }

    func contentSharingPickerStartDidFailWithError(_ error: Error) {
        Bridge.note("the sharing picker didn't open: \(error)")
        finish(nil, "failed")
    }
}

/// This Mac's screen, or one window of it, sent to a phone: the `computer` kind. Captured with
/// ScreenCaptureKit, encoded by the Mac's hardware, its sound captured too; the phone's touches and
/// keys posted back as the Mac's own when Accessibility allows.
final class SendSession: NSObject, SCStreamOutput, SCStreamDelegate {
    let id: String
    private let request: Message
    private let listener: LiveChannel.Listener
    let video: VideoCodec
    let audio: String?
    private var channel: LiveChannel?
    private var filter: SCContentFilter?
    private var stream: SCStream?
    private var encoder: VideoEncoder?
    private var sound: SoundEncoder?
    private var injector = Injector(area: CGDisplayBounds(CGMainDisplayID()))
    private let outbox = Outbox()
    private var ended = false
    private var endedWhy: String?
    private var paused = false
    private var maxSide: Int
    private var fps: Int
    private var bitrate: Int
    private var cap: Int?
    private var size = (width: 0, height: 0)
    private var lastPicture: CVPixelBuffer?
    private var lastAt = Date.distantPast
    private let capture = DispatchQueue(label: "opengarden.media.capture", qos: .userInteractive)
    private let hearing = DispatchQueue(label: "opengarden.media.capture.sound", qos: .userInteractive)
    private let inputs = DispatchQueue(label: "opengarden.media.input", qos: .userInteractive)

    /// Every session sent now, by id. Main thread.
    static var all: [String: SendSession] = [:]

    /// What can be encoded here, in the watcher's order of preference.
    static func codecs(_ request: Message) -> (video: VideoCodec?, audio: String?) {
        let videoWant = request.object("video")
        let video: VideoCodec? = videoWant == nil ? nil : (videoWant!.strings("codecs").isEmpty || videoWant!.strings("codecs").contains("h264") ? .h264 : nil)
        var audio: String?
        if let audioWant = request.object("audio") {
            let asked = audioWant.strings("codecs").isEmpty ? ["opus", "pcm"] : audioWant.strings("codecs")
            audio = asked.first { $0 == "pcm" || ($0 == "opus" && SoundEncoder(codec: "opus") != nil) }
        }
        return (video, audio)
    }

    /// What the person chose in the picker for this session, if they chose first (Picker.keep).
    private let choice: String?
    /// The watcher's name, for words ("Pixel 10 Pro didn't connect").
    private let watcher: String
    /// The watcher may use this Mac: the person here allowed it (security #6). Otherwise its
    /// touches and keys are dropped, whatever it sends.
    private var mayUse: Bool { request.bool("control") ?? false }
    /// It was asked for a whole display, not something the person picked: only then may the
    /// watcher move it to another display. A window the person picked stays that window.
    private var wholeDisplay: Bool { request.string("display") != nil }

    init(id: String, session: Data, key: Data, request: Message, video: VideoCodec, audio: String?, choice: String? = nil, watcher: String = "The phone") throws {
        self.id = id
        self.request = request
        self.choice = choice
        self.watcher = watcher
        self.video = video
        self.audio = audio
        let want = request.object("video") ?? [:]
        maxSide = want.int("maxSide") ?? 1920
        fps = max(1, min(120, want.int("fps") ?? 60))
        cap = want.int("bitrate")
        bitrate = min(cap ?? 8_000_000, 8_000_000)
        listener = try LiveChannel.Listener(session: session, key: key)
        super.init()
    }

    var port: Int { listener.port }

    func owns(_ stream: SCStream) -> Bool { self.stream === stream }

    /// Main thread: waits for the watcher and for what to show, together, then starts.
    func start() {
        SendSession.all[id] = self
        Awake.hold(id, screen: true)
        Thread.detachNewThread { [self] in
            do {
                let channel = try listener.accept()
                DispatchQueue.main.async { self.arrived(channel) }
            } catch {
                DispatchQueue.main.async { self.finish(why: "\(self.watcher) didn't connect", tellApp: true) }
            }
        }
        if let display = request.string("display") {
            chooseDisplay(display)
        } else if let choice, let chosen = Picker.chosen.removeValue(forKey: choice) {
            chose(chosen.filter)
        } else {
            Picker.shared.pick { [weak self] filter, why in
                guard let self else { return }
                if let filter { self.chose(filter) } else { self.finish(why: why == "cancelled" ? "Nothing was chosen to show" : "macOS didn't let OpenGarden show the screen", tellApp: true) }
            }
        }
    }

    /// A whole display, asked for by the phone: needs Screen Recording.
    private func chooseDisplay(_ display: String) {
        guard Permissions.screenRecording else {
            finish(why: "Screen Recording is off for OpenGarden", tellApp: true)
            return
        }
        let wanted = display == "main" ? CGMainDisplayID() : CGDirectDisplayID(UInt32(display) ?? CGMainDisplayID())
        SCShareableContent.getExcludingDesktopWindows(false, onScreenWindowsOnly: true) { content, error in
            DispatchQueue.main.async {
                guard let content, let screen = content.displays.first(where: { $0.displayID == wanted }) ?? content.displays.first else {
                    self.finish(why: error == nil ? "That display isn't there" : "macOS didn't let OpenGarden show the screen", tellApp: true)
                    return
                }
                // Not OpenGarden's own windows: a mirror inside a mirror.
                let ours = content.applications.filter { Picker.ours.contains($0.bundleIdentifier) }
                self.injector.area = CGDisplayBounds(screen.displayID)
                self.injector.window = nil
                self.chose(SCContentFilter(display: screen, excludingApplications: ours, exceptingWindows: []), area: CGDisplayBounds(screen.displayID))
            }
        }
    }

    private func chose(_ filter: SCContentFilter, area: CGRect? = nil) {
        guard !ended else { return }
        self.filter = filter
        injector.area = area ?? Self.area(of: filter)
        injector.window = Self.window(of: filter)
        begin()
    }

    private func arrived(_ channel: LiveChannel) {
        guard !ended else {
            // It ended before the watcher was in: it hears why, not only that the connection went.
            let why = endedWhy
            DispatchQueue.global().async {
                try? channel.send(json: LiveWire.Track.control, "ended", why.map { ["why": $0] } ?? [:])
                channel.close()
            }
            return
        }
        self.channel = channel
        Thread.detachNewThread { [self] in sendLoop(channel) }
        Thread.detachNewThread { [self] in receiveLoop(channel) }
        begin()
    }

    /// Where a chosen display or window is on the Mac's screens, for placing the phone's touches.
    /// The window [filter] sends, when it sends one, for the injector to follow as it moves.
    static func window(of filter: SCContentFilter) -> CGWindowID? {
        if #available(macOS 15.2, *), filter.includedDisplays.isEmpty { return filter.includedWindows.first?.windowID }
        return nil
    }

    static func area(of filter: SCContentFilter) -> CGRect {
        if #available(macOS 15.2, *) {
            if let display = filter.includedDisplays.first { return CGDisplayBounds(display.displayID) }
            if let window = filter.includedWindows.first { return window.frame }
        }
        let main = CGDisplayBounds(CGMainDisplayID())
        return CGRect(origin: main.origin, size: filter.contentRect.size)
    }

    /// Both the watcher and what to show are here: capture, encode, send.
    private func begin() {
        guard channel != nil, let filter, stream == nil, !ended else { return }
        let configuration = configure(filter)
        if let audio {
            sound = SoundEncoder(codec: audio)
            configuration.capturesAudio = true
            configuration.sampleRate = 48_000
            configuration.channelCount = 2
            configuration.excludesCurrentProcessAudio = true
        }
        let made = SCStream(filter: filter, configuration: configuration, delegate: self)
        do {
            try made.addStreamOutput(self, type: .screen, sampleHandlerQueue: capture)
            if sound != nil { try made.addStreamOutput(self, type: .audio, sampleHandlerQueue: hearing) }
        } catch {
            finish(why: "macOS didn't let OpenGarden show the screen", tellApp: true)
            return
        }
        stream = made
        SCContentSharingPicker.shared.setConfiguration(Picker.configuration, for: made)
        outbox.wantKey = { [weak self] in self?.keyFrame() }
        newEncoder()
        if let sound {
            control("audio", ["codec": sound.codec, "rate": 48_000, "channels": 2])
            if let header = sound.header { outbox.put([.init(track: LiveWire.Track.audio, flags: LiveWire.Flags.config, pts: 0, payload: header)]) }
        }
        made.startCapture { [weak self] error in
            guard let error else {
                Bridge.say("sending", ["session": self?.id ?? ""])
                return
            }
            Bridge.note("capture didn't start: \(error)")
            DispatchQueue.main.async { self?.finish(why: "macOS didn't let OpenGarden show the screen", tellApp: true) }
        }
    }

    /// The picture's size: the content's own pixels, no longer than the watcher's longest side.
    private func configure(_ filter: SCContentFilter) -> SCStreamConfiguration {
        let configuration = SCStreamConfiguration()
        var width = Double(filter.contentRect.width) * Double(filter.pointPixelScale)
        var height = Double(filter.contentRect.height) * Double(filter.pointPixelScale)
        if let exact = request.object("video")?.object("exact"), let w = exact.int("width"), let h = exact.int("height") {
            width = Double(w)
            height = Double(h)
        } else if max(width, height) > Double(maxSide) {
            let scale = Double(maxSide) / max(width, height)
            width *= scale
            height *= scale
        }
        size = (max(2, Int(width) & ~1), max(2, Int(height) & ~1))
        configuration.width = size.width
        configuration.height = size.height
        configuration.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        configuration.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        configuration.queueDepth = 5
        configuration.showsCursor = true
        configuration.scalesToFit = true
        configuration.preservesAspectRatio = true
        return configuration
    }

    /// An encoder for the picture's size; the watcher hears the size, then a key frame comes.
    private func newEncoder() {
        let size = self.size
        capture.async { [self] in
            encoder?.close()
            encoder = try? VideoEncoder(codec: video, width: size.width, height: size.height, fps: fps, bitrate: bitrate) { [weak self] unit in
                self?.encoded(unit)
            }
            if encoder == nil { DispatchQueue.main.async { self.finish(why: "The Mac's encoder didn't start", tellApp: true) } }
        }
        control("format", ["width": size.width, "height": size.height, "rotation": 0, "mirrored": false, "codec": video.rawValue, "fps": fps])
    }

    private func encoded(_ unit: VideoEncoder.Unit) {
        var group: [Outbox.Item] = []
        if let config = unit.config { group.append(.init(track: LiveWire.Track.video, flags: LiveWire.Flags.config, pts: unit.pts, payload: config)) }
        group.append(.init(track: LiveWire.Track.video, flags: unit.key ? LiveWire.Flags.key : 0, pts: unit.pts, payload: unit.data))
        outbox.put(group)
    }

    /// A key frame now. ScreenCaptureKit sends nothing while the screen is still, so the last
    /// picture is encoded again if no new one comes soon.
    func keyFrame() {
        capture.async { [self] in
            encoder?.keyFrame()
            let asked = Date()
            capture.asyncAfter(deadline: .now() + 0.1) { [self] in
                guard lastAt < asked, let picture = lastPicture, !paused else { return }
                encoder?.encode(picture, pts: CMClockGetTime(CMClockGetHostTimeClock()))
            }
        }
    }

    // MARK: SCStreamOutput

    func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        switch type {
        case .screen:
            guard let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]],
                  let raw = attachments.first?[.status] as? Int, SCFrameStatus(rawValue: raw) == .complete,
                  let picture = CMSampleBufferGetImageBuffer(sample) else { return }
            lastPicture = picture
            lastAt = Date()
            guard !paused else { return }
            encoder?.encode(picture, pts: CMSampleBufferGetPresentationTimeStamp(sample))
        case .audio:
            guard let sound, let floats = SoundEncoder.interleaved(sample) else { return }
            let pts = CMSampleBufferGetPresentationTimeStamp(sample)
            sound.encode(floats, pts: pts.isValid ? Int64(CMTimeGetSeconds(pts) * 1_000_000) : 0) { packet, at in
                outbox.put([.init(track: LiveWire.Track.audio, flags: 0, pts: at, payload: packet)])
            }
        default:
            break
        }
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        DispatchQueue.main.async { self.finish(why: "The Mac stopped sharing its screen", tellApp: true) }
    }

    /// The person chose something else in the menu bar's sharing menu.
    func update(_ filter: SCContentFilter) {
        guard let stream else { return }
        self.filter = filter
        injector.area = Self.area(of: filter)
        injector.window = Self.window(of: filter)
        let configuration = configure(filter)
        configuration.capturesAudio = sound != nil
        stream.updateContentFilter(filter, completionHandler: nil)
        stream.updateConfiguration(configuration, completionHandler: nil)
        newEncoder()
    }

    // MARK: The connection

    private func sendLoop(_ channel: LiveChannel) {
        while let item = outbox.take(unsent: { channel.queued }) {
            do {
                try channel.send(track: item.track, flags: item.flags, pts: item.pts, payload: item.payload)
            } catch {
                DispatchQueue.main.async { self.finish(why: "The connection to the phone was lost", tellApp: true) }
                return
            }
        }
    }

    private func receiveLoop(_ channel: LiveChannel) {
        do {
            while true {
                let frame = try channel.receive()
                guard let message = LiveChannel.json(frame) else { continue }
                if frame.track == LiveWire.Track.input {
                    guard mayUse else { continue }
                    inputs.async { [weak self] in self?.injector.handle(message) }
                } else if frame.track == LiveWire.Track.control {
                    DispatchQueue.main.async { self.heard(message) }
                }
            }
        } catch {
            DispatchQueue.main.async { self.finish(why: "The connection to the phone was lost", tellApp: true) }
        }
    }

    /// Main thread: what the watcher asks.
    private func heard(_ message: Message) {
        switch message.string("t") {
        case "keyframe":
            keyFrame()
        case "bitrate":
            guard let bps = message.int("bps") else { return }
            bitrate = min(bps, cap ?? bps)
            let rate = bitrate
            capture.async { self.encoder?.bitrate(rate) }
        case "pause":
            paused = message.bool("on") ?? true
            if !paused { keyFrame() }
        case "switch":
            if let side = message.int("maxSide") { maxSide = side }
            if let rate = message.int("fps") { fps = max(1, min(120, rate)) }
            if let display = message.string("display"), wholeDisplay, Permissions.screenRecording {
                stream?.stopCapture(completionHandler: nil)
                stream = nil
                chooseDisplay(display)
            } else if let filter {
                update(filter)
            }
        case "stop":
            finish(why: nil, tellApp: true, tellWatcher: false)
        case "divert", "hello":
            // The Mac keeps playing its own sound.
            break
        default:
            // Anything else (camera.*, names added later): the app's screens may know it.
            Bridge.say("control", ["session": id, "message": message])
        }
    }

    /// A control message from the app's screens, to the watcher.
    func say(_ name: String, _ fields: Message) {
        control(name, fields)
    }

    private func control(_ name: String, _ fields: Message) {
        var message = fields
        message["t"] = name
        guard let payload = try? JSONSerialization.data(withJSONObject: message) else { return }
        outbox.put([.init(track: LiveWire.Track.control, flags: 0, pts: 0, payload: payload)])
    }

    /// Main thread. Stops capturing and sending, says why to the watcher, and to the app unless it
    /// asked. Safe to call twice.
    func finish(why: String?, tellApp: Bool, tellWatcher: Bool = true) {
        guard !ended else { return }
        ended = true
        endedWhy = why
        // Nothing the phone pressed stays pressed here after it has gone.
        let injector = self.injector
        inputs.async { injector.releaseAll() }
        listener.close()
        stream?.stopCapture(completionHandler: nil)
        stream = nil
        if tellWatcher { control("ended", why.map { ["why": $0] } ?? [:]) }
        let channel = self.channel
        let outbox = self.outbox
        // A moment for "ended" to go, then the connection closes.
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.3) {
            outbox.close()
            channel?.close()
        }
        capture.async { [self] in
            encoder?.close()
            encoder = nil
        }
        SendSession.all[id] = nil
        Awake.release(id)
        if tellApp {
            var said: Message = ["session": id]
            if let why { said["why"] = why }
            Bridge.say("ended", said)
        }
    }
}
