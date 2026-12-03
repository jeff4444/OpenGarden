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
import AVFoundation
import CoreImage
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// What an output plugged in from another feature's files is given: the Camera feature's virtual
/// webcam is one. Media decodes once and hands it pictures; the output does the rest.
struct OutputContext {
    let session: String
    /// What the session asked for, as the app sent it (kind, camera, video with `exact`, ...).
    let request: Message
    let kind: String
    /// Sends a control message to the source ("camera.zoom", ["ratio": 2]).
    let control: (String, Message) -> Void
    /// Ends the session from the output's end (the last app using the webcam closed it).
    let end: (String?) -> Void
}

/// An output another feature adds without touching these files: an NSObject subclass that
/// conforms, under the Objective-C name `Outputs.plugins` gives for its output ("OGWebcamOutput"
/// for "webcam"), found at run time. For example, in the Camera feature's own file:
///
///     @objc(OGWebcamOutput) final class WebcamOutput: NSObject, PluggableOutput {
///         required init?(context: OutputContext) { ... }
///         var wants: PixelWant { PixelWant(width: 1920, height: 1080) }
///         ...
///     }
protocol PluggableOutput: VideoOutput {
    init?(context: OutputContext)
}

enum Outputs {
    /// The outputs that come from elsewhere, by the name the app uses for them.
    static let plugins = ["webcam": "OGWebcamOutput"]

    /// Why the last output plugged in couldn't start, in the app's words ("off", "refused"); set
    /// by the output before its init gives nil. Read on the thread that asked, straight after.
    static var failure: String?

    static func plugin(_ name: String, _ context: OutputContext) -> VideoOutput? {
        guard let className = plugins[name], let type = NSClassFromString(className) as? PluggableOutput.Type else { return nil }
        failure = nil
        return type.init(context: context)
    }

    static func available(_ name: String) -> Bool {
        switch name {
        case "window", "preview", "none": return true
        default: return plugins[name].flatMap { NSClassFromString($0) as? PluggableOutput.Type } != nil
        }
    }
}

/// Pictures to a display layer (the mirror window's), each shown the moment it is decoded and
/// replacing any not yet shown. For an app's media, held back instead by `delay` so the picture
/// keeps step with its sound.
final class LayerOutput: VideoOutput {
    let layer = AVSampleBufferDisplayLayer()
    /// Main thread: the picture's description changed.
    var described: ((PictureFormat) -> Void)?
    /// The first picture is in.
    var first: (() -> Void)?
    private let nextLock = NSLock()
    private var nextPicture: (() -> Void)?

    /// Main thread: [action] runs once, on the main thread, when the next picture is in.
    func onNextPicture(_ action: @escaping () -> Void) {
        nextLock.lock()
        nextPicture = action
        nextLock.unlock()
    }
    var wantKeyFrame: (() -> Void)?
    /// Seconds to hold each picture back; nil to show at once (see holdBack).
    private var delay: (() -> Double)?
    private var description: CMVideoFormatDescription?
    /// Pictures handed to the layer, for the app's tests.
    private(set) var shown = 0
    private var timebase: CMTimebase?

    init() {
        layer.videoGravity = .resizeAspect
        layer.backgroundColor = NSColor.black.cgColor
    }

    var wants: PixelWant { PixelWant() }

    func format(_ format: PictureFormat) {
        DispatchQueue.main.async { self.described?(format) }
    }

    func show(_ picture: CVPixelBuffer, pts: Int64) {
        let renderer = layer.sampleBufferRenderer
        if renderer.status == .failed {
            renderer.flush()
            wantKeyFrame?()
        }
        if description == nil || !CMVideoFormatDescriptionMatchesImageBuffer(description!, imageBuffer: picture) {
            var made: CMVideoFormatDescription?
            CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: picture, formatDescriptionOut: &made)
            description = made
        }
        guard let description else { return }
        let hold = delay?()
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: .zero, decodeTimeStamp: .invalid)
        if let hold {
            timing.presentationTimeStamp = CMTimeAdd(CMClockGetTime(CMClockGetHostTimeClock()), CMTime(seconds: hold, preferredTimescale: 1_000_000))
        }
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReadyWithImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: picture, formatDescription: description,
                                                       sampleTiming: &timing, sampleBufferOut: &sample) == noErr, let sample else { return }
        if hold == nil, let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true), CFArrayGetCount(attachments) > 0 {
            let first = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(first, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                                 Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        // Newest wins: a picture the layer can't take now is dropped, never queued behind.
        guard renderer.isReadyForMoreMediaData || hold != nil else { return }
        renderer.enqueue(sample)
        shown += 1
        if shown == 1 { DispatchQueue.main.async { self.first?() } }
        nextLock.lock()
        let next = nextPicture
        nextPicture = nil
        nextLock.unlock()
        if let next { DispatchQueue.main.async(execute: next) }
    }

    /// Holds each picture back by `delay` seconds on the host's clock, so an app's picture keeps
    /// step with its sound. Called once, on the main thread, before the first picture.
    func holdBack(_ delay: @escaping () -> Double) {
        var made: CMTimebase?
        CMTimebaseCreateWithSourceClock(allocator: kCFAllocatorDefault, sourceClock: CMClockGetHostTimeClock(), timebaseOut: &made)
        guard let made else { return }
        CMTimebaseSetTime(made, time: CMClockGetTime(CMClockGetHostTimeClock()))
        CMTimebaseSetRate(made, rate: 1)
        timebase = made
        layer.controlTimebase = made
        self.delay = delay
    }

    func close() {
        layer.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
    }
}

/// Small pictures for OpenGarden's own screens (a live view on a device page): JPEG, at most 640
/// pixels a side, about 15 a second, sent to the app over the pipe. The full picture never leaves.
final class PreviewOutput: VideoOutput {
    private let session: String
    private let queue = DispatchQueue(label: "opengarden.media.preview", qos: .utility)
    private let context = CIContext(options: [.cacheIntermediates: false])
    private var last = Date.distantPast
    private var busy = false
    private var picture = PictureFormat(width: 0, height: 0)
    private let lock = NSLock()
    static let side: CGFloat = 640
    static let interval = 1.0 / 15

    init(session: String) {
        self.session = session
    }

    var wants: PixelWant { PixelWant() }

    func format(_ format: PictureFormat) {
        lock.withLock { picture = format }
    }

    func show(_ picture: CVPixelBuffer, pts: Int64) {
        let now = Date()
        let format: PictureFormat? = lock.withLock {
            guard !busy, now.timeIntervalSince(last) >= Self.interval else { return nil }
            busy = true
            last = now
            return self.picture
        }
        guard let format else { return }
        queue.async {
            defer { self.lock.withLock { self.busy = false } }
            guard let jpeg = Self.jpeg(picture, format, self.context) else { return }
            Bridge.say("preview", ["session": self.session, "jpeg": jpeg.base64EncodedString()])
        }
    }

    static func jpeg(_ picture: CVPixelBuffer, _ format: PictureFormat, _ context: CIContext) -> Data? {
        var image = CIImage(cvPixelBuffer: picture).oriented(forExifOrientation: exif(format))
        let longest = max(image.extent.width, image.extent.height)
        if longest > side {
            let scale = side / longest
            image = image.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        }
        guard let made = context.createCGImage(image, from: image.extent.integral) else { return nil }
        let data = NSMutableData()
        guard let out = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(out, made, [kCGImageDestinationLossyCompressionQuality: 0.6] as CFDictionary)
        return CGImageDestinationFinalize(out) ? data as Data : nil
    }

    /// The EXIF orientation that stands the picture upright: rotation clockwise, then mirrored.
    static func exif(_ format: PictureFormat) -> Int32 {
        switch (format.rotation, format.mirrored) {
        case (90, false): return 6
        case (180, false): return 3
        case (270, false): return 8
        case (0, true): return 2
        // Turned, then mirrored: 90 then mirrored is the transpose (5), 270 the transverse (7).
        case (90, true): return 5
        case (180, true): return 4
        case (270, true): return 7
        default: return 1
        }
    }

    func close() {}
}
