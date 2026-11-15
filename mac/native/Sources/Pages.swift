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
import ImageIO
import UniformTypeIdentifiers

/// What the device pages' commands share. They read a disk, a library or a database, which can
/// take a while, so they run on a queue of their own and never hold up the main thread.
///
/// A command that can't do what was asked still answers ok, with "error" saying why in one word
/// ("denied", "missing", "busy", "failed"): the app decides what to tell the person. Nothing here
/// writes what it reads (a file name, a photo, a message) to the log.
enum Pages {
    static let work = DispatchQueue(label: "opengarden.native.pages", qos: .userInitiated, attributes: .concurrent)

    /// Makes `name` a command that runs off the main thread.
    static func on(_ name: String, _ command: @escaping Command) {
        Bridge.on(name) { ask, answer in work.async { command(ask, answer) } }
    }

    static func string(_ ask: Message, _ key: String) -> String? { ask[key] as? String }

    static func int(_ ask: Message, _ key: String, _ otherwise: Int) -> Int { (ask[key] as? NSNumber)?.intValue ?? otherwise }

    /// Milliseconds since 1970, as the app counts time.
    static func ms(_ date: Date?) -> Int64 { Int64(((date?.timeIntervalSince1970) ?? 0) * 1000) }

    /// A picture made no wider or taller than `side`, as a JPEG, or a PNG if it has see-through parts.
    static func encode(_ image: CGImage, side: Int, quality: Double) -> Data? {
        let clear = hasAlpha(image)
        let picture = scaled(image, side) ?? image
        let data = NSMutableData()
        let type = clear ? UTType.png : UTType.jpeg
        guard let out = CGImageDestinationCreateWithData(data, type.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(out, picture, clear ? nil : [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
        return CGImageDestinationFinalize(out) ? data as Data : nil
    }

    /// The picture in an image file's bytes, no wider or taller than `side`.
    static func picture(_ data: Data, side: Int) -> CGImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: max(1, side),
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    private static func hasAlpha(_ image: CGImage) -> Bool {
        switch image.alphaInfo {
        case .none, .noneSkipFirst, .noneSkipLast: return false
        default: return true
        }
    }

    private static func scaled(_ image: CGImage, _ side: Int) -> CGImage? {
        let longest = max(image.width, image.height)
        guard side > 0, longest > side else { return image }
        let factor = Double(side) / Double(longest)
        let width = max(1, Int((Double(image.width) * factor).rounded()))
        let height = max(1, Int((Double(image.height) * factor).rounded()))
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        context.interpolationQuality = .high
        context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        return context.makeImage()
    }

    /// The MIME type for a uniform type identifier ("public.heic" is "image/heic").
    static func mime(_ uti: String?) -> String? {
        guard let uti, let type = UTType(uti) else { return nil }
        return type.preferredMIMEType
    }
}

/// Opens one of System Settings' privacy panes for the person ("Privacy_AllFiles" is Full Disk
/// Access), when what a page needs can only be allowed there.
enum SystemSettings {
    static func register() {
        Bridge.on("settings.open") { ask, answer in
            guard let pane = Pages.string(ask, "pane"),
                  let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?" + pane) else {
                answer(["error": "failed"])
                return
            }
            answer(["opened": NSWorkspace.shared.open(url)])
        }
    }
}
