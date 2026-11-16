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

import CoreGraphics
import CoreText
import CoreVideo
import Foundation

/// The still card apps see while no phone is sending: OpenGarden's green, its mark, and how to start.
enum Card {
    static func draw(into buffer: CVPixelBuffer) {
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        let width = CVPixelBufferGetWidth(buffer), height = CVPixelBufferGetHeight(buffer)
        guard let base = CVPixelBufferGetBaseAddress(buffer),
              let context = CGContext(
                  data: base, width: width, height: height, bitsPerComponent: 8,
                  bytesPerRow: CVPixelBufferGetBytesPerRow(buffer), space: CGColorSpaceCreateDeviceRGB(),
                  bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
              )
        else { return }
        let w = CGFloat(width), h = CGFloat(height), unit = h / 720

        // OpenGarden's green, deep at the foot.
        let colours = [CGColor(srgbRed: 0.10, green: 0.50, blue: 0.27, alpha: 1), CGColor(srgbRed: 0.06, green: 0.30, blue: 0.16, alpha: 1)] as CFArray
        if let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colours, locations: [0, 1]) {
            context.drawLinearGradient(gradient, start: CGPoint(x: 0, y: h), end: CGPoint(x: 0, y: 0), options: [])
        }

        // The mark: three joined dots, as in the menu bar.
        let centre = CGPoint(x: w / 2, y: h * 0.60), size = 120 * unit
        let top = CGPoint(x: centre.x, y: centre.y + size * 0.42)
        let left = CGPoint(x: centre.x - size * 0.42, y: centre.y - size * 0.36)
        let right = CGPoint(x: centre.x + size * 0.42, y: centre.y - size * 0.36)
        context.setStrokeColor(CGColor(gray: 1, alpha: 0.95))
        context.setLineWidth(10 * unit)
        context.setLineCap(.round)
        context.move(to: top); context.addLine(to: left); context.addLine(to: right); context.addLine(to: top)
        context.strokePath()
        context.setFillColor(CGColor(gray: 1, alpha: 1))
        for dot in [top, left, right] { context.fillEllipse(in: CGRect(x: dot.x - 17 * unit, y: dot.y - 17 * unit, width: 34 * unit, height: 34 * unit)) }

        line(context, "OpenGarden Camera", size: 44 * unit, weight: 0.4, y: h * 0.36, width: w, alpha: 1)
        line(context, "Choose a phone in OpenGarden’s menu bar panel to use its camera here.", size: 24 * unit, weight: 0, y: h * 0.29, width: w, alpha: 0.85)
    }

    private static func line(_ context: CGContext, _ text: String, size: CGFloat, weight: CGFloat, y: CGFloat, width: CGFloat, alpha: CGFloat) {
        let traits: [CFString: Any] = [kCTFontWeightTrait: weight]
        let descriptor = CTFontDescriptorCreateWithAttributes([kCTFontFamilyNameAttribute: "Helvetica Neue", kCTFontTraitsAttribute: traits] as CFDictionary)
        let font = CTFontCreateWithFontDescriptor(descriptor, size, nil)
        let attributes: [NSAttributedString.Key: Any] = [
            NSAttributedString.Key(kCTFontAttributeName as String): font,
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): CGColor(gray: 1, alpha: alpha),
        ]
        let shown = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attributes))
        let bounds = CTLineGetBoundsWithOptions(shown, .useOpticalBounds)
        context.textPosition = CGPoint(x: (width - bounds.width) / 2, y: y)
        CTLineDraw(shown, context)
    }
}
