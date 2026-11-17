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
import Foundation
import UserNotifications

/// OpenGarden's notifications: what another device of the garden is doing with this Mac (showing
/// its screen, using its camera, sending it files), so the person here always knows.
///
/// They come from OpenGarden Notices, an app of its own (dev.opengarden.mac.notices) called
/// OpenGarden and with its icon, so they read as OpenGarden's and the person allows them once,
/// for OpenGarden. Not from the app itself: macOS refuses an app that is both an old kind of
/// notification client (NSUserNotificationCenter) and the new kind (UNUserNotificationCenter),
/// and the JVM's menu bar mark (java.awt.TrayIcon) made OpenGarden the old kind as it started.
/// macOS remembers: what is posted in its name stays "not allowed" on a Mac that has run it, even
/// now that the app keeps the mark from registering (AppKit.noOldNotifications). macOS takes
/// them only from a helper signed with a Developer ID (mac/sign.sh), in an app that isn't in a
/// temporary folder: an ad hoc build is "not allowed", and says so. Run outside its app it has no
/// bundle, and UNUserNotificationCenter would end the process; then every command answers why and
/// does nothing.
///
///   `notice.post {key, title, body?, button?, buttonTitle?, quiet?, silent?, thread?}`  shows
///       one, or replaces the one with its key. The first asks the person whether OpenGarden may
///       notify. `button` is "stop" or "show"; `quiet` ones make no sound, show no banner and are
///       grouped together; `silent` ones only make no sound; the others are grouped by `thread`.
///   `notice.remove {key}`       takes it away from Notification Center
///   `notice.allow {provisional?}`  asks now; provisional (for tests) asks nobody and delivers quietly
///   `notice.delivered`          the keys still in Notification Center
///
/// What the person does is the event `notice.answered {key, action}`: "open" (the notification
/// was clicked), "stop", "show", or "dismissed". What goes wrong is `notice.trouble {key, why}`.
enum Notices {
    /// Nil where this process has no app bundle to post in the name of.
    private static let center: UNUserNotificationCenter? = {
        guard Bundle.main.bundleIdentifier != nil, Bundle.main.bundleURL.pathExtension == "app" else { return nil }
        let center = UNUserNotificationCenter.current()
        center.delegate = listener
        return center
    }()
    private static let listener = Listener()
    private static let noBundle = "notifications need OpenGarden Notices.app; this helper isn't inside it"

    private static var asking: UNAuthorizationOptions = [.alert, .sound]
    /// The buttons the notifications have, by id ("stop": "Stop"), and the categories made of them.
    private static var buttons: [String: String] = [:]
    private static var provided = false
    /// Each key's latest post: an answer from the person that comes after it was taken away adds nothing.
    private static var wanted: [String: Int] = [:]
    private static var posts = 0

    static func register() {
        Bridge.on("notice.post") { ask, answer in
            guard let center else {
                Bridge.say("notice.trouble", ["key": ask["key"] as? String ?? "", "why": noBundle])
                return answer(["ok": false, "why": noBundle])
            }
            guard let key = ask["key"] as? String, let title = ask["title"] as? String else {
                return answer(["ok": false, "why": "a notice needs a key and a title"])
            }
            let quiet = ask["quiet"] as? Bool ?? false
            let content = UNMutableNotificationContent()
            content.title = title
            content.body = ask["body"] as? String ?? ""
            content.userInfo = ["key": key, "quiet": quiet]
            // Quiet ones are one group; the others are grouped by the device doing them.
            content.threadIdentifier = quiet ? "quiet" : (ask["thread"] as? String ?? "activity")
            // Silent: it takes the place of one already shown, which rang.
            if !quiet, ask["silent"] as? Bool != true { content.sound = .default }
            if #available(macOS 12.0, *) { content.interruptionLevel = quiet ? .passive : .active }
            if let button = ask["button"] as? String, let words = ask["buttonTitle"] as? String {
                provide(button, words)
                content.categoryIdentifier = "opengarden." + button
            } else {
                provide(nil, nil)
                content.categoryIdentifier = "opengarden.plain"
            }
            posts += 1
            let post = posts
            wanted[key] = post
            // Asked each time: the first time macOS asks the person; after that it answers at once.
            center.requestAuthorization(options: asking) { allowed, error in
                DispatchQueue.main.async {
                    guard wanted[key] == post else { return answer(["ok": false, "why": "taken away before it was allowed"]) }
                    guard allowed else {
                        let why = error.map { "not allowed: \($0.localizedDescription)" } ?? "not allowed in System Settings"
                        Bridge.say("notice.trouble", ["key": key, "why": why])
                        return answer(["ok": false, "why": why])
                    }
                    center.add(UNNotificationRequest(identifier: key, content: content, trigger: nil)) { error in
                        if let error {
                            Bridge.say("notice.trouble", ["key": key, "why": error.localizedDescription])
                            answer(["ok": false, "why": error.localizedDescription])
                        } else {
                            answer([:])
                        }
                    }
                }
            }
        }

        Bridge.on("notice.remove") { ask, answer in
            guard let center else { return answer(["ok": false, "why": noBundle]) }
            guard let key = ask["key"] as? String else { return answer(["ok": false, "why": "no key"]) }
            wanted[key] = nil
            center.removePendingNotificationRequests(withIdentifiers: [key])
            center.removeDeliveredNotifications(withIdentifiers: [key])
            answer([:])
        }

        Bridge.on("notice.allow") { ask, answer in
            guard let center else { return answer(["ok": false, "why": noBundle]) }
            if ask["provisional"] as? Bool == true { asking.insert(.provisional) }
            provide(nil, nil)
            center.requestAuthorization(options: asking) { allowed, error in
                answer(["allowed": allowed, "why": error?.localizedDescription ?? ""])
            }
        }

        Bridge.on("notice.delivered") { _, answer in
            guard let center else { return answer(["ok": false, "why": noBundle]) }
            center.getDeliveredNotifications { delivered in
                answer(["keys": delivered.map { $0.request.identifier }])
            }
        }
    }

    /// Makes sure there is a category with [button] (its [words] on it), and one with none. Each
    /// tells when a notification is closed, so what is over is cleared in the panel too.
    private static func provide(_ button: String?, _ words: String?) {
        if let button, let words {
            if provided, buttons[button] == words { return }
            buttons[button] = words
        } else if provided {
            return
        }
        provided = true
        var categories: Set<UNNotificationCategory> = [
            UNNotificationCategory(identifier: "opengarden.plain", actions: [], intentIdentifiers: [], options: [.customDismissAction]),
        ]
        for (id, words) in buttons {
            let action = UNNotificationAction(identifier: id, title: words, options: [])
            categories.insert(UNNotificationCategory(identifier: "opengarden." + id, actions: [action], intentIdentifiers: [], options: [.customDismissAction]))
        }
        center?.setNotificationCategories(categories)
    }

    /// Hears the person's answers, and shows a notification even while OpenGarden is in front.
    private final class Listener: NSObject, UNUserNotificationCenterDelegate {
        func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                    withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
            let quiet = notification.request.content.userInfo["quiet"] as? Bool ?? false
            if #available(macOS 11.0, *) {
                done(quiet ? [.list] : [.banner, .list, .sound])
            } else {
                done(quiet ? [] : [.alert, .sound])
            }
        }

        func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                    withCompletionHandler done: @escaping () -> Void) {
            let action: String
            switch response.actionIdentifier {
            case UNNotificationDefaultActionIdentifier: action = "open"
            case UNNotificationDismissActionIdentifier: action = "dismissed"
            default: action = response.actionIdentifier
            }
            if action == "open" { Notices.yieldToApp() }
            Bridge.say("notice.answered", ["key": response.notification.request.identifier, "action": action])
            done()
        }
    }

    /// A notification pressed brings this helper to the front, and OpenGarden's panel opens next:
    /// since macOS 14 an app comes forward only when the one in front lets it, so this lets the
    /// app that started it (OpenGarden) have the front.
    static func yieldToApp() {
        guard #available(macOS 14.0, *), let app = NSRunningApplication(processIdentifier: getppid()) else { return }
        NSApplication.shared.yieldActivation(to: app)
    }
}
