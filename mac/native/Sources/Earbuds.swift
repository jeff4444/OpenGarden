// AirPods on this Mac, for hand-off: seeing where they are and what they say, connecting and
// letting go, pausing, keeping the speakers quiet, and the beacons devices tell each other with.
// No rules here: when to do any of it is the shared core's HandoffEngine. The code that talks to
// macOS comes from the hand-off helper built in the LibrePods fork (Audio, Adverts, Media).
//
//   earbuds.watch {address?}      start reporting; address picks the AirPods if there are several
//   -> earbuds.seen {found, name, address, here, heardAgo, worn, state, holder, playing, sinceInput, bluetooth}
//                                 ten times a second: everything the engine needs to see
//   earbuds.take {}               connect them here and make them the sound output
//   -> earbuds.took {ok, seconds, why}
//   earbuds.release {}            let them go
//   media.pause {}                pause what is playing
//   speakers.quiet {on}           silence this Mac's own speakers, or let them sound again
//   beacon.say {uuid?}            broadcast this (nothing, if missing)
//   beacon.listen {uuids}         report these when heard
//   -> beacon.heard {uuid}

import AppKit
import CoreBluetooth
import IOBluetooth

final class Earbuds: NSObject {
    static let shared = Earbuds()

    private var device: IOBluetoothDevice?
    private var scanner: AdvertScanner?
    private var advertiser: BeaconAdvertiser?
    private var advert: ProximityAdvert?
    private var advertAt = Date.distantPast
    private var bluetooth = "starting"
    private var timer: Timer?
    private var listening: Set<CBUUID> = []
    private var taking = false
    private var takeStarted = Date()
    private var quieted: AudioObjectID?
    private var quietTries = 0

    /// Sounds that aren't the person playing something. macOS names some of these processes with a
    /// bundle id and some without (the notification sound on macOS 27 comes from a process called
    /// just "systemsoundserverd"), so both forms are here: missing the bare one let every
    /// notification chime count as playing, and take the AirPods while the person typed.
    private static let ignoredApps: Set<String> = [
        "com.apple.audio.SystemSoundServer-OSX", "SystemSoundServer-OSX",
        "com.apple.systemsoundserverd", "systemsoundserverd",
        "com.apple.coreaudiod", "coreaudiod",
        "com.apple.controlcenter", "com.apple.notificationcenterui", "com.apple.accessibility.heard",
        "com.apple.UserNotificationCenter", "usernoted",
        "dev.opengarden.mac",
    ]

    /// Apps whose sound is media: music, podcasts, films, videos in a browser (Safari plays through
    /// WebKit's own process, Chrome and its kin through helpers). Only their sound takes the AirPods
    /// at once when the person has just pressed something; any other app's (a chat app's chime,
    /// Mail's) must keep playing a moment first, which a notification never does.
    private static let mediaApps: [String] = [
        "com.apple.Music", "com.apple.podcasts", "com.apple.TV", "com.apple.QuickTimePlayerX",
        "com.apple.Safari", "com.apple.WebKit", "com.google.Chrome", "org.mozilla.firefox",
        "com.microsoft.edgemac", "company.thebrowser", "com.brave.Browser", "com.operasoftware.Opera",
        "com.vivaldi.Vivaldi", "com.spotify.client", "com.tidal.desktop", "com.deezer",
        "com.amazon.music", "org.videolan.vlc", "com.colliderli.iina", "io.mpv",
        "com.plexapp", "tv.plex", "com.netflix", "dev.opengarden.mac.media",
    ]

    /// What plays here: whether anything the person might be playing, and whether it is media.
    static func sounding() -> (playing: Bool, media: Bool) {
        let apps = Audio.playingApps().filter { !ignoredApps.contains($0) }
        let media = apps.contains { app in mediaApps.contains { app == $0 || app.hasPrefix($0 + ".") || app.hasPrefix($0) } }
        return (!apps.isEmpty, media)
    }

    static func register() {
        Bridge.on("earbuds.watch") { ask, answer in
            shared.watch(address: ask["address"] as? String)
            answer([:])
        }
        Bridge.on("earbuds.take") { _, answer in
            shared.take()
            answer([:])
        }
        Bridge.on("earbuds.release") { _, answer in
            if let device = shared.device, device.isConnected() { device.closeConnection() }
            answer([:])
        }
        Bridge.on("media.pause") { _, answer in answer(["ok": Media.pause()]) }
        Bridge.on("speakers.quiet") { ask, answer in
            shared.quiet(ask["on"] as? Bool ?? false)
            answer([:])
        }
        Bridge.on("beacon.say") { ask, answer in
            if shared.advertiser == nil { shared.advertiser = BeaconAdvertiser() }
            shared.advertiser?.advertise((ask["uuid"] as? String).map { CBUUID(string: $0) })
            answer([:])
        }
        Bridge.on("beacon.listen") { ask, answer in
            shared.listening = Set(((ask["uuids"] as? [String]) ?? []).map { CBUUID(string: $0) })
            answer([:])
        }
    }

    private func watch(address: String?) {
        if let address {
            device = IOBluetoothDevice(addressString: address)
        } else {
            let paired = IOBluetoothDevice.pairedDevices() as? [IOBluetoothDevice] ?? []
            device = paired.first { ($0.name ?? "").contains("AirPods") }
        }
        if scanner == nil {
            scanner = AdvertScanner(onState: { [weak self] state in self?.bluetooth = state }) { [weak self] data, _, _, name in
                // macOS only knows a name for (and only decrypts) broadcasts from AirPods it is
                // paired with, which keeps the neighbours' AirPods out.
                guard let self else { return }
                let mine = self.device?.name
                guard let name, let mine, self.isMine(name: name, mine: mine), let heard = ProximityAdvert(data) else {
                    // An AirPods-style broadcast that isn't taken as these AirPods: say what macOS
                    // labelled it, now and then, for working out why the earbuds go unheard.
                    // (Unlabelled ones are AirPods this Mac isn't paired with: the filter working.)
                    if let name, ProximityAdvert(data) != nil { self.noteRefused(name: name, mine: mine) }
                    return
                }
                if Date().timeIntervalSince(self.advertAt) > 10 { Self.diag("heard them again (\(name))") }
                self.advert = heard
                self.advertAt = Date()
            }
            scanner?.onServices = { [weak self] services in
                guard let self else { return }
                for uuid in services where self.listening.contains(uuid) { Bridge.say("beacon.heard", ["uuid": uuid.uuidString]) }
            }
            // A Mac that goes to sleep holding the earbuds would keep every other device from them.
            NSWorkspace.shared.notificationCenter.addObserver(self, selector: #selector(willSleep), name: NSWorkspace.willSleepNotification, object: nil)
        }
        if timer == nil {
            timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in self?.report() }
        }
    }

    /**
     * Whether a broadcast macOS labelled [name] is from these AirPods. macOS only labels (and
     * decrypts) broadcasts from AirPods it is paired with, but the paired device's name and the
     * label can differ: on 14 Nov 2026 the paired name went from "Jeff's AirPods Pro" to plain
     * "AirPods Pro" while the broadcasts kept saying "Jeff's AirPods Pro", and the Mac stopped
     * hearing them. So the same name, or one inside the other. (Not by CoreBluetooth ID: each bud
     * broadcasts on its own, and an ID taken once went quiet, so the Mac went deaf again.)
     */
    private func isMine(name: String, mine: String) -> Bool {
        let a = Self.plain(name), b = Self.plain(mine)
        return a == b || a.contains(b) || b.contains(a)
    }

    /** A name with every kind of space made a plain one (Apple writes "AirPods Pro" with a no-break space), curly apostrophes straight, and lower case. */
    static func plain(_ name: String) -> String {
        var out = ""
        for scalar in name.unicodeScalars {
            if CharacterSet.whitespacesAndNewlines.contains(scalar) || scalar.value == 0x00A0 || scalar.value == 0x202F || scalar.value == 0x2007 { out.append(" ") }
            else if scalar.value == 0x2019 || scalar.value == 0x2018 { out.append("'") }
            else { out.unicodeScalars.append(scalar) }
        }
        return out.lowercased().split(separator: " ").joined(separator: " ")
    }

    private var refusedNotedAt = Date.distantPast

    private func noteRefused(name: String?, mine: String?) {
        guard Date().timeIntervalSince(refusedNotedAt) > 5 else { return }
        refusedNotedAt = Date()
        func codes(_ s: String?) -> String { s.map { $0.unicodeScalars.map { String(format: "%X", $0.value) }.joined(separator: " ") } ?? "-" }
        Self.diag("an AirPods broadcast labelled \(name.map { "'\($0)'" } ?? "with no name"), not taken (paired AirPods: \(mine.map { "'\($0)'" } ?? "none"); codes \(codes(name)) / \(codes(mine)))")
    }

    /// A line in the garden folder's native.log, for working things out (kept short: 256 KB).
    static func diag(_ line: String) {
        let dir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support/OpenGarden")
        let file = dir.appendingPathComponent("native.log")
        let stamp = ISO8601DateFormatter.string(from: Date(), timeZone: .current, formatOptions: [.withFullTime, .withFractionalSeconds])
        guard let bytes = "\(stamp) \(line)\n".data(using: .utf8) else { return }
        if let size = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? Int), size > 256 * 1024 {
            try? FileManager.default.removeItem(at: file)
        }
        if let handle = try? FileHandle(forWritingTo: file) {
            handle.seekToEndOfFile()
            handle.write(bytes)
            try? handle.close()
        } else {
            try? bytes.write(to: file)
        }
    }

    private func report() {
        var seen: Message = ["found": device != nil, "bluetooth": bluetooth]
        if let device {
            seen["name"] = device.name ?? "AirPods"
            seen["address"] = (device.addressString ?? "").uppercased().replacingOccurrences(of: "-", with: ":")
            seen["here"] = device.isConnected()
        }
        let age = Date().timeIntervalSince(advertAt)
        seen["heardAgo"] = age < 3600 ? Int(age * 1000) : -1
        if let advert {
            seen["worn"] = advert.worn
            seen["state"] = Int(advert.state.raw)
            seen["holder"] = [UInt8](advert.tail)[4...6].map { String(format: "%02x", $0) }.joined()
        }
        let sound = Self.sounding()
        seen["playing"] = sound.playing
        seen["media"] = sound.media
        // Since the last key press, click or move of the pointer on this Mac.
        let idle = CGEventSource.secondsSinceLastEventType(.combinedSessionState, eventType: CGEventType(rawValue: ~0)!)
        seen["sinceInput"] = Int(idle * 1000)
        Bridge.say("earbuds.seen", seen)
    }

    // MARK: Taking

    private func take() {
        guard let device, !taking else {
            if device == nil { Bridge.say("earbuds.took", ["ok": false, "seconds": 0, "why": "no AirPods are paired with this Mac"]) }
            return
        }
        taking = true
        takeStarted = Date()
        let result = device.openConnection(self)
        if result != kIOReturnSuccess { finishTake(false, "openConnection \(result)") }
    }

    /// IOBluetooth calls this when the connection attempt ends.
    @objc func connectionComplete(_ device: IOBluetoothDevice!, status: IOReturn) {
        guard taking else { return }
        if status != kIOReturnSuccess {
            finishTake(false, "connection failed (\(status))")
            return
        }
        waitForOutput(until: Date().addingTimeInterval(6))
    }

    private func waitForOutput(until deadline: Date) {
        guard taking else { return }
        let name = device?.name ?? "AirPods"
        if let out = Audio.defaultOutput(), out.bluetooth, out.name == name {
            finishTake(true, "")
            return
        }
        // macOS usually switches by itself; if the output is there and it hasn't, switch.
        if let airPods = Audio.outputs().first(where: { $0.bluetooth && $0.name == name }), Date().timeIntervalSince(takeStarted) > 1.0 {
            Audio.setDefaultOutput(airPods.id)
        }
        if Date() > deadline {
            finishTake(false, "no sound output appeared")
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { [weak self] in self?.waitForOutput(until: deadline) }
    }

    private func finishTake(_ ok: Bool, _ why: String) {
        taking = false
        Bridge.say("earbuds.took", ["ok": ok, "seconds": Date().timeIntervalSince(takeStarted), "why": why])
    }

    @objc private func willSleep() {
        if let device, device.isConnected() { device.closeConnection() }
    }

    // MARK: Quiet

    /// Silences the Mac's own speakers (never the earbuds), or undoes that. After the earbuds
    /// leave, the output falls back to the speakers a moment later, so this keeps trying briefly.
    private func quiet(_ on: Bool) {
        if !on {
            quietTries = 0
            if let id = quieted {
                Audio.setMuted(id, false)
                quieted = nil
            }
            return
        }
        quietTries = 20
        tryQuiet()
    }

    private func tryQuiet() {
        guard quietTries > 0, quieted == nil else { return }
        quietTries -= 1
        if let out = Audio.defaultOutput(), !out.bluetooth {
            if Audio.muted(out.id) == false, Audio.setMuted(out.id, true) { quieted = out.id }
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.03) { [weak self] in self?.tryQuiet() }
    }
}

/// Broadcasts one Bluetooth LE service UUID: what this Mac says about the earbuds to devices it
/// has no link to.
final class BeaconAdvertiser: NSObject, CBPeripheralManagerDelegate {
    private var manager: CBPeripheralManager!
    private var wanted: CBUUID?
    private var current: CBUUID?

    override init() {
        super.init()
        manager = CBPeripheralManager(delegate: self, queue: nil)
    }

    /// Broadcasts `uuid`; nil stops.
    func advertise(_ uuid: CBUUID?) {
        wanted = uuid
        apply()
    }

    private func apply() {
        guard manager.state == .poweredOn, wanted != current else { return }
        if current != nil { manager.stopAdvertising() }
        current = wanted
        if let uuid = wanted { manager.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [uuid]]) }
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        if peripheral.state != .poweredOn { current = nil }
        apply()
    }
}
