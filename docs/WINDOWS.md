# The Windows app

A Windows PC is a member of the garden like a Mac: it joins by showing a code a phone scans,
shows every device, shares the clipboard, and takes the AirPods when something plays on it.
Almost all of it is the Mac app's own code (`desktop/`); what is Windows' alone is small:

| Where | What |
|---|---|
| `windows/src/.../WindowsPlatform.kt` | How a PC describes itself, where it keeps the garden, its addresses, finding members |
| `windows/src/.../Main.kt` | The notification area, the title bar, opening at sign-in, one copy at a time |
| `windows/native/` | The native layer, C++: the clipboard, mDNS, Bluetooth, the sound output, media |

The native layer is to Windows what `mac/native` is to macOS: a small program with no window
that the app starts and speaks to in lines of JSON, with the same commands (`pasteboard.*`,
`bonjour.*`, `earbuds.*`, `beacon.*`, `media.pause`, `speakers.quiet`) plus two of its own
(`system.info`, `net.addresses`). It makes no decisions; the core does.

## Installing

A release has `OpenGarden-<version>-windows-x64.exe`, an installer. Open it: it installs
OpenGarden for you alone, with no administrator, in `%LOCALAPPDATA%\OpenGarden App`, and adds it to
the Start menu and the desktop. It carries its own Java, so nothing else needs installing. A
later version's installer updates it in place; it is removed from Settings, Apps, which leaves the
garden itself (`%LOCALAPPDATA%\OpenGarden`) where it is.

Windows asks two things the first time, once each:

- **SmartScreen** ("Windows protected your PC"), for the installer: it isn't signed, which needs a
  code-signing certificate. *More info*, then *Run anyway*.
- **Windows Firewall**: allow OpenGarden on **private** networks. Phones and Macs then connect to
  the PC as well as the PC to them. (If it is refused, the PC still reaches them itself, but a
  device that comes back later has to wait for the PC to find it.)

Then, on a phone in the garden: **Add a device**, **A Mac or PC**, and scan the code on the PC.
The phone needs a phone app built with Windows support (commit 0f5b687 or later): an older one
says the code isn't an OpenGarden code. Every device in the garden should have it, the Mac too
(an older one leaves a PC out of its list). 0.1.0-beta.1's phone and Mac apps were first built
before it and were rebuilt with it later on 14 Nov 2026: a phone or Mac app downloaded before
then has to be downloaded again. To start a garden on the PC instead, *Start one on this PC*.

With its window closed, OpenGarden stays in the notification area; a click on its mark opens the
panel. **Open at login** is on This PC's page (it puts OpenGarden in your own Startup list, as
the Run key in the registry; switching it off takes it out).

## What it does, and how

**Finding members.** Through Windows' own mDNS (DNS-SD, Windows 10 1809 and later), so it lives
beside Windows' responder and its firewall rules: the same `_opengarden._tcp` announcement as the
phone and the Mac. Codes and invites carry only the PC's Wi-Fi and Ethernet addresses: Windows
also has addresses on virtual networks (WSL, Hyper-V, VPNs) that a phone can't reach.

**The clipboard.** Text with its HTML, images (PNG, JPEG, GIF, and bitmaps made into PNG), and
files copied in Explorer, up to the core's limits. Password managers on Windows mark a copy with
`ExcludeClipboardContentFromMonitorProcessing`, `Clipboard Viewer Ignore`, or
`CanIncludeInClipboardHistory`/`CanUploadToCloudClipboard` set to 0: such a copy is shared marked
sensitive, as a Mac shares one marked concealed. What the garden puts on the clipboard is kept out
of Windows' own cloud clipboard (it would hand it on a second time), and a sensitive copy out of
clipboard history too. Received files are kept in `%LOCALAPPDATA%\OpenGarden\inbox`, the last
five sets.

**Hand-off.** The AirPods must be paired with the PC in Windows' Bluetooth settings.

- *Seeing them*: the AirPods' own Bluetooth LE broadcasts say whether they are worn and what their
  device is doing. A Mac's Bluetooth knows which broadcasts are from the AirPods it is paired
  with; Windows doesn't, and can't ask the AirPods (that takes a Bluetooth channel Windows doesn't
  let apps open). So the phone puts the AirPods' identity key in the garden (`irk` in their
  record), once it has connected to them with this version, and the PC tells their broadcasts from
  anyone else's with it. Until it has the key, the closest AirPods (within a metre or two) are
  taken to be them.
- *Taking*: first a Bluetooth link to them (an uncached service query makes Windows open one). The
  AirPods drop the device that had them about half a second later, and the link counts as a
  source, so a Mac's Smart Routing leaves them alone; a query every 2 s keeps Windows from closing
  it. Then the Bluetooth audio driver's own one-shot connect (what the Connect button in Sound
  settings does). Windows ignores that until about 10 s after a fresh link, so the one-shots start
  8 s after it, every 1.5 s. A take from a busy device takes 11 to 13 s, with no sound anywhere
  meanwhile; the core allows a PC 15 s. Without the link first, the one-shot does nothing while
  another device holds them. Each take's stages and timings go into `handoff.log`.
- *Letting go*: the driver's one-shot disconnect. While stereo audio is streaming, Windows accepts
  it but keeps the stereo connection (only the hands-free one goes), so a person sending them away
  mid-song doesn't work yet. Hand-off doesn't need it: the AirPods drop the PC themselves when
  another device takes them.
- *What plays*: an app's sound session that isn't system sounds and isn't silent. Pausing is the
  system media controls, the ones the media keys drive.
- *Beacons*: Windows doesn't let an app broadcast a bare service UUID, so the PC advertises a
  Bluetooth service with that UUID instead; phones and Macs hear the same UUID either way. It
  needs a Bluetooth adapter that can advertise (most built-in ones can).
- Going to sleep, the PC lets the AirPods go first, as a Mac does.

**Where it keeps things.** `%LOCALAPPDATA%\OpenGarden`, which Windows never copies to another PC
(the garden's key is in there, and a copy would be a second this-PC).

## Building

Needs a JDK 17 or later (one with `jpackage` to package it) and Visual Studio 2022 or later with
the C++ tools ("Desktop development with C++", or the Build Tools). The Android SDK isn't needed:
without it the build leaves the phone app out.

```bat
gradlew :windows:run                     :: from source (builds the native layer first)
gradlew :windows:snapshots               :: every screen to windows\build\snapshots, and icon.ico
powershell -File windows\package.ps1     :: the release installer, into build\release
```

To try it beside a garden you use: `set OPENGARDEN_JVM_ARGS=-Dopengarden.folder=C:/temp/pc
-Dopengarden.debug=true` before `gradlew :windows:run` (a garden of its own, and it prints its
codes). A packaged app takes the same with `JAVA_TOOL_OPTIONS`.

## What has been checked

On 14 Nov 2026, on an ASUS Zephyrus G14 with Windows 11 (build 26200):

- The native layer: this PC's name, model, Windows, laptop; its Wi-Fi address chosen over the WSL
  one; Bluetooth LE able to listen and advertise; mDNS hearing the real phone and Mac in a garden
  on the same Wi-Fi; a beacon advertised (not yet heard by another device).
- The installer: installing for one person, the installed app starting, and uninstalling (the
  app and its shortcuts gone, the garden kept).
- The app from source and the packaged app: joining a garden by its code
  (`tools/peer` letting it in, as a phone would), linking, the device list, the garden kept and
  opened again after a restart, a second copy handing over to the first.
- The clipboard both ways with `tools/peer`: text, an image, a file, a password manager's copy
  arriving marked sensitive, and an image from a member the PC isn't linked to (passed on by
  another).
- Every screen drawn (`gradlew :windows:snapshots`), in light and dark.
- Hand-off, with AirPods Pro in someone's ears, the PC in a real garden with two Pixels and Macs:
  music playing on a Pixel, play pressed on the PC, and OpenGarden on the PC took them in 12.4 s
  (link 1.0 s) and kept them. Streaming from the PC held for minutes in four runs. (Earlier the
  same day, while test builds on the other devices were being changed, the PC lost them 4 to 5 s
  into streaming three times; it hasn't happened since.) And back: play pressed on the Pixel while
  the PC played, the PC gave way, and the AirPods were on the Pixel 1.3 s after it asked, with no
  moment free.

Not yet checked, because it needs a person or a device that wasn't there: hand-off between the PC
and a Mac; the panel from the notification area by hand; Windows 10.
