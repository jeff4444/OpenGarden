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

import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

enum VideoCodec: String {
    case h264
    case h265

    var type: CMVideoCodecType { self == .h264 ? kCMVideoCodecType_H264 : kCMVideoCodecType_HEVC }
}

/// The picture as the source last described it (`format` on the control track).
struct PictureFormat: Equatable {
    var width: Int
    var height: Int
    /// Degrees clockwise the picture is to be turned to stand upright: 0, 90, 180 or 270.
    var rotation: Int = 0
    var mirrored: Bool = false
    var codec: String = "h264"
    var fps: Int = 60

    init(width: Int, height: Int, rotation: Int = 0, mirrored: Bool = false, codec: String = "h264", fps: Int = 60) {
        self.width = width
        self.height = height
        self.rotation = rotation
        self.mirrored = mirrored
        self.codec = codec
        self.fps = fps
    }

    init?(_ message: Message) {
        guard let width = message.int("width"), let height = message.int("height"), width > 0, height > 0 else { return nil }
        self.init(width: width, height: height, rotation: ((message.int("rotation") ?? 0) % 360 + 360) % 360,
                  mirrored: message.bool("mirrored") ?? false, codec: message.string("codec") ?? "h264", fps: message.int("fps") ?? 60)
    }

    /// Its size once turned upright.
    var upright: (width: Int, height: Int) { rotation % 180 == 0 ? (width, height) : (height, width) }
}

/// The decoded pictures an output wants: IOSurface-backed, in this pixel format, and at this size
/// if it gives one (the decoder scales), or at the picture's own.
struct PixelWant: Equatable {
    /// NV12 (video range) by default, which the display layer and a camera extension both take as is.
    var pixelFormat: OSType = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
    var width: Int? = nil
    var height: Int? = nil
}

/// Where a watched session's decoded pictures go: a window (WindowOutput), small pictures for the
/// app (PreviewOutput), or the Camera feature's virtual webcam, which plugs in from its own files
/// (see PluggableOutput in Outputs.swift).
protocol VideoOutput: AnyObject {
    /// What the decoder should make for it. Read whenever a decoder is made.
    var wants: PixelWant { get }

    /// The source described its picture: before the first, and whenever it changes.
    func format(_ format: PictureFormat)

    /// A decoded picture, on the decoder's queue. The newest wins: don't hold it up, drop instead.
    func show(_ picture: CVPixelBuffer, pts: Int64)

    /// A control message from the source that the session doesn't handle itself (camera.state, camera.taken).
    func control(_ message: Message)

    /// The session ended; let go of everything.
    func close()
}

extension VideoOutput {
    func control(_ message: Message) {}
}

/// NAL units: Annex-B (start codes, as Android's encoder and the session's video track carry
/// them) and AVCC/HVCC (4-byte lengths, as VideoToolbox takes and gives them).
enum NAL {
    /// The units of an Annex-B access unit, without their start codes.
    static func units(_ data: Data) -> [Data] {
        var units: [Data] = []
        data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            let n = raw.count
            var i = 0
            var start = -1
            func close(_ end: Int) {
                var end = end
                // A 4-byte start code's first zero, and any zero padding, isn't the unit's.
                while end > start && base[end - 1] == 0 { end -= 1 }
                if end > start { units.append(Data(bytes: base + start, count: end - start)) }
            }
            while i + 2 < n {
                if base[i] == 0 && base[i + 1] == 0 && base[i + 2] == 1 {
                    if start >= 0 { close(i) }
                    i += 3
                    start = i
                } else {
                    i += 1
                }
            }
            if start >= 0 { close(n) } else if n > 0 { units.append(Data(bytes: base, count: n)) }
        }
        return units
    }

    static func annexB(_ units: [Data]) -> Data {
        var out = Data()
        for unit in units {
            out.append(contentsOf: [0, 0, 0, 1])
            out.append(unit)
        }
        return out
    }

    static func lengthPrefixed(_ units: [Data]) -> Data {
        var out = Data(capacity: units.reduce(0) { $0 + $1.count + 4 })
        for unit in units {
            withUnsafeBytes(of: UInt32(unit.count).bigEndian) { out.append(contentsOf: $0) }
            out.append(unit)
        }
        return out
    }

    /// The units of a length-prefixed sample, as VideoToolbox's encoder makes them.
    static func fromLengthPrefixed(_ data: Data, lengthSize: Int = 4) -> [Data] {
        var units: [Data] = []
        var at = data.startIndex
        while at + lengthSize <= data.endIndex {
            var length = 0
            for i in 0..<lengthSize { length = (length << 8) | Int(data[at + i]) }
            at += lengthSize
            guard length > 0, at + length <= data.endIndex else { break }
            units.append(data.subdata(in: at..<(at + length)))
            at += length
        }
        return units
    }

    static func type(_ unit: Data, _ codec: VideoCodec) -> Int {
        guard let first = unit.first else { return -1 }
        return codec == .h264 ? Int(first & 0x1F) : Int((first >> 1) & 0x3F)
    }

    /// VPS, SPS, PPS: which of the three a unit is (0, 1, 2), or nil.
    static func parameterSet(_ unit: Data, _ codec: VideoCodec) -> Int? {
        let type = type(unit, codec)
        switch codec {
        case .h264: return type == 7 ? 1 : type == 8 ? 2 : nil
        case .h265: return type >= 32 && type <= 34 ? type - 32 : nil
        }
    }

    /// A unit that starts a picture afresh (IDR, or for H.265 any random access point).
    static func isKey(_ unit: Data, _ codec: VideoCodec) -> Bool {
        let type = type(unit, codec)
        return codec == .h264 ? type == 5 : (type >= 16 && type <= 21)
    }

    /// Access unit delimiters and filler, which carry no picture.
    static func isFiller(_ unit: Data, _ codec: VideoCodec) -> Bool {
        let type = type(unit, codec)
        return codec == .h264 ? (type == 9 || type == 12) : (type == 35 || type == 38)
    }

    static func formatDescription(_ codec: VideoCodec, _ sets: [Data]) -> CMVideoFormatDescription? {
        guard !sets.isEmpty, sets.allSatisfy({ !$0.isEmpty }) else { return nil }
        let copies = sets.map { set -> UnsafeMutablePointer<UInt8> in
            let pointer = UnsafeMutablePointer<UInt8>.allocate(capacity: set.count)
            set.copyBytes(to: pointer, count: set.count)
            return pointer
        }
        defer { copies.forEach { $0.deallocate() } }
        var pointers = copies.map { UnsafePointer($0) }
        var sizes = sets.map(\.count)
        var description: CMFormatDescription?
        let status: OSStatus
        switch codec {
        case .h264:
            status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: sets.count, parameterSetPointers: &pointers,
                parameterSetSizes: &sizes, nalUnitHeaderLength: 4, formatDescriptionOut: &description)
        case .h265:
            status = CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: sets.count, parameterSetPointers: &pointers,
                parameterSetSizes: &sizes, nalUnitHeaderLength: 4, extensions: nil, formatDescriptionOut: &description)
        }
        return status == noErr ? description : nil
    }
}

/// Decodes a session's video track with the Mac's hardware decoder and hands each picture to its
/// output as soon as it is ready. Never drops a compressed frame it can decode (every frame after a
/// key frame refers back to the one before); after a loss it waits for a key frame, and asks for one.
/// Called on one queue only.
final class VideoDecoder {
    private(set) var codec: VideoCodec
    private let output: VideoOutput
    private let wantKeyFrame: () -> Void
    /// VPS (H.265 only), SPS, PPS, as last seen.
    private var sets: [Data?] = [nil, nil, nil]
    private var format: CMVideoFormatDescription?
    private var session: VTDecompressionSession?
    private var made: PixelWant?
    private var waitingForKey = true
    private var askedAt = Date.distantPast

    private(set) var decoded = 0
    private(set) var dropped = 0
    private(set) var failures = 0
    /// The size of the last picture decoded.
    private(set) var size: (width: Int, height: Int) = (0, 0)

    init(codec: VideoCodec, output: VideoOutput, wantKeyFrame: @escaping () -> Void) {
        self.codec = codec
        self.output = output
        self.wantKeyFrame = wantKeyFrame
    }

    deinit { reset() }

    /// The source switched codec (a `format` with another one): start again.
    func use(_ codec: VideoCodec) {
        guard codec != self.codec else { return }
        self.codec = codec
        sets = [nil, nil, nil]
        format = nil
        reset()
        waitingForKey = true
    }

    /// One access unit from the video track, Annex-B.
    func feed(_ unit: Data, flags: UInt8, pts: Int64) {
        var slices: [Data] = []
        var changed = false
        var key = flags & LiveWire.Flags.key != 0
        for nal in NAL.units(unit) {
            if let index = NAL.parameterSet(nal, codec) {
                if sets[index] != nal {
                    sets[index] = nal
                    changed = true
                }
            } else if !NAL.isFiller(nal, codec) {
                if NAL.isKey(nal, codec) { key = true }
                slices.append(nal)
            }
        }
        if changed { describe() }
        guard !slices.isEmpty else { return }
        // The output wants another kind of picture (it was switched): a new decoder, from a key frame.
        if session != nil && made != output.wants {
            reset()
            if !key { waitingForKey = true }
        }
        if waitingForKey && !key {
            dropped += 1
            askForKeyFrame()
            return
        }
        guard let format, prepare(format) else {
            dropped += 1
            askForKeyFrame()
            return
        }
        waitingForKey = false
        decode(NAL.lengthPrefixed(slices), format: format, pts: pts)
    }

    /// New parameter sets: a new description, and a new decoder only if the old one can't take it.
    private func describe() {
        let needed = codec == .h264 ? Array(sets[1...2]) : sets
        guard needed.allSatisfy({ $0 != nil }), let made = NAL.formatDescription(codec, needed.compactMap { $0 }) else { return }
        if let session, VTDecompressionSessionCanAcceptFormatDescription(session, formatDescription: made) {
            format = made
            return
        }
        format = made
        reset()
        waitingForKey = true
    }

    /// A decoding session for `format`, made if there isn't one.
    private func prepare(_ format: CMVideoFormatDescription) -> Bool {
        if session != nil { return true }
        let want = output.wants
        var attributes: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: want.pixelFormat,
            kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any]() as CFDictionary,
            kCVPixelBufferMetalCompatibilityKey: true,
        ]
        if let width = want.width, let height = want.height {
            attributes[kCVPixelBufferWidthKey] = width
            attributes[kCVPixelBufferHeightKey] = height
        }
        // The hardware decoder if it will take the stream; else whichever will.
        for hardware in [true, false] {
            let specification: [CFString: Any] = hardware ? [kVTVideoDecoderSpecification_RequireHardwareAcceleratedVideoDecoder: true] : [:]
            var made: VTDecompressionSession?
            let status = VTDecompressionSessionCreate(
                allocator: kCFAllocatorDefault, formatDescription: format, decoderSpecification: specification as CFDictionary,
                imageBufferAttributes: attributes as CFDictionary, outputCallback: nil, decompressionSessionOut: &made)
            if status == noErr, let made {
                VTSessionSetProperty(made, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
                session = made
                self.made = want
                return true
            }
        }
        Bridge.note("no decoder for this \(codec.rawValue) stream")
        return false
    }

    private func decode(_ data: Data, format: CMVideoFormatDescription, pts: Int64) {
        guard let session, let sample = Self.sample(data, format: format, pts: pts) else { return }
        var picture: CVImageBuffer?
        var result: OSStatus = noErr
        let status = VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample, flags: [], infoFlagsOut: nil) { status, _, image, _, _ in
            result = status
            picture = image
        }
        if status != noErr || result != noErr {
            failures += 1
            // A decoder macOS took away (the Mac slept) is made again; bad data waits for a key frame.
            if status == kVTInvalidSessionErr || result == kVTInvalidSessionErr { reset() }
            waitingForKey = true
            askForKeyFrame()
            return
        }
        guard let picture else {
            dropped += 1
            return
        }
        decoded += 1
        size = (CVPixelBufferGetWidth(picture), CVPixelBufferGetHeight(picture))
        output.show(picture, pts: pts)
    }

    static func sample(_ data: Data, format: CMVideoFormatDescription, pts: Int64) -> CMSampleBuffer? {
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: data.count, blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil, offsetToData: 0, dataLength: data.count, flags: kCMBlockBufferAssureMemoryNowFlag,
            blockBufferOut: &block) == noErr, let block else { return nil }
        let copied = data.withUnsafeBytes { raw in
            CMBlockBufferReplaceDataBytes(with: raw.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: data.count)
        }
        guard copied == noErr else { return nil }
        var sample: CMSampleBuffer?
        var size = data.count
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMTime(value: pts, timescale: 1_000_000), decodeTimeStamp: .invalid)
        guard CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format, sampleCount: 1,
            sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1, sampleSizeArray: &size,
            sampleBufferOut: &sample) == noErr else { return nil }
        return sample
    }

    /// Asks the source for a key frame, at most twice a second.
    func askForKeyFrame() {
        let now = Date()
        guard now.timeIntervalSince(askedAt) > 0.5 else { return }
        askedAt = now
        wantKeyFrame()
    }

    /// Lets the decoder go; the next frame makes another.
    func reset() {
        if let session {
            VTDecompressionSessionWaitForAsynchronousFrames(session)
            VTDecompressionSessionInvalidate(session)
        }
        session = nil
        made = nil
    }
}
