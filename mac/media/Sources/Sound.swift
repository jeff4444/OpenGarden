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

import AVFoundation
import AudioToolbox
import Foundation
import os

/// AudioToolbox's converter, for one compressed format to float PCM (decoding) or back (encoding):
/// Opus and AAC both ways, as macOS has them built in.
final class Converter {
    private var ref: AudioConverterRef?
    let from: AudioStreamBasicDescription
    let to: AudioStreamBasicDescription
    private var pending: UnsafeMutableRawPointer?
    private var pendingBytes = 0
    private var pendingPackets: UInt32 = 0
    private var given = true
    private var description = AudioStreamPacketDescription()

    init?(from: AudioStreamBasicDescription, to: AudioStreamBasicDescription) {
        var input = from
        var output = to
        guard AudioConverterNew(&input, &output, &ref) == noErr, ref != nil else { return nil }
        self.from = from
        self.to = to
    }

    deinit {
        if let ref { AudioConverterDispose(ref) }
        pending?.deallocate()
    }

    func set(_ property: AudioConverterPropertyID, _ value: UInt32) {
        guard let ref else { return }
        var value = value
        AudioConverterSetProperty(ref, property, UInt32(MemoryLayout<UInt32>.size), &value)
    }

    /// The codec's own setup (the Opus header, AAC's AudioSpecificConfig), where it wants it.
    func cookie(_ data: Data) {
        guard let ref, !data.isEmpty else { return }
        data.withUnsafeBytes { raw in
            _ = AudioConverterSetProperty(ref, kAudioConverterDecompressionMagicCookie, UInt32(data.count), raw.baseAddress!)
        }
    }

    var primeLeading: Int {
        guard let ref else { return 0 }
        var prime = AudioConverterPrimeInfo()
        var size = UInt32(MemoryLayout<AudioConverterPrimeInfo>.size)
        return AudioConverterGetProperty(ref, kAudioConverterPrimeInfo, &size, &prime) == noErr ? Int(prime.leadingFrames) : 0
    }

    private func hold(_ data: Data, packets: UInt32) {
        pending?.deallocate()
        pending = UnsafeMutableRawPointer.allocate(byteCount: max(1, data.count), alignment: 16)
        data.withUnsafeBytes { raw in if let base = raw.baseAddress { pending!.copyMemory(from: base, byteCount: data.count) } }
        pendingBytes = data.count
        pendingPackets = packets
        given = false
    }

    fileprivate func supply(_ packets: UnsafeMutablePointer<UInt32>, _ list: UnsafeMutablePointer<AudioBufferList>,
                            _ descriptions: UnsafeMutablePointer<UnsafeMutablePointer<AudioStreamPacketDescription>?>?) -> OSStatus {
        if given {
            packets.pointee = 0
            return Converter.later
        }
        given = true
        list.pointee.mNumberBuffers = 1
        list.pointee.mBuffers.mData = pending
        list.pointee.mBuffers.mDataByteSize = UInt32(pendingBytes)
        list.pointee.mBuffers.mNumberChannels = from.mChannelsPerFrame
        packets.pointee = pendingPackets
        if let descriptions, from.mBytesPerPacket == 0 {
            description = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(pendingBytes))
            withUnsafeMutablePointer(to: &description) { descriptions.pointee = $0 }
        }
        return noErr
    }

    /// What the input callback says when it has nothing more for now (not an error).
    static let later: OSStatus = 0x6D6F7265 // "more"

    /// One compressed packet to PCM, as `to` describes it.
    func decode(_ packet: Data, maxFrames: Int = 5_760) -> Data {
        guard let ref else { return Data() }
        hold(packet, packets: 1)
        let bytesPerFrame = Int(to.mBytesPerFrame)
        var out = Data()
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: maxFrames * bytesPerFrame, alignment: 16)
        defer { buffer.deallocate() }
        while true {
            var frames = UInt32(maxFrames)
            var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: to.mChannelsPerFrame,
                                                                               mDataByteSize: UInt32(maxFrames * bytesPerFrame), mData: buffer))
            let status = AudioConverterFillComplexBuffer(ref, converterFeed, Unmanaged.passUnretained(self).toOpaque(), &frames, &list, nil)
            if frames > 0 { out.append(Data(bytes: buffer, count: Int(list.mBuffers.mDataByteSize))) }
            if status != noErr || frames == 0 { break }
        }
        return out
    }

    /// PCM frames, as `from` describes them, to whole packets.
    func encode(_ pcm: Data, frames: Int) -> [Data] {
        guard let ref else { return [] }
        hold(pcm, packets: UInt32(frames))
        var size = UInt32(MemoryLayout<UInt32>.size)
        var largest: UInt32 = 4_096
        AudioConverterGetProperty(ref, kAudioConverterPropertyMaximumOutputPacketSize, &size, &largest)
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: Int(largest), alignment: 16)
        defer { buffer.deallocate() }
        var packets: [Data] = []
        while true {
            var count: UInt32 = 1
            var described = AudioStreamPacketDescription()
            var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: to.mChannelsPerFrame, mDataByteSize: largest, mData: buffer))
            let status = AudioConverterFillComplexBuffer(ref, converterFeed, Unmanaged.passUnretained(self).toOpaque(), &count, &list, &described)
            if count > 0 {
                let length = described.mDataByteSize > 0 ? Int(described.mDataByteSize) : Int(list.mBuffers.mDataByteSize)
                packets.append(Data(bytes: buffer, count: length))
            }
            if status != noErr || count == 0 { break }
        }
        return packets
    }

    /// 48 kHz float, interleaved: what the player and the encoders take.
    static func float(rate: Double = 48_000, channels: UInt32 = 2) -> AudioStreamBasicDescription {
        AudioStreamBasicDescription(mSampleRate: rate, mFormatID: kAudioFormatLinearPCM,
                                    mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked,
                                    mBytesPerPacket: 4 * channels, mFramesPerPacket: 1, mBytesPerFrame: 4 * channels,
                                    mChannelsPerFrame: channels, mBitsPerChannel: 32, mReserved: 0)
    }

    static func opus(channels: UInt32 = 2) -> AudioStreamBasicDescription {
        AudioStreamBasicDescription(mSampleRate: 48_000, mFormatID: kAudioFormatOpus, mFormatFlags: 0, mBytesPerPacket: 0,
                                    mFramesPerPacket: 960, mBytesPerFrame: 0, mChannelsPerFrame: channels, mBitsPerChannel: 0, mReserved: 0)
    }

    static func aac(rate: Double, channels: UInt32) -> AudioStreamBasicDescription {
        AudioStreamBasicDescription(mSampleRate: rate, mFormatID: kAudioFormatMPEG4AAC, mFormatFlags: 0, mBytesPerPacket: 0,
                                    mFramesPerPacket: 1024, mBytesPerFrame: 0, mChannelsPerFrame: channels, mBitsPerChannel: 0, mReserved: 0)
    }
}

private let converterFeed: AudioConverterComplexInputDataProc = { _, packets, list, descriptions, user in
    Unmanaged<Converter>.fromOpaque(user!).takeUnretainedValue().supply(packets, list, descriptions)
}

/// Sound headers, as the session's audio track carries them with flags 2.
enum SoundHeaders {
    /// OpusHead (RFC 7845): the identification header Android's encoder gives as its setup.
    static func opusHead(channels: Int = 2, preSkip: Int = 312, rate: Int = 48_000) -> Data {
        var out = Data("OpusHead".utf8)
        out.append(1)
        out.append(UInt8(channels))
        withUnsafeBytes(of: UInt16(preSkip).littleEndian) { out.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt32(rate).littleEndian) { out.append(contentsOf: $0) }
        out.append(contentsOf: [0, 0, 0])
        return out
    }

    /// The OpusHead inside a setup packet, wherever it starts (Android wraps it in its own markers).
    static func findOpusHead(_ data: Data) -> Data? {
        guard let range = data.range(of: Data("OpusHead".utf8)), data.endIndex - range.lowerBound >= 19 else { return nil }
        return data.subdata(in: range.lowerBound..<(range.lowerBound + 19))
    }

    /// Rate and channels from an AAC AudioSpecificConfig.
    static func aacConfig(_ data: Data) -> (rate: Double, channels: UInt32)? {
        guard data.count >= 2 else { return nil }
        let bytes = [UInt8](data)
        let index = Int((bytes[0] & 0x07) << 1 | bytes[1] >> 7)
        let channels = UInt32((bytes[1] >> 3) & 0x0F)
        let rates: [Double] = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
        guard index < rates.count, channels > 0 else { return nil }
        return (rates[index], channels)
    }
}

/// Decoded sound waiting to be played, and how much to keep: enough that Wi-Fi's hiccups don't
/// stutter, and no more, since every millisecond kept is a millisecond late. Written on the
/// session's thread, read on the audio thread.
final class SoundRing {
    private let lock = OSAllocatedUnfairLock()
    private var samples: [Float]
    private var readAt = 0
    private var count = 0
    private let channels: Int
    private(set) var target: Int
    private var priming = true
    private var sinceSkip = 0
    var muted = false
    private(set) var underflows = 0

    init(channels: Int, rate: Double, targetMs: Int) {
        self.channels = channels
        samples = [Float](repeating: 0, count: Int(rate) * 2 * channels)
        target = Int(rate) * targetMs / 1000
    }

    /// Frames waiting.
    var frames: Int { lock.withLock { count / channels } }

    func write(_ interleaved: UnsafeBufferPointer<Float>) {
        lock.withLockUnchecked {
            let capacity = samples.count
            for value in interleaved {
                if count == capacity {
                    readAt = (readAt + 1) % capacity
                    count -= 1
                }
                samples[(readAt + count) % capacity] = value
                count += 1
            }
            // Far behind (a stall, then a burst): start again from the target, not from where it was.
            if count / channels > target * 3 {
                let drop = (count / channels - target) * channels
                readAt = (readAt + drop) % capacity
                count -= drop
            }
        }
    }

    /// Fills `frames` frames of each channel, silence where there isn't enough yet.
    func read(into buffers: UnsafeMutableAudioBufferListPointer, frames: Int) {
        lock.withLockUnchecked {
            let capacity = samples.count
            if priming && count / channels >= target { priming = false }
            for frame in 0..<frames {
                var have = !priming && count >= channels
                // A little ahead of the target for long: one frame in 500 skipped, too few to hear.
                if have && count / channels > target * 3 / 2 {
                    sinceSkip += 1
                    if sinceSkip >= 500 {
                        sinceSkip = 0
                        readAt = (readAt + channels) % capacity
                        count -= channels
                        have = count >= channels
                    }
                }
                for (channel, buffer) in buffers.enumerated() {
                    let out = buffer.mData!.assumingMemoryBound(to: Float.self)
                    let index = channel < channels ? channel : channels - 1
                    out[frame] = have && !muted ? samples[(readAt + index) % capacity] : 0
                }
                if have {
                    readAt = (readAt + channels) % capacity
                    count -= channels
                } else if !priming {
                    // Ran dry: silence until the target is back, never sound taken away.
                    priming = true
                    underflows += 1
                }
            }
        }
    }
}

/// Plays a session's sound track: PCM, Opus or AAC, through the Mac's own output, as soon as it
/// can (a screen: 40 to 60 ms kept) or smoothly (an app's media: about 200 ms kept, the picture
/// held back to match).
final class SoundPlayer {
    private var codec: String
    private var rate: Double = 48_000
    private var channels = 2
    private var decoder: Converter?
    private var cookie: Data?
    private let targetMs: Int
    private var ring: SoundRing
    private var engine: AVAudioEngine?
    private var node: AVAudioSourceNode?
    private var observer: NSObjectProtocol?
    private var restart = false
    private(set) var packets = 0

    init(codec: String, targetMs: Int) {
        self.codec = codec
        self.targetMs = targetMs
        ring = SoundRing(channels: 2, rate: 48_000, targetMs: targetMs)
    }

    deinit { stop() }

    var muted: Bool {
        get { ring.muted }
        set { ring.muted = newValue }
    }

    /// How late the sound plays, in seconds: what is kept, and what the output itself adds.
    var latency: Double {
        let output = engine.map { $0.outputNode.presentationLatency } ?? 0
        return Double(ring.target) / rate + output
    }

    /// The source said what its sound is (`audio {codec, rate, channels}`).
    func configure(codec: String, rate: Int?, channels: Int?) {
        let rate = Double(rate ?? 48_000)
        let channels = max(1, min(2, channels ?? 2))
        guard codec != self.codec || rate != self.rate || channels != self.channels || engine == nil else { return }
        self.codec = codec
        self.rate = rate
        self.channels = channels
        decoder = nil
        stop()
        ring = SoundRing(channels: channels, rate: rate, targetMs: targetMs)
    }

    func feed(_ packet: Data, flags: UInt8) {
        if flags & LiveWire.Flags.config != 0 {
            setup(packet)
            return
        }
        if restart {
            restart = false
            stop()
        }
        if engine == nil { start() }
        packets += 1
        switch codec {
        case "pcm":
            let frames = packet.count / 2
            var floats = [Float](repeating: 0, count: frames)
            packet.withUnsafeBytes { raw in
                let values = raw.bindMemory(to: Int16.self)
                for i in 0..<frames { floats[i] = Float(Int16(littleEndian: values[i])) / 32_768 }
            }
            floats.withUnsafeBufferPointer { ring.write($0) }
        default:
            if decoder == nil { decoder = makeDecoder() }
            guard let decoder else { return }
            let pcm = decoder.decode(packet)
            pcm.withUnsafeBytes { raw in ring.write(raw.bindMemory(to: Float.self)) }
        }
    }

    private func setup(_ packet: Data) {
        switch codec {
        case "opus":
            cookie = SoundHeaders.findOpusHead(packet)
            if let head = cookie, head.count > 9 { channels = max(1, min(2, Int(head[head.startIndex + 9]))) }
        case "aac":
            cookie = packet
            if let config = SoundHeaders.aacConfig(packet) {
                rate = config.rate
                channels = Int(min(2, config.channels))
            }
        default:
            return
        }
        decoder = nil
    }

    private func makeDecoder() -> Converter? {
        let from: AudioStreamBasicDescription
        switch codec {
        case "opus": from = Converter.opus(channels: UInt32(channels))
        case "aac": from = Converter.aac(rate: rate, channels: UInt32(channels))
        default: return nil
        }
        let made = Converter(from: from, to: Converter.float(rate: rate, channels: UInt32(channels)))
        if let cookie, codec == "aac" { made?.cookie(cookie) }
        if made == nil { Bridge.note("no \(codec) decoder") }
        return made
    }

    private func start() {
        let engine = AVAudioEngine()
        guard let format = AVAudioFormat(standardFormatWithSampleRate: rate, channels: AVAudioChannelCount(channels)) else { return }
        let ring = self.ring
        let node = AVAudioSourceNode(format: format) { _, _, frames, list in
            ring.read(into: UnsafeMutableAudioBufferListPointer(list), frames: Int(frames))
            return noErr
        }
        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: format)
        do {
            try engine.start()
        } catch {
            Bridge.note("the sound output didn't start: \(error)")
            return
        }
        self.engine = engine
        self.node = node
        // Another output (AirPods connected, a display's speakers): started again on it by the
        // next packet, on the session's own thread like everything else here.
        observer = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: nil) { [weak self] _ in
            self?.restart = true
        }
    }

    func stop() {
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
        engine?.stop()
        engine = nil
        node = nil
    }
}

/// Sound from this Mac (ScreenCaptureKit's, float at 48 kHz) to the session's audio track: PCM, or
/// Opus where the watcher wants it, in packets of 20 ms.
final class SoundEncoder {
    let codec: String
    private var opus: Converter?
    private var waiting: [Float] = []
    private var waitingPts: Int64 = 0
    private let channels = 2
    static let frames = 960

    init?(codec: String) {
        self.codec = codec
        if codec == "opus" {
            guard let made = Converter(from: Converter.float(), to: Converter.opus()) else { return nil }
            made.set(kAudioConverterEncodeBitRate, 128_000)
            opus = made
        } else if codec != "pcm" {
            return nil
        }
    }

    /// The setup to send before the first packet (flags 2), if the codec has one.
    var header: Data? { codec == "opus" ? SoundHeaders.opusHead(channels: channels, preSkip: opus?.primeLeading ?? 312) : nil }

    /// Interleaved stereo float frames in; whole packets out, each with its time.
    func encode(_ interleaved: [Float], pts: Int64, deliver: (Data, Int64) -> Void) {
        if waiting.isEmpty { waitingPts = pts }
        waiting.append(contentsOf: interleaved)
        let per = Self.frames * channels
        while waiting.count >= per {
            let chunk = Array(waiting[0..<per])
            waiting.removeFirst(per)
            let at = waitingPts
            waitingPts += Int64(Self.frames) * 1_000_000 / 48_000
            if let opus {
                let pcm = chunk.withUnsafeBufferPointer { Data(buffer: $0) }
                for packet in opus.encode(pcm, frames: Self.frames) { deliver(packet, at) }
            } else {
                var out = Data(capacity: per * 2)
                for value in chunk {
                    let sample = Int16(max(-1, min(1, value)) * 32_767)
                    withUnsafeBytes(of: sample.littleEndian) { out.append(contentsOf: $0) }
                }
                deliver(out, at)
            }
        }
    }

    /// ScreenCaptureKit's sound (float, usually one buffer per channel) as interleaved stereo.
    static func interleaved(_ sample: CMSampleBuffer) -> [Float]? {
        guard let format = CMSampleBufferGetFormatDescription(sample),
              let description = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee,
              description.mFormatID == kAudioFormatLinearPCM, description.mFormatFlags & kAudioFormatFlagIsFloat != 0 else { return nil }
        var block: CMBlockBuffer?
        var size = 0
        CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(sample, bufferListSizeNeededOut: &size, bufferListOut: nil, bufferListSize: 0,
                                                                blockBufferAllocator: nil, blockBufferMemoryAllocator: nil, flags: 0, blockBufferOut: nil)
        let raw = UnsafeMutableRawPointer.allocate(byteCount: size, alignment: 16)
        defer { raw.deallocate() }
        let list = raw.assumingMemoryBound(to: AudioBufferList.self)
        guard CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sample, bufferListSizeNeededOut: nil, bufferListOut: list, bufferListSize: size, blockBufferAllocator: nil,
            blockBufferMemoryAllocator: nil, flags: kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment, blockBufferOut: &block) == noErr else { return nil }
        let buffers = UnsafeMutableAudioBufferListPointer(list)
        let frames = CMSampleBufferGetNumSamples(sample)
        var out = [Float](repeating: 0, count: frames * 2)
        let nonInterleaved = description.mFormatFlags & kAudioFormatFlagIsNonInterleaved != 0
        if nonInterleaved {
            for (channel, buffer) in buffers.enumerated() where channel < 2 {
                guard let data = buffer.mData?.assumingMemoryBound(to: Float.self) else { continue }
                for i in 0..<frames { out[i * 2 + channel] = data[i] }
            }
            if buffers.count == 1 { for i in 0..<frames { out[i * 2 + 1] = out[i * 2] } }
        } else if let data = buffers.first?.mData?.assumingMemoryBound(to: Float.self) {
            let channels = Int(description.mChannelsPerFrame)
            for i in 0..<frames {
                out[i * 2] = data[i * channels]
                out[i * 2 + 1] = data[i * channels + min(1, channels - 1)]
            }
        }
        return out
    }
}
