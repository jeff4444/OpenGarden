# OpenGarden

One garden for your Android phones, Macs, Windows PCs and earbuds. Every device knows every
other device, so the things that only work inside one company's walls work across them: earbuds
that move to the device you're using, a clipboard shared between phone and computer, and
whatever comes next.

OpenGarden brings together two projects and replaces both:

- **LibrePods** (Jeff's fork of it): AirPods and Pixel Buds on Android, with their settings,
  the case card, stem remote, head tracking, spatial audio and hand-off to a Mac.
- **ClipBridge**: clipboard sync between a Mac and an Android phone: text, images and files.

No accounts and no servers. Devices talk to each other directly, over Wi-Fi when they share a
network and over Bluetooth when they don't, and everything is encrypted with a key that only
your devices hold.

## Status

The features of both older projects are in, on one shared core, and checked as far as they can
be without a person's hands: on the Mac itself and on a phone emulator. What is left is
switching the real devices over, which has steps only their owner can do
([docs/SWITCHING.md](docs/SWITCHING.md)), and checking hand-off with AirPods in someone's ears.

| Part | State |
|---|---|
| `core`: garden key, device list, encrypted link, pairing codes and joining, the Wi-Fi node, beacons, the hand-off engine, the shared clipboard, pictures of devices | Written, 84 tests |
| `ui`: the screens both apps share (garden, device page, add a device, setup) | Written to the agreed design; used by both apps |
| Phone app (from LibrePods) | Starts or joins a garden, shows every device, links over Wi-Fi. Earbuds pages and settings are LibrePods' screens in the garden's look |
| Mac app | Joins by showing a code, shows the garden, menu-bar panel, start at login |
| Windows app | The Mac app's screens and workings (`desktop/`) on Windows: joins by showing a code, notification-area panel, clipboard, hand-off, start at login. Checked against `tools/peer`; not yet with a real phone or AirPods ([docs/WINDOWS.md](docs/WINDOWS.md)) |
| Clipboard (from ClipBridge) | On both. ClipBridge's 15 end-to-end checks pass between the Mac app and the phone app (emulator); three devices checked too |
| Hand-off | One engine in `core`, run by both apps. Not yet run with real AirPods on the new code |
| System-wide spatial audio | The head tracker is held by OpenGarden's own helper; Shizuku is no longer needed |

The order of work is in [docs/PLAN.md](docs/PLAN.md).

## How it is built

One language. The phone app, the Mac app and the Windows app are all Kotlin, and everything they
must agree on lives in `core`, written and tested once: who is in the garden, how devices prove it to each
other, what a message looks like, when the earbuds should move, which copy of the clipboard
wins. Each app adds only what its platform makes different: Bluetooth, sound, the clipboard
itself, and the screen.

```
core/      Shared Kotlin, no Android, macOS or Windows code. Used unchanged by every app.
ui/        The screens every app shares, in Compose, with no platform code either.
android/   The phone app: app/ and the earbuds code it is built on, earbuds/ (from LibrePods).
desktop/   What the Mac app and the Windows app share: the window, the panel, clipboard, hand-off.
mac/       The Mac app: what only a Mac has, and its native layer (Swift).
windows/   The Windows app: what only a PC has, and its native layer (C++).
tools/     peer/: a garden member in a terminal, for testing the apps against.
           clipboard-e2e.sh: the end-to-end clipboard checks.
docs/      ARCHITECTURE.md  how the pieces fit
           PROTOCOL.md      what devices say to each other
           DESIGN.md        how it should look and feel
           PLAN.md          the order of work, and what comes from where
           SWITCHING.md     moving a device over from ClipBridge and LibrePods
           PORTING.md       what was learned bringing the two projects in
           WINDOWS.md       the Windows app: installing, how it works, what is checked
```

## Build and test

Needs a JDK 17 or later (Android Studio's is fine). Without the Android SDK the build leaves the
phone app (and `:ui`'s tests) out.

```bash
./gradlew :core:test :ui:testDebugUnitTest   # the shared core's and screens' tests
./gradlew :android:app:assembleDebug         # the phone app (needs the Android SDK)
./gradlew :tools:peer:installDist            # the terminal member (see docs/ARCHITECTURE.md)
./gradlew :mac:run                           # the Mac app, from source
mac/bundle.sh install                        # OpenGarden.app, into ~/Applications
./release.sh                                 # both apps, into build/release/ (see the script's first lines)
gradlew :windows:run                         # the Windows app, from source (on Windows, with Visual Studio's C++ tools)
powershell -File windows\package.ps1         # the Windows app's installer (see docs/WINDOWS.md)
```

## Licence

GPL-3.0-or-later; see [LICENSE](LICENSE). The phone app descends from
[LibrePods](https://github.com/librepods-org/librepods) by Kavish Devar and contributors, which
is under the same licence.
