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
import CoreMediaIO
import Foundation

/// Hears when apps start and stop reading OpenGarden Camera (the camera extension), and at which
/// size, so the app starts the chosen phone's camera for the first and stops it after the last.
///
/// `camera.watch` starts hearing (it keeps looking for the camera, which exists only once the
/// extension is on) and answers what it knows now; `camera.status` answers it. Each change is the
/// event `camera.readers {count, width, height}`.
enum CameraWatch {
    private static let queue = DispatchQueue(label: "dev.opengarden.native.camera")
    private static var stream: CMIOStreamID = 0
    private static var looking: DispatchSourceTimer?
    private static var last: Message = [:]

    static let deviceUID = "6F70656E-4761-7264-656E-43616D657261"
    /// The extension's reader count: a custom property, 'ogrd'.
    private static let readers = CMIOObjectPropertySelector(0x6F67_7264)

    static func register() {
        Bridge.on("camera.watch") { _, answer in
            queue.async {
                if stream == 0 { find() }
                if stream == 0, looking == nil {
                    let timer = DispatchSource.makeTimerSource(queue: queue)
                    timer.schedule(deadline: .now() + 5, repeating: 5)
                    timer.setEventHandler { if stream == 0 { find() } else { looking?.cancel(); looking = nil } }
                    timer.resume()
                    looking = timer
                }
                answer(state())
            }
        }
        Bridge.on("camera.status") { _, answer in queue.async { answer(state()) } }
    }

    private static func state() -> Message {
        var now = current()
        now["on"] = stream != 0
        return now
    }

    /// Finds the camera's source stream and starts hearing its readers and its size.
    private static func find() {
        guard let device = ids(CMIOObjectID(kCMIOObjectSystemObject), kCMIOHardwarePropertyDevices).first(where: { string($0, kCMIODevicePropertyDeviceUID) == deviceUID || string($0, kCMIOObjectPropertyName) == "OpenGarden Camera" }),
              let source = ids(device, kCMIODevicePropertyStreams).first(where: { string($0, kCMIOObjectPropertyName) == "OpenGarden Camera" })
        else { return }
        stream = source
        for selector in [readers, CMIOObjectPropertySelector(kCMIOStreamPropertyFormatDescription)] {
            var where_ = address(Int(selector))
            CMIOObjectAddPropertyListenerBlock(source, &where_, queue) { _, _ in changed() }
        }
        changed()
    }

    private static func changed() {
        let now = current()
        guard !NSDictionary(dictionary: now).isEqual(to: last) else { return }
        last = now
        Bridge.say("camera.readers", now)
    }

    private static func current() -> Message {
        guard stream != 0 else { return ["count": 0] }
        var found: Message = ["count": Int(string(stream, Int(readers)) ?? "0") ?? 0]
        var where_ = address(kCMIOStreamPropertyFormatDescription)
        var description: Unmanaged<CMFormatDescription>?
        var used: UInt32 = 0
        let status = withUnsafeMutablePointer(to: &description) {
            CMIOObjectGetPropertyData(stream, &where_, 0, nil, UInt32(MemoryLayout<Unmanaged<CMFormatDescription>?>.size), &used, $0)
        }
        if status == noErr, let format = description?.takeRetainedValue() {
            let size = CMVideoFormatDescriptionGetDimensions(format)
            found["width"] = Int(size.width)
            found["height"] = Int(size.height)
        }
        return found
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

    private static func string(_ object: CMIOObjectID, _ selector: Int) -> String? {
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
