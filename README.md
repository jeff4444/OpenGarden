<p align="center">
  <img src="docs/images/opengarden.png" width="128" alt="OpenGarden">
</p>

<h1 align="center">OpenGarden</h1>

<p align="center"><b>One garden for your Android phones, Macs, Windows PCs and earbuds.</b></p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white" alt="Android 13+">
  <img src="https://img.shields.io/badge/macOS-13%2B-000000?logo=apple&logoColor=white" alt="macOS 13+">
  <img src="https://img.shields.io/badge/Windows-10%2B-0078D4?logo=windows&logoColor=white" alt="Windows 10+">
  <br>
  <a href="https://github.com/jeff4444/OpenGarden/releases"><img src="https://img.shields.io/badge/release-1.0.0--beta.2-1A7F45" alt="Release 1.0.0-beta.2"></a>
  <img src="https://img.shields.io/badge/licence-GPL--3.0-blue" alt="GPL-3.0">
  <img src="https://img.shields.io/badge/accounts%20%26%20servers-none-1A7F45" alt="No accounts or servers">
  <a href="https://github.com/sponsors/jeff4444"><img src="https://img.shields.io/badge/sponsor-%E2%9D%A4-DB61A2?logo=githubsponsors&logoColor=white" alt="Sponsor"></a>
</p>

Your phones, computers and earbuds work as one: AirPods that follow you between devices, one
clipboard everywhere, every device's files, photos and texts from any other, phone screens on your
computer, and your phone as a webcam. No accounts and no servers: your devices talk directly,
encrypted end to end.

It grows from [ClipBridge](https://github.com/jeff4444/clipbridge) and
[a feature-enhanced fork](https://github.com/jeff4444/librepods) of
[LibrePods](https://github.com/librepods-org/librepods).

**[Download the latest release](https://github.com/jeff4444/OpenGarden/releases)** &nbsp;·&nbsp;
**[Sponsor OpenGarden](https://github.com/sponsors/jeff4444)**

## Features

✅ works &nbsp; 🧪 experimental or still being tested &nbsp; 🔜 coming &nbsp; ➖ not on this device

| Feature | Android | macOS | Windows |
|---|:-:|:-:|:-:|
| **[Earbuds](docs/features/earbuds.md)** | | | |
| [AirPods controls](docs/features/earbuds.md#airpods): noise control, Conversation Awareness, EQ, stem presses, hearing protection | ✅ | ➖ | ➖ |
| [AirPods battery, ear detection and case card](docs/features/earbuds.md#airpods-readings-and-metrics) | ✅ | ➖ | ➖ |
| [Heart rate](docs/features/earbuds.md#airpods) (AirPods Pro 3), with Health Connect | ✅ | ➖ | ➖ |
| [AirPods mic recorder](docs/features/earbuds.md#airpods) | ✅ | ➖ | ➖ |
| [AirPods as the phone's microphone](docs/features/earbuds.md#airpods) | 🧪 | ➖ | ➖ |
| [Head-tracked spatial audio](docs/features/earbuds.md#spatial-audio-and-head-tracking), in a player or system-wide | 🧪 | ➖ | ➖ |
| [Head gestures and head mouse](docs/features/earbuds.md#spatial-audio-and-head-tracking) | ✅ | ➖ | ➖ |
| [Pixel Buds Pro 2 controls](docs/features/earbuds.md#pixel-buds-pro-2): noise, EQ, seal check, head gestures | ✅ | ➖ | ➖ |
| [AirPods hand-off](docs/features/earbuds.md#hand-off-between-devices) between devices | ✅ | ✅ | ✅ |
| Earbuds battery on every device | ✅ | 🔜 | 🔜 |
| AirPods Hearing Aid and custom Transparency | 🔜 | ➖ | ➖ |
| **[The garden](docs/features/garden.md)** | | | |
| [Join with a QR code](docs/features/garden.md#joining-and-security), end-to-end encrypted | ✅ | ✅ | ✅ |
| [Shared clipboard](docs/features/garden.md#shared-clipboard): text, images and files | ✅ | ✅ | ✅ |
| [Menu bar / tray panel](docs/features/garden.md#the-menu-bar-and-tray-panel) | ➖ | ✅ | ✅ |
| Link over Bluetooth when there's no Wi-Fi | 🔜 | 🔜 | 🔜 |
| **[Device pages](docs/features/pages.md)**: what other devices can open | | | |
| Overview, files and photos | ✅ | ✅ | ✅ |
| Contacts | ✅ | ✅ | ➖ |
| Texts (SMS) / iMessage, read and sent from any device | ✅ | ✅ | ➖ |
| RCS texts | 🔜 | ➖ | ➖ |
| Notifications, and Ring to find it | ✅ | ➖ | ➖ |
| [Send files from the system share menu](docs/features/pages.md) | ✅ | ✅ | ✅ |
| Drag files out of a page into Finder or Explorer | ➖ | ✅ | ✅ |
| **[Screens](docs/features/screens.md)** | | | |
| See and use a phone's screen here | ➖ | ✅ | ✅ |
| A phone's apps on a screen of their own here | ➖ | ✅ | ✅ |
| Play a phone's sound or video here | ➖ | ✅ | ✅ |
| Show this computer on a phone | ➖ | ✅ | ✅ |
| Use a computer from the phone: trackpad, keyboard, pinch, three-finger swipes | ✅ | ➖ | ➖ |
| **[Cameras](docs/features/cameras.md)** | | | |
| See a phone's camera here and take photos | ➖ | ✅ | ✅ |
| Use a phone as this computer's webcam | ➖ | 🔜 | ✅ |
| Another device's camera inside a phone's apps | ✅ | ➖ | ➖ |

## More

- **[Every feature in depth](docs/features/)**: [earbuds](docs/features/earbuds.md),
  [the garden](docs/features/garden.md), [device pages](docs/features/pages.md),
  [screens](docs/features/screens.md), [cameras](docs/features/cameras.md).
- **[Still to come](docs/ROADMAP.md)**
- **[Building and testing](docs/BUILDING.md)**
- **[What's in each release](docs/releases/)**

## Taking part

OpenGarden is free software and glad of help: bug reports from your devices, tests on hardware we
don't have, fixes, features from the [roadmap](docs/ROADMAP.md), clearer docs. Start with
**[CONTRIBUTING.md](CONTRIBUTING.md)**, and please report security problems privately, as
[SECURITY.md](SECURITY.md) says. Everyone taking part follows the
[code of conduct](CODE_OF_CONDUCT.md).

If OpenGarden is useful to you, you can [sponsor its development](https://github.com/sponsors/jeff4444).

## Licence

GPL-3.0-or-later; see [LICENSE](LICENSE). The earbuds code descends from
[LibrePods](https://github.com/librepods-org/librepods) by Kavish Devar and contributors, and
the clipboard from [ClipBridge](https://github.com/jeff4444/clipbridge). Parts of screen sharing
follow [scrcpy](https://github.com/Genymobile/scrcpy) (Apache-2.0).
