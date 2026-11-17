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
import UniformTypeIdentifiers

/// One file to send: where it is, what it is called and how big.
struct Shared {
    let url: URL
    let name: String
    let size: Int64
}

/**
 * Turns what an app shared into files: Finder and Preview hand over files where they are; Photos
 * and others hand over a copy, or the data, which is written to the extension's own temporary
 * folder for as long as the menu is open. Folders are left out (the app sends files).
 */
enum Items {
    static func load(_ items: [NSExtensionItem], then: @escaping ([Shared], _ leftOut: Int) -> Void) {
        let providers = items.flatMap { $0.attachments ?? [] }
        var found = [Int: Shared]()
        var leftOut = 0
        let group = DispatchGroup()
        let lock = NSLock()
        for (index, provider) in providers.enumerated() {
            group.enter()
            load(provider) { shared in
                lock.lock()
                if let shared { found[index] = shared } else { leftOut += 1 }
                lock.unlock()
                group.leave()
            }
        }
        group.notify(queue: .main) {
            then(found.keys.sorted().compactMap { found[$0] }, leftOut)
        }
    }

    private static func load(_ provider: NSItemProvider, then: @escaping (Shared?) -> Void) {
        if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
                let url = (item as? URL) ?? (item as? Data).flatMap { URL(dataRepresentation: $0, relativeTo: nil) }
                then(url.flatMap(file))
            }
            return
        }
        // No file to point at: the data itself, as a file the system makes for a moment, copied.
        guard let type = provider.registeredTypeIdentifiers.compactMap(UTType.init).first(where: { $0.conforms(to: .data) }) else {
            then(nil)
            return
        }
        provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { url, _ in
            guard let url else { return then(nil) }
            let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
            var name = provider.suggestedName ?? url.deletingPathExtension().lastPathComponent
            if (name as NSString).pathExtension.isEmpty, let ending = type.preferredFilenameExtension ?? (url.pathExtension.isEmpty ? nil : url.pathExtension) {
                name += "." + ending
            }
            let copy = folder.appendingPathComponent(name.replacingOccurrences(of: "/", with: "-"))
            do {
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                try FileManager.default.copyItem(at: url, to: copy)
                then(file(copy))
            } catch {
                then(nil)
            }
        }
    }

    /// A file at [url] with its name and size; nil for a folder or what can't be read.
    private static func file(_ url: URL) -> Shared? {
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }
        guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]), values.isRegularFile == true else { return nil }
        let size = Int64(values.fileSize ?? -1)
        guard size >= 0 else { return nil }
        return Shared(url: url, name: url.lastPathComponent, size: size)
    }
}
