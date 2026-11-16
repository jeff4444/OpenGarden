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
import CoreGraphics

/// The phone using this Mac: its touches, mouse, scrolling and keys from the session's input track,
/// posted as if from the Mac's own. macOS drops them silently without Accessibility, so they are
/// only posted when it is given. Nothing reaches the login window or the lock screen.
final class Injector {
    /// Where the picture the phone sees is on this Mac's screens, in points from the top left of the
    /// main display: the display, or the window, being sent.
    var area: CGRect
    private let source = CGEventSource(stateID: .hidSystemState)
    private var held: CGMouseButton?
    private var lastDown = (at: Date.distantPast, point: CGPoint.zero, clicks: 0)
    private var scrollLeft = (x: 0.0, y: 0.0)
    private var allowed = Permissions.accessibility
    private var checked = Date()
    private(set) var posted = 0

    init(area: CGRect) {
        self.area = area
    }

    /// One input message from the watcher.
    func handle(_ message: Message) {
        if Date().timeIntervalSince(checked) > 2 {
            allowed = Permissions.accessibility
            checked = Date()
        }
        guard allowed else { return }
        switch message.string("t") {
        case "touch": touch(message)
        case "mouse": mouse(message)
        case "scroll": scroll(message)
        case "key": key(message)
        case "text": text(message.string("s") ?? "")
        case "nav": nav(message.string("k") ?? "")
        default: break
        }
    }

    private func point(_ message: Message) -> CGPoint? {
        guard let x = message.double("x"), let y = message.double("y") else { return nil }
        return CGPoint(x: area.minX + max(0, min(1, x)) * area.width, y: area.minY + max(0, min(1, y)) * area.height)
    }

    private var cursor: CGPoint { CGEvent(source: nil)?.location ?? .zero }

    /// A finger is the left button: down, moved (dragging), up.
    private func touch(_ message: Message) {
        guard let at = point(message) else { return }
        switch message.string("a") {
        case "down": button(.left, down: true, at: at)
        case "move": post(CGEvent(mouseEventSource: source, mouseType: .leftMouseDragged, mouseCursorPosition: at, mouseButton: .left))
        case "up", "cancel": button(.left, down: false, at: at)
        default: break
        }
    }

    private func mouse(_ message: Message) {
        var at = point(message) ?? cursor
        if let dx = message.double("dx"), let dy = message.double("dy") { at = CGPoint(x: cursor.x + dx, y: cursor.y + dy) }
        let which: CGMouseButton = message.string("b") == "right" ? .right : message.string("b") == "middle" ? .center : .left
        switch message.string("a") {
        case "down": button(which, down: true, at: at)
        case "up": button(which, down: false, at: at)
        default:
            let type: CGEventType
            switch held {
            case .left?: type = .leftMouseDragged
            case .right?: type = .rightMouseDragged
            case .center?: type = .otherMouseDragged
            default: type = .mouseMoved
            }
            post(CGEvent(mouseEventSource: source, mouseType: type, mouseCursorPosition: at, mouseButton: held ?? .left))
        }
    }

    private func button(_ which: CGMouseButton, down: Bool, at: CGPoint) {
        let type: CGEventType
        switch (which, down) {
        case (.left, true): type = .leftMouseDown
        case (.left, false): type = .leftMouseUp
        case (.right, true): type = .rightMouseDown
        case (.right, false): type = .rightMouseUp
        case (_, true): type = .otherMouseDown
        default: type = .otherMouseUp
        }
        guard let event = CGEvent(mouseEventSource: source, mouseType: type, mouseCursorPosition: at, mouseButton: which) else { return }
        // Two presses close together in time and place are a double click, as the Mac counts them.
        if down {
            let near = hypot(at.x - lastDown.point.x, at.y - lastDown.point.y) < 6
            let clicks = near && Date().timeIntervalSince(lastDown.at) < NSEvent.doubleClickInterval ? lastDown.clicks + 1 : 1
            lastDown = (Date(), at, clicks)
            held = which
        } else {
            held = nil
        }
        event.setIntegerValueField(.mouseEventClickState, value: Int64(lastDown.clicks))
        post(event)
    }

    /// Lines, fractions allowed: kept until they add up to a whole pixel step.
    private func scroll(_ message: Message) {
        if let at = point(message) { post(CGEvent(mouseEventSource: source, mouseType: .mouseMoved, mouseCursorPosition: at, mouseButton: .left)) }
        let pixelsPerLine = 12.0
        scrollLeft.y += (message.double("dy") ?? 0) * pixelsPerLine
        scrollLeft.x += (message.double("dx") ?? 0) * pixelsPerLine
        let y = Int32(scrollLeft.y.rounded(.towardZero))
        let x = Int32(scrollLeft.x.rounded(.towardZero))
        guard x != 0 || y != 0 else { return }
        scrollLeft.y -= Double(y)
        scrollLeft.x -= Double(x)
        // dy > 0 scrolls down and dx > 0 right, as a web page's wheel; the Mac's wheel counts the other way.
        post(CGEvent(scrollWheelEvent2Source: source, units: .pixel, wheelCount: 2, wheel1: -y, wheel2: -x, wheel3: 0))
    }

    private func key(_ message: Message) {
        guard let code = message.string("code"), let virtual = Keys.virtualKeys[code] else { return }
        let down = message.string("a") != "up"
        guard let event = CGEvent(keyboardEventSource: source, virtualKey: virtual, keyDown: down) else { return }
        event.flags = Keys.flags(message.strings("mods"))
        post(event)
    }

    /// Typed text as one piece, whatever the Mac's keyboard layout.
    private func text(_ text: String) {
        let units = Array(text.utf16)
        var at = 0
        while at < units.count {
            let piece = Array(units[at..<min(units.count, at + 20)])
            at += piece.count
            for down in [true, false] {
                guard let event = CGEvent(keyboardEventSource: source, virtualKey: 0, keyDown: down) else { continue }
                piece.withUnsafeBufferPointer { event.keyboardSetUnicodeString(stringLength: piece.count, unicodeString: $0.baseAddress) }
                post(event)
            }
        }
    }

    /// A phone's own keys, on a Mac: Back is the browser's and Finder's back.
    private func nav(_ key: String) {
        switch key {
        case "back": chord(0x21, [.maskCommand]) // ⌘[
        case "home": chord(0x04, [.maskCommand, .maskAlternate]) // ⌘⌥H, hide the others
        case "recents": chord(0x30, [.maskCommand]) // ⌘Tab
        case "volume_up": chord(0x48, [])
        case "volume_down": chord(0x49, [])
        default: break
        }
    }

    private func chord(_ key: UInt16, _ flags: CGEventFlags) {
        for down in [true, false] {
            guard let event = CGEvent(keyboardEventSource: source, virtualKey: key, keyDown: down) else { continue }
            event.flags = flags
            post(event)
        }
    }

    private func post(_ event: CGEvent?) {
        guard let event else { return }
        event.post(tap: .cghidEventTap)
        posted += 1
    }
}
