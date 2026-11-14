# OpenGarden

One garden for your Android phones, Macs and earbuds. Every device knows every other device,
so the things that only work inside one company's walls work across them: earbuds that move
to the device you're using, a clipboard shared between phone and Mac, and whatever comes next.

OpenGarden brings together two projects and replaces both:

- **LibrePods** (Jeff's fork of it): AirPods and Pixel Buds on Android, with their settings,
  the case card, stem remote, head tracking, spatial audio and hand-off to a Mac.
- **ClipBridge**: clipboard sync between a Mac and an Android phone: text, images and files.

No accounts and no servers. Devices talk to each other directly, over Wi-Fi when they share a
network and over Bluetooth when they don't, and everything is encrypted with a key that only
your devices hold.

## Status

Early. The shared core exists and is tested, and the phone app starts, joins and shows a garden. The features (hand-off, the shared clipboard) are being moved onto it.

| Part | State |
|---|---|
| `core`: garden key, device list, encrypted link, pairing codes and joining, the Wi-Fi node, beacons, hand-off rules, clipboard rules | Written, 56 tests |
| `ui`: the screens both apps share (garden, device page, add a device, setup) | Written to the agreed design; used by the phone app |
| Phone app (from LibrePods) | Starts or joins a garden, shows every device, links over Wi-Fi. Earbuds pages and settings are still LibrePods' screens |
| Mac app | Runs: joins by showing a code, shows the garden, links over Wi-Fi. No hand-off or clipboard yet |
| Clipboard (from ClipBridge) | Rules in `core`; the rest not moved yet |
| Hand-off | Rules in `core`; phone and Mac sides still live in the LibrePods fork |

The order of work is in [docs/PLAN.md](docs/PLAN.md).

## How it is built

One language. The phone app and the Mac app are both Kotlin, and everything they must agree on
lives in `core`, written and tested once: who is in the garden, how devices prove it to each
other, what a message looks like, when the earbuds should move, which copy of the clipboard
wins. Each app adds only what its platform makes different: Bluetooth, sound, the clipboard
itself, and the screen.

```
core/      Shared Kotlin, no Android or macOS code. Used unchanged by both apps.
ui/        The screens both apps share, in Compose, with no platform code either.
android/   The phone app: app/ and the earbuds code it is built on, earbuds/ (from LibrePods).
mac/       The Mac app: Kotlin and Compose, sharing core and the screens in ui/.
tools/     peer/: a garden member in a terminal, for testing the apps against.
docs/      ARCHITECTURE.md  how the pieces fit
           PROTOCOL.md      what devices say to each other
           DESIGN.md        how it should look and feel
           PLAN.md          the order of work, and what comes from where
```

## Build and test

Needs a JDK 17 or later (Android Studio's is fine).

```bash
./gradlew :core:test :ui:testDebugUnitTest   # the shared core's and screens' tests
./gradlew :android:app:assembleDebug         # the phone app (needs the Android SDK)
./gradlew :tools:peer:installDist            # the terminal member (see docs/ARCHITECTURE.md)
./gradlew :mac:run                           # the Mac app, from source
mac/bundle.sh install                        # OpenGarden.app, into ~/Applications
```

## Licence

GPL-3.0-or-later; see [LICENSE](LICENSE). The phone app descends from
[LibrePods](https://github.com/librepods-org/librepods) by Kavish Devar and contributors, which
is under the same licence.
