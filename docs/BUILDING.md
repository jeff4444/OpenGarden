# Building and testing

How to build each app, test it, and how the code is laid out.

You need a JDK 17 or later (Android Studio's is fine), and the Android SDK for the phone app.
The Mac app needs Xcode's command-line tools. The Windows app builds on Windows with Visual
Studio's C++ tools.

```bash
./gradlew :core:test :ui:testDebugUnitTest          # the shared core and screens
./gradlew :android:app:assembleDebug                # the phone app
./gradlew :android:app:testDebugUnitTest            # the phone app's tests
./gradlew :mac:run                                  # the Mac app, from source
./gradlew :mac:test                                 # the Mac app's tests
sh mac/bundle.sh install                            # OpenGarden.app, signed and bundled
./gradlew :mac:snapshots                            # every Mac screen drawn, light and dark
./release.sh                                        # the phone and Mac apps, into build/release/
```

`./release.sh` needs the phone app's release key and a Developer ID for the Mac app, and stops
without either: the debug build is debuggable and carries adb-only test screens, and an ad hoc
Mac build has no hardened runtime, so neither is ever published. The release key is given in
`local.properties` (`RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`,
`RELEASE_KEY_PASSWORD`; never committed), or kept at `~/.opengarden/signing/release.jks` with its
password in the Mac's Keychain as "OpenGarden release key". The release build is the app
`dev.opengarden`; debug builds are `dev.opengarden.dev`, signed with the computer's own debug key.

On Windows:

```bat
gradlew :windows:run                                :: the Windows app, from source
gradlew :windows:snapshots                          :: every PC screen drawn
powershell -File windows\package.ps1                :: the installer (see docs/WINDOWS.md)
```

**Test tools**
- **`tools/peer`:** a garden member in a terminal, to test any app against
  (`./gradlew :tools:peer:installDist`).
- **`tools/clipboard-e2e.sh`:** ClipBridge's 15 end-to-end clipboard checks.
- **Media's self-tests:**
  - `OpenGarden Media --self-test` on the Mac;
  - on Windows, `opengarden-media.exe --self-test`, plus `--test-decode`, `--test-pinch`,
    `--test-release` and `--test-camera`.
  - Both check live sessions against the exact bytes in `docs/live-vectors.json`.
- **On a phone** (debug builds):
  - **`LiveProbe`**, an adb entry point, tries live sessions with no computer:
    `adb shell am start -n dev.opengarden.dev/dev.opengarden.app.live.LiveProbe --es what ...`
  - **The helper's `Tool`** reads the clipboard and runs multi-finger gestures from adb.
  - **`android/helper-usb.sh`** starts the helper over USB.
- **Debug switches:** the phone app's debug mode, and its adb broadcasts for the earbuds (show the
  case card, sensors, hand-off report, mic probe).

## How it's built

One language for the logic. The phone, Mac and Windows apps are all Kotlin. Everything they must
agree on lives in `core`, written and tested once:
- who is in the garden;
- how devices prove it;
- what a message looks like;
- when the earbuds should move;
- which copy of the clipboard wins.

Each app adds only what its platform does differently. Swift handles the Mac's native layer and
its media app, C++ the Windows one.

```
core/      Shared Kotlin with no platform code, used unchanged by every app
ui/        The screens every app shares, in Compose
android/   The phone app (app/) and the earbuds code it's built on (earbuds/, from LibrePods)
desktop/   What the Mac and Windows apps share: the window, the panel, clipboard, hand-off
mac/       The Mac app, its native layer (native/), OpenGarden Media (media/) and camera (camera/)
windows/   The Windows app, its native layer and OpenGarden Media (native/)
tools/     peer/ (a garden member in a terminal) and clipboard-e2e.sh
docs/      ARCHITECTURE  how the pieces fit
           PROTOCOL      what devices say to each other
           DESIGN        how it looks and feels
           PLAN          the order of work
           SWITCHING     moving over from ClipBridge and LibrePods
           PORTING       what was learned bringing the two in
           WINDOWS       the Windows app in depth
           features/     each feature in depth
           ROADMAP       what's still to come
           releases/     what's in each release
```

---

[Back to the README](../README.md)
