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

// OpenGarden Camera: a camera macOS lists beside the built-in one, for FaceTime, Zoom, Meet, OBS
// and the rest. What it shows comes from OpenGarden: the app (OpenGarden Media) puts each picture
// from another device's camera into this camera's sink stream, and the camera passes it on to
// whichever apps are reading it. With nothing coming in, it shows a still card that says how to
// start, so an app never sees a frozen picture.
//
// It is a Core Media I/O camera extension: a system extension inside OpenGarden.app, sandboxed,
// started by macOS when an app first opens the camera.

import CoreMediaIO
import CoreMedia
import CoreVideo
import Foundation
import Security
import IOKit.audio
import VideoToolbox
import os.log

let log = Logger(subsystem: "dev.opengarden.mac.camera", category: "camera")

/// The sizes apps can choose, all at 30 pictures a second. OpenGarden asks the phone for exactly
/// the one chosen, cropped to fill, so no picture is ever letterboxed.
let sizes: [(width: Int32, height: Int32)] = [(1280, 720), (1920, 1080)]
let fps: Int32 = 30
/// NV12, as cameras give and as OpenGarden Media decodes to.
let pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange

/// How many apps are reading the camera, for OpenGarden to start the phone when the first opens it
/// and stop it when the last closes. A property of the source stream, read and heard by the app:
/// a number written as text, as camera extensions' own properties are.
let readersProperty = CMIOExtensionProperty(rawValue: "4cc_ogrd_glob_0000")

final class ProviderSource: NSObject, CMIOExtensionProviderSource {
    private(set) var provider: CMIOExtensionProvider!
    private var deviceSource: DeviceSource!

    init(clientQueue: DispatchQueue?) {
        super.init()
        provider = CMIOExtensionProvider(source: self, clientQueue: clientQueue)
        deviceSource = DeviceSource(localizedName: "OpenGarden Camera")
        do {
            try provider.addDevice(deviceSource.device)
        } catch {
            log.error("couldn't add the camera: \(error.localizedDescription, privacy: .public)")
        }
    }

    func connect(to client: CMIOExtensionClient) throws {}

    func disconnect(from client: CMIOExtensionClient) {}

    var availableProperties: Set<CMIOExtensionProperty> { [.providerManufacturer] }

    func providerProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionProviderProperties {
        let found = CMIOExtensionProviderProperties(dictionary: [:])
        if properties.contains(.providerManufacturer) { found.manufacturer = "OpenGarden" }
        return found
    }

    func setProviderProperties(_ providerProperties: CMIOExtensionProviderProperties) throws {}
}

/// The camera: a source stream apps read, and a sink stream OpenGarden writes.
final class DeviceSource: NSObject, CMIOExtensionDeviceSource {
    private(set) var device: CMIOExtensionDevice!
    private(set) var source: StreamSource!
    private(set) var sink: SinkSource!

    private let queue = DispatchQueue(label: "dev.opengarden.mac.camera.frames", qos: .userInteractive)
    private var timer: DispatchSourceTimer?
    private var pools: [Int: CVPixelBufferPool] = [:]
    /// How many apps are reading.
    private var readers = 0
    /// When the last picture came in from OpenGarden; the card shows when none has for a moment.
    private var lastFed: UInt64 = 0
    private var card: [Int: (picture: CVPixelBuffer, description: CMFormatDescription)] = [:]

    init(localizedName: String) {
        super.init()
        // The same id on every start, so an app that chose this camera finds it again.
        let id = UUID(uuidString: "6F70656E-4761-7264-656E-43616D657261")!
        device = CMIOExtensionDevice(localizedName: localizedName, deviceID: id, legacyDeviceID: nil, source: self)

        var formats: [CMIOExtensionStreamFormat] = []
        for (index, size) in sizes.enumerated() {
            var description: CMFormatDescription?
            CMVideoFormatDescriptionCreate(allocator: kCFAllocatorDefault, codecType: pixelFormat, width: size.width, height: size.height, extensions: nil, formatDescriptionOut: &description)
            guard let description else { continue }
            let attributes: NSDictionary = [
                kCVPixelBufferWidthKey: size.width,
                kCVPixelBufferHeightKey: size.height,
                kCVPixelBufferPixelFormatTypeKey: pixelFormat,
                kCVPixelBufferIOSurfacePropertiesKey: [:] as NSDictionary,
            ]
            var pool: CVPixelBufferPool?
            CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attributes, &pool)
            pools[index] = pool
            let duration = CMTime(value: 1, timescale: fps)
            formats.append(CMIOExtensionStreamFormat(formatDescription: description, maxFrameDuration: duration, minFrameDuration: duration, validFrameDurations: nil))
        }
        source = StreamSource(localizedName: "OpenGarden Camera", streamID: UUID(uuidString: "6F70656E-4761-7264-656E-536F75726365")!, formats: formats, device: device)
        sink = SinkSource(localizedName: "OpenGarden Camera Input", streamID: UUID(uuidString: "6F70656E-4761-7264-656E-53696E6B0000")!, formats: formats, device: device)
        do {
            try device.addStream(source.stream)
            try device.addStream(sink.stream)
        } catch {
            log.error("couldn't add the streams: \(error.localizedDescription, privacy: .public)")
        }
    }

    var availableProperties: Set<CMIOExtensionProperty> { [.deviceTransportType, .deviceModel] }

    func deviceProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionDeviceProperties {
        let found = CMIOExtensionDeviceProperties(dictionary: [:])
        if properties.contains(.deviceTransportType) { found.transportType = kIOAudioDeviceTransportTypeVirtual }
        if properties.contains(.deviceModel) { found.model = "OpenGarden Camera" }
        return found
    }

    func setDeviceProperties(_ deviceProperties: CMIOExtensionDeviceProperties) throws {}

    // MARK: Apps reading

    func startReading() {
        queue.async { [self] in
            readers += 1
            source.readersChanged(readers)
            guard timer == nil else { return }
            let tick = DispatchSource.makeTimerSource(flags: .strict, queue: queue)
            tick.schedule(deadline: .now(), repeating: 1.0 / Double(fps), leeway: .milliseconds(2))
            tick.setEventHandler { [weak self] in self?.showCardIfQuiet() }
            tick.resume()
            timer = tick
        }
    }

    func stopReading() {
        queue.async { [self] in
            readers = max(0, readers - 1)
            source.readersChanged(readers)
            if readers == 0 {
                timer?.cancel()
                timer = nil
            }
        }
    }

    /// A picture from OpenGarden: passed straight on to the apps reading.
    func fed(_ buffer: CMSampleBuffer) {
        queue.async { [self] in
            lastFed = clock_gettime_nsec_np(CLOCK_UPTIME_RAW)
            guard readers > 0 else { return }
            let now = clock_gettime_nsec_np(CLOCK_UPTIME_RAW)
            source.stream.send(buffer, discontinuity: [], hostTimeInNanoseconds: now)
        }
    }

    /// With no picture from OpenGarden for half a second, the still card, so apps see something.
    private func showCardIfQuiet() {
        let now = clock_gettime_nsec_np(CLOCK_UPTIME_RAW)
        guard now - lastFed > 500_000_000 else { return }
        let index = source.activeFormatIndex
        guard let shown = card[index] ?? makeCard(index) else { return }
        card[index] = shown
        var timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: fps), presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        let made = CMSampleBufferCreateForImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: shown.picture, dataReady: true, makeDataReadyCallback: nil, refcon: nil, formatDescription: shown.description, sampleTiming: &timing, sampleBufferOut: &sample)
        guard made == noErr, let sample else { return }
        source.stream.send(sample, discontinuity: [], hostTimeInNanoseconds: now)
    }

    /// The card, drawn in colour and turned into NV12 once per size, with a description made from
    /// the picture itself: the colour conversion marks it as BT.709, and a sample whose description
    /// doesn't say the same is refused, which left apps with a black picture.
    private func makeCard(_ index: Int) -> (picture: CVPixelBuffer, description: CMFormatDescription)? {
        guard let pool = pools[index] else { return nil }
        var buffer: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &buffer)
        guard let buffer else { return nil }
        var drawn: CVPixelBuffer?
        CVPixelBufferCreate(kCFAllocatorDefault, CVPixelBufferGetWidth(buffer), CVPixelBufferGetHeight(buffer), kCVPixelFormatType_32BGRA, nil, &drawn)
        guard let drawn else { return nil }
        Card.draw(into: drawn)
        var transfer: VTPixelTransferSession?
        VTPixelTransferSessionCreate(allocator: kCFAllocatorDefault, pixelTransferSessionOut: &transfer)
        guard let transfer else { return nil }
        defer { VTPixelTransferSessionInvalidate(transfer) }
        guard VTPixelTransferSessionTransferImage(transfer, from: drawn, to: buffer) == noErr else { return nil }
        var description: CMFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: buffer, formatDescriptionOut: &description)
        guard let description else { return nil }
        return (buffer, description)
    }
}

/// What apps read.
final class StreamSource: NSObject, CMIOExtensionStreamSource {
    private(set) var stream: CMIOExtensionStream!
    let device: CMIOExtensionDevice
    let formats: [CMIOExtensionStreamFormat]
    var activeFormatIndex: Int = 0
    private var readers = 0

    /// Tells OpenGarden how many apps are reading now.
    func readersChanged(_ count: Int) {
        readers = count
        stream.notifyPropertiesChanged([readersProperty: CMIOExtensionPropertyState(value: String(count) as NSString as AnyObject)])
    }

    init(localizedName: String, streamID: UUID, formats: [CMIOExtensionStreamFormat], device: CMIOExtensionDevice) {
        self.device = device
        self.formats = formats
        super.init()
        stream = CMIOExtensionStream(localizedName: localizedName, streamID: streamID, direction: .source, clockType: .hostTime, source: self)
    }

    var availableProperties: Set<CMIOExtensionProperty> { [.streamActiveFormatIndex, .streamFrameDuration, readersProperty] }

    func streamProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionStreamProperties {
        let found = CMIOExtensionStreamProperties(dictionary: [:])
        if properties.contains(.streamActiveFormatIndex) { found.activeFormatIndex = activeFormatIndex }
        if properties.contains(.streamFrameDuration) { found.frameDuration = CMTime(value: 1, timescale: fps) }
        if properties.contains(readersProperty) { found.setPropertyState(CMIOExtensionPropertyState(value: String(readers) as NSString as AnyObject), forProperty: readersProperty) }
        return found
    }

    func setStreamProperties(_ streamProperties: CMIOExtensionStreamProperties) throws {
        if let index = streamProperties.activeFormatIndex, index >= 0, index < formats.count { activeFormatIndex = index }
    }

    func authorizedToStartStream(for client: CMIOExtensionClient) -> Bool {
        log.notice("source: client pid \(client.pid, privacy: .public), identifier \(client.signingID ?? "none", privacy: .public)")
        return true
    }

    func startStream() throws { (device.source as? DeviceSource)?.startReading() }

    func stopStream() throws { (device.source as? DeviceSource)?.stopReading() }
}

/// What OpenGarden writes: each picture it is sent goes on to the apps reading.
final class SinkSource: NSObject, CMIOExtensionStreamSource {
    private(set) var stream: CMIOExtensionStream!
    let device: CMIOExtensionDevice
    let formats: [CMIOExtensionStreamFormat]
    var activeFormatIndex: Int = 0
    private var client: CMIOExtensionClient?

    init(localizedName: String, streamID: UUID, formats: [CMIOExtensionStreamFormat], device: CMIOExtensionDevice) {
        self.device = device
        self.formats = formats
        super.init()
        stream = CMIOExtensionStream(localizedName: localizedName, streamID: streamID, direction: .sink, clockType: .hostTime, source: self)
    }

    var availableProperties: Set<CMIOExtensionProperty> {
        [.streamActiveFormatIndex, .streamFrameDuration, .streamSinkBufferQueueSize, .streamSinkBuffersRequiredForStartup, .streamSinkBufferUnderrunCount, .streamSinkEndOfData]
    }

    func streamProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionStreamProperties {
        let found = CMIOExtensionStreamProperties(dictionary: [:])
        if properties.contains(.streamActiveFormatIndex) { found.activeFormatIndex = activeFormatIndex }
        if properties.contains(.streamFrameDuration) { found.frameDuration = CMTime(value: 1, timescale: fps) }
        if properties.contains(.streamSinkBufferQueueSize) { found.sinkBufferQueueSize = 1 }
        if properties.contains(.streamSinkBuffersRequiredForStartup) { found.sinkBuffersRequiredForStartup = 1 }
        return found
    }

    func setStreamProperties(_ streamProperties: CMIOExtensionStreamProperties) throws {
        if let index = streamProperties.activeFormatIndex, index >= 0, index < formats.count { activeFormatIndex = index }
    }

    func authorizedToStartStream(for client: CMIOExtensionClient) -> Bool {
        // Only OpenGarden Media puts pictures here, never another program (security #24).
        let verdict = Self.check(client)
        log.notice("sink: client pid \(client.pid, privacy: .public), identifier \(client.signingID ?? "none", privacy: .public): \(verdict.words, privacy: .public)")
        guard verdict.allowed else { return false }
        self.client = client
        return true
    }

    /// What the sink made of a client, and how it could tell (for the log).
    struct Verdict {
        let allowed: Bool
        let words: String
    }

    /// OpenGarden Media's signing identifier.
    private static let media = "dev.opengarden.mac.media"

    /// Identifiers that say nothing about the client: macOS 27 says "unknown" of OpenGarden Media itself.
    private static let unsaid: Set<String> = ["", "unknown"]

    /**
     * Whether [client] is OpenGarden Media, signed by the same team as this camera. The client's
     * own code is looked at, the running process's, else its program's on disk, because macOS 27
     * no longer says the client's identifier ("unknown"). Where the camera can see neither, an
     * identifier of OpenGarden Media's is taken at its word, and one that says nothing is let in
     * with a fault in the log, as before #24. An ad hoc build has no team: its identifier alone.
     */
    static func check(_ client: CMIOExtensionClient) -> Verdict {
        let said = client.signingID ?? ""
        if !unsaid.contains(said), said != media { return Verdict(allowed: false, words: "refused: another program's identifier") }
        guard let team = ownTeam() else {
            return Verdict(allowed: said == media, words: "no team to check (an ad hoc build): by its identifier")
        }
        let requirement = "identifier \"\(media)\" and anchor apple generic and certificate leaf[subject.OU] = \"\(team)\""
        switch running(client.pid, requirement) {
        case true?: return Verdict(allowed: true, words: "its running code is OpenGarden Media's")
        case false?: return Verdict(allowed: false, words: "refused: its running code isn't OpenGarden Media's")
        case nil: break
        }
        switch onDisk(client.pid, requirement) {
        case true?: return Verdict(allowed: true, words: "its program is OpenGarden Media")
        case false?: return Verdict(allowed: false, words: "refused: its program isn't OpenGarden Media")
        case nil: break
        }
        if said == media { return Verdict(allowed: true, words: "its code can't be seen: by its identifier") }
        log.fault("sink: a client whose code can't be seen and that gives no identifier was let in, as before #24")
        return Verdict(allowed: true, words: "its code can't be seen, nor its identifier: let in")
    }

    /// Whether the running process [pid] meets [requirement]; nil when the camera can't tell.
    private static func running(_ pid: pid_t, _ requirement: String) -> Bool? {
        guard pid > 0 else { return nil }
        var guest: SecCode?
        let attributes = [kSecGuestAttributePid: NSNumber(value: pid)] as CFDictionary
        let found = SecCodeCopyGuestWithAttributes(nil, attributes, [], &guest)
        guard found == errSecSuccess, let guest else {
            log.notice("sink: the client's running code can't be seen (\(found, privacy: .public))")
            return nil
        }
        guard let wanted = made(requirement) else { return false }
        return meets(SecCodeCheckValidity(guest, [], wanted), "running code")
    }

    /// Whether the program [pid] was started from meets [requirement]; nil when the camera can't tell.
    private static func onDisk(_ pid: pid_t, _ requirement: String) -> Bool? {
        guard pid > 0 else { return nil }
        var buffer = [CChar](repeating: 0, count: 4 * Int(MAXPATHLEN))
        guard proc_pidpath(pid, &buffer, UInt32(buffer.count)) > 0 else {
            log.notice("sink: the client's program can't be found (\(errno, privacy: .public))")
            return nil
        }
        let path = URL(fileURLWithPath: String(cString: buffer))
        var code: SecStaticCode?
        let found = SecStaticCodeCreateWithPath(path as CFURL, [], &code)
        guard found == errSecSuccess, let code else {
            log.notice("sink: the client's program can't be read (\(found, privacy: .public))")
            return nil
        }
        guard let wanted = made(requirement) else { return false }
        return meets(SecStaticCodeCheckValidity(code, [], wanted), "program")
    }

    /// A check's answer: met, plainly not met (another signer, unsigned, broken), or nil, couldn't tell.
    private static func meets(_ status: OSStatus, _ what: String) -> Bool? {
        switch status {
        case errSecSuccess: return true
        case errSecCSReqFailed, errSecCSUnsigned, errSecCSSignatureFailed, errSecCSSignatureInvalid, errSecCSSignatureUnsupported:
            log.notice("sink: the client's \(what, privacy: .public) fails the check (\(status, privacy: .public))")
            return false
        default:
            log.notice("sink: the client's \(what, privacy: .public) couldn't be checked (\(status, privacy: .public))")
            return nil
        }
    }

    private static func made(_ text: String) -> SecRequirement? {
        var requirement: SecRequirement?
        guard SecRequirementCreateWithString(text as CFString, [], &requirement) == errSecSuccess else { return nil }
        return requirement
    }

    /// This camera's own team, from its signature; nil if it has none (an ad hoc build).
    private static func ownTeam() -> String? {
        var me: SecCode?
        guard SecCodeCopySelf([], &me) == errSecSuccess, let me else { return nil }
        var information: CFDictionary?
        guard SecCodeCopySigningInformation(me as! SecStaticCode, SecCSFlags(rawValue: kSecCSSigningInformation), &information) == errSecSuccess,
              let info = information as? [String: Any] else { return nil }
        return info[kSecCodeInfoTeamIdentifier as String] as? String
    }

    func startStream() throws {
        guard let client else { return }
        take(from: client)
    }

    func stopStream() throws {
        client = nil
    }

    /// Takes OpenGarden's pictures one at a time, for as long as it writes.
    private func take(from client: CMIOExtensionClient) {
        stream.consumeSampleBuffer(from: client) { [weak self] buffer, sequence, _, _, error in
            guard let self, self.client === client else { return }
            if let buffer {
                (self.device.source as? DeviceSource)?.fed(buffer)
                let output = CMIOExtensionScheduledOutput(sequenceNumber: sequence, hostTimeInNanoseconds: clock_gettime_nsec_np(CLOCK_UPTIME_RAW))
                self.stream.notifyScheduledOutputChanged(output)
                self.take(from: client)
            } else {
                if let error { log.debug("sink: \(error.localizedDescription, privacy: .public)") }
                // Nothing yet: look again shortly, rather than asking in a tight loop.
                DispatchQueue.global(qos: .userInteractive).asyncAfter(deadline: .now() + .milliseconds(10)) { self.take(from: client) }
            }
        }
    }
}
