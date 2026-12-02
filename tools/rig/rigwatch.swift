// OpenGarden: one garden for your Android phones, Macs and earbuds.
// Copyright (C) 2026 OpenGarden contributors. GPL-3.0-or-later (see LICENSE).
//
// The earbuds test rig's watcher for a Mac: sends the collector (tools/rig/collector.py) every new
// line of OpenGarden's hand-off logs, and what macOS itself says, whenever it changes:
//   bt       the earbuds' Bluetooth link to this Mac (system_profiler, once a second: IOBluetooth
//            needs a Bluetooth permission a command-line tool can't ask for)
//   sound    whether macOS lists them as a sound device
//   out, in  the default output and input
//   playing  the default output is running for some app
//   call     an input and an output are both running (what OpenGarden counts as a call)
//
//   rigwatch --dev mbp2 --url http://192.168.1.165:8787 --token TOKEN [--earbuds 54-2A-43-22-E8-78]
//   rigwatch --dev 6a --phone SERIAL --token TOKEN [--adb PATH]     (a phone, through adb: logcat
//            PhoneHandoff/LibrePodsService, and bt, a2dp, hfp, out, in, playing, call from dumpsys)
//
// Build: xcrun swiftc -O tools/rig/rigwatch.swift -o rigwatch -framework CoreAudio

import CoreAudio
import Foundation

var options: [String: String] = ["--earbuds": "54-2A-43-22-E8-78", "--url": "http://192.168.1.165:8787", "--dev": "mac"]
var args = CommandLine.arguments.dropFirst().makeIterator()
while let key = args.next() { if let value = args.next() { options[key] = value } }
guard let token = options["--token"] else { FileHandle.standardError.write("rigwatch needs --token\n".data(using: .utf8)!); exit(2) }
let dev = options["--dev"]!
let collector = URL(string: options["--url"]! + "/event")!
let logs = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support/OpenGarden")

var pending: [[String: Any]] = []
let pendingLock = NSLock()
func now() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
func emit(_ event: [String: Any]) {
    var e = event
    e["t"] = e["t"] ?? now()
    e["dev"] = dev
    pendingLock.lock(); pending.append(e); pendingLock.unlock()
}

// Posting, twice a second, keeping what couldn't be sent for the next try (at most 5000).
func flush() {
    pendingLock.lock(); let batch = pending; pending.removeAll(); pendingLock.unlock()
    guard !batch.isEmpty else { return }
    let body = batch.compactMap { try? JSONSerialization.data(withJSONObject: $0) }.map { String(decoding: $0, as: UTF8.self) }.joined(separator: "\n")
    var request = URLRequest(url: collector, timeoutInterval: 3)
    request.httpMethod = "POST"
    request.setValue(token, forHTTPHeaderField: "X-Rig")
    request.httpBody = body.data(using: .utf8)
    let done = DispatchSemaphore(value: 0)
    var ok = false
    URLSession.shared.dataTask(with: request) { _, response, _ in
        ok = (response as? HTTPURLResponse)?.statusCode == 200
        done.signal()
    }.resume()
    done.wait()
    if !ok {
        pendingLock.lock(); pending = Array((batch + pending).suffix(5000)); pendingLock.unlock()
    }
}

// The logs: every line added since the watcher started (or since the file was rotated).
var offsets: [String: UInt64] = [:]
for name in ["handoff.log", "native.log"] {
    let size = (try? FileManager.default.attributesOfItem(atPath: logs.appendingPathComponent(name).path)[.size] as? UInt64) ?? 0
    offsets[name] = size ?? 0
}
var partial: [String: String] = [:]
func readLogs() {
    for name in offsets.keys.sorted() {
        let path = logs.appendingPathComponent(name).path
        guard let handle = FileHandle(forReadingAtPath: path) else { continue }
        defer { try? handle.close() }
        let size = (try? handle.seekToEnd()) ?? 0
        var from = offsets[name] ?? 0
        if size < from { from = 0; partial[name] = "" }
        guard size > from else { continue }
        try? handle.seek(toOffset: from)
        let data = handle.readData(ofLength: Int(size - from))
        offsets[name] = size
        let text = (partial[name] ?? "") + String(decoding: data, as: UTF8.self)
        var lines = text.components(separatedBy: "\n")
        partial[name] = lines.removeLast()
        for line in lines where !line.isEmpty { emit(["src": "log", "file": name, "text": line]) }
    }
}

// What macOS says.
func property<T>(_ object: AudioObjectID, _ selector: AudioObjectPropertySelector, _ scope: AudioObjectPropertyScope = kAudioObjectPropertyScopeGlobal, _ empty: T) -> T {
    var address = AudioObjectPropertyAddress(mSelector: selector, mScope: scope, mElement: kAudioObjectPropertyElementMain)
    var value = empty
    var size = UInt32(MemoryLayout<T>.size)
    return AudioObjectGetPropertyData(object, &address, 0, nil, &size, &value) == noErr ? value : empty
}
func name(_ device: AudioObjectID) -> String {
    var address = AudioObjectPropertyAddress(mSelector: kAudioObjectPropertyName, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
    var value: Unmanaged<CFString>?
    var size = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
    guard AudioObjectGetPropertyData(device, &address, 0, nil, &size, &value) == noErr, let value else { return "?" }
    return value.takeRetainedValue() as String
}
func devices() -> [AudioObjectID] {
    var address = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDevices, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
    var size: UInt32 = 0
    AudioObjectGetPropertyDataSize(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &size)
    var ids = [AudioObjectID](repeating: 0, count: Int(size) / MemoryLayout<AudioObjectID>.size)
    AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &size, &ids)
    return ids
}
func streams(_ device: AudioObjectID, _ scope: AudioObjectPropertyScope) -> Bool {
    var address = AudioObjectPropertyAddress(mSelector: kAudioDevicePropertyStreams, mScope: scope, mElement: kAudioObjectPropertyElementMain)
    var size: UInt32 = 0
    return AudioObjectGetPropertyDataSize(device, &address, 0, nil, &size) == noErr && size > 0
}

let wanted = options["--earbuds"]!.uppercased().replacingOccurrences(of: "-", with: ":")
var link = "unknown"
var earbudsName = "not paired"
func readLink() {
    let tool = Process()
    tool.executableURL = URL(fileURLWithPath: "/usr/sbin/system_profiler")
    tool.arguments = ["SPBluetoothDataType", "-json"]
    let out = Pipe()
    tool.standardOutput = out
    tool.standardError = FileHandle.nullDevice
    guard (try? tool.run()) != nil else { return }
    let data = out.fileHandleForReading.readDataToEndOfFile()
    tool.waitUntilExit()
    guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
          let info = (root["SPBluetoothDataType"] as? [[String: Any]])?.first else { return }
    for (key, value) in [("device_connected", "connected"), ("device_not_connected", "disconnected")] {
        for entry in info[key] as? [[String: Any]] ?? [] {
            for (name, details) in entry {
                if ((details as? [String: Any])?["device_address"] as? String)?.uppercased() == wanted { link = value; earbudsName = name; return }
            }
        }
    }
    link = "not paired"
}
var last: [String: String] = [:]
func readState() {
    var now: [String: String] = [:]
    now["bt"] = link
    let all = devices()
    let bluetooth = all.filter { property($0, kAudioDevicePropertyTransportType, kAudioObjectPropertyScopeGlobal, UInt32(0)) == kAudioDeviceTransportTypeBluetooth }
    now["sound"] = bluetooth.isEmpty ? "none" : bluetooth.map(name).sorted().joined(separator: ", ")
    let output = property(AudioObjectID(kAudioObjectSystemObject), kAudioHardwarePropertyDefaultOutputDevice, kAudioObjectPropertyScopeGlobal, AudioObjectID(0))
    let input = property(AudioObjectID(kAudioObjectSystemObject), kAudioHardwarePropertyDefaultInputDevice, kAudioObjectPropertyScopeGlobal, AudioObjectID(0))
    now["out"] = name(output)
    now["in"] = name(input)
    let running = { (d: AudioObjectID) in property(d, kAudioDevicePropertyDeviceIsRunningSomewhere, kAudioObjectPropertyScopeGlobal, UInt32(0)) != 0 }
    now["playing"] = running(output) ? "true" : "false"
    let anyIn = all.contains { streams($0, kAudioObjectPropertyScopeInput) && running($0) }
    let anyOut = all.contains { streams($0, kAudioObjectPropertyScopeOutput) && running($0) }
    now["call"] = (anyIn && anyOut) ? "true" : "false"
    let changed = now.filter { last[$0.key] != $0.value }
    if !changed.isEmpty {
        var event: [String: Any] = ["src": "state"]
        for (k, v) in changed { event[k] = (v == "true" || v == "false") ? (v == "true") as Any : v as Any }
        emit(event)
        last = now
    }
}

// A phone, through adb: its hand-off and earbuds-service lines from logcat, and what Android says
// about the earbuds' link, their two sound profiles, where sound goes, playback and calls.
func run(_ path: String, _ arguments: [String]) -> String {
    let tool = Process()
    tool.executableURL = URL(fileURLWithPath: path)
    tool.arguments = arguments
    let out = Pipe()
    tool.standardOutput = out
    tool.standardError = FileHandle.nullDevice
    guard (try? tool.run()) != nil else { return "" }
    let data = out.fileHandleForReading.readDataToEndOfFile()
    tool.waitUntilExit()
    return String(decoding: data, as: UTF8.self)
}
func findAdb() -> String {
    if let given = options["--adb"] { return given }
    let home = FileManager.default.homeDirectoryForCurrentUser.path
    let places = (ProcessInfo.processInfo.environment["PATH"] ?? "").split(separator: ":").map { "\($0)/adb" }
        + ["\(home)/Library/Android/sdk/platform-tools/adb", "/opt/homebrew/bin/adb", "/usr/local/bin/adb"]
    return places.first { FileManager.default.isExecutableFile(atPath: $0) } ?? "adb"
}
let addressTail = String(wanted.suffix(5))  // dumpsys hides all but the last two bytes
func phoneState(_ adb: String, _ serial: String) -> [String: String]? {
    let bluetooth = run(adb, ["-s", serial, "shell", "dumpsys bluetooth_manager"])
    guard bluetooth.contains("Profile:") else { return nil }
    var now: [String: String] = ["bt": "not paired", "a2dp": "disconnected", "hfp": "disconnected"]
    var profile = "", inA2dpMachine = false, inHfpMachine = false, a2dpActive = false, hfpActive = false, bonded = false
    for raw in bluetooth.components(separatedBy: "\n") {
        let line = raw.trimmingCharacters(in: .whitespaces)
        if line.hasPrefix("Profile: ") { profile = String(line.dropFirst(9)); inA2dpMachine = false; inHfpMachine = false; continue }
        if !bonded, line.contains("\(addressTail)(Public)"), let acl = line.range(of: "[ACL BR/EDR:") {
            bonded = true
            now["bt"] = line[acl.upperBound...].hasPrefix("Y") ? "connected" : "disconnected"
        }
        if profile == "A2dpService" {
            if line.hasPrefix("mActiveDevice:") { a2dpActive = line.contains(addressTail) }
            if line.contains("A2dpStateMachine for"), line.contains(addressTail) { inA2dpMachine = true }
            if inA2dpMachine, line.hasPrefix("mConnectionState:") {
                now["a2dp"] = line.components(separatedBy: " ")[1].replacingOccurrences(of: "STATE_", with: "").replacingOccurrences(of: ",", with: "").lowercased()
                inA2dpMachine = false
            }
        }
        if profile == "HeadsetService" {
            if line.hasPrefix("mActiveDevice:") { hfpActive = line.contains(addressTail) }
            if line.contains("StateMachine for"), line.contains(addressTail) { inHfpMachine = true }
            if inHfpMachine, line.hasPrefix("mCurrentState:") {
                now["hfp"] = line.replacingOccurrences(of: "mCurrentState: ", with: "").lowercased()
                inHfpMachine = false
            }
        }
    }
    let audio = run(adb, ["-s", serial, "shell", "dumpsys audio"])
    let lines = audio.components(separatedBy: "\n")
    let media = lines.filter { $0.contains("AudioPlaybackConfiguration") && $0.contains("state:started") && ($0.contains("usage=USAGE_MEDIA") || $0.contains("usage=USAGE_GAME") || $0.contains("usage=USAGE_UNKNOWN")) }
    now["playing"] = media.isEmpty ? "false" : "true"
    let mode = lines.first { $0.contains("mAudioModeOwner") } ?? ""
    let call = mode.contains("mMode=2") || mode.contains("mMode=3")
    now["call"] = call ? "true" : "false"
    if let comm = lines.first(where: { $0.contains("Active communication device:") }), let type = comm.range(of: "type:") {
        now["in"] = String(comm[type.upperBound...].prefix { $0 != " " })
    }
    now["out"] = a2dpActive ? "earbuds (stereo)" : (hfpActive && call ? "earbuds (hands-free)" : "phone")
    return now
}
func watchLogcat(_ adb: String, _ serial: String) {
    Thread {
        while true {
            let tool = Process()
            tool.executableURL = URL(fileURLWithPath: adb)
            tool.arguments = ["-s", serial, "logcat", "-v", "epoch", "-T", "1", "-s", "PhoneHandoff:V", "LibrePodsService:I", "HandoffHealth:V"]
            let out = Pipe()
            tool.standardOutput = out
            tool.standardError = FileHandle.nullDevice
            var buffer = ""
            out.fileHandleForReading.readabilityHandler = { handle in
                buffer += String(decoding: handle.availableData, as: UTF8.self)
                var lines = buffer.components(separatedBy: "\n")
                buffer = lines.removeLast()
                for line in lines {
                    // "  1796224963.452  2028  2028 I PhoneHandoff: text"
                    let parts = line.trimmingCharacters(in: .whitespaces).split(separator: " ", maxSplits: 4, omittingEmptySubsequences: true)
                    guard parts.count == 5, let seconds = Double(parts[0]) else { continue }
                    emit(["t": Int64(seconds * 1000), "src": "log", "file": "logcat", "text": String(parts[4])])
                }
            }
            if (try? tool.run()) != nil { tool.waitUntilExit() }
            out.fileHandleForReading.readabilityHandler = nil
            emit(["src": "note", "text": "logcat ended; starting it again"])
            Thread.sleep(forTimeInterval: 2)
        }
    }.start()
}

if let serial = options["--phone"] {
    let adb = findAdb()
    emit(["src": "note", "text": "rigwatch watching phone \(serial) through \(adb), earbuds …\(addressTail)"])
    watchLogcat(adb, serial)
    Thread {
        var missing = false
        while true {
            if let now = phoneState(adb, serial) {
                if missing { emit(["src": "note", "text": "phone reachable again"]); missing = false }
                let changed = now.filter { last[$0.key] != $0.value }
                if !changed.isEmpty {
                    var event: [String: Any] = ["src": "state"]
                    for (k, v) in changed { event[k] = (v == "true" || v == "false") ? (v == "true") as Any : v as Any }
                    emit(event)
                    last = now
                }
            } else if !missing {
                emit(["src": "note", "text": "phone not reachable through adb"])
                missing = true
            }
            Thread.sleep(forTimeInterval: 1)
        }
    }.start()
} else {
    readLink()
    emit(["src": "note", "text": "rigwatch started on \(Host.current().localizedName ?? "?"), earbuds \(options["--earbuds"]!) (\(earbudsName))"])
    last = [:]
    readState()
    Timer.scheduledTimer(withTimeInterval: 0.3, repeats: true) { _ in readState(); readLogs() }
    Thread { while true { readLink(); Thread.sleep(forTimeInterval: 1) } }.start()
}
let poster = Thread { while true { flush(); Thread.sleep(forTimeInterval: 0.5) } }
poster.start()
RunLoop.main.run()
