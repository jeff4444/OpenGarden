# Contributing to OpenGarden

Thanks for wanting to help. OpenGarden is one person's project that is opening up, so every
bug report, test on a device we don't have, fix and idea makes a real difference.

## Ways to help

- **Try a beta on your devices** and [report what breaks](https://github.com/jeff4444/OpenGarden/issues/new/choose).
  Say which phones, computers and earbuds you have and what you did; that is often the whole fix.
- **Test hardware we don't own.** AirPods and Pixel Buds models, Android phones other than Pixels,
  older Macs, Windows PCs with unusual Bluetooth or cameras.
- **Pick up something from the [roadmap](docs/ROADMAP.md)** or an issue labelled
  `good first issue` or `help wanted`.
- **Improve the docs.** If something in [docs/](docs/) was hard to follow, it is a bug.
- **Sponsor the work** with the **Sponsor** button at the top of the repository.

Before starting something big (a new feature, a new channel in the protocol, a new platform), open
an issue first so we can agree on the shape before you spend the time.

## Building and testing

Everything about building is in **[docs/BUILDING.md](docs/BUILDING.md)**: what to install, how
to build each app, the test tools, and how the code is laid out. In short:

```bash
./gradlew :core:test :ui:testDebugUnitTest          # the shared core and screens: run these always
./gradlew :android:app:assembleFullDebug            # the phone app (assemblePlayDebug: its Play build)
./gradlew :android:app:testFullDebugUnitTest        # the phone app's tests
./gradlew :mac:run                                  # the Mac app, from source
./gradlew :mac:test                                 # the Mac app's tests
```

The Windows app builds on Windows; see [docs/WINDOWS.md](docs/WINDOWS.md).

You don't need every device to help. `tools/peer` is a garden member that runs in a terminal, so
you can test a phone or a computer against it alone (see
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#testing-without-a-second-device)).

## Before you open a pull request

1. **Run the tests** for what you touched, at least `./gradlew :core:test :ui:testDebugUnitTest`.
2. **Try it on a real device** when the change is about a device. Say in the pull request which
   ones you used. Emulators hide real Bluetooth and camera problems.
3. **Keep it to one change.** Small pull requests are reviewed sooner.
4. **Update the docs with the code.** A change to what devices say to each other updates
   [docs/PROTOCOL.md](docs/PROTOCOL.md); a new or changed feature updates its page in
   [docs/features/](docs/features/) and the table in the README.
5. **Mind older versions.** Devices in one garden may run different versions. A protocol change
   must not break a device that is one release behind; say how yours handles that.

## How the code is written

- **Rules go in `core`, once.** What every app must agree on lives in `core/` with tests; each
  platform adds only what its system does differently. [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
  says what a new feature needs.
- **Follow the code around you.** Kotlin for the apps, Swift for the Mac's native layer, C++ for
  the Windows one. Match the naming, comments and layout of the file you are in.
- **Screens follow [docs/DESIGN.md](docs/DESIGN.md).** Plain words, the same on every device;
  every state says what is happening; an error comes with the way out.
- **Privacy is not negotiable.** No accounts, servers, analytics or trackers, and no network
  connections except to devices in the garden. Logs never hold clipboard contents, messages or
  keys.

## Licence and credit

OpenGarden is under the [GNU GPL, version 3 or later](LICENSE). By opening a pull request you
agree that your contribution is released under the same licence. New source files start with the
same header as the others (`Copyright (C) 2026 OpenGarden contributors`).

Code from another project must have a licence that fits with the GPL-3.0, keep its copyright
lines, and be credited in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), the way the files
from scrcpy are. Don't add pictures, sounds or other material you don't have the right to share.

## Security problems

Please don't report them in public issues. See [SECURITY.md](SECURITY.md).

## Code of conduct

Everyone taking part is expected to follow the [code of conduct](CODE_OF_CONDUCT.md).
