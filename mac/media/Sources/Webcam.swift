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

// The Camera feature's output: a phone's camera, decoded here, goes into OpenGarden Camera (the
// camera extension in mac/camera), which FaceTime, Zoom and the rest read as a camera. Plugged in
// by name (see PluggableOutput in Outputs.swift); nothing else in Media knows of it.

import CoreMedia
import CoreMediaIO
import CoreVideo
import Foundation

@objc(OGWebcamOutput) final class WebcamOutput: NSObject, PluggableOutput {
    private let context: OutputContext
    private let sink: CameraSink
    private let size: (width: Int, height: Int)?
    /** The menu bar's thumbnail of what the camera shows: small pictures, a few a second. */
    private let thumbnail: PreviewOutput
    private var count = 0

    required init?(context: OutputContext) {
        self.context = context
        let sink: CameraSink
        switch CameraSink.open() {
        case .success(let opened): sink = opened
        case .failure(let why):
            Bridge.note("webcam: \(why)")
            Outputs.failure = why.answer
            return nil
        }
        self.sink = sink
        // The size the camera's app chose, which the phone was asked for exactly (upright, cropped to fill).
        let exact = (context.request["video"] as? Message)?["exact"] as? Message
        if let width = exact?["width"] as? Int, let height = exact?["height"] as? Int { size = (width, height) } else { size = nil }
        thumbnail = PreviewOutput(session: context.session)
        super.init()
    }

    var wants: PixelWant { PixelWant(width: size?.width, height: size?.height) }

    func format(_ format: PictureFormat) {
        thumbnail.format(format)
    }

    func show(_ picture: CVPixelBuffer, pts: Int64) {
        sink.put(picture)
        // One in eight (about four a second at 30): enough for a thumbnail, and cheap for an hour's call.
        count += 1
        if count % 8 == 1 { thumbnail.show(picture, pts: pts) }
    }

    func close() {
        sink.close()
        thumbnail.close()
    }
}

/// OpenGarden Camera's sink stream, as this process writes to it.
final class CameraSink {
    private let device: CMIOObjectID
    private let stream: CMIOStreamID
    private let queue: CMSimpleQueue
    private var description: CMVideoFormatDescription?
    private var closed = false
    private let lock = NSLock()

    private init(device: CMIOObjectID, stream: CMIOStreamID, queue: CMSimpleQueue) {
        self.device = device
        self.stream = stream
        self.queue = queue
    }

    /// The camera's id, as the extension gives it.
    static let deviceUID = "6F70656E-4761-7264-656E-43616D657261"

    /// Why the sink couldn't be opened: "off" (macOS lists no OpenGarden Camera) or "refused" (it
    /// is there but won't take this process's pictures), as Media answers the app.
    struct Failure: Error, CustomStringConvertible {
        let answer: String
        let description: String
    }

    /// Finds OpenGarden Camera and starts its sink.
    static func open() -> Result<CameraSink, Failure> {
        guard let device = devices().first(where: { string($0, kCMIODevicePropertyDeviceUID) == deviceUID || string($0, kCMIOObjectPropertyName) == "OpenGarden Camera" }) else {
            return .failure(Failure(answer: "off", description: "OpenGarden Camera isn't on"))
        }
        guard let stream = streams(device).first(where: { string($0, kCMIOObjectPropertyName) == "OpenGarden Camera Input" }) else {
            return .failure(Failure(answer: "refused", description: "OpenGarden Camera has no input"))
        }
        var made: Unmanaged<CMSimpleQueue>?
        let status = CMIOStreamCopyBufferQueue(stream, { _, _, _ in }, nil, &made)
        guard status == noErr, let queue = made?.takeRetainedValue() else {
            return .failure(Failure(answer: "refused", description: "no queue (\(status))"))
        }
        let started = CMIODeviceStartStream(device, stream)
        guard started == noErr else {
            return .failure(Failure(answer: "refused", description: "couldn't start the sink (\(started))"))
        }
        return .success(CameraSink(device: device, stream: stream, queue: queue))
    }

    /// One picture to the camera; dropped if the camera hasn't taken the last yet (newest wins).
    func put(_ picture: CVPixelBuffer) {
        lock.lock()
        defer { lock.unlock() }
        guard !closed, CMSimpleQueueGetCount(queue) < CMSimpleQueueGetCapacity(queue) else { return }
        if description == nil || !CMVideoFormatDescriptionMatchesImageBuffer(description!, imageBuffer: picture) {
            var made: CMVideoFormatDescription?
            CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: picture, formatDescriptionOut: &made)
            description = made
        }
        guard let description else { return }
        var timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: 30), presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateForImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: picture, dataReady: true, makeDataReadyCallback: nil, refcon: nil, formatDescription: description, sampleTiming: &timing, sampleBufferOut: &sample) == noErr, let sample else { return }
        // The queue holds it until the extension takes it (and releases it).
        CMSimpleQueueEnqueue(queue, element: Unmanaged.passRetained(sample).toOpaque())
    }

    func close() {
        lock.lock()
        defer { lock.unlock() }
        guard !closed else { return }
        closed = true
        CMIODeviceStopStream(device, stream)
    }

    // MARK: Core Media I/O's properties

    private static func address(_ selector: Int) -> CMIOObjectPropertyAddress {
        CMIOObjectPropertyAddress(mSelector: CMIOObjectPropertySelector(selector), mScope: CMIOObjectPropertyScope(kCMIOObjectPropertyScopeGlobal), mElement: CMIOObjectPropertyElement(kCMIOObjectPropertyElementMain))
    }

    private static func ids(_ object: CMIOObjectID, _ selector: Int) -> [CMIOObjectID] {
        var where_ = address(selector)
        var size: UInt32 = 0
        guard CMIOObjectGetPropertyDataSize(object, &where_, 0, nil, &size) == noErr, size > 0 else { return [] }
        var found = [CMIOObjectID](repeating: 0, count: Int(size) / MemoryLayout<CMIOObjectID>.size)
        var used: UInt32 = 0
        guard CMIOObjectGetPropertyData(object, &where_, 0, nil, size, &used, &found) == noErr else { return [] }
        return Array(found.prefix(Int(used) / MemoryLayout<CMIOObjectID>.size))
    }

    static func devices() -> [CMIOObjectID] { ids(CMIOObjectID(kCMIOObjectSystemObject), kCMIOHardwarePropertyDevices) }

    static func streams(_ device: CMIOObjectID) -> [CMIOStreamID] { ids(device, kCMIODevicePropertyStreams) }

    static func string(_ object: CMIOObjectID, _ selector: Int) -> String? {
        var where_ = address(selector)
        var value: Unmanaged<CFString>?
        var used: UInt32 = 0
        let status = withUnsafeMutablePointer(to: &value) {
            CMIOObjectGetPropertyData(object, &where_, 0, nil, UInt32(MemoryLayout<Unmanaged<CFString>?>.size), &used, $0)
        }
        guard status == noErr, let value else { return nil }
        return value.takeRetainedValue() as String
    }
}
