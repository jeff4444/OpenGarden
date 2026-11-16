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
import ApplicationServices
import IOKit.pwr_mgt

/// What macOS lets this Mac do for live sessions. Both are asked of OpenGarden, the app that
/// started this one, and are checked without asking: macOS only asks the person when the app
/// says so ("permission.ask"), never by surprise.
enum Permissions {
    /// Screen Recording, for showing the whole screen when a phone asks. The sharing picker needs none.
    static var screenRecording: Bool { CGPreflightScreenCaptureAccess() }

    /// Accessibility, for the phone to use the Mac (posting the mouse and keys).
    static var accessibility: Bool { AXIsProcessTrusted() }

    static func ask(_ what: String) -> Bool {
        switch what {
        case "screen": return CGRequestScreenCaptureAccess()
        case "accessibility":
            let prompt = kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String
            return AXIsProcessTrustedWithOptions([prompt: true] as CFDictionary)
        default: return false
        }
    }

    /// System Settings at the right list, where the person switches OpenGarden on.
    static func openSettings(_ what: String) -> Bool {
        guard what == "screen" || what == "accessibility" else { return false }
        let pane = what == "screen" ? "Privacy_ScreenCapture" : "Privacy_Accessibility"
        guard let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?" + pane) else { return false }
        return NSWorkspace.shared.open(url)
    }

    private static var heard: (Bool, Bool)?

    /// Tells the app when either changes (the person switched one on in System Settings).
    static func watch() {
        Timer.scheduledTimer(withTimeInterval: 3, repeats: true) { _ in
            let now = (screenRecording, accessibility)
            if let heard, heard == now { return }
            heard = now
            Bridge.say("status", ["screenRecording": now.0, "accessibility": now.1])
        }
    }
}

/// This Mac's displays, as a phone may ask for one: no permission needed to list them.
enum Displays {
    static func list() -> [Message] {
        NSScreen.screens.compactMap { screen in
            guard let number = screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber else { return nil }
            let id = CGDirectDisplayID(number.uint32Value)
            return ["id": String(id), "name": screen.localizedName, "width": CGDisplayPixelsWide(id), "height": CGDisplayPixelsHigh(id)]
        }
    }

    static var main: CGDirectDisplayID { CGMainDisplayID() }
}

/// Keeps the Mac's screen on while a session shows or sends one, and the process from being
/// slowed down (App Nap, timer coalescing) while any session runs, sound alone too.
enum Awake {
    private static var holders = Set<String>()
    private static var screens = Set<String>()
    private static var assertion: IOPMAssertionID = 0
    private static var activity: NSObjectProtocol?

    /// Main thread. `screen`: it shows or sends a picture, so the screen stays on.
    static func hold(_ who: String, screen: Bool) {
        holders.insert(who)
        if screen { screens.insert(who) }
        if screen && assertion == 0 {
            IOPMAssertionCreateWithName(kIOPMAssertionTypePreventUserIdleDisplaySleep as CFString, IOPMAssertionLevel(kIOPMAssertionLevelOn),
                                        "OpenGarden is showing a live screen" as CFString, &assertion)
        }
        if activity == nil {
            activity = ProcessInfo.processInfo.beginActivity(options: [.userInitiated, .latencyCritical], reason: "A live session")
        }
    }

    static func release(_ who: String) {
        holders.remove(who)
        screens.remove(who)
        if screens.isEmpty && assertion != 0 {
            IOPMAssertionRelease(assertion)
            assertion = 0
        }
        guard holders.isEmpty else { return }
        if let activity { ProcessInfo.processInfo.endActivity(activity) }
        activity = nil
    }
}
