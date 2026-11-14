# Plan

The order of work, what each step is done when, and what comes from the two older projects.
Decisions already made are at the end.

## Steps

### 1. Shared core. Done (first version)

`core/`: garden key, device list and how members keep it the same, encrypted link, pairing
codes and the two ways to join, the saved garden, the node that links members over Wi-Fi,
beacons, hand-off rules, clipboard rules. 56 tests, no devices needed (gardens link over
localhost).

Still to add as the steps below need them: the messages for the clipboard and hand-off
channels; the same link over Bluetooth; a new key for the garden when a device is lost.

### 2. Design the screens. Done (light mode)

The garden screen, a device page for each kind of device, and the whole setup path, on phone
and Mac, drawn and agreed on 14 Nov 2026 (see DESIGN.md). Dark mode and the in-between states
are still to draw, each before the screen that needs it is built.

### 3. The phone app. In progress

Done: LibrePods' app is in `android/`, distilled (see below), named OpenGarden, building in this
repo's one Gradle build. It installs and starts as `dev.opengarden.dev` beside LibrePods.

Done, to the agreed design (`ui/`, shared with the Mac app to come): welcome; start a garden;
join one by scanning; "Allow what it needs"; the garden as the home screen, with earbuds, phones
and computers; a device's page, with removing a device and leaving the garden; add a device,
with this phone's code and scanning a Mac's. The phone keeps its garden on disk, links to other
members over Wi-Fi, finds them by mDNS, and keeps the device list the same.

Checked on the Android emulator against `tools/peer` (a garden member in a terminal): starting,
joining by scanning a code with the camera, letting in a device that shows a code, linking, the
list staying the same, removing in both directions, leaving.

Checked on a Pixel 6a (Android 17) on real Wi-Fi: starting a garden, the permissions step, both
pairs of earbuds appearing in the garden with their pictures, a member on the Mac joining from
the phone's code, the phone finding that member by mDNS and linking to it by itself, the
garden surviving a reinstall, and the member leaving.

Also on the 6a: AirPods connected to the phone show "On this phone" and their battery in the
garden, and their row opens their full page.

Not yet checked: two real phones together; scanning with a real phone's camera; what the
earbuds' page says when a connection fails (written after the one failure seen, not seen since).

Still LibrePods' screens: an earbuds' own page and everything under it, and settings.

Left for when each screen is redrawn: the `isPremium` and `navigateToPurchase` parameters that
screens still pass around (always unlocked, and a no-op), the `vendorIdHook` field (always
off), the billing fields in the saved app state, and strings nothing uses any more.

Then:

- two real phones in one garden, each showing the other and the other's earbuds (the test this
  step is done by);
- earbuds' live state (where they are, battery) shared between members, not only shown on the
  phone that has them;
- the earbuds page redrawn to the agreed design.

### 4. The Mac app. In progress

Done: `mac/` runs as OpenGarden.app. Before it is in a garden it shows a code for a phone to
scan (or starts a garden itself); in one, a window with every device down the side, tiles, a
device's page with remove and leave, and add-a-device with a code for a phone. It keeps its
garden in Application Support (private, out of Time Machine), links over Wi-Fi with the same
`Member` the phone uses, announces itself by Bonjour so phones find it, shows macOS's own
picture of this Mac, and stays in the menu bar when its window is closed.

Checked: every screen drawn and compared with the design; the running app let in by a test
phone (`tools/peer`), linked, and its garden saved and reopened. And for real, on 14 Nov 2026:
a Pixel 6a scanned this Mac's code with its camera, the Mac joined the phone's garden with both
pairs of earbuds in it, each shows the other as nearby, and after the Mac app restarted the
phone found it again by itself. That is the test this step was to be done by.

Still to do: the menu-bar panel as designed (today the menu-bar item only opens the window or quits); start at
login; listening for other Macs (it announces, phones find it, but two Macs don't find each
other yet); sharing a Mac's picture with the garden so phones show it; the Swift native layer;
a slim, properly packaged app (see Open questions).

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

- The Mac app carries a whole Java runtime (about 150 MB in all) and starts from a script,
  because the build machine's JDK has neither the packaging tool (jpackage) nor what jlink needs
  to make a slim runtime. A full JDK download fixes both; ask Jeff first.
- Whether a second Mac joins by a phone scanning its code (planned) or also directly from the
  first Mac.
- What the next features are, so the device pages leave room for them.
