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

/// The garden's colours (ui/Look.kt's Palette), in the light look and the dark.
struct Palette {
    let dark: Bool
    let ground: NSColor
    let card: NSColor
    let text: NSColor
    let quiet: NSColor
    let hairline: NSColor
    let accent: NSColor
    let tint: NSColor
    let danger: NSColor

    static func of(_ appearance: NSAppearance) -> Palette {
        appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light
    }

    static let light = Palette(
        dark: false, ground: rgb(0xF2F2F7), card: rgb(0xFFFFFF), text: rgb(0x111113), quiet: rgb(0x5B5B66),
        hairline: rgb(0xEDEDF2), accent: rgb(0x1A7F45), tint: rgb(0xDCEFE3), danger: rgb(0xB3261E)
    )
    static let dark = Palette(
        dark: true, ground: rgb(0x0B0B0D), card: rgb(0x1C1C1F), text: rgb(0xF4F4F6), quiet: rgb(0xA3A3AE),
        hairline: rgb(0x2B2B30), accent: rgb(0x3DBA6F), tint: rgb(0x14311F), danger: rgb(0xFF8A80)
    )

    private static func rgb(_ value: Int) -> NSColor {
        NSColor(srgbRed: CGFloat((value >> 16) & 0xFF) / 255, green: CGFloat((value >> 8) & 0xFF) / 255, blue: CGFloat(value & 0xFF) / 255, alpha: 1)
    }
}

/// A line of text in the system's font.
final class Label: NSTextField {
    init(size: CGFloat, weight: NSFont.Weight = .regular) {
        super.init(frame: .zero)
        isEditable = false
        isSelectable = false
        isBordered = false
        drawsBackground = false
        font = .systemFont(ofSize: size, weight: weight)
        lineBreakMode = .byTruncatingTail
        maximumNumberOfLines = 1
        cell?.truncatesLastVisibleLine = true
        translatesAutoresizingMaskIntoConstraints = false
    }

    required init?(coder: NSCoder) { fatalError() }

    override func viewDidChangeEffectiveAppearance() {
        super.viewDidChangeEffectiveAppearance()
        if textColor == nil || textColor == Palette.light.text || textColor == Palette.dark.text { textColor = Palette.of(effectiveAppearance).text }
    }
}

/// The sheet's ground.
final class Backdrop: NSView {
    override var wantsUpdateLayer: Bool { true }
    override func updateLayer() { layer?.backgroundColor = Palette.of(effectiveAppearance).ground.cgColor }
    override init(frame: NSRect) { super.init(frame: frame); wantsLayer = true }
    required init?(coder: NSCoder) { fatalError() }
}

/// A card: the devices sit on one, as in the app.
final class Card: NSView {
    override var wantsUpdateLayer: Bool { true }
    override func updateLayer() {
        layer?.backgroundColor = Palette.of(effectiveAppearance).card.cgColor
        layer?.cornerRadius = 14
    }
    override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        translatesAutoresizingMaskIntoConstraints = false
    }
    required init?(coder: NSCoder) { fatalError() }
}

/// The thin line between two rows, starting under the names.
final class Hairline: NSView {
    private let inset: CGFloat
    init(inset: CGFloat) {
        self.inset = inset
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        heightAnchor.constraint(equalToConstant: 1).isActive = true
    }
    required init?(coder: NSCoder) { fatalError() }
    override func draw(_ dirtyRect: NSRect) {
        Palette.of(effectiveAppearance).hairline.setFill()
        NSRect(x: inset, y: 0, width: bounds.width - inset, height: 1).fill()
    }
    override func viewDidMoveToSuperview() {
        super.viewDidMoveToSuperview()
        if let superview { widthAnchor.constraint(equalTo: superview.widthAnchor).isActive = true }
    }
}

/// Words inside the card, with room around them.
final class Padded: NSView {
    init(_ content: NSView) {
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        content.translatesAutoresizingMaskIntoConstraints = false
        addSubview(content)
        NSLayoutConstraint.activate([
            content.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            content.trailingAnchor.constraint(lessThanOrEqualTo: trailingAnchor, constant: -16),
            content.topAnchor.constraint(equalTo: topAnchor, constant: 14),
            content.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -14),
        ])
    }
    required init?(coder: NSCoder) { fatalError() }
}

/**
 * One device: its picture, its name, and how it is ("Connected · Wi-Fi" in the garden's green,
 * or when it was last here). The whole row is the button; it tints under the pointer.
 */
final class DeviceRow: NSView {
    let device: Device
    private let palette: Palette
    private let pressed: () -> Void
    private var hovering = false { didSet { needsDisplay = true } }
    var enabled = true { didSet { needsDisplay = true; alphaValue = enabled || chosen ? 1 : 0.5 } }
    var chosen = false { didSet { needsDisplay = true; alphaValue = enabled || chosen ? 1 : 0.5 } }

    init(device: Device, palette: Palette, pressed: @escaping () -> Void) {
        self.device = device
        self.palette = palette
        self.pressed = pressed
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        heightAnchor.constraint(equalToConstant: 62).isActive = true
        setAccessibilityRole(.button)
        setAccessibilityLabel("Send to \(device.name)")

        let picture = NSImageView()
        picture.image = device.picture.flatMap(NSImage.init(data:))
        picture.imageScaling = .scaleProportionallyUpOrDown
        picture.translatesAutoresizingMaskIntoConstraints = false

        let name = Label(size: 13, weight: .medium)
        name.stringValue = device.name
        name.textColor = palette.text
        let line = Label(size: 11.5)
        line.stringValue = device.here ? device.line : device.line + " · gets it when it’s back"
        line.textColor = device.here ? palette.accent : palette.quiet
        let words = NSStackView(views: [name, line])
        words.orientation = .vertical
        words.alignment = .leading
        words.spacing = 2
        words.translatesAutoresizingMaskIntoConstraints = false

        addSubview(picture)
        addSubview(words)
        NSLayoutConstraint.activate([
            picture.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 14),
            picture.centerYAnchor.constraint(equalTo: centerYAnchor),
            picture.widthAnchor.constraint(equalToConstant: 40),
            picture.heightAnchor.constraint(equalToConstant: 40),
            words.leadingAnchor.constraint(equalTo: picture.trailingAnchor, constant: 12),
            words.trailingAnchor.constraint(lessThanOrEqualTo: trailingAnchor, constant: -14),
            words.centerYAnchor.constraint(equalTo: centerYAnchor),
            name.widthAnchor.constraint(lessThanOrEqualToConstant: 300),
            line.widthAnchor.constraint(lessThanOrEqualToConstant: 300),
        ])
    }

    required init?(coder: NSCoder) { fatalError() }

    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        trackingAreas.forEach(removeTrackingArea)
        addTrackingArea(NSTrackingArea(rect: bounds, options: [.mouseEnteredAndExited, .activeAlways, .inVisibleRect], owner: self))
    }

    override func mouseEntered(with event: NSEvent) { hovering = true }
    override func mouseExited(with event: NSEvent) { hovering = false }
    override func resetCursorRects() { addCursorRect(bounds, cursor: .pointingHand) }

    override func mouseUp(with event: NSEvent) {
        guard enabled, bounds.contains(convert(event.locationInWindow, from: nil)) else { return }
        pressed()
    }

    override func accessibilityPerformPress() -> Bool {
        guard enabled else { return false }
        pressed()
        return true
    }

    override func draw(_ dirtyRect: NSRect) {
        guard chosen || (hovering && enabled) else { return }
        palette.tint.setFill()
        NSBezierPath(roundedRect: bounds.insetBy(dx: 4, dy: 2), xRadius: 10, yRadius: 10).fill()
    }
}
