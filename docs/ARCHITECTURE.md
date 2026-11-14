# Architecture

## The idea

A **garden** is one person's set of devices: Android phones, Macs and earbuds. Each device runs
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
| **Platform** | `android/`, `mac/` | What differs: Bluetooth, sound, the clipboard itself, files, start at login, the network |
| **Screens** | Compose on both | One design language; shared components where the screens are the same |

A rule changes in one place and both apps get it. The core is tested on its own, with no devices.

## Core

- **`GardenKey`**: 32 random bytes, made by the first device. Holding it is what makes a device a
  member. It is never used directly: a separate key is derived for each purpose (links, beacons).
- **`Registry`**: the list of devices, kept the same on every member with nobody in charge. Each
  record carries when it changed and by whom; the later change wins. Members describe themselves;
  earbuds are added by whichever member is paired with them, together with what the others need to
  recognise them (for AirPods, the keys that make their broadcasts readable).
- **`SecureChannel`**: an encrypted, authenticated conversation over any pair of byte streams.
  Frames are numbered by channel, one channel per feature, so features share a connection without
  knowing of each other.
- **`Invite` / `JoinRequest`**: the two codes a screen can show so a device joins with one scan.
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
  the helper replaces it).

## The Mac

The Mac app is Kotlin too, so it runs the same core and can share screens with the phone. What
only macOS can do is in a thin native layer written in Swift, with no decisions in it: connect
and release Bluetooth devices, read the AirPods' broadcasts, watch and set the sound output,
read and write the pasteboard, find other devices on the network, start at login. The Kotlin side
asks; the Swift side does and reports.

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
- Logs never contain clipboard contents or keys.
