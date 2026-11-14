# Porting notes

What the two older projects taught, kept here so the port doesn't lose it. The full sources are
ClipBridge (`~/Documents/projects/clipbridge`) and the hand-off work in the LibrePods fork
(`~/Documents/projects/librepods`, `macos/handoff` and `research/handoff`).

## Clipboard (from ClipBridge)

**On the phone**

- Reading the clipboard in the background needs the shell user. The helper is the app's own
  APK run with `app_process` as uid 2000, started over the phone's own Wireless debugging
  (libadb-android), from a wrapper loop that restarts it; killed by exact command line.
- The pairing code is typed into a notification's reply field: Android stops its pairing server
  when Settings leaves the foreground, and the notification shade is the one place to type
  without that. The pairing port is random per dialog: look it up by mDNS when the code is sent.
- Other phones advertise the same adb services: keep only those that resolve to this phone's
  own addresses, and resolve one at a time. Pair to the Wi-Fi address; reconnect on 127.0.0.1.
- libadb crashes on non-ASCII in the command it runs: escape everything as `\uXXXX`.
- The launcher must stay alive until the helper has written its pid and detached.
- An app update moves the APK: the helper watches its own APK path and exits so the wrapper
  restarts it from the new one; the app treats a helper from another path as stale.
- `IClipboard`'s methods change shape between Android versions: find them by name and fill the
  arguments by type (package `com.android.shell`, user 0).
- The shell can read clipboard URIs with the `content` tool but cannot grant URIs to other
  apps, so received files are served by an exported provider that only the shell may write to.
- A locked phone returns nothing from the clipboard: check after unlock and write again.
- Android reports a copy twice: wait 120 ms. Record what is being written before writing it, so
  the report of the write is known for an echo.
- Starting after a reboot is a job, not a foreground service (Android 15 forbids the latter).
- Never wake a sleeping phone for a copy; never use the mobile network.

**On the Mac**

- Poll the pasteboard's change count every 0.15 s and wait 0.05 s more: apps fill it in steps.
- Skip copies marked transient or auto-generated; a concealed one is a password (keep the mark).
- Never touch a copied file on the main thread: reading even its size can stop on a
  permission prompt. Open each once on a background queue first.
- A copy is an image only when there is no real text beside it (spreadsheets copy a picture of
  the cells too). Pass PNG and JPEG through untouched; convert TIFF and HEIC to PNG.
- Put received file addresses on the pasteboard at once, not lazily, so they outlive the app.
- Mark what the app itself wrote, and step past its own change, so it isn't sent back.
- New in OpenGarden: write received copies for this Mac only (`.currentHostOnly`), or Apple's
  own sharing between a person's Macs would hand them on a second time.

**Rules both sides share (now in `core`)**

- Whatever is on a clipboard when the app starts is stamped "now" with no contents: a restart
  neither sends old contents nor is handed them.
- Stamps only move forward, so devices whose clocks disagree still agree on which copy is newer.

## Hand-off (from the LibrePods fork)

- AirPods keep two hosts only when both show Apple's vendor ID, which an unrooted phone can't.
  With a phone in the picture, whoever connects last has them. So devices hand them over.
- The AirPods' own broadcast says who has them and whether that host is playing: after
  `4c 00 07 19`, the host-state byte is flags (0 none; bit 0 playing; bit 1 call; anything else
  silent), and macOS decrypts the tail, whose bytes 4 to 6 are the end of the holder's address.
- Android keeps AirPods saying "playing" for about 5 s after a pause, so devices also say
  their own state (busy, idle, away, taking) by Bluetooth beacon, heard in 0.1 to 0.5 s.
- The rules: never take from a call; a short sound never moves the earbuds; sound that the
  person started takes them from an idle device at once (0.15 s), other sound after 1.5 s; the
  newest play wins over a playing device only when started by the person, after 1.5 s, and
  not for five minutes after being overruled; with nothing playing, they follow the device in use.
- Measured: Mac takes in about 1.3 s, phone in about 2.1 s, from a playing device about 5 s.

**Found while mapping the old code, to fix as it moves**

- The phone's "seen recently" check compares two different clocks, so every AirPods advert
  always counts as fresh (`BLEManager.getCandidateDevicesForProxConnect`).
- The phone's beacon keeps advertising after its service is destroyed.
- Parts of the phone's code read the host-state byte as a list of values instead of flags, so
  a Mac that has been silent a while (0x08) counts as busy for auto-connect.
- When the Mac yields to a phone's "taking", it then treats the loss as unexpected and mutes.
- The Mac never says "taking" and the phone never listens for it; with several devices both must.
- An idle host: the Mac waits 0.15 or 1.5 s before taking; the phone takes at once.
