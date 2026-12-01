# Plan

The order of work, what each step is done when, and what comes from the two older projects.
Decisions already made are at the end.

## Steps

### 1. Shared core. Done (first version)

`core/`: garden key, device list and how members keep it the same, encrypted link, pairing
codes and the two ways to join, the saved garden, the node that links members over Wi-Fi,
beacons, hand-off and clipboard rules and their channels, pictures of devices. 83 tests, no
devices needed (gardens link over localhost).

Still to add: the same link over Bluetooth; a new key for the garden when a device is lost.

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

Not yet checked: two real phones together; what the earbuds' page says when a connection fails
(written after the one failure seen, not seen since).

Brought from LibrePods and restyled to the garden's look (14 Nov 2026), layouts unchanged: an earbuds' own page and everything under it, and settings.

Left for when each screen is redrawn: the `isPremium` and `navigateToPurchase` parameters that
screens still pass around (always unlocked, and a no-op), the `vendorIdHook` field (always
off), the billing fields in the saved app state, and strings nothing uses any more.

Then:

- two real phones in one garden, each showing the other and the other's earbuds (the test this
  step is done by);
- earbuds' live state (battery) shared between members, not only shown on the phone that has
  them (who holds them and whether they are playing already is, through hand-off);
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

Since then: the Swift native layer (`mac/native`: pasteboard, Bonjour, the AirPods, sound output,
beacons, media keys); the menu-bar panel as designed; start at login; finding other members by
Bonjour, so two Macs find each other and a restarted Mac is found again; and this Mac's picture
given to the garden, which members pass on (channel 5), so a phone shows a Mac as it looks.

Still to do: a slim, properly packaged app (see Open questions).

### 5. Hand-off on the core. Written; to be checked with real AirPods

The rules and their timing are one class in `core`, `HandoffEngine`, with 14 tests: it waits out
short sounds, keeps the speakers quiet meanwhile, says "taking" before interrupting, gives way
to a device that says so, backs off after being overruled or after a take that didn't bring
them, and follows the device in use. What a device says about the earbuds goes over the garden
link (channel 3) and as a beacon made from the garden's key. With more than two devices nothing
changes: whoever holds the earbuds says how busy it is and each of the others decides for
itself; between two Macs macOS moves AirPods itself, so a Mac leaves another Mac's AirPods alone.

On the Mac the native layer sees and does (connect, release, read the AirPods' broadcasts, mute,
pause) and `MacHandoff` feeds the engine. On the phone `PhoneHandoff` feeds the same engine and
the earbuds service keeps only the doing; its own rules, the old beacon and the six-way
connection settings are gone, and the phone's choices are the Mac's three.

Not yet done, because it needs a person: running it with AirPods in someone's ears, on a Mac
where OpenGarden has been allowed Bluetooth, and measuring against 14 Nov 2026 (the Mac took
them in about 1.3 s, the phone in about 2.1 s). See SWITCHING.md.

### 6. The helper, and the clipboard. Done on the emulator; to be set up on the real phones

The clipboard's messages and rules are in `core` (`ClipboardSync`, channel 2). On the Mac the
native layer reads and writes the pasteboard. On the phone ClipBridge's shell-user helper is
OpenGarden's helper (`dev.opengarden.helper`), started through the phone's own Wireless
debugging from the designed setup step, and spoken to over an encrypted local link.

Checked on 14 Nov 2026 with the Mac app and the phone app on an emulator (Android 17):

- ClipBridge's 15 end-to-end checks (`tools/clipboard-e2e.sh`) all pass: text, rich text, images
  small and large, a TIFF arriving as PNG, one file and two, a password staying marked
  sensitive, a transient copy not shared, each way, and nothing echoing.
- Three devices in one garden: a copy on any one reaches the other two, once each, including a
  device the copying one isn't linked to.
- The setup step itself: Wireless debugging on, the pairing code typed into OpenGarden's
  notification, and the helper started and connected about four seconds later. After an app
  update the helper restarted itself from the new app file.
- With sharing switched off, a copy is not read at all.

Two Macs: what the garden puts on a Mac's pasteboard is kept from Apple's own clipboard sharing,
and what Apple's sharing brought from another Mac is left alone, so nothing is sent twice.

The virtual head tracker (system-wide spatial audio) is held by the helper now, and Shizuku is
gone from the app. Checked on the emulator that the helper makes and removes it and takes poses;
not yet with AirPods on a real phone.

Not yet done, because it needs a person: the setup step on the real phones (Wireless debugging
is theirs to switch on), and the release build's shrunk helper running on a phone.

### 6b. The Windows app. Written; checked against a test member

`windows/`: the Mac app's screens and workings, moved into `desktop/` so both computers run the
same code (the Mac's screens drawn before and after the move are the same, pixel for pixel, but
for "A Mac or PC"), with a C++ native layer for what only Windows can do. A PC is a new kind of
device in the core (`PC`); the phone lets one in from "A Mac or PC", and gives the garden the
AirPods' identity key, which a PC needs to recognise them. On the way the core learnt to save
the garden on Windows (renaming over a file doesn't work there) and to read a device list with a
kind it doesn't know.

Checked on 14 Nov 2026 on a Windows 11 laptop: joining, linking, the list, the garden kept over
a restart, one copy at a time, and the clipboard both ways (text, image, file, a password,
through another member) against `tools/peer`; the installer installs, runs and uninstalls. The
installer was added to 0.1.0-beta.1, whose phone and Mac apps predate Windows support. See
WINDOWS.md.

Then: a real phone scanning the PC's code; a Mac and a PC in one garden; hand-off with AirPods;
signing the app, and an installer.

### 7. Bluetooth when there's no Wi-Fi

A Bluetooth LE channel between phone and Mac carrying the same link. Done when text copied on
one arrives on the other with Wi-Fi off, and hand-off settings still sync.

### 8. Shipping. Begun

One version number (`version.properties`) and one script (`release.sh`) build the phone app and
the Mac app and can publish them as a GitHub release. 0.1.0-beta.1 went out that way on
14 Nov 2026, to the private repository, for trying on every device.

The phone app has had a release key since 1.0.0-beta.3 (the app `dev.opengarden`; until then it
was the debug build). Still to do: notarization for the Mac app, and a slim, properly packaged
one; more than one Mac and more than one phone in a garden tested for real.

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
- **Two phone builds** (Jeff, 1 Dec 2026, once he had a Play developer account): the helper
  relies on things Google Play doesn't allow, so the **full** build, with the helper, stays a
  direct download from GitHub, and a **Play** build without it goes on Google Play. Same app ID,
  version and key, so a phone moves between them and keeps its garden. On Play each feature
  takes Android's own way, and what only the helper can do (the camera window, the AirPods as
  the phone's microphone and as Android's head tracker) is in the full build only.

## Open questions

- The Mac app carries a whole Java runtime (about 150 MB in all) and starts from a script,
  because the build machine's JDK has neither the packaging tool (jpackage) nor what jlink needs
  to make a slim runtime. A full JDK download fixes both; ask Jeff first.
- Whether a second Mac joins by a phone scanning its code (planned) or also directly from the
  first Mac.
- What the next features are, so the device pages leave room for them.
