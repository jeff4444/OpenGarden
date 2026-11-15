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
import Photos
import UniformTypeIdentifiers

/// The Photos library, through PhotoKit: its albums, its photos and videos newest first, their
/// thumbnails, previews and originals, and adding new ones. Nothing is read until the person has
/// allowed it: only "photos.ask" can bring up macOS's question.
enum PhotoLibrary {
    private static var observer: Observer?
    private static var saying = false

    static func register() {
        // Answered at once, never behind pictures being made: a page that can't hear it says it needs a permission.
        Bridge.on("photos.status") { _, answer in answer(status()) }
        Bridge.on("photos.ask") { _, answer in
            PHPhotoLibrary.requestAuthorization(for: .readWrite) { _ in answer(status()) }
        }
        Pages.on("photos.albums") { _, answer in
            guard readable(answer) else { return }
            answer(["albums": albums()])
        }
        Pages.on("photos.list") { ask, answer in
            guard readable(answer) else { return }
            guard let found = assets(album: Pages.string(ask, "album")) else {
                answer(["error": "missing"])
                return
            }
            let offset = max(0, Pages.int(ask, "offset", 0))
            let limit = max(1, min(500, Pages.int(ask, "limit", 200)))
            var items: [Message] = []
            if offset < found.count {
                for index in offset..<min(found.count, offset + limit) { items.append(describe(found.object(at: index), detail: false)) }
            }
            answer(["items": items, "total": found.count])
        }
        Pages.on("photos.stat") { ask, answer in
            guard readable(answer) else { return }
            guard let asset = asset(Pages.string(ask, "item")) else {
                answer(["error": "missing"])
                return
            }
            answer(describe(asset, detail: true))
        }
        // A few at a time, on their own: a picture can wait on iCloud, and a page asks for dozens.
        Bridge.on("photos.picture") { ask, answer in
            pictures.addOperation {
                guard readable(answer) else { return }
                guard let asset = asset(Pages.string(ask, "item")) else {
                    answer(["error": "missing"])
                    return
                }
                let side = max(16, min(4096, Pages.int(ask, "size", 256)))
                let quality = side <= 512 ? 0.7 : 0.85
                guard let image = picture(asset, side: side), let data = Pages.encode(image, side: side, quality: quality) else {
                    answer(["none": true])
                    return
                }
                answer(["data": data.base64EncodedString()])
            }
        }
        Pages.on("photos.original") { ask, answer in
            guard readable(answer) else { return }
            guard let asset = asset(Pages.string(ask, "item")), let folder = Pages.string(ask, "folder") else {
                answer(["error": "missing"])
                return
            }
            original(asset, into: URL(fileURLWithPath: folder, isDirectory: true), answer)
        }
        Pages.on("photos.token") { _, answer in
            guard readable(answer) else { return }
            if #available(macOS 13.0, *),
               let data = try? NSKeyedArchiver.archivedData(withRootObject: PHPhotoLibrary.shared().currentChangeToken, requiringSecureCoding: true) {
                answer(["token": data.base64EncodedString()])
            } else {
                answer([:])
            }
        }
        Pages.on("photos.add") { ask, answer in add(ask, answer) }
        Bridge.on("photos.watch") { _, answer in
            if observer == nil, canRead() {
                let watcher = Observer()
                PHPhotoLibrary.shared().register(watcher)
                observer = watcher
            }
            answer(["watching": observer != nil])
        }
    }

    private static func word(_ status: PHAuthorizationStatus) -> String {
        switch status {
        case .authorized: return "allowed"
        case .limited: return "limited"
        case .denied: return "denied"
        case .restricted: return "restricted"
        case .notDetermined: return "unasked"
        @unknown default: return "denied"
        }
    }

    /// Whether the library may be read, and whether things may be added to it. Asks nobody.
    private static func status() -> Message {
        ["read": word(PHPhotoLibrary.authorizationStatus(for: .readWrite)), "add": word(PHPhotoLibrary.authorizationStatus(for: .addOnly))]
    }

    private static func canRead() -> Bool {
        let status = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        return status == .authorized || status == .limited
    }

    /// True if the library may be read; otherwise answers "denied" (never asking the person).
    private static func readable(_ answer: (Message) -> Void) -> Bool {
        if canRead() { return true }
        answer(["error": "denied"])
        return false
    }

    /// Photos and videos, newest first.
    private static func newestFirst() -> PHFetchOptions {
        let options = PHFetchOptions()
        options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        options.predicate = NSPredicate(format: "mediaType == %d OR mediaType == %d", PHAssetMediaType.image.rawValue, PHAssetMediaType.video.rawValue)
        return options
    }

    private static func asset(_ id: String?) -> PHAsset? {
        guard let id else { return nil }
        return PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).firstObject
    }

    private static func assets(album: String?) -> PHFetchResult<PHAsset>? {
        guard let album else { return PHAsset.fetchAssets(with: newestFirst()) }
        guard let collection = PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: [album], options: nil).firstObject else { return nil }
        return PHAsset.fetchAssets(in: collection, options: newestFirst())
    }

    /// The smart albums people look for, then their own albums, each with how many it holds; empty ones are left out.
    private static func albums() -> [Message] {
        var found: [Message] = []
        func add(_ collection: PHAssetCollection) {
            let count = PHAsset.fetchAssets(in: collection, options: newestFirst()).count
            guard count > 0, let name = collection.localizedTitle else { return }
            found.append(["id": collection.localIdentifier, "name": name, "count": count])
        }
        let smart: [PHAssetCollectionSubtype] = [
            .smartAlbumFavorites, .smartAlbumVideos, .smartAlbumSelfPortraits, .smartAlbumLivePhotos, .smartAlbumDepthEffect,
            .smartAlbumPanoramas, .smartAlbumScreenshots, .smartAlbumSlomoVideos, .smartAlbumTimelapses, .smartAlbumBursts,
        ]
        for subtype in smart {
            PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: subtype, options: nil).enumerateObjects { collection, _, _ in add(collection) }
        }
        PHAssetCollection.fetchAssetCollections(with: .album, subtype: .any, options: nil).enumerateObjects { collection, _, _ in add(collection) }
        return found
    }

    /// The resource that is the photo or video as it looks now (edited, if it was), and the one that names it.
    private static func resources(_ asset: PHAsset) -> (data: PHAssetResource, named: PHAssetResource)? {
        let all = PHAssetResource.assetResources(for: asset)
        let video = asset.mediaType == .video
        let original = all.first { $0.type == (video ? .video : .photo) } ?? all.first
        let current = all.first { $0.type == (video ? .fullSizeVideo : .fullSizePhoto) } ?? original
        guard let current, let original else { return nil }
        return (current, original)
    }

    private static func describe(_ asset: PHAsset, detail: Bool) -> Message {
        var found: Message = [
            "id": asset.localIdentifier,
            "video": asset.mediaType == .video,
            "taken": Pages.ms(asset.creationDate ?? asset.modificationDate),
            "width": asset.pixelWidth,
            "height": asset.pixelHeight,
        ]
        if asset.mediaType == .video { found["durationMs"] = Int64(asset.duration * 1000) }
        if detail, let (data, named) = resources(asset) {
            found["name"] = name(data, named)
            found["mime"] = Pages.mime(data.uniformTypeIdentifier) ?? NSNull()
            if let local = onThisMac(data) { found["inCloud"] = !local }
        }
        return found
    }

    /// Whether the original is on this Mac's disk, or only in iCloud. Asks Photos for its bytes
    /// without letting it go to the network, and stops at the first piece. Nil if Photos won't say.
    private static func onThisMac(_ resource: PHAssetResource) -> Bool? {
        let manager = PHAssetResourceManager.default()
        let options = PHAssetResourceRequestOptions()
        options.isNetworkAccessAllowed = false
        let lock = NSLock()
        let done = DispatchSemaphore(value: 0)
        var local: Bool?
        var request: PHAssetResourceDataRequestID = 0
        func settle(_ answer: Bool?) -> Bool {
            lock.lock()
            defer { lock.unlock() }
            guard local == nil, let answer else { return false }
            local = answer
            return true
        }
        request = manager.requestData(for: resource, options: options, dataReceivedHandler: { _ in
            if settle(true) {
                manager.cancelDataRequest(request)
                done.signal()
            }
        }, completionHandler: { error in
            // 3164: it would need the network, so it's only in iCloud.
            let answer: Bool? = error == nil ? true : (error as NSError?)?.code == 3164 ? false : nil
            _ = settle(answer)
            done.signal()
        })
        _ = done.wait(timeout: .now() + 3)
        lock.lock()
        defer { lock.unlock() }
        return local
    }

    /// The original's name, with the extension of what is really sent (an edited HEIC can be a JPEG).
    private static func name(_ data: PHAssetResource, _ named: PHAssetResource) -> String {
        let base = (filename(named) as NSString).deletingPathExtension
        let ext = UTType(data.uniformTypeIdentifier)?.preferredFilenameExtension ?? (filename(data) as NSString).pathExtension
        return ext.isEmpty ? filename(named) : base + "." + ext
    }

    private static func filename(_ resource: PHAssetResource) -> String {
        if #available(macOS 27, *), let name = resource.filename { return name }
        return resource.originalFilename
    }

    /// A picture of it no wider or taller than about `side`, fetched from iCloud if need be.
    /** Pictures being made, four at a time at most. */
    private static let pictures: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "opengarden.native.pictures"
        queue.maxConcurrentOperationCount = 4
        queue.qualityOfService = .userInitiated
        return queue
    }()

    /// A thumbnail (up to 512) is the small copy Photos keeps on this Mac, never a download: in a
    /// library whose originals are in iCloud each one would wait for its original. A preview may
    /// fetch the original from iCloud.
    private static func picture(_ asset: PHAsset, side: Int) -> CGImage? {
        let thumbnail = side <= 512
        let options = PHImageRequestOptions()
        options.isSynchronous = true
        options.deliveryMode = thumbnail ? .fastFormat : .highQualityFormat
        options.resizeMode = .fast
        options.isNetworkAccessAllowed = !thumbnail
        var image: CGImage?
        PHImageManager.default().requestImage(for: asset, targetSize: CGSize(width: side, height: side), contentMode: .aspectFit, options: options) { found, _ in
            image = found?.cgImage(forProposedRect: nil, context: nil, hints: nil)
        }
        return image
    }

    /// Writes the photo or video as it looks now into `folder`, fetching it from iCloud if it's only there.
    private static func original(_ asset: PHAsset, into folder: URL, _ answer: @escaping (Message) -> Void) {
        guard let (data, named) = resources(asset) else {
            answer(["error": "missing"])
            return
        }
        let name = name(data, named)
        let file = folder.appendingPathComponent(UUID().uuidString + "." + ((name as NSString).pathExtension))
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let options = PHAssetResourceRequestOptions()
        options.isNetworkAccessAllowed = true
        // Progress is only reported for what has to come down from iCloud.
        let fetched = NSLock()
        var fromCloud = false
        options.progressHandler = { _ in fetched.lock(); fromCloud = true; fetched.unlock() }
        PHAssetResourceManager.default().writeData(for: data, toFile: file, options: options) { error in
            guard error == nil else {
                try? FileManager.default.removeItem(at: file)
                answer(["error": "failed"])
                return
            }
            let size = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? NSNumber)?.int64Value ?? 0
            fetched.lock(); let cloud = fromCloud; fetched.unlock()
            answer(["path": file.path, "name": name, "mime": Pages.mime(data.uniformTypeIdentifier) ?? NSNull(), "size": size, "fromCloud": cloud])
        }
    }

    /// Adds a photo or video file to the library (the file is moved in). Needs leave to add, or to read and write.
    private static func add(_ ask: Message, _ answer: @escaping (Message) -> Void) {
        let addOnly = PHPhotoLibrary.authorizationStatus(for: .addOnly)
        guard canRead() || addOnly == .authorized || addOnly == .limited else {
            answer(["error": "denied"])
            return
        }
        guard let path = Pages.string(ask, "path") else {
            answer(["error": "failed"])
            return
        }
        let video = ask["video"] as? Bool ?? false
        var placeholder: PHObjectPlaceholder?
        PHPhotoLibrary.shared().performChanges({
            let request = PHAssetCreationRequest.forAsset()
            let options = PHAssetResourceCreationOptions()
            options.originalFilename = Pages.string(ask, "name")
            options.shouldMoveFile = true
            request.addResource(with: video ? .video : .photo, fileURL: URL(fileURLWithPath: path), options: options)
            placeholder = request.placeholderForCreatedAsset
        }) { done, _ in
            answer(done ? ["id": placeholder?.localIdentifier ?? ""] : ["error": "failed"])
        }
    }

    fileprivate static func changedSoon() {
        guard !saying else { return }
        saying = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) {
            saying = false
            Bridge.say("photos.changed")
        }
    }

    private final class Observer: NSObject, PHPhotoLibraryChangeObserver {
        func photoLibraryDidChange(_ changeInstance: PHChange) {
            DispatchQueue.main.async { PhotoLibrary.changedSoon() }
        }
    }
}
