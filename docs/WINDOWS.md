# The Windows app

A Windows PC is a member of the garden like a Mac: it joins by showing a code a phone scans,
shows every device, shares the clipboard, and takes the AirPods when something plays on it.
Almost all of it is the Mac app's own code (`desktop/`); what is Windows' alone is small:

| Where | What |
|---|---|
| `windows/src/.../WindowsPlatform.kt` | How a PC describes itself, where it keeps the garden, its addresses, finding members |
| `windows/src/.../Main.kt` | The notification area, the title bar, opening at sign-in, one copy at a time |
| `windows/src/.../WindowsSources.kt` and the files beside it | What the PC shows on its device page: `WindowsOverview`, `WindowsFiles`, `WindowsPhotos`, with `Thumbnails` and `FolderWatch`; `PagesCheck` tries them on the PC |
| `windows/native/` | The native layer, C++: the clipboard, mDNS, Bluetooth, the sound output, media, the battery, thumbnails |

The native layer is to Windows what `mac/native` is to macOS: a small program with no window
that the app starts and speaks to in lines of JSON, with the same commands (`pasteboard.*`,
`bonjour.*`, `earbuds.*`, `beacon.*`, `media.pause`, `speakers.quiet`) plus its own
(`system.info`, `net.addresses`, and for the device page, in `pages.cpp`: `power.status`,
`media.now`, `media.control`, `overview.watch`, `shell.thumbnail`). It makes no decisions; the
core does.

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

**Send to and dragging out.** Each device in the garden that takes files is an entry in
Explorer's Send to (on Windows 11 under "Show more options"), with its picture: the installed app
keeps shortcuts in `%APPDATA%\Microsoft\Windows\SendTo` (it lists the ones it made in
`%LOCALAPPDATA%\OpenGarden\send-to.txt` and touches no other). Explorer's newer Share sheet would
need OpenGarden to be a packaged (MSIX) app with a signed package identity; that is the step to
take if Send to isn't enough. Files and photos dragged out of a device's page into Explorer are
virtual files from `opengarden-drag.dll` (windows/native/drag), which the app loads into itself:
Explorer copies them after the drop with its own progress, while the app fetches each into
`%LOCALAPPDATA%\OpenGarden\drag` first. Uninstalling leaves the Send to entries behind (they then
point at nothing): delete them from that folder.

**What other devices do here.** When another device shows or uses this PC's screen, uses its
camera, copies files off it or sends it some (and so on: core/.../activity), the person is told in
Windows' own notifications (`notify.*` in windows/native/src/notify.cpp), as on a Mac
(ActivityNotices decides which, for both; something only looked at goes straight into the
notification centre, with no banner or sound), and the mark in the notification area has a red
dot while something goes on. *Show in Explorer* is done by the native layer as it is pressed
(SHOpenFolderAndSelectItems): Windows lets the process pressed bring a window to the front only
for a moment, and Explorer asked by the app comes up behind everything. OpenGarden isn't a packaged app, so it gives itself an app ID,
`dev.opengarden.OpenGarden`, under `HKCU\Software\Classes\AppUserModelId`, with its name and
icon (`%LOCALAPPDATA%\OpenGarden\notify-icon.png`). *Stop*, *Show in Explorer* and a press on
the notification come back through a COM class, `HKCU\Software\Classes\CLSID\{6ADC0E97-…}`,
which the native layer registers while it runs (when OpenGarden isn't running, Windows starts
OpenGarden.exe for a press). Windows shows such notifications from an unpackaged app only when a
Start menu shortcut carries that app ID and class: the app gives them to the installer's shortcut
(or makes one), and its process carries the same app ID, so the taskbar keeps its window with the
shortcut. (A link scheme registered for the person, `opengarden:`, was tried first for the
buttons: Windows wouldn't open it from a notification, and offered an app from the Store
instead.) Uninstalling leaves the two registry keys behind, like the Send to entries.

**Hand-off.** The AirPods must be paired with the PC in Windows' Bluetooth settings.

- *Seeing them*: the AirPods' own Bluetooth LE broadcasts say whether they are worn and what their
  device is doing. A Mac's Bluetooth knows which broadcasts are from the AirPods it is paired
  with; Windows doesn't, and can't ask the AirPods (that takes a Bluetooth channel Windows doesn't
  let apps open). So the phone puts the AirPods' identity key in the garden (`irk` in their
  record), once it has connected to them with this version, and the PC tells their broadcasts from
  anyone else's with it. Until it has the key, the closest AirPods (within a metre or two) are
  taken to be them. With their encryption key too (`enc`), the broadcasts say which device has
  them: the end of its Bluetooth address, in the encrypted part. That counts more than Windows'
  own word: Windows keeps the AirPods' output up for a long while after another device took them
  (19 s seen, with a Mac), while the broadcast says so at once. So the PC is only "here" while the
  broadcasts, since the output came up, don't name another device twice in a row (during a call
  here one broadcast named a phone for a moment while the sound went on here), and a take only
  succeeds then.
- *Checking itself*: the native layer also reports the earbuds' Bluetooth link (Windows'
  connection status, kept current by listening for its changes), whether their sound output is
  there, whether it is the default, and whether hand-off has silenced the speakers. The core's
  health checks use these, and when a gap lasts, ask for it to be put right: the one-shot connect
  for their sound (with the link brought up first, if it is down), or making them the output.
- *A call here*: one app (not OpenGarden) with a running sound session on a microphone and on an
  output at once, as Meet in Chrome or Edge, Teams and Zoom do; a microphone alone (voice typing,
  a recorder) isn't a call. A call counts as sound here even while nobody talks. A call takes the earbuds from an idle device. While it goes on with
  them here, their hands-free microphone is the default (Windows only switches the output by
  itself), and their output the communications output; a take brings their stereo audio only, so
  if their hands-free microphone isn't up, the PC asks for it with the one-shot connect (every
  6 s, three times at most). Once per call, so one the person picks during it stays; the one from before comes back
  when it ends, even after a crash (kept in `call-microphone.txt` until then).
- *Taking*: first a Bluetooth link to them (an uncached service query makes Windows open one). The
  AirPods drop the device that had them about half a second later, and the link counts as a
  source, so a Mac's Smart Routing leaves them alone; a query every 2 s keeps Windows from closing
  it. The query goes even when Windows says the link is already up: that can be a stale one, kept
  from before another device took them, which dropped under a take on the rig. If the link drops
  before their sound comes, the take links again, holds it as at the start, and waits for the swap
  anew. Then their sound. On a PC whose Bluetooth audio goes through AMD's offload (this Zephyrus),
  Windows takes their classic stereo output away 9 to 15 s after the link and makes an "AMD
  Bluetooth Render Audio Device" one for them (the swap: a stereo output that was there at the
  link going away; one coming back, as Windows does a while after another device took them,
  isn't it). It connected that one by itself 20 s after the swap (20.0 to 20.9 s on the test rig
  on 2 Dec 2026, whatever the PC sent to their stereo output), until their hands-free link had
  once been up with this PC (a call here first brought it up): from then on Windows connected
  their stereo output at the swap, 0.1 to 0.4 s after it, and brought hands-free back with it on
  every connect, 19 takes in a row at 9 to 21 s in all. That lasted through their hands-free
  link alone being dropped and through the AirPods going into their case; a reboot is untested.
  So at the swap, if their hands-free microphone isn't up, the take sends the audio driver's
  one-shot connect (what Sound settings' Connect does) to it: the first take was 14.8 s with it,
  and their sound stayed stereo (no hands-free output came up). After the swap the take waits,
  with one backstop one-shot 22 s after it if the sound still isn't there. A take there lasted
  about 30 s before; it may go on
  until 38 s after the link, 40 s at most, and the core allows a PC 42 s; or, if the AirPods
  only come over late (their broadcast first names the PC well into the take), until 38 s after
  that, a minute at most, as Windows brings their sound 25 to 35 s after they come. On a PC without the
  offload there is no swap, and one-shots go from 16 s after the link, every 6 s. A take that
  begins on a leftover link (Windows still linked, their output up, while the broadcast names
  another device) drops it first and links afresh: on one, the AirPods moved only 8 to 13 s in,
  one-shots or not, and Windows connected their sound 35 s after that. Given up
  sooner, the link closes, the AirPods are free, and a Mac takes them. Without the link first,
  the one-shot does nothing while another device holds them. Each take's stages and timings go into
  `handoff.log` (with the swap's time); one that failed while the broadcasts name another device
  says so, with the end of that device's address.
- *Letting go*: the driver's one-shot disconnect. Windows accepts it but may keep the stereo
  connection (only the hands-free one goes): on this PC, after a send-away, the link and their
  stereo audio were still up 30 s later. So 1.5 s after it, if the link is still up, the PC drops
  the link itself (the Bluetooth radio's disconnect, what Settings' Disconnect does), and the
  stereo connection goes with it. Every default output that is theirs (media, console and
  communications, which Windows also moves to them) goes back to the one from before they came;
  if there was none (the app started with them already here), to another output that is up, the
  speakers first. The outputs go back as soon as they've gone by themselves too (their broadcast
  names another device, or their sound has been down a second): Windows kept them the default
  for about 20 s either way. And once the broadcast has named another device twice in a row, the
  link they left behind is dropped, so the PC's next take starts afresh.
- *What plays*: an app's sound session that isn't system sounds and isn't silent. A music or video
  app's counts at once, and goes on counting through a song's quiet moments (1.5 s); another app's
  counts once it has gone on 0.5 s, until 0.5 s after it stops, so a 1 s chime reads as 1 s.
  Pausing is the system media controls, the ones the media keys drive.
- *Beacons*: Windows doesn't let an app broadcast a bare service UUID, so the PC advertises a
  Bluetooth service with that UUID instead; phones and Macs hear the same UUID either way. It
  needs a Bluetooth adapter that can advertise (most built-in ones can).
- Going to sleep, the PC lets the AirPods go first, as a Mac does.

**Its device page.** What another device sees when it opens the PC: its Overview, Files and
Photos. A PC offers no Contacts, Notifications or Messages, so those tabs never appear for it.
Nothing needs a permission, and nothing is gathered ahead of a request.

- *Overview*: the battery and whether it is plugged in (a laptop's; none on a desktop), from
  `GetSystemPowerStatus`; the system disk, free of total; "Windows 11" or "Windows 10"; Wi-Fi or
  Ethernet, from the same adapters the garden's addresses come from; and what is playing, from the
  system's media controls (the media flyout's, the ones the media keys drive): the title and
  artist, the app as the Start menu names it, and where it is heard ("its speakers", or the
  output's name). Play, next and previous go to that app; pause is hand-off's own `media.pause`.
  A change to the battery or to what is playing is told to pages that are open. No Ring.
- *Files*: the person's own folders, Desktop, Documents, Downloads, Pictures, Music and Videos,
  where Windows says they are (`SHGetKnownFolderPath`, so a folder moved into OneDrive is found
  there), and nothing outside them: every path asked for is checked, links and junctions followed,
  to lie inside one. What Explorer hides (hidden and system files) isn't listed. Folders come
  first, then names as Explorer sorts them, the newest, or the largest, 200 at a time. Thumbnails
  are the shell's own (`IShellItemImageFactory`: Windows' thumbnail cache, or the file type's own
  thumbnail maker, so videos, HEIC photos and PDFs have them); without the native layer, JPEG,
  PNG, GIF and BMP get one made in Java. Files sent to the PC go to Downloads, or the folder that
  was open, through a hidden partial file put in place under its own name or "name (2).ext",
  never over another file.
- *Files only in OneDrive* (its "online-only" files: most of a OneDrive Pictures folder, often):
  reading one downloads it, so nothing that only lists or shows thumbnails reads them. Their
  thumbnails come from OneDrive through the shell, and while OneDrive isn't running they have none;
  a photo's size isn't read from them. Opening one (a preview, or the file itself) downloads it, as
  Explorer would; when OneDrive can't fetch it (not running, or offline) that is said at once, not
  part way through.
- *Photos*: what is in Pictures, and in Camera Roll and Screenshots wherever they are kept, newest
  first. Its albums are Camera Roll, Screenshots, the pictures loose in Pictures, and each folder
  in Pictures that holds any. When one was taken comes from its name where the camera or Windows
  put the time there (`IMG_20261114_140512`, `Screenshot 2026-11-14 140512`,
  `WIN_20261114_14_05_12`), else from when the file was made or last changed, whichever is
  earlier: reading each photo's own details would mean opening every file, and downloading those
  that are only in OneDrive. Photos sent to the PC go to `Pictures\OpenGarden`, as on a phone.
- *Changes*: once a page has asked for files or photos, the folders are watched, each whole tree
  at once (`ReadDirectoryChangesW`, through Java's watch service), and a folder that changed is
  told at most once a second.

**Its screen on a phone.** OpenGarden Media for Windows (`opengarden-media.exe`, beside the native
layer; `windows/native/media`) sends the PC's screen in a live session (the `computer` kind, see
[PROTOCOL.md](PROTOCOL.md)), asked for from the phone (the PC's page, *Show its screen*) or from
the PC (*Show this PC on a phone*, which opens Windows' own capture picker for the screen or a
window). Windows.Graphics.Capture takes the picture (Windows draws a yellow border round what it
captures; nothing asks permission); the graphics card's video processor makes it NV12 at the
session's size, and Media Foundation's hardware H.264 encoder encodes it (low latency, no
B-frames, Annex-B, the SPS and PPS before every key frame). The sound is WASAPI loopback of the
default output, 20 ms PCM packets. The phone may use the PC by touch, mouse and keys through
`SendInput`, except a program running as administrator, which Windows keeps input from; whatever
the phone still holds down when the session ends (a shortcut cut off half way, a drag) is let go
then, not left held (`--test-release` checks it, sending nothing). Media starts with the app, so that the encoder (AMD's takes 3 s to start the first time in a process)
is warm before anyone asks. The session's port is listened on by the app itself and handed to
Media (`WSADuplicateSocket`): Windows Firewall takes the phone's connection as OpenGarden's, which
was allowed when it first ran, and asks nothing for Media. `opengarden-media.exe --self-test
docs/live-vectors.json` checks the session's connection against the protocol's vectors.

**A phone's screen on the PC.** Media also watches: a phone's screen or one of its apps in a window
of its own, from the phone's *Show on* or the PC's screens. Windows' own decoder takes the picture
on the graphics card (H.264 on every PC; H.265 only where Windows' HEVC Video Extensions are
installed, so the PC offers only what it really decodes), and the video processor draws it into
the window straight from NV12, the bar over it in Direct2D. A click is a tap, a drag a swipe, the
right button Back, the middle one Home; the wheel scrolls; a touchpad's pinch (Ctrl with the wheel,
as Windows gives it) is two fingers pinched around the pointer, and a touchscreen's fingers go as
the phone's own, so two pinch there too (`--test-pinch` checks the touchpad's, in a window off the
screen); what a key types goes as text (so the
PC's keyboard layout and input methods decide it), Enter, the arrows and shortcuts as keys. The
sound plays 50 ms behind, on the PC unless *Sound here* is off (an app's too: a Mac plays an app's
200 ms behind, smoother, and holds its picture back to match, which a PC doesn't yet). `opengarden-media.exe --test-decode 3` encodes the screen and decodes it
again, and says which codecs this PC decodes.

**A window, not the whole screen.** With *Show this PC on a phone* the person may pick one window.
Its picture follows its size (a window picked minimized, restored, or resized: the encoder is made
again at the size it comes in, and the phone told), and a press, a touch or a key from the phone
brings it in front first, as the person's own click would, so that it reaches that window and not
whatever covered it.

**A phone's camera as the PC's webcam.** *OpenGarden Camera* is a camera other apps on the PC can
choose (Camera, Teams, Meet in a browser): a device's camera feeds it while an app reads it, at
exactly the size the app chose (1280x720 or 1920x1080, 30 a second), and stops when the last app
closes it; with nothing feeding it, apps see a still card. It is a media source Windows' Camera
Frame Server loads (`opengarden-camera.dll`, `windows/native/camera`), so it has to be installed
for the whole PC, once: the first time *Use as this PC's camera* is switched on (the Camera tab of
a device that shares its camera), Windows asks to let OpenGarden make a change, and
`opengarden-camera-setup.exe --install` copies it to `C:\Program Files\OpenGarden Camera` (where a
service may read it) and registers it in HKLM. The setup is the only part of OpenGarden ever run as
an administrator, and since it runs from the person's own folder it trusts nothing there: it loads
only Windows' own known DLLs (its C runtime is built in), and copies only the camera it was built
with, checking the bytes it read against a SHA-256 built into it and writing those same bytes. An updated OpenGarden carrying a newer camera
installs it again the same way; if the Frame Server still has the one before loaded (it keeps a
camera until it stops), the setup restarts the Frame Server so the new one is used at once. Media makes the camera (MFCreateVirtualCamera, for this session
and this person) whenever it runs, so apps list it while OpenGarden runs. The pictures pass through
a section of memory the camera makes for the person whose Media made it, under their SID, which
only their own programs at medium integrity may open, not another person signed in at the same PC.
The camera learns whose it is from the device's security descriptor, which Windows' camera service
writes for that person (a program can't), through the symbolic link the Frame Server gives it;
when it can't tell, it shows its still card and says why in the Application log (source
"OpenGarden Camera"). `--test-camera-others` checks that another person couldn't open it. Removing OpenGarden in Settings leaves the camera installed (the installer is
the person's own and can't touch Program Files): `opengarden-camera-setup.exe --uninstall`, run
as administrator, removes it. `--test-camera <dll>` reads the camera made from the DLL in that one
process, and `--test-camera-device` reads the installed one as an app would.

**Where it keeps things.** `%LOCALAPPDATA%\OpenGarden`, which Windows never copies to another PC
(the garden's key is in there, and a copy would be a second this-PC). Thumbnails the shell makes
pass through `shell-thumbnails` in it for a moment, and are deleted as soon as they are read.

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

A change to `windows/native` or `windows/src` reaches people only in a new installer: after one,
`powershell -File windows\package.ps1`, then `powershell -File windows\package.ps1 upload` to add
it to the release.

### Checking the device page on the PC

Until the core's device services are in, no other device can open the PC's page, so its sources
are tried on the PC itself. What these print is counts and shapes, not names; where a command
would show a title or a path, it is blanked.

1. Build the native layer: `windows\native\build.cmd`. It ends with no error, and
   `windows\build\native\opengarden-native.exe` is new.
2. Ask the native layer directly (PowerShell, from the repository):

   ```powershell
   $p = New-Object System.Diagnostics.Process
   $p.StartInfo.FileName = (Resolve-Path windows\build\native\opengarden-native.exe).Path
   $p.StartInfo.UseShellExecute = $false
   $p.StartInfo.RedirectStandardInput = $true
   $p.StartInfo.RedirectStandardOutput = $true
   [void]$p.Start()
   # Windows PowerShell puts a byte-order mark before the first line it writes: that line is lost, so it's an empty one.
   $p.StandardInput.WriteLine('')
   $pictures = [Environment]::GetFolderPath('MyPictures')
   # Files on this PC's disk, not ones only in OneDrive (attributes 0x400000 or 0x1000): those have no thumbnail while OneDrive isn't running.
   $onDisk = { ([int]$_.Attributes -band 0x401000) -eq 0 }
   $jpg = (Get-ChildItem $pictures -Recurse -File -Include *.jpg, *.png | Where-Object $onDisk | Select-Object -First 1).FullName
   $mp4 = (Get-ChildItem $pictures, ([Environment]::GetFolderPath('MyVideos')) -Recurse -File -Include *.mp4 | Where-Object $onDisk | Select-Object -First 1).FullName
   @('{"id":1,"do":"power.status"}', '{"id":2,"do":"net.addresses"}', '{"id":3,"do":"media.now"}', '{"id":4,"do":"overview.watch"}',
     (@{id=5; 'do'='shell.thumbnail'; path=$jpg; size=256; out="$env:TEMP\og-jpg.jpg"} | ConvertTo-Json -Compress),
     (@{id=6; 'do'='shell.thumbnail'; path=$mp4; size=256; out="$env:TEMP\og-mp4.jpg"} | ConvertTo-Json -Compress),
     (@{id=7; 'do'='shell.thumbnail'; path="$env:WINDIR\win.ini"; size=256; out="$env:TEMP\og-ini.jpg"} | ConvertTo-Json -Compress)
   ) | ForEach-Object { $p.StandardInput.WriteLine($_) }
   Start-Sleep 4
   $p.StandardInput.Close()
   $p.StandardOutput.ReadToEnd() -split "`n" | ForEach-Object { $_ -replace '"(title|artist|output)":"[^"]*"', '"$1":"..."' -replace '"addresses":\[[^\]]*\]', '"addresses":[...]' }
   ```

   Expect one line of JSON for each: 1 `battery` 0 to 100 with `ac` and `charging` on a laptop (no
   `battery` on a desktop); 2 `network` `"wifi"` (or `"ethernet"`); 3 `present` false with nothing
   playing, or, with something you started yourself in Spotify, Media Player or a browser,
   `present` true, `playing` true, a `title`, an `app` named as the Start menu names it, and
   `speakers` true on the PC's own speakers; 4 `ok`, then `{"on":"media.changed"}` at once (and
   `power.changed` when Windows tells the power state, and again when the charger goes in or
   out); 5 and 6 a `width` and `height` no more than 256, with `og-jpg.jpg` and `og-mp4.jpg` in
   `%TEMP%` real pictures (the photo the right way up); 7 `ok` false (an .ini file has no
   thumbnail, and the shell's icon is never given instead). A failure says which step and its code:
   `making the thumbnail: (0x8004B200)` is the shell having none, as for a file only in OneDrive
   while OneDrive isn't running. Delete the three `og-*.jpg` after.
3. With something you started playing yourself, sent the same way (the lines in `@( ... )`),
   `{"id":8,"do":"media.control","action":"next"}` skips to the next track (`ok` true) and
   `"previous"` goes back; with nothing playing, `ok` false. (`media.pause` is hand-off's, already
   checked.)
4. Ask the sources as another device's page would: `gradlew :windows:run --args=--check-pages`.
   No window opens and no garden is touched (it uses `%TEMP%\opengarden-check`). It prints the
   overview; every root, with how many things are in it and whether it is in OneDrive; pages
   through the biggest folder and tries the three sorts; makes sure system files, AppData and
   `..` aren't offered; reads a small file from its middle; lists the albums with their counts;
   makes a thumbnail and a preview of the newest picture and a thumbnail of the newest video, with
   how long each took; and waits for the native layer's events. It says how many files and photos
   are only in OneDrive (and whether OneDrive is running), tries the reading and thumbnails with
   ones on the disk, and makes sure a thumbnail of one only in OneDrive doesn't download it. It
   ends "Everything as it should be." and BUILD SUCCESSFUL; anything else is marked WRONG, and the
   build fails.
   `--args=--check-pages=write` also sends an 11-byte `OpenGarden check.txt` to Downloads,
   checks the watch told Downloads as changed, and deletes it.
5. Look at the timings it printed: the first albums list walks all of Pictures (a library of tens
   of thousands of photos should take seconds, not minutes), and a thumbnail from the shell's
   cache well under a second.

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

Not yet checked on a PC: the device page's sources and `pages.cpp`, written on the Mac on 14 Nov
2026 (C++ isn't built there). On the Mac the sources were tried against made-up folders, with no
native layer and with a stand-in for it answering in `pages.cpp`'s shapes: the roots and their
order, paging, the three sorts, nothing hidden and no link or `..` leading out, reading from an
offset, thumbnails and previews made in Java, sending into Downloads, a named folder and
`Pictures\OpenGarden` (names made safe, numbered, nothing left by one given up), the albums,
newest first by the time in a name, the watch telling a new photo, and the overview with and
without the native layer. "Checking the device page on the PC" is what is left.
