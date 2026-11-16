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

/// The Mac's hardware encoder, set for a live picture: real time, no B-frames (so nothing waits for
/// a later frame), a key frame only when asked (low-latency rate control keeps one long run of
/// frames after it), and a bitrate that can change as it goes. Hands out Annex-B, as the session's
/// video track carries it, with the parameter sets ready to send before each key frame.
final class VideoEncoder {
    struct Unit {
        /// The access unit, Annex-B.
        let data: Data
        let key: Bool
        /// SPS/PPS (and VPS), Annex-B, for a key frame.
        let config: Data?
        /// Microseconds.
        let pts: Int64
    }

    let codec: VideoCodec
    let width: Int
    let height: Int
    private var session: VTCompressionSession?
    private let deliver: (Unit) -> Void
    private let lock = NSLock()
    private var keyWanted = true
    private(set) var lowLatency = false

    init(codec: VideoCodec = .h264, width: Int, height: Int, fps: Int, bitrate: Int, deliver: @escaping (Unit) -> Void) throws {
        self.codec = codec
        self.width = width
        self.height = height
        self.deliver = deliver
        // Low-latency rate control where the encoder has it (Apple silicon does); else the ordinary one.
        for lowLatency in [true, false] {
            let specification: [CFString: Any] = lowLatency ? [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true] : [:]
            var made: VTCompressionSession?
            let status = VTCompressionSessionCreate(
                allocator: kCFAllocatorDefault, width: Int32(width), height: Int32(height), codecType: codec.type,
                encoderSpecification: specification as CFDictionary, imageBufferAttributes: nil,
                compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &made)
            if status == noErr, let made {
                session = made
                self.lowLatency = lowLatency
                break
            }
        }
        guard let session else { throw SocketError("no \(codec.rawValue) encoder") }
        func set(_ key: CFString, _ value: CFTypeRef) { VTSessionSetProperty(session, key: key, value: value) }
        set(kVTCompressionPropertyKey_RealTime, kCFBooleanTrue)
        set(kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse)
        set(kVTCompressionPropertyKey_ProfileLevel, codec == .h264 ? kVTProfileLevel_H264_High_AutoLevel : kVTProfileLevel_HEVC_Main_AutoLevel)
        set(kVTCompressionPropertyKey_ExpectedFrameRate, fps as CFNumber)
        set(kVTCompressionPropertyKey_PrioritizeEncodingSpeedOverQuality, kCFBooleanTrue)
        // Without low-latency rate control, still no key frames unasked (a phone asks when it needs one).
        if !lowLatency { set(kVTCompressionPropertyKey_MaxKeyFrameInterval, Int32.max as CFNumber) }
        set(kVTCompressionPropertyKey_AverageBitRate, bitrate as CFNumber)
        VTCompressionSessionPrepareToEncodeFrames(session)
    }

    deinit { close() }

    /// The next frame to be a key frame.
    func keyFrame() {
        lock.lock()
        keyWanted = true
        lock.unlock()
    }

    func bitrate(_ bps: Int) {
        guard let session else { return }
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: max(200_000, bps) as CFNumber)
    }

    func encode(_ image: CVPixelBuffer, pts: CMTime) {
        guard let session else { return }
        lock.lock()
        let key = keyWanted
        keyWanted = false
        lock.unlock()
        let properties: CFDictionary? = key ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        let status = VTCompressionSessionEncodeFrame(session, imageBuffer: image, presentationTimeStamp: pts, duration: .invalid,
                                                     frameProperties: properties, infoFlagsOut: nil) { [weak self] status, _, sample in
            guard let self, status == noErr, let sample else { return }
            self.handle(sample)
        }
        if status != noErr && key { keyFrame() }
    }

    /// Waits for every frame given to come out.
    func flush() {
        guard let session else { return }
        VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
    }

    func close() {
        guard let session else { return }
        VTCompressionSessionInvalidate(session)
        self.session = nil
    }

    private func handle(_ sample: CMSampleBuffer) {
        guard let buffer = CMSampleBufferGetDataBuffer(sample) else { return }
        let length = CMBlockBufferGetDataLength(buffer)
        var data = Data(count: length)
        let copied = data.withUnsafeMutableBytes { raw in
            CMBlockBufferCopyDataBytes(buffer, atOffset: 0, dataLength: length, destination: raw.baseAddress!)
        }
        guard copied == noErr else { return }
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        let key = !((attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false)
        var config: Data?
        if key, let format = CMSampleBufferGetFormatDescription(sample) { config = NAL.annexB(Self.parameterSets(format, codec)) }
        let pts = CMSampleBufferGetPresentationTimeStamp(sample)
        let micros = pts.isValid ? Int64(CMTimeGetSeconds(pts) * 1_000_000) : 0
        deliver(Unit(data: NAL.annexB(NAL.fromLengthPrefixed(data)), key: key, config: config, pts: micros))
    }

    static func parameterSets(_ format: CMFormatDescription, _ codec: VideoCodec) -> [Data] {
        var count = 0
        var sets: [Data] = []
        var index = 0
        repeat {
            var pointer: UnsafePointer<UInt8>?
            var size = 0
            let status = codec == .h264
                ? CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: index, parameterSetPointerOut: &pointer,
                                                                    parameterSetSizeOut: &size, parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil)
                : CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, parameterSetIndex: index, parameterSetPointerOut: &pointer,
                                                                    parameterSetSizeOut: &size, parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil)
            guard status == noErr, let pointer else { break }
            sets.append(Data(bytes: pointer, count: size))
            index += 1
        } while index < count
        return sets
    }
}
