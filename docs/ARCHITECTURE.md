# Architecture

## The idea

A **garden** is one person's set of devices: Android phones, Macs, Windows PCs and earbuds. Each device runs
the same OpenGarden app (earbuds can't, so a device that knows them speaks for them). Joining is
one scan, and from then on every device knows every other device and what it can do. Features
such as hand-off and the shared clipboard are built on that, so a new feature never needs its own
pairing, its own connection or its own settings screen.

## One codebase, not two apps in a folder

The two projects this replaces each had their own pairing, their own connection, their own
storage and their own setup, and the rules that both ends had to agree on were written twice
(Swift and Java for the clipboard, Swift and Kotlin for hand-off). OpenGarden has one of each:

| Layer | Where | What it holds |
|---|---|---|
| **Core** | `core/` (Kotlin, no platform code) | The garden key and what is derived from it; the device list and how members keep it the same; the encrypted link; pairing codes; beacons; and each feature's rules (when earbuds move, which clipboard copy wins) |
| **Platform** | `android/`, `mac/`, `windows/` | What differs: Bluetooth, sound, the clipboard itself, files, start at login, the network |
| **Desktop** | `desktop/` (Kotlin and Compose) | What the Mac app and the Windows app share: the window and its panes, the panel from the menu bar or notification area, and the workings around each one's native layer |
| **Screens** | `ui/` (Compose, no platform code) | The garden, a device's page, adding a device and the setup path, written once and compiled for each app. Each platform passes in what only it has: pictures of devices, the camera view, the font |

A rule changes in one place and both apps get it. The core is tested on its own, with no devices.

## Core

- **`GardenKey`**: 32 random bytes, made by the first device. Holding it is what makes a device a
  member. It is never used directly: a separate key is derived for each purpose (links, beacons).
- **`Identity`**: each device's own key pair, made on it and never handed over. Its public half is
  in the device's record, and every link proves it, so a device can't speak as another.
- **`GardenKeys`**: the garden's keys as one device holds them. When a phone, a Mac or a PC is taken
  out, the members move to a new key it doesn't have; each key lists the devices it is for, so a
  member that was away comes back on its older key and is handed the new one, and the removed
  device can't. Until every device has an identity (all have updated) the garden keeps its first.
- **`Registry`**: the list of devices, kept the same on every member with nobody in charge. Each
  record carries when it changed and by whom; the later change wins. Members describe themselves;
  earbuds are added by whichever member is paired with them, together with what the others need to
  recognise them (for AirPods, the keys that make their broadcasts readable).
- **`SecureChannel`**: an encrypted, authenticated conversation over any pair of byte streams.
  Frames are numbered by channel, one channel per feature, so features share a connection without
  knowing of each other.
- **`Invite` / `JoinRequest`**: the two codes a screen can show so a device joins with one scan,
  **`Join`** for letting in a device that showed a request, and **`Qr`** to turn a code into
  squares for a screen to draw.
- **`Garden`**: one device's garden, saved and opened again: its keys, which device this is and its
  identity, the list. In `garden.json`, with the identity and the keys also in `garden-keys.json`,
  which an older version given the device never rewrites.
- **`Member`**: one device's whole part in its garden while the app runs: it keeps the garden on
  disk, runs the node, joins, lets others in, removes, leaves, and says what there is to show.
  Each app holds one and gives it a small `Platform` (where to keep the garden, how the device
  describes itself, whether the network is allowed, finding other members).
- **`Node`**: this device's place in the network. It listens, connects, keeps one link to each
  member, keeps the device list the same over every link, and carries each feature's frames. It
  uses plain sockets, so the phone and the Mac run the same code.
- **`Beacon`**: one-way Bluetooth LE signals for things that can't wait for a connection.
- **`Handoff`, `Clipboard`**: each feature's rules, as plain functions over what a device can see.

## Getting from one device to another

Features send messages; they don't know how they travel. Underneath, a pair of devices is linked
by the best way available:

1. **Wi-Fi**, when both are on the same network: found by Bonjour/mDNS, one TCP connection.
   Fast enough for images and files.
2. **Bluetooth**, when they aren't: a Bluetooth LE channel between the phone and the Mac. Slower,
   fine for text and small things; large files wait for Wi-Fi or are sent slowly, as the feature decides.
3. **Beacons**, with no connection at all, for the few things where a quarter of a second matters.

The same `SecureChannel` runs over 1 and 2, so nothing above it changes when the link does.

## The phone

The phone app is LibrePods' app, kept for what it does well (AirPods and Pixel Buds, their
screens, the overlays) and extended to show the whole garden. Two things ordinary Android apps
can't do are done by a small **helper** that runs as the phone's shell user, started by the app
itself through the phone's own Wireless debugging (ClipBridge's technique, no computer needed):

- reading the clipboard in the background, for the shared clipboard;
- creating the virtual head tracker for system-wide spatial audio (today this needs Shizuku;
  the helper replaces it);
- making the AirPods' own high-quality mic the phone's microphone for other apps. The AirPods
  stream it over the control link the app already holds (AAC-ELD, 64 kHz mono) while the music
  keeps playing; the app decodes it and the helper, which may change where recordings come from,
  plays it into an audio-policy mix that takes the mic's place. Apps that pick a mic themselves
  (Recorder) and calls are left alone.

## The Mac

The Mac app (`mac/`) is Kotlin and Compose too. It uses the core as it is and compiles the
shared screens for the desktop, adding the layouts only a window needs (a sidebar, tiles). What
only macOS can do is in a thin native layer with no decisions in it: connect and release
Bluetooth devices, read the AirPods' broadcasts, watch and set the sound output, read and write
the pasteboard, find other devices on the network, start at login. The Kotlin side asks; the
native side does and reports.

That layer is `mac/native`: a small Swift program the app starts and speaks to in lines of
JSON (`desktop/.../Native.kt` is the app's side, shared with the Windows app). It does the
pasteboard, Bonjour (announcing this Mac and finding other members), and for hand-off the
AirPods' connection and broadcasts, the sound
output, pausing, and beacons. A few one-off questions (the Mac's name, model and picture)
are still asked of macOS's command-line tools from `MacPlatform`.

Live sessions (a phone's screen in a window, an app's sound, this Mac's screen on a phone) have
a Swift program of their own, `mac/media`: OpenGarden Media, an app nested inside OpenGarden.app
(Contents/Helpers) so a mirror window gets a Dock icon and full screen while it is open. The app
starts it the same way and speaks the same JSON lines (`MacLive` is its side, the Mac's
`LiveHost`); Media opens each session's own encrypted connection itself, decodes and shows with
VideoToolbox, captures with ScreenCaptureKit, so no picture passes through the JVM. A decoder's
trouble there never stalls the clipboard or the pages. `OpenGarden Media --self-test` checks it
against PROTOCOL.md and docs/live-vectors.json.

The notifications of what other devices do with this Mac come from a third, `mac/notices`:
OpenGarden Notices, also nested in Contents/Helpers, called OpenGarden and with its icon but
with a bundle id of its own, `dev.opengarden.mac.notices`. macOS won't take them in the app's own
name: the JVM's menu bar mark (`java.awt.TrayIcon`) registered the app as an old-style
notification client, and macOS goes on refusing the new kind for it. (The app now keeps the
mark from registering, `AppKit.noOldNotifications`, so it no longer asks a question of its own
at first start or shows up twice in System Settings.) `MacNotices` starts Notices with the
first notification and speaks the same JSON lines; Stop, Show in Finder and a press on a
notification come back the same way.

`./gradlew :mac:run` runs it; `./gradlew :mac:snapshots` draws every screen to a picture without
opening a window, to hold up against the design; `mac/bundle.sh install` builds OpenGarden.app
and puts it in ~/Applications.

## The computers share one app

The window, its panes, the panel, the shared clipboard's and hand-off's workings, and the app's
start (`desktopApp`) are in `desktop/`, the same for a Mac and a PC. Each app gives it a `Host`:
what it calls itself ("this Mac", "this PC"), where the window's own buttons are, its mark for
the menu bar or the notification area, how it opens at login, and how to start its native layer.
Both native layers take the same commands, so `Native`, `DesktopClipboard` and `DesktopHandoff`
don't know which they speak to.

## The PC

The Windows app (`windows/`) is the shared desktop app with a `WindowsHost` and a
`WindowsPlatform`. Its native layer, `windows/native`, is C++ (C++/WinRT and Win32) built with
Visual Studio's compiler: the clipboard, mDNS through Windows' own DNS-SD, the AirPods'
broadcasts and the beacons (Bluetooth LE), connecting and releasing the AirPods through the
Bluetooth audio driver, the sound output, what is playing, pausing, and idle time. A PC is its
own kind of device (`PC`): it isn't a Mac, and Apple doesn't move AirPods between a PC and a Mac.
See [WINDOWS.md](WINDOWS.md).

## Testing without a second device

`tools/peer` is a garden member that runs in a terminal, on the same core as the apps. It can
start a garden and show its code as a picture, join one from a screenshot of a phone's code, or
show a join request the way a new Mac would; then it links and prints the device list as it
changes. Pointed at the Android emulator (whose camera scene can show a picture on a wall), it
exercises starting, joining both ways, linking, removing and leaving against the real phone app.

```sh
./gradlew :tools:peer:installDist
tools/peer/build/install/peer/bin/peer            # prints what it can do
```

## What a new feature needs

1. Its rules in `core`, with tests.
2. A channel number, and the messages it sends on it.
3. On each platform, the few things it needs from the system.
4. Its settings on the device pages that already exist.

It gets the device list, pairing, encryption, Wi-Fi and Bluetooth for free.

## Privacy

- No accounts, no servers, no analytics. The phone app has the INTERNET permission because
  Android has no narrower one for the local network; it only ever connects to devices in the garden
  and to the phone's own debugging service.
- Whoever can see a pairing code can join, so codes are shown only while pairing.
- A device taken out of the garden is shut out for good, even if it kept the garden key: the others
  move to a new key, and every link proves which device it is (see PROTOCOL.md, "Keys"). Someone
  who recorded links while holding the key can't read them either. Device pages, and whatever is
  built after them, travel only between devices that have proven who they are.
- Logs never contain clipboard contents or keys.
