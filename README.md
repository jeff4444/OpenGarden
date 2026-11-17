# OpenGarden

**One garden for your Android phones, Macs, Windows PCs and earbuds.** Every device knows every
other device, so the things that usually only work inside one company's walls work across all of
them. Your AirPods follow you from phone to Mac to PC. What you copy on one device pastes on
another. You can open a phone's files, photos and texts from your computer, show a phone's screen
on a Mac and work it with the mouse, or use your phone's camera as your PC's webcam in a call.

No accounts, no servers, no cloud, no ads, no analytics. Your devices talk to each other directly
over your own network, and everything between them is encrypted with keys only your devices hold.

OpenGarden runs on **Android 13 or later**, **macOS 13 or later** on Apple silicon (screens and
cameras need macOS 14), and **Windows 10 (1809) or later** on x64 (the webcam needs Windows 11).

---

## Contents

- [Where it comes from](#where-it-comes-from)
- [At a glance](#at-a-glance)
- [Earbuds](#earbuds): [AirPods](#airpods), [AirPods readings and metrics](#airpods-readings-and-metrics), [Pixel Buds Pro 2](#pixel-buds-pro-2), [Spatial audio and head tracking](#spatial-audio-and-head-tracking), [Hand-off between devices](#hand-off-between-devices), [On the phone's screen](#on-the-phones-screen)
- [The garden](#the-garden)
- [Shared clipboard](#shared-clipboard)
- [Device pages](#device-pages)
- [Screens and casting](#screens-and-casting)
- [Cameras](#cameras)
- [The menu bar and tray panel](#the-menu-bar-and-tray-panel)
- [Setting up, and the phone's helper](#setting-up-and-the-phones-helper)
- [Look and feel](#look-and-feel)
- [What works where](#what-works-where)
- [Still to come](#still-to-come)
- [Building and testing](#building-and-testing)
- [How it's built](#how-its-built)
- [Licence and credits](#licence-and-credits)

---

## Where it comes from

OpenGarden brings two of my projects together into one app, and replaces both:

- **[ClipBridge](https://github.com/jeff4444/clipbridge)**, which I built: clipboard sync between
  a Mac and an Android phone, for text, images and files.
- **[My feature-enhanced fork of LibrePods](https://github.com/jeff4444/librepods)**, built on
  [LibrePods](https://github.com/librepods-org/librepods) by Kavish Devar and contributors, which
  brings AirPods features to Android. The fork adds:
  - Pixel Buds Pro 2 support;
  - AirPods hand-off between a Mac and an unrooted phone;
  - heart rate, the AirPods' studio-quality mic and recording;
  - a head-tracked spatial audio player;
  - the AirPods as Android's system-wide head tracker;
  - a head mouse;
  - much more besides.

Both live on in OpenGarden, on one shared core that every app runs.

---

## At a glance

- **Earbuds:** every AirPods setting on Android, from noise control to hearing protection, and
  full Pixel Buds Pro 2 control. Battery, heart rate, sound level, head motion and more.
- **Hand-off:** your AirPods move to the phone, Mac or PC you're using, by the same rules on
  every device.
- **Spatial audio:** head-tracked spatial audio, in a built-in player or for every app on the
  phone.
- **Clipboard:** copy on one device and paste on any other, for text, rich text, images and
  files. Passwords stay hidden.
- **Device pages:** open any device from any other: its battery, storage and what's playing, plus
  its files, photos, texts or iMessages, contacts and notifications. Ring a lost phone. Send files
  by dropping them on a device.
- **Screens:**
  - show a phone's screen on a Mac or PC and use it with the mouse and keyboard, or open its apps
    on a screen of their own while the phone stays locked;
  - bring a phone's sound, or its video, to the computer;
  - show a Mac or PC on a phone, and drive it like a trackpad, with pinch and three-finger swipes.
- **Cameras:** see through a phone's camera from a computer and take photos with it. Use a phone
  as a Windows PC's webcam in Teams, Meet or Zoom, upright however it's held. Or use another
  device's camera inside any app on your phone.
- **A menu bar and tray panel** for all of the quick things.
- **Private by design:** direct links, end-to-end encryption, a key per device, and no servers.

---

## Earbuds

All earbuds settings live on the phone. Hand-off works across phones, Macs and PCs.

### AirPods

What a pair offers follows a capability table for every model, from the original AirPods to
AirPods 4, AirPods Pro 1, 2 and 3, and AirPods Max.

**Noise control and sound**
- Noise control: **Off, Transparency, Adaptive or Noise Cancellation**. You choose whether Off is
  offered.
- **Adaptive strength** slider.
- **Personalized Volume.**
- **Conversation Awareness**: the AirPods lower the sound when you speak, and the phone lowers
  its own media too.
- **Equalizer**: Recommended, or Custom with Low, Mid and High (firmware 9 and later).
- **Noise Cancellation with one AirPod.**

**Hearing health**
- **Hearing Protection** (EN 352, AirPods Pro 3): limits media to 82 dBA, for loud workplaces.

**Stem presses and controls**
- **Single, double and triple press, set separately for each bud**: play/pause, next, previous,
  volume up or down, cycle listening modes, digital assistant, head mouse on or off, or nothing.
- An **"Automation apps"** action broadcasts the press to Tasker or MacroDroid.
- **Press and hold, per bud**, with your choice of which listening modes it cycles through.
- **Call controls**: answer with a press, and choose whether mute and hang up take one press or two.
- **Press speed** and **press-and-hold duration.**
- **Volume swipe** on the stem, and its speed.
- **Tone volume** for the AirPods' own chimes.

**Everyday**
- **Automatic ear detection**: taking a bud out pauses and putting it back resumes. Putting one
  in brings up a banner and the sound.
- **Microphone**: Automatic, Always Right or Always Left.
- **Pause media when you fall asleep.**
- **Optimized charge limit.**
- **Rename your AirPods**, written to the AirPods themselves.

**Connecting**
- **Connect to this phone automatically**, or **only when no other device is connected**.
- **Disconnect when not wearing.**
- A **Disconnect** button. After a manual disconnect, the app waits until you connect again.
- **Connect to this phone** from the garden.

**Heart rate** (AirPods Pro 3)
- Live **heart rate in bpm**, with start and stop.
- Each minute written to **Health Connect**.
- A **high heart rate alert** at a threshold you set, from 120 to 200 bpm.

**The AirPods' microphone**
- **Recorder**: records the AirPods' own studio-quality mic (AAC-ELD at 64 kHz) to WAV while your
  music keeps playing. Recordings are listed, ready to open or share.
- **AirPods as this phone's microphone** (experimental): every recording app hears the AirPods'
  mic, including the Camera app and voice typing. Calls are left alone.

**Head mouse**
- Move a cursor on the phone by turning your head.
- Left stem: click, double-click, scroll, and grab-and-drag.
- Right stem: Back, Home, recentre, off.
- Adjustable speed, from 0.4× to 2.5×.

### AirPods readings and metrics

| Reading | Detail |
|---|---|
| **Battery** | Left, right, case, or headset (Max), each with its charging state and the optimized-charging limit. The ring turns red at 25% or below. Read from three sources: the AirPods' own channel, the buds' Bluetooth broadcasts and the case's, so battery shows even when they aren't connected. The last known level is kept for a part that's away. |
| **Heart rate** | Live bpm (Pro 3), stored on the phone and written to Health Connect. |
| **Head motion** | The head's orientation (a quaternion), rotation rate (rad/s), and each bud's head-to-headphone transform, at up to 50 Hz. |
| **Ear state** | Each bud in your ear, out, or in the case. |
| **Case lid** | Open or closed; it drives the case card. |
| **What the AirPods are doing** | Idle, music, call, ringing or hanging up, on whichever device has them. Hand-off reads this. |
| **About** | Model name and number, serial numbers of the case and each bud, and firmware versions. |
| **In the garden** | "L 82% · R 87% · Case 53%", which phone they're with, and their picture by model and colour. |
| **For the curious** (debug mode) | Primary bud, which device the sound comes from and why, connected devices, where each battery reading came from and how old it is, the AirPods' packet log, raw packets, and the raw accelerometer, gyro and sound-level sensor services. |

### Pixel Buds Pro 2

OpenGarden talks to Pixel Buds over Google's own settings channel. It needs Google's Pixel Buds
app to be uninstalled or turned off; until then it shows the last values it read.

**Controls**
- Noise mode: **Off, Noise Cancellation, Transparency or Adaptive**, also from the banner and the
  notification.
- **Conversation detection.**
- **Touch controls** on or off.
- **Press and hold, per bud**: noise control, Assistant or Gemini, play/pause, next, previous,
  or check notifications. You also choose which modes it cycles through.
- **Equalizer**: five bands from low bass to upper treble, -6 to +6 dB. Presets: Default,
  Balanced, Clarity, Heavy bass, Light bass and Vocal boost, or your own.
- **Volume EQ**, **mono audio**, and **balance** from left to right.
- **Ear tip seal check**: plays a test sound, then grades each bud's fit and noise as Good,
  Adjust, Change tips, Too noisy or Failed.
- **In-ear detection**, **multipoint**, **sleep detection**.
- **Volume exposure notifications.**
- **Head gestures** (nod and shake), with a live view of what the buds detect.
- **Case chimes** for returning a bud, and other case sounds.
- **Call options**: mute with a gesture, and phone booth.
- **Diagnostics**, plus experimental switches for settings not yet named.

**Readings**
- **Battery** for each bud and the case, with charging. The case level is kept between visits.
- **Whether each bud is in the case.**
- **Live sound level at your ears**, in dB.
- **Fit and noise scores** from the seal check.
- **About**: model, colour, firmware and serial numbers for each bud and the case, and the
  Bluetooth address.

### Spatial audio and head tracking

For AirPods with head motion: AirPods 3, 4 and 5, and AirPods Pro 2 and 3.

- **Head-tracked spatial audio player** (experimental): play any audio file with your head turned
  into the picture ("Facing 20° left"). It renders binaurally from measured head data (SADIE HRTF),
  with adjustable speaker width, room sound and Bluetooth delay compensation, plus Recentre.
- **System-wide spatial audio** (experimental): the AirPods become Android's own head tracker, so
  every app's spatial audio follows your head. It shows Android's spatializer state, and has a
  5.1 test sound and Recentre. No root, and no Shizuku.
- **Head gestures**: nod to answer a call, shake to decline, with a live chart and a test.

### Hand-off between devices

Your AirPods go where you are, by one set of rules that runs on every device:
- never move during a call;
- short sounds don't move them;
- something played here takes them from an idle device;
- the newest play wins over a playing device, with a back-off after being overruled;
- with nothing playing, they follow the device you're using.

- **Three switches, the same on every device:** "Come here when something plays", "Even from a
  device that is playing", and "Follow the device I'm using".
- **On a Mac or PC:**
  - "Bring them to this Mac" and "Let them go", in the panel and the window.
  - A line saying where they are: "On this Mac · Playing", "On Pixel 10 Pro", "Nearby".
- **Moving them, on each device:**
  - **Phone:** brings the AirPods over (the music link first) and resumes what was paused for
    them, falling back to the phone after 7 seconds if needed.
  - **Mac:** reads the AirPods' broadcasts, keeps its speakers quiet during a take, and lets the
    AirPods go before it sleeps. Between two Macs, macOS's own hand-off is left alone.
  - **PC:** recognises the AirPods by the key your phone shares with the garden.
- **When devices aren't linked:** they still tell each other who has the AirPods, through
  encrypted Bluetooth beacons.

### On the phone's screen

- **Case card** when you open the case near the phone: batteries, a Connect button and a looping
  video. You can change its size, position, colours, battery style and border.
- **A banner, like an island,** when you put a bud in: name, battery, and optionally the
  listening-mode controls. Expanded and compact styles, with your own colours, font size and
  position.
- **An ongoing notification** with each bud's battery and the noise-mode buttons.
- **A battery widget** for the home screen.
- **Bluetooth scan settings** for battery-versus-speed trade-offs.

---

## The garden

- **Starting a garden or joining one:**
  - A new phone scans a QR code that a member shows.
  - A Mac or PC shows a code for a phone in the garden to scan. That code works once, and only
    while its window is open.
  - The scanner explains wrong codes and unreachable devices.
- **A key for every device.** Each device makes its own identity key (EC P-256) that never leaves
  it, and proves itself to the others on every link.
- **Encrypted end to end.**
  - Keys come from HKDF-SHA256, and each connection gets a fresh AES-256-GCM key.
  - Each link also gets a one-off key agreement, so recorded traffic can't be read later, even by
    someone who has the garden key.
  - Each live session (a screen or a camera) gets its own random key.
- **Removing a device is final.** The garden moves to a new key, signed and listing the devices
  it's for. A device that was away picks it up when it's back. A removed one can never link
  again, and what others kept about it is deleted.
- **Direct links over Wi-Fi.** Devices find each other by Bonjour/mDNS and keep one encrypted
  link per pair. A laptop announces itself again on a new network.
- **Real pictures of your devices.** A Mac shares macOS's own picture of its model. Pixels from
  the 6 to the 10 Pro XL have their own pictures, and other phones and PCs are drawn.
- **Away doesn't mean gone.**
  - An away device's page still shows what was kept, marked "As it was at …", in a cache of up to
    500 MB.
  - Files sent to it wait, even across restarts, and go when it's back.
  - The clipboard catches up when it returns.
- **Logs with counts only**: never contents, names or numbers.

---

## Shared clipboard

From [ClipBridge](https://github.com/jeff4444/clipbridge).

- **Text, rich text, images and files**, up to 100 MB and 20 items a copy.
- **Images in the format each device wants:**
  - Mac: PNG and JPEG pass through untouched; TIFF, HEIC and WebP are converted.
  - PC: PNG, JPEG, GIF and bitmaps.
  - Files copied in Finder or Explorer go too.
- **The right copy wins**, even when device clocks disagree.
  - Each copy is counted once.
  - Nothing echoes back.
  - Restarting doesn't resend old contents.
  - A device that isn't directly linked still gets the copy, passed on by another.
- **Passwords stay hidden.**
  - Concealed or sensitive copies on a Mac, a PC or a phone stay hidden on the others.
  - They're kept out of clipboard-history apps.
- **Plays well with Apple and Microsoft.** OpenGarden never fights or echoes Apple's Universal
  Clipboard or Windows' cloud clipboard.
- **A switch on every device**, plus a "Last shared" line ("An image, 2 minutes ago, from Pixel
  6a"), and plain words about who isn't sharing and why.
- **On the phone**, it never wakes a sleeping phone and never uses mobile data.

---

## Device pages

Click any device to see it and use it from where you are. A tab shows only where that device
offers it.

- **Overview:**
  - battery and charging;
  - storage;
  - system version;
  - the phone's network and ringer mode;
  - what's playing, with previous, play/pause and next, and where it's heard ("on AirPods Pro").
- **Files:** browse a phone's, Mac's or PC's folders.
  - Sort them, search them (phone and Mac), see thumbnails, and open files.
  - Save a copy here, or send a file straight on to a third device.
  - Drop files from Finder or Explorer onto a device, its page or an open folder.
  - Nothing is ever overwritten, and a PC's online-only OneDrive files are never downloaded just
    to list them.
- **Photos:** newest first, with albums: a phone's albums, the Mac's Photos library (iCloud
  originals fetched when opened), and a PC's Camera Roll and Pictures. Includes a viewer and
  multi-select save.
- **Messages:**
  - **Phone texts (SMS and MMS):** read, search, and send from any device, including from a Mac.
    You also get delivery status: sending, sent, delivered, read, not sent.
  - **A Mac's iMessages**, read and sent from any device, including attachments.
  - **Names for unknown numbers** come from every device's contacts across the garden.
- **Contacts** (phones and Macs): A to Z, search, photos.
- **Notifications** (phones): grouped by app. Dismiss them, reply inline, or press their own
  buttons. One-time codes stay hidden.
- **Ring** a phone to find it: full volume, even on silent or vibrate.
- **Send files** from a page, the panel, the phone's "Send to this Mac", or the share sheet.
- **Transfers:**
  - Progress, pause, resume, cancel and try again.
  - "Waits for X, goes when it's back".
  - Resumes where it stopped, checked by size and SHA-256.
  - Big files never hold up the clipboard.
- **Each device decides what it shares**, with a switch per kind under "Shared with your garden".
  "Who looked" shows the last views, such as "Jeff's MacBook Pro opened Photos, 14:05".
- **Permissions, asked politely:** a page that needs a permission shows **Ask on <device>**. A
  phone gets a notification that opens the exact setting. A Mac gets macOS's own question, and
  the page fills in by itself once it's allowed.

---

## Screens and casting

- **A phone's screen on a Mac or PC**, in its own window with its sound.
  - **Mouse:** click is a tap, drag is a swipe, right-click is Back and the middle button is Home.
    Scroll works.
  - **Trackpad:** a pinch zooms on the phone.
  - **Touchscreen PC:** real multi-touch.
  - **Keyboard:** typing works, including input methods.
  - **Buttons:** Back, Home, Recent apps, Sound here, Stop.
  - **Mac menus:** Copy and Paste on the phone, volume, power, Notifications, and full screen.
- **Apps on this Mac or PC:** the phone's apps on a separate screen that only the computer sees,
  while the phone itself stays locked.
- **A phone's sound or video on the computer:**
  - **Play here** brings a phone's sound to the computer, and the phone goes quiet.
  - **With the picture** brings the playing app's video too.
  - From the phone: a **Play on Mac** Quick Settings tile.
  - **Open on Mac:** share a link or a video, and it continues on the computer from the same
    moment.
- **A Mac's or PC's screen on a phone**, the whole screen or one window, picked in the system's
  own picker.
  - **Trackpad or touch mode**, a keyboard, and a keys row with Esc, Tab, latching modifiers and
    arrows.
  - **Pinch to zoom**, and three-finger swipes:
    - **Mac:** Mission Control, App Exposé, the next desktop.
    - **PC:** Task View, the desktop, the next app.
  - A shared window keeps its size as you resize it, and comes forward when you click in it.
- **Asking for permission from afar:** a Mac without Accessibility can be watched but not used.
  The phone says so, offers **Ask on <Mac>** to bring up macOS's own question there, then **Use
  it**.
- **Sound stays where it belongs:** media sound moves, while calls, alarms and notifications stay
  on the phone.
- **Quality:** H.265 or H.264 at up to 60 fps, Opus sound, hardware encoding on every side, and
  the newest picture always wins.
- **Each phone decides:** a Screen switch, and "Let my computers open apps here" (off until you
  turn it on).

---

## Cameras

- **The Camera tab** (on Mac and PC, for a phone that shares its camera):
  - a live view, with lens and zoom chips, the torch and tap to focus;
  - **Take photo** at full size, with a strip of today's shots;
  - the picture turns with the phone, and a front camera stays mirrored the right way;
  - the phone's screen can stay off, or the phone can stay locked.
- **A phone as your PC's webcam: "OpenGarden Camera"** (Windows 11).
  - Shows up in Teams, Meet, Zoom and the Camera app, at 1280×720 or 1920×1080 and 30 fps.
  - The phone's camera runs only while an app uses it.
  - The picture stays upright however the phone is held, so a phone on its side on a stand is
    fine.
  - Apps see a still card, never a frozen picture, when nothing's coming in.
  - The tray panel shows a live thumbnail with Stop.
- **Use another camera in an app** (phone): open any app inside OpenGarden with another garden
  device's camera as its front camera. Where Android allows it, that camera becomes an external
  camera that every app sees.
- **60 fps in good light**, to roughly halve the delay.

---

## The menu bar and tray panel

On a Mac it lives in the menu bar; on a PC, in the notification area.
- At the top, the garden's state: "All in sync", or "Pixel 6a isn't connected".
- **Earbuds:** where they are, plus Bring them here and Let them go.
- **Playing on another device:** controls, plus Play here and With the picture.
- **Each phone and computer:**
  - battery, charging and how it's connected;
  - its screen, Ring and Send files;
  - drop files on it to send them, with progress.
- **Show this Mac/PC on a phone.**
- **Camera cards**, with a live thumbnail.
- **Clipboard** switch and its last share.
- **Open at login**: the app starts as just the panel.

---

## Setting up, and the phone's helper

- **Phone:**
  - Welcome, then scan the code, then allow what it needs, each with one sentence on why.
  - The optional last step is "Share what you copy". Every step can be done later.
- **Mac and PC:** show a code to your phone, or start a garden right there.
- **The phone's helper** unlocks the deeper features without root or Shizuku: background
  clipboard, screen and app sound sharing, input, the camera with the screen off, the camera
  window, the AirPods' head tracker and mic.
  - **Setup:** the app runs its own code as the shell user, through the phone's own Wireless
    debugging, with no computer or cable. You type the pairing code into a notification.
  - **Keeping it running:** it comes back by itself after a reboot or an update.

---

## Look and feel

- **One design across the phone, Mac and PC**: Material 3 Expressive, with the Inter font, the
  garden's green, and real pictures of your devices.
  - States are in plain words, and every error says the way out.
  - Desktop buttons respond to the pointer.
- **Dark mode** everywhere: following the system on a Mac or PC, and your choice on the phone.
- **The phone's appearance is yours.**
  - Design: Material 3 Expressive, or an Apple look.
  - Icons: Material Symbols or Apple's.
  - Fonts: System, Roboto Flex or Inter.
  - Colour: green, your wallpaper's, or your own.
  - Also: a pure black background, contrast, blur and glass, the highest refresh rate, and swipe
    anywhere to go back.

---

## What works where

| | Phone | Mac | PC |
|---|:-:|:-:|:-:|
| AirPods and Pixel Buds settings, readings, heart rate, spatial audio | ✓ | | |
| AirPods hand-off | ✓ | ✓ | ✓ |
| Shared clipboard | ✓ | ✓ | ✓ |
| Its page: overview, files, photos | ✓ | ✓ | ✓ |
| Its page: contacts | ✓ | ✓ | |
| Its page: texts / iMessages | ✓ | ✓ | |
| Its page: notifications, Ring | ✓ | | |
| Show a phone's screen, sound or camera here | | ✓ | ✓ |
| Show its own screen on a phone | ✓ | ✓ | ✓ |
| Use a phone as its webcam | | coming | ✓ |
| Menu bar / tray panel | | ✓ | ✓ |

Tried on a Pixel 6a and a Pixel 10 Pro, a MacBook Pro, and a Windows 11 PC with AMD graphics.

---

## Still to come

**Next up**
- **Sending files from the system share menus.** Each garden device becomes a target: in the
  Mac's Share menu, as Android Direct Share contacts, and in Windows' Send to. In progress.
- **A Bluetooth link** for when devices don't share a Wi-Fi network.
- **A phone as your Mac's webcam.** It's written; it needs an Apple developer account's signing
  files.
- **Earbuds:**
  - battery shared across the garden, shown on every device;
  - the earbuds page redrawn in the garden's design;
  - a heart rate history graph;
  - battery in Android's own Bluetooth settings.
- **Messages:** RCS through Google Messages pairing, and sending pictures and group texts.
- **Pages:** dragging out of a page and between devices, and playing videos in the photo viewer.

**Later**
- **AirPods hearing features**: Hearing Aid, custom Transparency and Loud Sound Reduction. They're
  written, but waiting for a way that needs no root.
- **Pixel Buds:** what the buds report about noise-mode changes and head gestures, and the daily
  sound-level summaries.
- **Releases:**
  - a release-signed phone app;
  - a notarized, slimmer Mac app;
  - a signed Windows installer.

**Known rough edges**
- On a phone's separate screen, Back and Home may not close an app. Use the window's own close.
- On a PC, an app's sound runs slightly ahead of its picture, and a PC without a hardware video
  encoder can't share its screen.
- On a PC, letting the AirPods go in the middle of a song isn't there yet.
- The noise-control widget and Quick Settings tile from LibrePods need rewiring.

---

## Building and testing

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

---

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
           releases/     what's in each release
```

---

## Licence and credits

GPL-3.0-or-later; see [LICENSE](LICENSE).

- **[ClipBridge](https://github.com/jeff4444/clipbridge)** by Jeff, where the shared clipboard
  comes from.
- **[LibrePods](https://github.com/librepods-org/librepods)** by Kavish Devar and contributors,
  under the same licence. The phone app's earbuds code descends from it, through
  [Jeff's feature-enhanced fork](https://github.com/jeff4444/librepods).
- **Live sessions:** parts of the phone's screen and sound capture follow
  [scrcpy](https://github.com/Genymobile/scrcpy) (Apache-2.0).
- **Spatial audio** uses SADIE head-related transfer functions.
