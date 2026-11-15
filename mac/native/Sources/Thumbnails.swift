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

import Foundation
import QuickLookThumbnailing

/// A file's thumbnail, made by QuickLook as Finder makes it: pictures, videos, PDFs and documents.
/// A file QuickLook can only show as an icon has none; the page draws its own.
enum Thumbnails {
    static func register() {
        Pages.on("files.thumb") { ask, answer in
            guard let path = Pages.string(ask, "path") else {
                answer(["error": "failed"])
                return
            }
            let side = max(16, min(2048, Pages.int(ask, "size", 256)))
            let request = QLThumbnailGenerator.Request(
                fileAt: URL(fileURLWithPath: path),
                size: CGSize(width: side, height: side),
                scale: 1,
                representationTypes: .thumbnail
            )
            QLThumbnailGenerator.shared.generateBestRepresentation(for: request) { thumbnail, _ in
                guard let image = thumbnail?.cgImage, let data = Pages.encode(image, side: side, quality: 0.75) else {
                    answer(["none": true])
                    return
                }
                answer(["data": data.base64EncodedString()])
            }
        }
    }
}
