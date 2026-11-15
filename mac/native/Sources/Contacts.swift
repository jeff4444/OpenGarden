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

import Contacts
import Foundation

/// The Contacts app's people, through the Contacts framework, in the order the person sorts them
/// there, with their numbers, addresses and pictures. Nothing is read until the person has allowed
/// it: only "contacts.ask" can bring up macOS's question.
enum AddressBook {
    /// Kept for its change notices, made only once reading is allowed.
    private static var watched: CNContactStore?
    private static var saying = false

    static func register() {
        Bridge.on("contacts.status") { _, answer in answer(["status": status()]) }
        Bridge.on("contacts.ask") { _, answer in
            CNContactStore().requestAccess(for: .contacts) { _, _ in answer(["status": status()]) }
        }
        Pages.on("contacts.all") { _, answer in
            guard status() == "allowed" else {
                answer(["error": "denied"])
                return
            }
            answer(all())
        }
        Pages.on("contacts.photo") { ask, answer in
            guard status() == "allowed" else {
                answer(["error": "denied"])
                return
            }
            let side = max(16, min(1024, Pages.int(ask, "size", 128)))
            guard let id = Pages.string(ask, "item"),
                  let contact = try? CNContactStore().unifiedContact(withIdentifier: id, keysToFetch: [CNContactThumbnailImageDataKey as CNKeyDescriptor, CNContactImageDataKey as CNKeyDescriptor]) else {
                answer(["error": "missing"])
                return
            }
            let bytes = (side <= 160 ? contact.thumbnailImageData : nil) ?? contact.imageData ?? contact.thumbnailImageData
            guard let bytes, let image = Pages.picture(bytes, side: side), let data = Pages.encode(image, side: side, quality: 0.8) else {
                answer(["none": true])
                return
            }
            answer(["data": data.base64EncodedString()])
        }
        Bridge.on("contacts.watch") { _, answer in
            if watched == nil, status() == "allowed" {
                watched = CNContactStore()
                NotificationCenter.default.addObserver(forName: .CNContactStoreDidChange, object: nil, queue: .main) { _ in changedSoon() }
            }
            answer(["watching": watched != nil])
        }
    }

    private static func status() -> String {
        switch CNContactStore.authorizationStatus(for: .contacts) {
        case .authorized: return "allowed"
        case .denied: return "denied"
        case .restricted: return "restricted"
        case .notDetermined: return "unasked"
        @unknown default: return "allowed"
        }
    }

    private static func label(_ raw: String?) -> Any {
        guard let raw, !raw.isEmpty else { return NSNull() }
        return CNLabeledValue<NSString>.localizedString(forLabel: raw)
    }

    /// Everyone, in the person's own order (by first or last name, as set in Contacts).
    private static func all() -> Message {
        let keys: [CNKeyDescriptor] = [
            CNContactFormatter.descriptorForRequiredKeys(for: .fullName),
            CNContactIdentifierKey as CNKeyDescriptor,
            CNContactOrganizationNameKey as CNKeyDescriptor,
            CNContactPhoneNumbersKey as CNKeyDescriptor,
            CNContactEmailAddressesKey as CNKeyDescriptor,
            CNContactImageDataAvailableKey as CNKeyDescriptor,
        ]
        let request = CNContactFetchRequest(keysToFetch: keys)
        request.sortOrder = .userDefault
        request.unifyResults = true
        var people: [Message] = []
        do {
            try CNContactStore().enumerateContacts(with: request) { contact, _ in
                people.append([
                    "id": contact.identifier,
                    "name": CNContactFormatter.string(from: contact, style: .fullName) ?? "",
                    "organization": contact.organizationName,
                    "phones": contact.phoneNumbers.map { ["value": $0.value.stringValue, "label": label($0.label)] },
                    "emails": contact.emailAddresses.map { ["value": $0.value as String, "label": label($0.label)] },
                    "photo": contact.imageDataAvailable,
                ])
            }
        } catch {
            return ["error": "failed"]
        }
        return ["people": people]
    }

    private static func changedSoon() {
        guard !saying else { return }
        saying = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) {
            saying = false
            Bridge.say("contacts.changed")
        }
    }
}
