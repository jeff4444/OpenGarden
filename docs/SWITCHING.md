# Switching over to OpenGarden

OpenGarden now does what ClipBridge and the LibrePods fork (with its Mac helper) do. They can't
run side by side on the same device: two things deciding where the AirPods go fight each other,
and two clipboard programs pass each copy round twice. So each device switches over in one go,
and a few of the steps are ones only the person holding the device can do.

Until a device has switched, leave its old apps running; the devices that haven't switched keep
working with each other as before.

## A Mac

1. Quit **LibrePods Handoff** (its menu-bar item, Quit) and **ClipBridge** (its menu-bar item,
   Quit). To stop ClipBridge coming back at login:
   `launchctl bootout gui/$(id -u)/dev.clipbridge.agent`
2. Install and open OpenGarden: from a release (open the disk image and drag OpenGarden onto
   Applications; the release's notes say how to get past macOS's first refusal), or from source
   with `mac/bundle.sh install`.
3. macOS asks twice, once each: **Bluetooth** (to see and move the AirPods) and **devices on
   your local network** (to find the garden). Allow both. Each new build asks again until the
   app is signed with a real identity.
4. If this Mac isn't in the garden yet: on a phone that is, Add a device, A Mac, and scan the
   code the Mac shows.

## A phone

1. Install OpenGarden: download the APK from a release and open it, or from source
   (`./gradlew :android:app:assembleFullDebug`, then `adb install -r` the APK).
2. Open it. Join the garden by scanning the code another phone shows (Add a device), or start one.
3. Allow what it asks for.
4. **Share what you copy**: follow the three steps on that screen (Wireless debugging on, Pair
   device with pairing code, type the six digits into OpenGarden's notification). Leave
   Wireless debugging on afterwards: OpenGarden uses it to start again after the phone restarts.
5. Force-stop **LibrePods** and **ClipBridge** on that phone, or uninstall them. Only one app
   can hold the AirPods, and only one should share the clipboard.

## What to check afterwards

- Copy on any device, paste on any other.
- With AirPods in: play something on the Mac, then on a phone, then on the Mac again; they
  should follow, and a short sound should not move them. Compare with what was measured on
  14 Nov 2026: the Mac took them in about 1.3 s, a phone in about 2.1 s.
- On the phone, the AirPods' page, "Configure automatic connections": the same three choices
  as on the Mac.
- On a phone with AirPods connected, spatial audio: the AirPods' page, "System-wide spatial
  audio". It needs the same one-time step as the clipboard, and nothing else installed.

If something is off, every device keeps what hand-off did, and why, in a small file (device ids cut
short, nothing private):

- a phone: `adb shell run-as dev.opengarden.dev cat no_backup/handoff.log`, or
  `adb shell am broadcast -a me.kavishdevar.librepods.DEBUG_HANDOFF -p dev.opengarden.dev`, which
  writes what hand-off sees now and the log's last lines to `adb logcat -s LibrePodsService`;
- a Mac: `~/Library/Application Support/OpenGarden/handoff.log`;
- a PC: `%LOCALAPPDATA%\OpenGarden\handoff.log` (from a Windows build made after this was written).

`adb shell cat /data/local/tmp/opengarden/daemon.log` is the phone helper's own log (kinds and
sizes only, never what was copied).
