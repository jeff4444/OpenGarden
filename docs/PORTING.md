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
  On a Mac or PC, "started by the person" for that means a press (click, tap, key, media key)
  at most 2.5 s before the sound began: moving the pointer isn't one, so a video preview that
  plays where the pointer rests doesn't interrupt a playing phone.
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

## Found while moving the phone side over (14 Nov 2026)

- **macOS ends a process that touches Bluetooth without the words that ask for it.** Run outside
  the app bundle (as tests do), the Mac's native layer was stopped the moment hand-off asked
  about the AirPods, and the clipboard and Bonjour went with it, silently. Bluetooth has a native
  process to itself now (`radio` in `mac/.../Main.kt`); whatever happens to it, the rest carries on.
- **Android allows no network on the main thread, not even to 127.0.0.1.** A switch flipped on a
  screen that sends one line to the helper fails without a sound if it sends from there.
- **Developer options are off on every new phone, and Android won't say whether they are.**
  "Open Developer options" opens nothing on a phone that has them off. Asking Android doesn't
  help: a Pixel 6a on Android 17 with them on tells an app they are off (the shell is told the
  truth, and so is an app on the emulator, which is why this was missed there). So the step goes
  by what happens: it opens Developer options, and only if that screen closes itself at once does
  it say they are off and offer About phone. That last case has only been seen on the emulator.
- **Settings can be opened at one row.** Opening a Settings page with the key of one of its rows
  (`:settings:fragment_args_key`, also inside `:settings:show_fragment_args`) scrolls to that row
  and lights it up. The step opens Developer options at Wireless debugging (`toggle_adb_wireless`).
  It needs a fresh page: one left open from before comes forward as it was.
- **Test on the real phone.** The emulator is a different build of Android and answers some
  questions differently.
- **The earbuds scanner compared two clocks** (wall time when a broadcast was heard, time since
  boot when asking how old it was), so a broadcast heard once counted as fresh for ever. Hand-off
  decides on that freshness; fixed in `BLEManager`.
- **A take that fails must not be retried at once.** A phone holds the song while it takes the
  earbuds; trying again every time the song resumes would pause it over and over. The engine
  waits a minute unless the person asks.
- **A device that has just joined is offered things before it knows who is in the garden.**
  Pictures offered in that moment were dropped as "for a device I don't know"; a feature now
  hears when the device list changes and asks again.
- **Shizuku is not needed.** The helper is the shell already, so it holds the virtual head
  tracker; one one-time step covers the clipboard and spatial audio.
- **"Nearby" is not "sharing".** The first copy on the Mac after the switch-over never reached the
  Pixel 6a, and the Mac said "Shared with Pixel 6a" all the while: the phone had been updated in
  place, so it was never shown the one-time clipboard step, and nothing said it was still to do.
  A member now says whether it shares, and the screens say who doesn't.
- **A phone grabbed the AirPods' sound whenever its link to them came back.** LibrePods' ear
  detection turns the sound on and presses play when a bud goes in. After any reconnect (and two
  seconds after connecting, even if the link had dropped again) the first ear report looked like a
  bud going in, so a phone took the AirPods from a Mac playing music, the Mac took them back, and
  round it went every few seconds. Ear detection now only touches this phone's own sound, or sound
  it switched off itself when the buds came out; an SDP answer is no longer taken for a connection.
- **AirPods stay linked to every Mac on the same Apple account.** The Mac that isn't playing them
  still sees them connected and said "away", and a phone that heard it last took the AirPods as
  free. The busiest word now wins. Each Mac still counts a link as "here"; telling the Mac that has
  their sound from one that is only linked is left for the hand-off work.
- **Taking two screens off at once left the phone's window blank** (the screen switcher slides one
  at a time). After a scan the phone goes back one screen.
- **The scanner took the app down when there was no camera to be had.**
- **The helper's launcher narrowed the app's hidden-API exemptions.** LibrePods exempts everything
  (hiddenapi.cpp) so it can open the AirPods' channel; the launcher's HiddenApiBypass call for
  Conscrypt replaced that list with Conscrypt alone. Once the helper had been started from the
  app (after every update, for one), the phone couldn't open the AirPods' channel until the app
  restarted: "Couldn't reach them", and takes that couldn't connect. The launcher now exempts
  everything too. (Since the Play build, the app exempts only `android.bluetooth`, in plain text,
  and the launcher keeps that beside Conscrypt.)
