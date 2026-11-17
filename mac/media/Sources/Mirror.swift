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
import AVFoundation

/// What the mirror window does with what the person does in it.
protocol MirrorDelegate: AnyObject {
    /// One input message for the source (touch, mouse, scroll, key, text, nav).
    func input(_ name: String, _ fields: Message)
    /// One control message for the source (switch, divert).
    func control(_ name: String, _ fields: Message)
    /// The person closed the window or pressed Stop.
    func stopped()
}

/// A phone's (or a computer's) screen in a window of its own, as drawn in "Mac · A phone's screen
/// in its own window": its name as the title, Sound here; The phone's screen or Apps on this Mac;
/// Back, Home, Recents; Stop; the picture, kept to its shape; and how to use it, underneath.
final class MirrorWindow: NSObject, NSWindowDelegate {
    let window: NSWindow
    let view: MirrorView
    let output = LayerOutput()
    private weak var delegate: MirrorDelegate?
    private let kind: String
    private var format: PictureFormat?
    private let waiting = NSTextField(labelWithString: "Connecting…")
    private let tabs: NSSegmentedControl?
    /// The screen shown now: 0 the phone's own, 1 its apps on a screen of their own here.
    private var tab = 0
    /// A switch was asked for: the waiting words go with the first picture after its new format.
    private var switching = false
    private let sound: NSButton?
    private var stopping = false

    /// Room around the picture: the bar above, the words below, the sides.
    private static let top: CGFloat = 46
    private static let bottom: CGFloat = 34
    private static let side: CGFloat = 16

    /// All open, for the activation policy and the menus.
    private(set) static var open: [MirrorWindow] = []

    init(title: String, kind: String, delegate: MirrorDelegate, sound: Bool?, separate: Bool, control: Bool, via: String?, display: String? = nil) {
        self.kind = kind
        self.delegate = delegate
        view = MirrorView(kind: kind, control: control)
        window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 420, height: 860),
                          styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        window.title = title
        window.isReleasedWhenClosed = false
        window.collectionBehavior.insert(.fullScreenPrimary)
        window.tabbingMode = .disallowed
        window.minSize = NSSize(width: 300, height: 300)
        // No opening and closing animation. AppKit runs a closing window's on a thread of its own,
        // stepped by the display; in OpenGarden (Media started by a menu-bar app) it stalled after
        // its first frames, and the window stayed on screen, slightly enlarged, after the phone had
        // stopped (found with the 6a). A mirror simply appears and goes.
        window.animationBehavior = .none

        // Sound here, on the title bar's right as drawn: off keeps the sound on the phone.
        if let on = sound {
            let toggle = NSButton(checkboxWithTitle: "Sound here", target: nil, action: nil)
            toggle.state = on ? .on : .off
            toggle.toolTip = "Play the sound on this Mac, and quieten it on the phone"
            let holder = NSTitlebarAccessoryViewController()
            let box = NSView(frame: NSRect(x: 0, y: 0, width: 110, height: 28))
            toggle.frame = NSRect(x: 4, y: 4, width: 100, height: 20)
            box.addSubview(toggle)
            holder.view = box
            holder.layoutAttribute = .trailing
            window.addTitlebarAccessoryViewController(holder)
            self.sound = toggle
        } else {
            self.sound = nil
        }

        let phone = kind == "screen"
        // The choice between the phone's own screen and its apps on one of their own here, only
        // where the phone allows the second (its "Let my computers open apps here"): a choice
        // that can't be made isn't shown.
        tab = display == "new" ? 1 : 0
        tabs = phone && (separate || tab == 1)
            ? NSSegmentedControl(labels: ["The phone's screen", "Apps on this Mac"], trackingMode: .selectOne, target: nil, action: nil)
            : nil
        super.init()
        window.delegate = self
        self.sound?.target = self
        self.sound?.action = #selector(soundChanged(_:))

        let bar = NSStackView()
        bar.orientation = .horizontal
        bar.spacing = 6
        bar.alignment = .centerY
        if let tabs {
            tabs.selectedSegment = tab
            tabs.target = self
            tabs.action = #selector(tabChanged(_:))
            tabs.setToolTip("What the phone shows on its own screen", forSegment: 0)
            tabs.setToolTip("Its apps on a screen of their own here, while the phone stays locked", forSegment: 1)
            tabs.controlSize = .regular
            bar.addArrangedSubview(tabs)
            // In a narrow window the buttons stay and the choice of screen steps aside.
            bar.setVisibilityPriority(.detachOnlyIfNecessary, for: tabs)
        }
        let spacer = NSView()
        spacer.setContentHuggingPriority(.init(1), for: .horizontal)
        bar.addArrangedSubview(spacer)
        if phone || kind == "app" {
            if control {
                bar.addArrangedSubview(round("chevron.backward", "Back", #selector(back)))
                bar.addArrangedSubview(round("circle", "Home", #selector(home)))
                bar.addArrangedSubview(round("square", "Recent apps", #selector(recents)))
            }
        }
        let stop = NSButton(title: "Stop", target: self, action: #selector(stopPressed))
        stop.bezelStyle = .push
        stop.toolTip = phone ? "Stop showing the phone" : "Stop showing it"
        bar.addArrangedSubview(stop)

        let hint = NSTextField(labelWithString: Self.hint(kind: kind, control: control))
        hint.font = .systemFont(ofSize: 12)
        hint.textColor = .secondaryLabelColor
        hint.lineBreakMode = .byTruncatingTail
        hint.setContentCompressionResistancePriority(.init(100), for: .horizontal)
        let how = NSTextField(labelWithString: via ?? "")
        how.font = .systemFont(ofSize: 12)
        how.textColor = .secondaryLabelColor
        how.alignment = .right

        waiting.font = .systemFont(ofSize: 14, weight: .medium)
        waiting.textColor = .white
        waiting.alignment = .center

        let content = NSView()
        for part in [bar, view, hint, how] as [NSView] {
            part.translatesAutoresizingMaskIntoConstraints = false
            content.addSubview(part)
        }
        waiting.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(waiting)
        let side = Self.side
        NSLayoutConstraint.activate([
            bar.topAnchor.constraint(equalTo: content.topAnchor, constant: 6),
            bar.leadingAnchor.constraint(equalTo: content.leadingAnchor, constant: side - 4),
            bar.trailingAnchor.constraint(equalTo: content.trailingAnchor, constant: -(side - 4)),
            bar.heightAnchor.constraint(equalToConstant: Self.top - 12),
            view.topAnchor.constraint(equalTo: content.topAnchor, constant: Self.top),
            view.leadingAnchor.constraint(equalTo: content.leadingAnchor, constant: side),
            view.trailingAnchor.constraint(equalTo: content.trailingAnchor, constant: -side),
            view.bottomAnchor.constraint(equalTo: content.bottomAnchor, constant: -Self.bottom),
            hint.leadingAnchor.constraint(equalTo: content.leadingAnchor, constant: side + 2),
            hint.centerYAnchor.constraint(equalTo: content.bottomAnchor, constant: -Self.bottom / 2),
            how.trailingAnchor.constraint(equalTo: content.trailingAnchor, constant: -(side + 2)),
            how.centerYAnchor.constraint(equalTo: hint.centerYAnchor),
            how.leadingAnchor.constraint(greaterThanOrEqualTo: hint.trailingAnchor, constant: 8),
            waiting.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            waiting.centerYAnchor.constraint(equalTo: view.centerYAnchor),
        ])
        window.contentView = content
        view.delegate = delegate
        view.attach(output.layer)
        output.described = { [weak self] format in self?.described(format) }
        output.first = { [weak self] in self?.waiting.isHidden = true }
    }

    private static func hint(kind: String, control: Bool) -> String {
        guard control else { return "Watching only" }
        switch kind {
        case "computer": return "The mouse and keyboard work as on that computer"
        default: return "Click to tap, drag to swipe, right-click for Back"
        }
    }

    private func round(_ symbol: String, _ name: String, _ action: Selector) -> NSButton {
        let image = NSImage(systemSymbolName: symbol, accessibilityDescription: name) ?? NSImage()
        let button = NSButton(image: image, target: self, action: action)
        button.bezelStyle = .circular
        button.toolTip = name
        button.setAccessibilityLabel(name)
        // Round and 30 points across, as drawn.
        button.translatesAutoresizingMaskIntoConstraints = false
        button.widthAnchor.constraint(equalToConstant: 30).isActive = true
        button.heightAnchor.constraint(equalToConstant: 30).isActive = true
        return button
    }

    func show() {
        sizeFor(PictureFormat(width: 1080, height: 2400), keepArea: false)
        window.center()
        MirrorWindow.open.append(self)
        MirrorWindow.policy()
        if hidden { window.alphaValue = 0 }
        window.makeKeyAndOrderFront(nil)
        window.makeFirstResponder(view)
        if !hidden { NSApp.activate() }
    }

    /// For the app's tests: the window is there, ordered and closed as any, but drawn see-through
    /// and never brought forward, so a test run doesn't take over the screen.
    var hidden = false

    /// Something went wrong before the first picture: say so in the window.
    func say(_ words: String) {
        waiting.stringValue = words
        waiting.isHidden = false
    }

    /// Closes without telling the session (it ended at the other end, or the app ended it).
    func close() {
        stopping = true
        window.orderOut(nil)
        window.close()
    }

    @objc private func stopPressed() { window.performClose(nil) }
    @objc func back() { delegate?.input("nav", ["k": "back"]) }
    @objc func home() { delegate?.input("nav", ["k": "home"]) }
    @objc func recents() { delegate?.input("nav", ["k": "recents"]) }

    @objc private func tabChanged(_ sender: NSSegmentedControl) {
        // The one already shown, pressed again: nothing to switch to.
        guard sender.selectedSegment != tab else { return }
        tab = sender.selectedSegment
        // A separate screen made for the Mac, or the phone's own: the same session, switched.
        delegate?.control("switch", ["display": tab == 1 ? "new" : "main"])
        waiting.stringValue = tab == 1 ? "Starting apps on this Mac…" : "Showing the phone's screen…"
        waiting.isHidden = false
        switching = true
        // However the switch goes, the words don't stay over a picture for good.
        let asked = tab
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) { [weak self] in
            guard let self, self.tab == asked, self.switching else { return }
            self.switching = false
            self.waiting.isHidden = true
        }
    }

    @objc private func soundChanged(_ sender: NSButton) {
        delegate?.control("divert", ["on": sender.state == .on])
    }

    func selectTab(_ index: Int) {
        guard let tabs, tabs.isEnabled(forSegment: index), tabs.selectedSegment != index else { return }
        tabs.selectedSegment = index
        tabChanged(tabs)
    }

    func toggleSound() {
        guard let sound else { return }
        sound.state = sound.state == .on ? .off : .on
        soundChanged(sound)
    }

    /// The source described its picture: the window takes its shape.
    private func described(_ format: PictureFormat) {
        let before = self.format
        self.format = format
        view.format = format
        if before != nil, format != before { waiting.isHidden = true }
        // After a switch the source describes its picture again, often the same: the words go
        // with the first picture that follows.
        if switching {
            switching = false
            output.onNextPicture { [weak self] in self?.waiting.isHidden = true }
        }
        if before?.upright.width != format.upright.width || before?.upright.height != format.upright.height {
            sizeFor(format, keepArea: before != nil)
        }
    }

    /// The picture's ratio, width over height, once upright.
    private var ratio: CGFloat {
        guard let format else { return 1080.0 / 2400.0 }
        return CGFloat(format.upright.width) / CGFloat(format.upright.height)
    }

    private func sizeFor(_ format: PictureFormat, keepArea: Bool) {
        guard !window.styleMask.contains(.fullScreen) else { return }
        let screen = window.screen ?? NSScreen.main
        let visible = screen?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
        let scale = window.backingScaleFactor
        let ratio = CGFloat(format.upright.width) / CGFloat(format.upright.height)
        var height: CGFloat
        if keepArea {
            // Turned: about the same area, about the same place.
            let area = view.bounds.width * view.bounds.height
            height = (area / ratio).squareRoot()
        } else {
            // Pixel for pixel where it fits.
            height = CGFloat(format.upright.height) / scale
        }
        height = min(height, visible.height * 0.85 - Self.top - Self.bottom)
        var width = height * ratio
        if width > visible.width * 0.9 - 2 * Self.side {
            width = visible.width * 0.9 - 2 * Self.side
            height = width / ratio
        }
        let content = NSSize(width: width + 2 * Self.side, height: height + Self.top + Self.bottom)
        var frame = window.frameRect(forContentRect: NSRect(origin: .zero, size: content))
        let old = window.frame
        frame.origin = NSPoint(x: old.midX - frame.width / 2, y: old.midY - frame.height / 2)
        frame.origin.x = max(visible.minX, min(frame.origin.x, visible.maxX - frame.width))
        frame.origin.y = max(visible.minY, min(frame.origin.y, visible.maxY - frame.height))
        window.contentMinSize = NSSize(width: max(200, width / 4) + 2 * Self.side, height: max(200, height / 4) + Self.top + Self.bottom)
        // Not animated: in this menu-bar-only app the resize animation could stall (a blocking
        // NSAnimation that never ended), and a window still animating ignored close(), so the
        // mirror stayed open after its session ended.
        window.setFrame(frame, display: true, animate: false)
    }

    // MARK: NSWindowDelegate

    /// Keeps the picture's shape as the window is resized, by whichever side moved more.
    func windowWillResize(_ sender: NSWindow, to frameSize: NSSize) -> NSSize {
        guard !sender.styleMask.contains(.fullScreen) else { return frameSize }
        let chrome = sender.frameRect(forContentRect: NSRect(x: 0, y: 0, width: 100, height: 100)).size
        let extraW = chrome.width - 100 + 2 * Self.side
        let extraH = chrome.height - 100 + Self.top + Self.bottom
        let old = sender.frame.size
        var width = frameSize.width - extraW
        var height = frameSize.height - extraH
        if abs(frameSize.width - old.width) >= abs(frameSize.height - old.height) {
            height = width / ratio
        } else {
            width = height * ratio
        }
        return NSSize(width: width + extraW, height: height + extraH)
    }

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        if !stopping {
            stopping = true
            delegate?.stopped()
        }
        return true
    }

    func windowWillClose(_ notification: Notification) {
        output.close()
        MirrorWindow.open.removeAll { $0 === self }
        // Back to the menu bar only once the window is off the screen, not while it is going.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { MirrorWindow.policy() }
        // And make sure it has gone: if the window server still shows it a moment later, order it
        // out again and say so (media.log), rather than leave a dead mirror on the screen.
        let number = window.windowNumber
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [window] in
            guard MirrorWindow.onScreen(number) else { return }
            Bridge.note("a closed mirror window was still on the screen; ordering it out again")
            window.orderOut(nil)
            window.setIsVisible(false)
        }
    }

    /// Whether the window server shows this app's window `number` (its own windows: no permission needed).
    static func onScreen(_ number: Int) -> Bool {
        windowsOnScreen().contains { $0.number == number }
    }

    /// This app's windows the window server shows now, with their frames.
    static func windowsOnScreen() -> [(number: Int, frame: String)] {
        let pid = ProcessInfo.processInfo.processIdentifier
        let list = (CGWindowListCopyWindowInfo([.optionOnScreenOnly], kCGNullWindowID) as? [[String: Any]]) ?? []
        return list.compactMap { info in
            guard (info[kCGWindowOwnerPID as String] as? Int32) == pid, (info[kCGWindowLayer as String] as? Int) == 0,
                  let number = info[kCGWindowNumber as String] as? Int else { return nil }
            let bounds = info[kCGWindowBounds as String] as? [String: Any] ?? [:]
            return (number, "\(bounds["X"] ?? 0) \(bounds["Y"] ?? 0) \(bounds["Width"] ?? 0) \(bounds["Height"] ?? 0)")
        }
    }

    /// A Dock icon, the app switcher and full screen while a window is open; only the menu bar's
    /// OpenGarden otherwise. The screen stays awake while one shows.
    static func policy() {
        // A test's see-through window doesn't put Media in the Dock.
        if open.allSatisfy(\.hidden) {
            NSApp.setActivationPolicy(.accessory)
            Awake.release("window")
        } else {
            if NSApp.activationPolicy() != .regular { NSApp.setActivationPolicy(.regular) }
            Awake.hold("window", screen: true)
        }
    }

    static func forKey() -> MirrorWindow? { open.first { $0.window.isKeyWindow } ?? open.last }
}

/// The picture, and the mouse, trackpad and keyboard over it. Positions go out as fractions of the
/// picture as the source described it. A phone gets touches (click is tap, drag is swipe, scroll
/// scrolls, right-click is Back); a computer gets the mouse itself.
final class MirrorView: NSView, NSTextInputClient, NSMenuItemValidation {
    weak var delegate: MirrorDelegate?
    let kind: String
    let control: Bool
    var format: PictureFormat? { didSet { needsLayout = true } }
    private var video: CALayer?
    private var touching = false
    /// A trackpad pinch over a phone: two fingers either side of where it began, and how far apart.
    private var pinch: (x: Double, y: Double, half: Double, scale: Double)?
    private var keysDown = Set<UInt16>()
    private var marked = NSMutableAttributedString()

    init(kind: String, control: Bool) {
        self.kind = kind
        self.control = control
        super.init(frame: .zero)
        wantsLayer = true
        layer?.backgroundColor = NSColor.black.cgColor
        layer?.cornerRadius = kind == "screen" ? 18 : 6
        layer?.masksToBounds = true
        addTrackingArea(NSTrackingArea(rect: .zero, options: [.mouseMoved, .activeInKeyWindow, .inVisibleRect], owner: self))
    }

    required init?(coder: NSCoder) { fatalError("not from a file") }

    var computer: Bool { kind == "computer" }

    func attach(_ layer: CALayer) {
        video = layer
        self.layer?.addSublayer(layer)
        needsLayout = true
    }

    /// Where the picture is in the view, upright, kept to its shape.
    private var fit: CGRect {
        guard let format, format.width > 0 else { return bounds }
        let upright = format.upright
        let scale = min(bounds.width / CGFloat(upright.width), bounds.height / CGFloat(upright.height))
        let size = CGSize(width: CGFloat(upright.width) * scale, height: CGFloat(upright.height) * scale)
        return CGRect(x: bounds.midX - size.width / 2, y: bounds.midY - size.height / 2, width: size.width, height: size.height)
    }

    override func layout() {
        super.layout()
        guard let video else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let rect = fit
        let rotation = format?.rotation ?? 0
        video.bounds = rotation % 180 == 0 ? CGRect(origin: .zero, size: rect.size) : CGRect(x: 0, y: 0, width: rect.height, height: rect.width)
        video.position = CGPoint(x: rect.midX, y: rect.midY)
        // Turned clockwise to stand upright, then mirrored left to right if it says so (a front
        // camera), as live.format means it and position(_:) undoes it. Mirrored first, a front
        // camera turned 90 or 270 stood upside down.
        var transform = CGAffineTransform(rotationAngle: -CGFloat(rotation) * .pi / 180)
        if format?.mirrored == true { transform = transform.concatenating(CGAffineTransform(scaleX: -1, y: 1)) }
        video.setAffineTransform(transform)
        CATransaction.commit()
    }

    override var acceptsFirstResponder: Bool { true }

    /// The fraction of the picture under a point, as the source sends it (before turning upright).
    private func position(_ event: NSEvent) -> (x: Double, y: Double) {
        let point = convert(event.locationInWindow, from: nil)
        let rect = fit
        var u = max(0, min(1, (point.x - rect.minX) / max(1, rect.width)))
        // The view counts up from the bottom; the picture from the top.
        let v = max(0, min(1, (rect.maxY - point.y) / max(1, rect.height)))
        if format?.mirrored == true { u = 1 - u }
        switch format?.rotation ?? 0 {
        case 90: return (Double(v), Double(1 - u))
        case 180: return (Double(1 - u), Double(1 - v))
        case 270: return (Double(1 - v), Double(u))
        default: return (Double(u), Double(v))
        }
    }

    private func inside(_ event: NSEvent) -> Bool { fit.contains(convert(event.locationInWindow, from: nil)) }

    private func send(_ name: String, _ fields: Message) {
        guard control else { return }
        delegate?.input(name, fields)
    }

    // MARK: Mouse

    override func mouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        guard inside(event) else { return }
        let at = position(event)
        if computer {
            send("mouse", ["a": "down", "b": "left", "x": at.x, "y": at.y])
        } else {
            touching = true
            send("touch", ["a": "down", "id": 0, "x": at.x, "y": at.y])
        }
    }

    override func mouseDragged(with event: NSEvent) {
        let at = position(event)
        if computer {
            send("mouse", ["a": "move", "x": at.x, "y": at.y])
        } else if touching {
            send("touch", ["a": "move", "id": 0, "x": at.x, "y": at.y])
        }
    }

    override func mouseUp(with event: NSEvent) {
        let at = position(event)
        if computer {
            send("mouse", ["a": "up", "b": "left", "x": at.x, "y": at.y])
        } else if touching {
            touching = false
            send("touch", ["a": "up", "id": 0, "x": at.x, "y": at.y])
        }
    }

    override func mouseMoved(with event: NSEvent) {
        guard computer, inside(event) else { return }
        let at = position(event)
        send("mouse", ["a": "move", "x": at.x, "y": at.y])
    }

    override func rightMouseDown(with event: NSEvent) {
        if computer {
            let at = position(event)
            send("mouse", ["a": "down", "b": "right", "x": at.x, "y": at.y])
        } else {
            send("nav", ["k": "back"])
        }
    }

    override func rightMouseUp(with event: NSEvent) {
        guard computer else { return }
        let at = position(event)
        send("mouse", ["a": "up", "b": "right", "x": at.x, "y": at.y])
    }

    override func rightMouseDragged(with event: NSEvent) { mouseDragged(with: event) }

    /// The trackpad's pinch, on a phone: two fingers either side of the pointer, moving apart or
    /// together as the fingers here do (a map, a photo zoom as under the person's own fingers).
    override func magnify(with event: NSEvent) {
        guard !computer, control else { return }
        switch event.phase {
        case .began:
            guard inside(event), !touching else { return }
            let at = position(event)
            pinch = (at.x, at.y, Self.pinchHalf, 1)
            fingers("down", pinch!)
        case .changed:
            guard var now = pinch else { return }
            now.scale = max(0.15, min(6, now.scale * (1 + Double(event.magnification))))
            pinch = now
            fingers("move", now)
        case .ended, .cancelled:
            guard let last = pinch else { return }
            fingers("up", last)
            pinch = nil
        default:
            break
        }
    }

    /// Both fingers of a pinch: side by side across the picture, kept inside it.
    private func fingers(_ action: String, _ p: (x: Double, y: Double, half: Double, scale: Double)) {
        let half = p.half * p.scale
        for (id, x) in [(0, p.x - half), (1, p.x + half)] {
            send("touch", ["a": action, "id": id, "x": max(0, min(1, x)), "y": p.y])
        }
    }

    private static let pinchHalf = 0.08

    /// The middle button is Home; the side buttons Recents and the notifications, as scrcpy has them.
    override func otherMouseDown(with event: NSEvent) {
        if computer {
            let at = position(event)
            send("mouse", ["a": "down", "b": "middle", "x": at.x, "y": at.y])
            return
        }
        switch event.buttonNumber {
        case 2: send("nav", ["k": "home"])
        case 3: send("nav", ["k": "recents"])
        case 4: send("nav", ["k": "notifications"])
        default: break
        }
    }

    override func otherMouseUp(with event: NSEvent) {
        guard computer else { return }
        let at = position(event)
        send("mouse", ["a": "up", "b": "middle", "x": at.x, "y": at.y])
    }

    /// In lines, as a web page's wheel counts them: dy > 0 scrolls down, dx > 0 scrolls right.
    /// (The Mac's own deltas say which way the content moves, so they are turned round.)
    override func scrollWheel(with event: NSEvent) {
        guard inside(event) else { return }
        let at = position(event)
        let perLine: CGFloat = event.hasPreciseScrollingDeltas ? 10 : 1
        let dy = -event.scrollingDeltaY / perLine
        let dx = -event.scrollingDeltaX / perLine
        guard dx != 0 || dy != 0 else { return }
        send("scroll", ["x": at.x, "y": at.y, "dx": Double(dx), "dy": Double(dy)])
    }

    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { false }

    // MARK: Keys

    /// Typing goes to the other end as keys where it is a key it knows; what only a Mac input
    /// method makes (é, an emoji, Japanese) goes as text.
    override func keyDown(with event: NSEvent) {
        guard control else { return }
        let composing = hasMarkedText() || (event.modifierFlags.contains(.option) && !event.modifierFlags.contains(.command) && !event.modifierFlags.contains(.control) && !computer)
        if !composing, let code = Keys.codes[event.keyCode] {
            keysDown.insert(event.keyCode)
            send("key", ["a": "down", "code": code, "mods": Keys.mods(event.modifierFlags)])
            return
        }
        interpretKeyEvents([event])
    }

    override func keyUp(with event: NSEvent) {
        guard keysDown.remove(event.keyCode) != nil, let code = Keys.codes[event.keyCode] else { return }
        send("key", ["a": "up", "code": code, "mods": Keys.mods(event.modifierFlags)])
    }

    /// A computer gets its modifier keys too, as keys, so ⌘-drag and the like work there.
    override func flagsChanged(with event: NSEvent) {
        guard computer, control, let code = Keys.codes[event.keyCode] else { return }
        let down = !keysDown.contains(event.keyCode)
        if down { keysDown.insert(event.keyCode) } else { keysDown.remove(event.keyCode) }
        send("key", ["a": down ? "down" : "up", "code": code, "mods": Keys.mods(event.modifierFlags)])
    }

    /// A computer gets ⌘-keys itself, all but the few that work this window.
    override func performKeyEquivalent(with event: NSEvent) -> Bool {
        guard computer, control, window?.isKeyWindow == true else { return super.performKeyEquivalent(with: event) }
        let flags = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
        let ours = (flags == .command && ["w", "q", "m"].contains(event.charactersIgnoringModifiers ?? ""))
            || (flags == [.command, .control] && event.charactersIgnoringModifiers == "f")
        if ours { return super.performKeyEquivalent(with: event) }
        guard let code = Keys.codes[event.keyCode] else { return super.performKeyEquivalent(with: event) }
        send("key", ["a": "down", "code": code, "mods": Keys.mods(flags)])
        send("key", ["a": "up", "code": code, "mods": Keys.mods(flags)])
        return true
    }

    // The menus' phone keys (see Menus): ⌘C, ⌘V and the rest go to the phone as Ctrl-C and so on,
    // which with the garden's shared clipboard copy and paste between the two.
    private func ctrl(_ code: String, shift: Bool = false) {
        let mods = shift ? ["ctrl", "shift"] : ["ctrl"]
        send("key", ["a": "down", "code": code, "mods": mods])
        send("key", ["a": "up", "code": code, "mods": mods])
    }

    @objc func copy(_ sender: Any?) { ctrl("KeyC") }
    @objc func cut(_ sender: Any?) { ctrl("KeyX") }
    @objc func paste(_ sender: Any?) { ctrl("KeyV") }
    @objc override func selectAll(_ sender: Any?) { ctrl("KeyA") }
    @objc func undo(_ sender: Any?) { ctrl("KeyZ") }
    @objc func redo(_ sender: Any?) { ctrl("KeyZ", shift: true) }
    @objc func phoneBack(_ sender: Any?) { send("nav", ["k": "back"]) }
    @objc func phoneHome(_ sender: Any?) { send("nav", ["k": "home"]) }
    @objc func phoneRecents(_ sender: Any?) { send("nav", ["k": "recents"]) }
    @objc func phoneNotifications(_ sender: Any?) { send("nav", ["k": "notifications"]) }
    @objc func phoneVolumeUp(_ sender: Any?) { send("nav", ["k": "volume_up"]) }
    @objc func phoneVolumeDown(_ sender: Any?) { send("nav", ["k": "volume_down"]) }
    @objc func phonePower(_ sender: Any?) { send("nav", ["k": "power"]) }

    func validateMenuItem(_ item: NSMenuItem) -> Bool {
        let phoneOnly: Set<Selector> = [#selector(phoneBack), #selector(phoneHome), #selector(phoneRecents), #selector(phoneNotifications),
                                        #selector(phoneVolumeUp), #selector(phoneVolumeDown), #selector(phonePower),
                                        #selector(copy(_:)), #selector(cut(_:)), #selector(paste(_:)), #selector(selectAll(_:)),
                                        #selector(undo(_:)), #selector(redo(_:))]
        if let action = item.action, phoneOnly.contains(action) { return control && !computer }
        return true
    }

    // MARK: NSTextInputClient, for what input methods compose

    func insertText(_ string: Any, replacementRange: NSRange) {
        let text = (string as? NSAttributedString)?.string ?? (string as? String) ?? ""
        marked = NSMutableAttributedString()
        if !text.isEmpty { send("text", ["s": text]) }
    }

    override func doCommand(by selector: Selector) {}

    func setMarkedText(_ string: Any, selectedRange: NSRange, replacementRange: NSRange) {
        marked = NSMutableAttributedString(string: (string as? NSAttributedString)?.string ?? (string as? String) ?? "")
    }

    func unmarkText() { marked = NSMutableAttributedString() }
    func selectedRange() -> NSRange { NSRange(location: NSNotFound, length: 0) }
    func markedRange() -> NSRange { marked.length > 0 ? NSRange(location: 0, length: marked.length) : NSRange(location: NSNotFound, length: 0) }
    func hasMarkedText() -> Bool { marked.length > 0 }
    func attributedSubstring(forProposedRange range: NSRange, actualRange: NSRangePointer?) -> NSAttributedString? { nil }
    func validAttributesForMarkedText() -> [NSAttributedString.Key] { [] }

    func firstRect(forCharacterRange range: NSRange, actualRange: NSRangePointer?) -> NSRect {
        window?.convertToScreen(convert(NSRect(x: bounds.midX, y: bounds.midY, width: 1, height: 20), to: nil)) ?? .zero
    }

    func characterIndex(for point: NSPoint) -> Int { NSNotFound }
}
