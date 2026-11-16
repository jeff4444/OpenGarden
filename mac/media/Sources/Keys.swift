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

/// Keys by where they are on the keyboard, both ways: a Mac's virtual key codes (HIToolbox's
/// kVK_*) and the W3C KeyboardEvent codes the session's input track carries ("KeyA", "Enter").
/// By position, not by letter, so the other end's own keyboard layout decides what a key types.
enum Keys {
    static let table: [(UInt16, String)] = [
        (0x00, "KeyA"), (0x0B, "KeyB"), (0x08, "KeyC"), (0x02, "KeyD"), (0x0E, "KeyE"), (0x03, "KeyF"), (0x05, "KeyG"),
        (0x04, "KeyH"), (0x22, "KeyI"), (0x26, "KeyJ"), (0x28, "KeyK"), (0x25, "KeyL"), (0x2E, "KeyM"), (0x2D, "KeyN"),
        (0x1F, "KeyO"), (0x23, "KeyP"), (0x0C, "KeyQ"), (0x0F, "KeyR"), (0x01, "KeyS"), (0x11, "KeyT"), (0x20, "KeyU"),
        (0x09, "KeyV"), (0x0D, "KeyW"), (0x07, "KeyX"), (0x10, "KeyY"), (0x06, "KeyZ"),
        (0x1D, "Digit0"), (0x12, "Digit1"), (0x13, "Digit2"), (0x14, "Digit3"), (0x15, "Digit4"), (0x17, "Digit5"),
        (0x16, "Digit6"), (0x1A, "Digit7"), (0x1C, "Digit8"), (0x19, "Digit9"),
        (0x24, "Enter"), (0x35, "Escape"), (0x33, "Backspace"), (0x30, "Tab"), (0x31, "Space"),
        (0x1B, "Minus"), (0x18, "Equal"), (0x21, "BracketLeft"), (0x1E, "BracketRight"), (0x2A, "Backslash"),
        (0x29, "Semicolon"), (0x27, "Quote"), (0x32, "Backquote"), (0x2B, "Comma"), (0x2F, "Period"), (0x2C, "Slash"),
        (0x0A, "IntlBackslash"), (0x5D, "IntlYen"), (0x5E, "IntlRo"), (0x68, "Lang1"), (0x66, "Lang2"),
        (0x39, "CapsLock"),
        (0x7A, "F1"), (0x78, "F2"), (0x63, "F3"), (0x76, "F4"), (0x60, "F5"), (0x61, "F6"), (0x62, "F7"), (0x64, "F8"),
        (0x65, "F9"), (0x6D, "F10"), (0x67, "F11"), (0x6F, "F12"), (0x69, "F13"), (0x6B, "F14"), (0x71, "F15"),
        (0x6A, "F16"), (0x40, "F17"), (0x4F, "F18"), (0x50, "F19"), (0x5A, "F20"),
        (0x72, "Insert"), (0x73, "Home"), (0x74, "PageUp"), (0x75, "Delete"), (0x77, "End"), (0x79, "PageDown"),
        (0x7B, "ArrowLeft"), (0x7C, "ArrowRight"), (0x7D, "ArrowDown"), (0x7E, "ArrowUp"),
        (0x47, "NumLock"), (0x4B, "NumpadDivide"), (0x43, "NumpadMultiply"), (0x4E, "NumpadSubtract"), (0x45, "NumpadAdd"),
        (0x4C, "NumpadEnter"), (0x41, "NumpadDecimal"), (0x51, "NumpadEqual"),
        (0x52, "Numpad0"), (0x53, "Numpad1"), (0x54, "Numpad2"), (0x55, "Numpad3"), (0x56, "Numpad4"),
        (0x57, "Numpad5"), (0x58, "Numpad6"), (0x59, "Numpad7"), (0x5B, "Numpad8"), (0x5C, "Numpad9"),
        (0x38, "ShiftLeft"), (0x3C, "ShiftRight"), (0x3B, "ControlLeft"), (0x3E, "ControlRight"),
        (0x3A, "AltLeft"), (0x3D, "AltRight"), (0x37, "MetaLeft"), (0x36, "MetaRight"), (0x6E, "ContextMenu"),
        (0x48, "AudioVolumeUp"), (0x49, "AudioVolumeDown"), (0x4A, "AudioVolumeMute"),
    ]

    static let codes: [UInt16: String] = Dictionary(table, uniquingKeysWith: { first, _ in first })
    static let virtualKeys: [String: UInt16] = Dictionary(table.map { ($1, $0) }, uniquingKeysWith: { first, _ in first })

    /// The modifier keys, which flagsChanged reports rather than keyDown.
    static let modifiers: Set<UInt16> = [0x38, 0x3C, 0x3B, 0x3E, 0x3A, 0x3D, 0x37, 0x36, 0x39]

    /// The modifiers held, in the input track's words.
    static func mods(_ flags: NSEvent.ModifierFlags) -> [String] {
        var out: [String] = []
        if flags.contains(.shift) { out.append("shift") }
        if flags.contains(.control) { out.append("ctrl") }
        if flags.contains(.option) { out.append("alt") }
        if flags.contains(.command) { out.append("meta") }
        return out
    }

    static func flags(_ mods: [String]) -> CGEventFlags {
        var flags: CGEventFlags = []
        if mods.contains("shift") { flags.insert(.maskShift) }
        if mods.contains("ctrl") { flags.insert(.maskControl) }
        if mods.contains("alt") { flags.insert(.maskAlternate) }
        if mods.contains("meta") { flags.insert(.maskCommand) }
        return flags
    }
}
