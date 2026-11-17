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

/**
 * OpenGarden in the Share menu: the garden's devices that take files, each with its picture and
 * whether it is here, and one click sends what was shared to it. The app does the sending (its
 * transfers, the same as a device's page), so the sheet closes as soon as the app has the files;
 * a device that is away gets them when it's back.
 */
@objc(ShareViewController)
final class ShareViewController: NSViewController {
    private let width: CGFloat = 400
    private let work = DispatchQueue(label: "dev.opengarden.share")

    private var shared: [Shared] = []
    private var leftOut = 0
    private var devices: [Device] = []
    private var sending = false

    private let titleLabel = Label(size: 15, weight: .semibold)
    private let whatLabel = Label(size: 12)
    private let list = NSStackView()
    private let status = Label(size: 12)
    private let bar = NSProgressIndicator()
    private let action = NSButton()
    private let cancel = NSButton()

    private var palette: Palette { Palette.of(view.effectiveAppearance) }

    override func loadView() {
        let root = Backdrop()
        root.translatesAutoresizingMaskIntoConstraints = false

        titleLabel.stringValue = "Send with OpenGarden"
        whatLabel.stringValue = "Getting it ready…"

        let mark = NSImageView()
        mark.image = Bundle.main.image(forResource: "OpenGarden") ?? NSApp.applicationIconImage
        mark.imageScaling = .scaleProportionallyUpOrDown
        mark.translatesAutoresizingMaskIntoConstraints = false
        mark.widthAnchor.constraint(equalToConstant: 36).isActive = true
        mark.heightAnchor.constraint(equalToConstant: 36).isActive = true

        let heading = NSStackView(views: [titleLabel, whatLabel])
        heading.orientation = .vertical
        heading.alignment = .leading
        heading.spacing = 1
        let top = NSStackView(views: [mark, heading])
        top.orientation = .horizontal
        top.alignment = .centerY
        top.spacing = 10

        list.orientation = .vertical
        list.alignment = .leading
        list.spacing = 0
        list.translatesAutoresizingMaskIntoConstraints = false
        let card = Card()
        card.addSubview(list)
        NSLayoutConstraint.activate([
            list.leadingAnchor.constraint(equalTo: card.leadingAnchor),
            list.trailingAnchor.constraint(equalTo: card.trailingAnchor),
            list.topAnchor.constraint(equalTo: card.topAnchor, constant: 4),
            list.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -4),
        ])

        status.maximumNumberOfLines = 3
        status.lineBreakMode = .byWordWrapping
        status.isHidden = true
        bar.isIndeterminate = false
        bar.minValue = 0
        bar.maxValue = 1
        bar.style = .bar
        bar.controlSize = .small
        bar.isHidden = true

        action.bezelStyle = .rounded
        action.isHidden = true
        action.target = self
        action.action = #selector(openApp)
        cancel.title = "Cancel"
        cancel.bezelStyle = .rounded
        cancel.keyEquivalent = "\u{1b}"
        cancel.target = self
        cancel.action = #selector(close)
        let spacer = NSView()
        spacer.setContentHuggingPriority(.defaultLow, for: .horizontal)
        let buttons = NSStackView(views: [action, spacer, cancel])
        buttons.orientation = .horizontal

        let column = NSStackView(views: [top, card, status, bar, buttons])
        column.orientation = .vertical
        column.alignment = .leading
        column.spacing = 14
        column.edgeInsets = NSEdgeInsets(top: 20, left: 20, bottom: 18, right: 20)
        column.translatesAutoresizingMaskIntoConstraints = false
        root.addSubview(column)
        NSLayoutConstraint.activate([
            root.widthAnchor.constraint(equalToConstant: width),
            column.leadingAnchor.constraint(equalTo: root.leadingAnchor),
            column.trailingAnchor.constraint(equalTo: root.trailingAnchor),
            column.topAnchor.constraint(equalTo: root.topAnchor),
            column.bottomAnchor.constraint(equalTo: root.bottomAnchor),
            card.widthAnchor.constraint(equalTo: column.widthAnchor, constant: -40),
            list.widthAnchor.constraint(equalTo: card.widthAnchor),
            status.widthAnchor.constraint(equalTo: column.widthAnchor, constant: -40),
            bar.widthAnchor.constraint(equalTo: column.widthAnchor, constant: -40),
            buttons.widthAnchor.constraint(equalTo: column.widthAnchor, constant: -40),
        ])
        view = root
        showWaiting("Finding your garden…")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        let items = (extensionContext?.inputItems as? [NSExtensionItem]) ?? []
        Items.load(items) { [weak self] files, leftOut in
            guard let self else { return }
            self.shared = files
            self.leftOut = leftOut
            self.whatLabel.stringValue = Words.what(files)
            if files.isEmpty {
                self.showWords(leftOut > 0 ? "Folders can’t be sent yet. Choose the files inside." : "There’s nothing here OpenGarden can send.")
                return
            }
            self.ask()
        }
    }

    /// Asks the app for the devices.
    private func ask() {
        let dark = palette.dark
        work.async { [weak self] in
            let result = Result { () -> (Bool, [Device], String?) in
                let link = try Link.open()
                let answer = try link.devices(dark: dark)
                return (answer.inGarden, answer.devices, answer.choose)
            }
            DispatchQueue.main.async { self?.heard(result) }
        }
    }

    private func heard(_ result: Result<(Bool, [Device], String?), Error>) {
        switch result {
        case .success(let (inGarden, devices, choose)):
            self.devices = devices
            if !inGarden {
                showWords("This Mac isn’t in a garden yet. Open OpenGarden to start one or join yours.", button: "Open OpenGarden")
            } else if devices.isEmpty {
                showWords("No device in your garden takes files yet. Add a phone or a computer in OpenGarden.", button: "Open OpenGarden")
            } else {
                showDevices()
                // A test run chose a device: as a click on it would, after a picture of the sheet.
                if let choose, let device = devices.first(where: { $0.id == choose }) {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { [weak self] in
                        self?.snapshot("devices")
                        self?.send(to: device)
                    }
                }
            }
        case .failure(let error):
            let trouble = error as? Trouble ?? Trouble(words: "OpenGarden didn’t answer. Open it, then share again.")
            showWords(trouble.words, button: trouble.notRunning ? "Open OpenGarden" : nil)
        }
    }

    private func showDevices() {
        clearList()
        for (index, device) in devices.enumerated() {
            if index > 0 { list.addArrangedSubview(Hairline(inset: 66)) }
            let row = DeviceRow(device: device, palette: palette) { [weak self] in self?.send(to: device) }
            list.addArrangedSubview(row)
            row.widthAnchor.constraint(equalTo: list.widthAnchor).isActive = true
        }
        if leftOut > 0 {
            status.stringValue = leftOut == 1 ? "A folder is left out: OpenGarden sends files." : "\(leftOut) folders are left out: OpenGarden sends files."
            status.textColor = palette.quiet
            status.isHidden = false
        } else {
            status.isHidden = true
        }
        fit()
    }

    private func send(to device: Device) {
        guard !sending else { return }
        sending = true
        for case let row as DeviceRow in list.arrangedSubviews { row.enabled = false; row.chosen = row.device.id == device.id }
        status.stringValue = "Handing \(shared.count == 1 ? "it" : "them") to OpenGarden…"
        status.textColor = palette.quiet
        status.isHidden = false
        let total = shared.reduce(Int64(0)) { $0 + $1.size }
        // A small file goes in a blink: the bar only shows for something that takes a while.
        bar.isHidden = total < 8 * 1024 * 1024
        bar.doubleValue = 0
        fit()
        let files = shared
        work.async { [weak self] in
            let result = Result { () -> (Bool, String) in
                let link = try Link.open()
                return try link.send(to: device.id, files: files) { done in
                    DispatchQueue.main.async { self?.bar.doubleValue = done }
                }
            }
            DispatchQueue.main.async { self?.sent(result, to: device) }
        }
    }

    private func sent(_ result: Result<(Bool, String), Error>, to device: Device) {
        bar.isHidden = true
        switch result {
        case .success(let (ok, words)):
            status.stringValue = words.isEmpty ? (ok ? "Sending to \(device.name)." : "It couldn’t be sent.") : words
            status.textColor = ok ? palette.accent : palette.danger
            fit()
            if ok {
                // The sheet grows for the words first.
                if testing { DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in self?.snapshot("sent") } }
                // Long enough to read; longer when it waits for a device that is away.
                DispatchQueue.main.asyncAfter(deadline: .now() + (device.here ? 0.9 : 2.2)) { [weak self] in self?.finish() }
                return
            }
        case .failure(let error):
            status.stringValue = (error as? Trouble)?.words ?? "It couldn’t be sent. Share it again."
            status.textColor = palette.danger
            fit()
        }
        sending = false
        for case let row as DeviceRow in list.arrangedSubviews { row.enabled = true; row.chosen = false }
    }

    private func showWaiting(_ words: String) {
        clearList()
        let waiting = Label(size: 13)
        waiting.stringValue = words
        waiting.textColor = palette.quiet
        list.addArrangedSubview(Padded(waiting))
        fit()
    }

    private func showWords(_ words: String, button: String? = nil) {
        clearList()
        let label = Label(size: 13)
        label.stringValue = words
        label.maximumNumberOfLines = 4
        label.lineBreakMode = .byWordWrapping
        label.preferredMaxLayoutWidth = width - 72
        list.addArrangedSubview(Padded(label))
        action.title = button ?? ""
        action.isHidden = button == nil
        fit()
    }

    private func clearList() {
        for view in list.arrangedSubviews { list.removeArrangedSubview(view); view.removeFromSuperview() }
    }

    private func fit() {
        view.layoutSubtreeIfNeeded()
        preferredContentSize = NSSize(width: width, height: view.fittingSize.height)
    }

    /// Opens OpenGarden (the app this extension is inside), then asks again once it is up.
    @objc private func openApp() {
        let app = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let configuration = NSWorkspace.OpenConfiguration()
        configuration.activates = false
        NSWorkspace.shared.openApplication(at: app, configuration: configuration) { _, _ in }
        action.isHidden = true
        showWaiting("Opening OpenGarden…")
        retry(times: 30)
    }

    private func retry(times: Int) {
        work.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            let result = Result { () -> (Bool, [Device], String?) in
                let link = try Link.open()
                let answer = try link.devices(dark: false)
                return (answer.inGarden, answer.devices, answer.choose)
            }
            DispatchQueue.main.async {
                guard let self else { return }
                if case .failure(let error) = result, (error as? Trouble)?.notRunning == true, times > 0 {
                    self.retry(times: times - 1)
                } else {
                    // Asked again for pictures in this look.
                    if case .success = result { self.ask() } else { self.heard(result) }
                }
            }
        }
    }

    /// Whether a test run is choosing (the app said which device): then pictures of the sheet go to the app.
    private var testing = false

    /// Tests only: the sheet as it looks now, handed to the app, which keeps it in a test run.
    private func snapshot(_ name: String) {
        testing = true
        view.layoutSubtreeIfNeeded()
        guard let rep = view.bitmapImageRepForCachingDisplay(in: view.bounds) else { return }
        view.cacheDisplay(in: view.bounds, to: rep)
        guard let png = rep.representation(using: .png, properties: [:]) else { return }
        work.async { try? Link.open().snapshot(png, name: name) }
    }

    @objc private func close() {
        extensionContext?.cancelRequest(withError: NSError(domain: NSCocoaErrorDomain, code: NSUserCancelledError))
    }

    private func finish() {
        extensionContext?.completeRequest(returningItems: nil, completionHandler: nil)
    }
}

/// The words the sheet says.
enum Words {
    static func what(_ files: [Shared]) -> String {
        if files.count == 1 { return files[0].name }
        let pictures = ["jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "dng", "mp4", "mov", "m4v", "3gp", "webm"]
        let all = files.allSatisfy { pictures.contains(($0.name as NSString).pathExtension.lowercased()) }
        return "\(files.count) \(all ? "photos" : "files")"
    }
}
