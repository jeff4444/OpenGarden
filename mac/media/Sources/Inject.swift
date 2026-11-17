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
    /// The window being sent, when it is one: its place is looked up again as it moves, so the
    /// phone's touches and its pointer go where the window is now, not where it was when picked.
    var window: CGWindowID? {
        didSet { placed = .distantPast }
    }
    private var placed = Date.distantPast
    private let source = CGEventSource(stateID: .hidSystemState)
    private var held: CGMouseButton?
    private var lastDown = (at: Date.distantPast, point: CGPoint.zero, clicks: 0)
    private var scrollLeft = (x: 0.0, y: 0.0)
    private var allowed = Permissions.accessibility
    private var checked = Date()
    private(set) var posted = 0
    /// The modifiers the phone holds down now (its latched ⌘, ⌥, ⌃, ⇧), pressed as a keyboard
    /// presses them. Every event that goes in carries exactly these, and when the phone lets go,
    /// they are let go here: a modifier only marked on a key and never pressed and released left
    /// macOS thinking ⌃ was still down, so the person's own clicks came out as right clicks.
    private var mods: CGEventFlags = []

    /// The modifier keys by virtual key, and the flag each is.
    private static let modifierKeys: [UInt16: CGEventFlags] = [
        0x3B: .maskControl, 0x3E: .maskControl, 0x3A: .maskAlternate, 0x3D: .maskAlternate,
        0x38: .maskShift, 0x3C: .maskShift, 0x37: .maskCommand, 0x36: .maskCommand,
    ]
    /// The order a chord's modifiers go down (and the other way up), and the key each is pressed with.
    private static let chordOrder: [(CGEventFlags, UInt16)] = [
        (.maskControl, 0x3B), (.maskAlternate, 0x3A), (.maskShift, 0x38), (.maskCommand, 0x37),
    ]

    init(area: CGRect) {
        self.area = area
    }

    /// The window's place now (at most four times a second): it may have been moved, or its
    /// first place may have been measured a little differently from where macOS puts the pointer.
    private func follow() {
        guard let window, Date().timeIntervalSince(placed) > 0.25 else { return }
        placed = Date()
        guard let info = (CGWindowListCopyWindowInfo(.optionIncludingWindow, window) as? [[String: Any]])?.first,
              let bounds = info[kCGWindowBounds as String] as? NSDictionary,
              let rect = CGRect(dictionaryRepresentation: bounds), rect.width > 0, rect.height > 0 else { return }
        area = rect
    }

    /// One input message from the watcher.
    func handle(_ message: Message) {
        follow()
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

    /// [p] kept inside what is being sent: a trackpad's moves, or a press with no place of its own,
    /// never reach past a picked window (or the display) to whatever else is on this Mac's screen.
    private func inside(_ p: CGPoint) -> CGPoint {
        CGPoint(x: min(max(p.x, area.minX), area.maxX - 1), y: min(max(p.y, area.minY), area.maxY - 1))
    }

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
        // A place of its own (a touch, a click where a finger landed) is already inside; a
        // trackpad's move, and a press with no place, start from the cursor, which may be anywhere.
        var at = point(message) ?? inside(cursor)
        if let dx = message.double("dx"), let dy = message.double("dy") { at = inside(CGPoint(x: cursor.x + dx, y: cursor.y + dy)) }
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
        event.flags = mods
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
        // Scrolls what is under the cursor: with no place of its own, the cursor is first brought
        // inside what is being sent, so it never scrolls something beside a picked window.
        let at = point(message) ?? inside(cursor)
        if at != cursor { post(CGEvent(mouseEventSource: source, mouseType: .mouseMoved, mouseCursorPosition: at, mouseButton: .left)) }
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
        // A modifier key itself (the phone's latched ⌘): held, or let go, as a keyboard's is.
        if let flag = Self.modifierKeys[virtual] {
            if down { mods.insert(flag) } else { mods.remove(flag) }
            flagsChanged(virtual, mods)
            return
        }
        // The chord's own modifiers, beyond those already held: down before its key goes down,
        // up after it comes up.
        let chord = Keys.flags(message.strings("mods")).subtracting(mods)
        if down { press(chord) }
        if let event = CGEvent(keyboardEventSource: source, virtualKey: virtual, keyDown: down) {
            event.flags = mods.union(chord).union(Self.own(virtual))
            post(event)
        }
        if !down { release(chord) }
    }

    /// Presses [flags]' modifier keys, one by one, as the keyboard does.
    private func press(_ flags: CGEventFlags) {
        var now = mods
        for (flag, key) in Self.chordOrder where flags.contains(flag) {
            now.insert(flag)
            flagsChanged(key, now)
        }
    }

    /// Lets [flags]' modifier keys go, the other way round.
    private func release(_ flags: CGEventFlags) {
        var now = mods.union(flags)
        for (flag, key) in Self.chordOrder.reversed() where flags.contains(flag) {
            now.remove(flag)
            flagsChanged(key, now)
        }
    }

    /// The flags a Mac keyboard's own key carries: the arrows are keypad and fn keys, and the keys
    /// above them fn keys. macOS's shortcuts (⌃↑ Mission Control, ⌃→ the next desktop) only match
    /// a key that says so.
    private static func own(_ key: UInt16) -> CGEventFlags {
        switch key {
        case 0x7B, 0x7C, 0x7D, 0x7E: return [.maskNumericPad, .maskSecondaryFn]
        case 0x73, 0x77, 0x74, 0x79, 0x75: return [.maskSecondaryFn] // Home, End, Page Up, Page Down, Forward Delete
        default: return []
        }
    }

    private func flagsChanged(_ key: UInt16, _ flags: CGEventFlags) {
        guard let event = CGEvent(keyboardEventSource: source, virtualKey: key, keyDown: true) else { return }
        event.type = .flagsChanged
        event.flags = flags
        post(event)
    }

    /// The session ended: whatever the phone still held is let go, and any button.
    func releaseAll() {
        if let button = held { self.button(button, down: false, at: cursor) }
        if !mods.isEmpty {
            let was = mods
            mods = []
            release(was)
        }
        // Whatever macOS believes is held from here, nothing is.
        flagsChanged(0x3B, [])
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
        let extra = flags.subtracting(mods)
        press(extra)
        for down in [true, false] {
            guard let event = CGEvent(keyboardEventSource: source, virtualKey: key, keyDown: down) else { continue }
            event.flags = mods.union(extra)
            post(event)
        }
        release(extra)
    }

    private func post(_ event: CGEvent?) {
        guard let event else { return }
        // Pointer events carry exactly what the phone holds, never what macOS last saw.
        if event.type == .mouseMoved || event.type == .leftMouseDragged || event.type == .rightMouseDragged
            || event.type == .otherMouseDragged || event.type == .scrollWheel {
            event.flags = mods
        }
        event.post(tap: .cghidEventTap)
        posted += 1
    }
}
