# Plan

The order of work, what each step is done when, and what comes from the two older projects.
Decisions already made are at the end.

## Steps

### 1. Shared core. Done (first version)

`core/`: garden key, device list, encrypted link, pairing codes, beacons, hand-off rules,
clipboard rules. 37 tests, no devices needed.

Still to add as the steps below need them: the messages for the device list, clipboard and
hand-off channels; the join-request exchange; a `Link` that keeps one connection per pair of
devices alive over whichever of Wi-Fi and Bluetooth is available.

### 2. Design the screens. Done (light mode)

The garden screen, a device page for each kind of device, and the whole setup path, on phone
and Mac, drawn and agreed on 14 Nov 2026 (see DESIGN.md). Dark mode and the in-between states
are still to draw, each before the screen that needs it is built.

### 3. The phone app. In progress

Done: LibrePods' app is in `android/`, distilled (see below), named OpenGarden, building in this
repo's one Gradle build with `core` on its classpath. It installs and starts as
`dev.opengarden.dev` beside LibrePods. Its screens are still LibrePods' screens.

Left for when each screen is redrawn: the `isPremium` and `navigateToPurchase` parameters that
screens still pass around (always unlocked, and a no-op), the `vendorIdHook` field (always
off), the billing fields in the saved app state, and strings nothing uses any more.

Then:

- the garden screen replaces the earbuds-only device list;
- start or join a garden by scanning;
- Wi-Fi link to other members (find by mDNS, connect, keep the device list the same).

Done when two phones in one garden show each other and each other's earbuds.

### 4. The Mac app

`mac/`: Kotlin, with the Swift native layer. The garden screen, joining by showing a code for
a phone to scan, the Wi-Fi link, start at login, a menu-bar item. Done when a Mac and a phone in
one garden show each other.

### 5. Hand-off on the core

Move the phone and Mac sides of hand-off (built in the LibrePods fork on 14 Nov 2026) onto
`core`'s `Handoff` rules and garden beacons. The Mac's Swift code keeps only the doing: connect,
release, read the AirPods' broadcasts, mute, pause. Done when the timings and behaviour match
what was measured then, with the rules running from `core` on both sides.

### 6. The helper, and the clipboard

Bring ClipBridge's shell-user helper and on-device debugging setup into the phone app as
OpenGarden's helper, inside the designed setup path. Bring its clipboard reading and writing
across on both platforms, speaking on the garden link instead of its own connection. Done when
ClipBridge's 15 end-to-end checks pass against OpenGarden.

Then move the virtual head tracker (system-wide spatial audio) from Shizuku to the helper, and
remove Shizuku.

### 7. Bluetooth when there's no Wi-Fi

A Bluetooth LE channel between phone and Mac carrying the same link. Done when text copied on
one arrives on the other with Wi-Fi off, and hand-off settings still sync.

### 8. Shipping

One version number, one script that builds the phone app and the Mac app, signing, and the
licence notices for both. More than one Mac and more than one phone in a garden tested for real.

## What comes from where

**From the LibrePods fork (branch Jallo), kept:** AirPods and Pixel Buds support and their
screens; the case card and island; the stem remote; the head mouse; the spatial audio player and
system-wide head tracking; heart rate to Health Connect; the hold after a manual disconnect; the
phone side of hand-off.

**Left behind:** the old, commented-out v1 service; the `privileged` scratch module; the Xposed
module and its native hook (they need root); the Play Store flavour, billing and the purchase
screen (everything is unlocked); the Play review prompt; the links that sent email, Discord
invites and bug reports to LibrePods' developer, and that developer's privacy text; the Linux
app; upstream's funding and store material.

**From ClipBridge, kept:** the shell-user helper and how the app starts it by itself; clipboard
reading and writing on both platforms, including images, files, and passwords staying marked as
sensitive; the rules for which copy wins (now in `core`); the end-to-end test; the release script's
signing steps.

**Replaced by the garden:** its own pairing code and key file; its own connection and message
format; its separate setup screens; the USB developer mode.

**From the Mac hand-off helper:** the Swift code that talks to macOS. Its decisions are now
`core`'s `Handoff`.

## Decisions

- **Name and home:** OpenGarden, at github.com/jeff4444/OpenGarden, private until Jeff says
  otherwise.
- **Kotlin on both** the phone and the Mac, with a shared core; Swift only for what macOS requires.
- **INTERNET permission is allowed** on the phone, for the local network only, with Bluetooth as
  the fallback when there is no Wi-Fi.
- **No accounts, no servers.**
- **Premium look and a designed setup path** are requirements (DESIGN.md).
- **Licence:** GPL-3.0-or-later, as LibrePods requires of anything built from it.
- **Identifiers:** `dev.opengarden` (phone), `dev.opengarden.mac` (Mac). Code brought from
  LibrePods keeps its `me.kavishdevar.librepods` package names at first, so upstream fixes still
  apply cleanly.
- **Not for the Play Store:** the helper relies on things Play doesn't allow. Direct downloads.

## Open questions

- The Mac app needs a Java runtime bundled with it; the build machine's JDK has no packaging
  tool, so one will have to be downloaded when the Mac app is first packaged.
- Whether a second Mac joins by a phone scanning its code (planned) or also directly from the
  first Mac.
- What the next features are, so the device pages leave room for them.
