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
import CoreAudio
import IOKit.ps
import Network

/// This Mac's facts for its device page: the battery, the startup disk, the system, the network,
/// the sound output and what is playing. It reports what it finds; the app decides what to show,
/// and which apps playing sound count.
enum Facts {
    private static var network: NWPathMonitor?
    private static var path: String?
    private static let heardPath = DispatchSemaphore(value: 0)
    private static let networkTurn = DispatchQueue(label: "opengarden.native.network")
    private static var watching = false
    private static var saying = false
    private static var followed: AudioObjectID = 0
    private static let system = AudioObjectID(kAudioObjectSystemObject)

    static func register() {
        Bridge.on("device.info") { _, answer in
            startNetwork()
            // What only the main thread may read, then what may take a moment elsewhere.
            var facts: Message = [:]
            facts["power"] = power() ?? NSNull()
            facts["disk"] = disk()
            facts["system"] = ProcessInfo.processInfo.operatingSystemVersion.majorVersion
            facts["output"] = output() ?? NSNull()
            facts["apps"] = playingApps()
            Pages.work.async {
                facts["network"] = networkKind() ?? "unknown"
                facts["nowPlaying"] = NowPlaying.info() ?? NSNull()
                answer(facts)
            }
        }
        Bridge.on("device.watch") { _, answer in
            watch()
            answer([:])
        }
        Bridge.on("media.control") { ask, answer in
            answer(["sent": Media.command(Pages.string(ask, "action") ?? "")])
        }
        Bridge.on("media.available") { _, answer in answer(["available": Media.available]) }
    }

    /// Starts following the network, the first time a page asks (the clipboard's process never does).
    private static func startNetwork() {
        guard network == nil else { return }
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { update in
            let before = path
            path = kind(update)
            if before == nil { heardPath.signal() }
            if before != nil, before != path { DispatchQueue.main.async { if watching { changedSoon() } } }
        }
        monitor.start(queue: networkTurn)
        network = monitor
    }

    /// The network in use; waits a moment for the first word after starting.
    private static func networkKind() -> String? {
        if networkTurn.sync(execute: { path }) == nil {
            if heardPath.wait(timeout: .now() + 0.5) == .success { heardPath.signal() }
        }
        return networkTurn.sync { path }
    }

    private static func kind(_ path: NWPath) -> String {
        guard path.status == .satisfied else { return "none" }
        if path.usesInterfaceType(.wiredEthernet) { return "ethernet" }
        if path.usesInterfaceType(.wifi) { return "wifi" }
        if path.usesInterfaceType(.cellular) { return "cellular" }
        return "other"
    }

    /// The internal battery, if this Mac has one: its level, whether it is charging, and whether it is on power.
    private static func power() -> Message? {
        guard let blob = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
              let sources = IOPSCopyPowerSourcesList(blob)?.takeRetainedValue() as? [CFTypeRef] else { return nil }
        for source in sources {
            guard let found = IOPSGetPowerSourceDescription(blob, source)?.takeUnretainedValue() as? [String: Any],
                  found[kIOPSTypeKey] as? String == kIOPSInternalBatteryType else { continue }
            let now = found[kIOPSCurrentCapacityKey] as? Int ?? 0
            let full = found[kIOPSMaxCapacityKey] as? Int ?? 100
            return [
                "level": full > 0 ? Int((Double(now) * 100 / Double(full)).rounded()) : now,
                "charging": found[kIOPSIsChargingKey] as? Bool ?? false,
                "plugged": found[kIOPSPowerSourceStateKey] as? String == kIOPSACPowerValue,
            ]
        }
        return nil
    }

    /// The startup disk: what is free (as Finder counts it, with what macOS can clear) and its size.
    private static func disk() -> Message {
        let keys: Set<URLResourceKey> = [.volumeAvailableCapacityForImportantUsageKey, .volumeTotalCapacityKey]
        guard let values = try? URL(fileURLWithPath: "/").resourceValues(forKeys: keys) else { return [:] }
        var found: Message = [:]
        if let free = values.volumeAvailableCapacityForImportantUsage { found["free"] = free }
        if let total = values.volumeTotalCapacity { found["total"] = total }
        return found
    }

    private static func property(_ id: AudioObjectID, _ selector: AudioObjectPropertySelector) -> UInt32? {
        var address = AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var size = UInt32(MemoryLayout<UInt32>.size)
        var value: UInt32 = 0
        return AudioObjectGetPropertyData(id, &address, 0, nil, &size, &value) == noErr ? value : nil
    }

    /// Where sound is heard now: the default output's name, and whether it is the Mac's own speakers.
    private static func output() -> Message? {
        guard let out = Audio.defaultOutput() else { return nil }
        let transport = property(out.id, kAudioDevicePropertyTransportType) ?? 0
        return ["name": out.name, "builtIn": transport == kAudioDeviceTransportTypeBuiltIn, "bluetooth": out.bluetooth, "running": Audio.running(out.id)]
    }

    /// The apps playing sound right now, by bundle ID and the name the person knows them by.
    private static func playingApps() -> [Message] {
        Audio.playingApps().map { id in
            let name = NSRunningApplication.runningApplications(withBundleIdentifier: id).first?.localizedName
            return ["id": id, "name": name ?? NSNull()]
        }
    }

    /// Starts saying "device.changed" when the battery, the network or the sound output changes.
    /// Each is a notice macOS gives; nothing is polled.
    private static func watch() {
        guard !watching else { return }
        watching = true
        startNetwork()
        if let source = IOPSNotificationCreateRunLoopSource({ _ in DispatchQueue.main.async { Facts.changedSoon() } }, nil)?.takeRetainedValue() {
            CFRunLoopAddSource(CFRunLoopGetMain(), source, .defaultMode)
        }
        var address = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDefaultOutputDevice, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        AudioObjectAddPropertyListenerBlock(system, &address, .main) { _, _ in
            follow()
            changedSoon()
        }
        follow()
    }

    private static let running: AudioObjectPropertyListenerBlock = { _, _ in changedSoon() }

    /// Listens to the default output starting and stopping, moving with it when it changes.
    private static func follow() {
        var address = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyDeviceIsRunningSomewhere, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        let now = Audio.defaultOutput()?.id ?? 0
        guard now != followed else { return }
        if followed != 0 { AudioObjectRemovePropertyListenerBlock(followed, &address, .main, running) }
        followed = now
        if now != 0 { AudioObjectAddPropertyListenerBlock(now, &address, .main, running) }
    }

    /// Says a change once things settle, so a burst of notices is one.
    private static func changedSoon() {
        guard !saying else { return }
        saying = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
            saying = false
            Bridge.say("device.changed")
        }
    }
}

/// What macOS says is playing, through its MediaRemote framework. Since macOS 15.4 it tells only
/// Apple's own apps, and answers others with nothing: then the app knows only that something is
/// playing, from the sound output.
enum NowPlaying {
    private typealias GetInfo = @convention(c) (DispatchQueue, @escaping @convention(block) (CFDictionary?) -> Void) -> Void

    private static let getInfo: GetInfo? = {
        guard let handle = dlopen("/System/Library/PrivateFrameworks/MediaRemote.framework/MediaRemote", RTLD_NOW),
              let symbol = dlsym(handle, "MRMediaRemoteGetNowPlayingInfo") else { return nil }
        return unsafeBitCast(symbol, to: GetInfo.self)
    }()

    private static let queue = DispatchQueue(label: "opengarden.native.nowplaying")

    /// The title, artist and whether it is moving, if macOS says. Waits at most a third of a second.
    static func info() -> Message? {
        guard let getInfo else { return nil }
        let done = DispatchSemaphore(value: 0)
        var found: Message?
        getInfo(queue) { dictionary in
            if let info = dictionary as? [String: Any] {
                var out: Message = [:]
                if let title = info["kMRMediaRemoteNowPlayingInfoTitle"] as? String, !title.isEmpty { out["title"] = title }
                if let artist = info["kMRMediaRemoteNowPlayingInfoArtist"] as? String, !artist.isEmpty { out["artist"] = artist }
                if let rate = info["kMRMediaRemoteNowPlayingInfoPlaybackRate"] as? NSNumber { out["rate"] = rate.doubleValue }
                found = out.isEmpty ? nil : out
            }
            done.signal()
        }
        _ = done.wait(timeout: .now() + 0.35)
        return queue.sync { found }
    }
}
