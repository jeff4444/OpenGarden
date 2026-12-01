# What OpenGarden is built from

OpenGarden is free software under the GNU General Public License, version 3 or later (see
LICENSE). It includes or is built on the work below.

## LibrePods

The phone app's earbuds support, their screens and overlays come from
[LibrePods](https://github.com/librepods-org/librepods) by Kavish Devar and contributors,
GPL-3.0-or-later. Files brought from it keep their `me.kavishdevar.librepods` package names.

## Libraries

| Library | Used for | Licence |
|---|---|---|
| ZXing core | Making and reading pairing codes (QR) | Apache-2.0 |
| AndroidX CameraX | The camera view that reads a code | Apache-2.0 |
| AndroidX, Jetpack Compose, kotlinx.serialization | The apps themselves | Apache-2.0 |
| Compose Multiplatform and Skiko (JetBrains) | The Mac app's and the Windows app's screens | Apache-2.0 |
| JetBrains Runtime (OpenJDK) | Copied into OpenGarden.app by `mac/bundle.sh` to run it | GPL-2.0 with the Classpath exception |
| OpenJDK (a trimmed runtime made by jpackage) | Inside the Windows app, to run it | GPL-2.0 with the Classpath exception |
| JNA and JNA Platform | The Windows app's title bar and its login item | Apache-2.0 (or LGPL-2.1) |
| C++/WinRT and the Windows SDK headers (Microsoft) | Compiling the Windows app's native layer; nothing of them ships but what the compiler makes | MIT (C++/WinRT) |
| libadb-android (Muntashir Al-Islam) | Starting the phone's helper through the phone's own Wireless debugging | GPL-3.0-or-later OR Apache-2.0 |
| sun-security-android | The certificate for that connection's key | GPL-2.0 with the Classpath exception |
| spake2-android (comes with libadb-android) | The pairing-code handshake | LGPL-3.0 |
| Bouncy Castle (comes with libadb-android) | Cryptography for that handshake | Bouncy Castle licence (MIT-style) |
| Conscrypt | TLS 1.3 for that connection | Apache-2.0 |
| HiddenApiBypass (LSPosed) | A fallback for the same connection on some phones | Apache-2.0 |

The licence texts that aren't the GPL-3.0 in LICENSE are in `legal/`. The phone app lists the
libraries it ships under Settings, Open source licenses (that list is generated and is behind:
it lacks the camera, pairing-code and helper libraries above).

## Pictures of devices

- **AirPods:** the renders LibrePods ships (`android/earbuds/src/main/res-apple`).
- **Pixel Buds:** OpenGarden's own drawings, made in code under this project's licence: the buds,
  each bud, the case and their animations (`ui/src/main/kotlin/dev/opengarden/ui/BudsDrawings.kt`
  and `BudsMotion.kt`), and the buds and case symbols (`ic_pixel_buds*.xml` in the phone app).
  None of Google's artwork is in them; only the colours follow the real colourways. The seal
  check's sound is OpenGarden's own too, made on the phone when it is needed
  (`PixelBudsFitSound.kt`).
- **Pixel phones:** drawn in code (`phoneFront` in `ui/.../DeviceDrawings.kt`) from each model's
  measurements: its shape, where its screen is and how round its corners are.
- **Macs:** none are included. A Mac's picture is the one macOS has for that model, read by the
  Mac app on that Mac and shared with the garden; until then a Mac is drawn as a plain laptop.

## Fonts

- **Inter**, by Rasmus Andersson and the Inter Project Authors, SIL Open Font License 1.1.
- **Roboto Flex**, by the Roboto Flex Project Authors, SIL Open Font License 1.1.

Both are in `android/app/src/main/res/font`; their licence and copyright lines are
`legal/LICENSE-OFL-1.1.txt`.

## SADIE HRTF data

The spatial player's head-related impulse responses
(`android/app/src/main/assets/hrtf/sh_hrir_order_3.wav`) come from the
[SADIE HRTF database](https://www.york.ac.uk/sadie-project/) of the University of York (subject
002, the KU100 dummy head), encoded into third-order spherical harmonics by Google's
[Resonance Audio](https://github.com/resonance-audio/resonance-audio)
(`third_party/SADIE_hrtf_database`). Both are under the Apache License 2.0. The licence ships
beside the data, in `android/app/src/main/assets/hrtf/LICENSE`, with the encoding parameters
(`README`) and where the file came from (`SOURCE`).

## Head tracking

`UhidHeadTracker.kt` is adapted from the
[DroidThug/librepods](https://github.com/DroidThug/librepods) fork (GPL-3.0-or-later), and its HID
report descriptor comes from [O-Pose](https://github.com/fengkaobanli/O-Pose) (MIT). Both are
credited, with O-Pose's licence, in
`android/app/src/main/kotlin/me/kavishdevar/librepods/spatial/system/THIRD_PARTY_NOTICES.md`.

## ClipBridge

The phone's helper (`android/app/src/main/java/dev/opengarden/helper`), the Mac's pasteboard
code (`mac/native/Sources/Pasteboard.swift`) and the end-to-end clipboard checks
(`tools/clipboard-e2e.sh`, `tools/pbtool.swift`) come from ClipBridge, by the same author.

## scrcpy

The helper's live sessions (screen capture, the video encoder, sound diversion and input) are
ported from the phone side of [scrcpy](https://github.com/Genymobile/scrcpy), at commit
a60891a (v5.0.1): Copyright (C) 2018 Genymobile, Copyright (C) 2018-2026 Romain Vimont, under the
Apache License 2.0. The ported files, in `android/app/src/main/java/dev/opengarden/helper/daemon`,
are `Displays.java`, `VideoEncoder.java`, `ScreenSession.java`, `AudioMirror.java` and
`InputInjector.java`; each says at its top which scrcpy files it comes from and how it was changed.
scrcpy has no NOTICE file. The licence is `legal/LICENSE-Apache-2.0.txt`, and scrcpy's own
`LICENSE` ships inside the phone app as `assets/licenses/scrcpy-LICENSE.txt`. "scrcpy" is
Genymobile's name for their program and is not used for anything in OpenGarden.
