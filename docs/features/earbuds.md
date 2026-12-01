# Earbuds

AirPods and Pixel Buds on Android, their readings, spatial audio, and AirPods hand-off between your phones, Macs and PCs.

All earbuds settings live on the phone. Hand-off works across phones, Macs and PCs.

## AirPods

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
- **Media limit for loud workplaces** (AirPods Pro 3): turns on the AirPods' own 82 dBA limit for
  media. OpenGarden only switches the AirPods' hearing features on and off; it isn't a medical
  device.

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

## AirPods readings and metrics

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

## Pixel Buds Pro 2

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

## Spatial audio and head tracking

For AirPods with head motion: AirPods 3, 4 and 5, and AirPods Pro 2 and 3.

- **Head-tracked spatial audio player** (experimental): play any audio file with your head turned
  into the picture ("Facing 20° left"). It renders binaurally from measured head data (SADIE HRTF),
  with adjustable speaker width, room sound and Bluetooth delay compensation, plus Recentre.
- **System-wide spatial audio** (experimental): the AirPods become Android's own head tracker, so
  every app's spatial audio follows your head. It shows Android's spatializer state, and has a
  5.1 test sound and Recentre. No root, and no Shizuku.
- **Head gestures**: nod to answer a call, shake to decline, with a live chart and a test.

## Hand-off between devices

Your AirPods go where you are, by one ladder of rules that runs on every device, highest first:
1. **A call** takes them, and nothing takes them from a call.
2. **Music, a video, a podcast or a game you start** takes them from an idle device at once. From
   a device that's playing too, the newest wins if you're using this device and it keeps going
   1.5 seconds; if you take them straight back, it leaves them for two minutes.
3. **Notifications and other short sounds never move them.** A chime plays where it is.
4. **With nothing playing, they stay where they are.** On any of your devices the AirPods stay put
   until another device needs them: a call, or music or a video you start there. Using another
   device isn't a reason to move them. (If you want them to follow the device you're using, turn
   on "Follow the device I'm using"; it's off unless you do.)
5. **In your ears (or just out of the case) with no device connected**, exactly one device
   connects them, taking turns so two never race: the one playing, then the one you're using, then
   the one that had them last, then a phone. The rest stand down; if the first fails, the next tries.

The AirPods' own broadcast says which device has them, so a device that can't hear the one with
the AirPods never treats them as free.

### It checks and fixes itself

Every device checks its AirPods every few seconds, beside the rules. Nothing is done about a gap
until it has lasted a few seconds, each fix is tried a few times with longer waits in between, and
every check and fix goes in the hand-off log with its reason.

- **Connected means fully connected.** Connected but with the Bluetooth link gone: the stale
  connection is dropped. In your ears with the link up but no sound: the sound is connected. The
  sound connected but not playing out of them, just after they came: they're made the output. On
  the phone, the AirPods' own control channel is reopened if it closed.
- **The device that has them is the one that says so.** The AirPods' broadcast names the device
  with their sound. A device with only a link stops counting them as its own, so playing something
  there still brings them over.
- **The right device has them.** Taken mid-song by a device that then does nothing with them, they
  go back to the device that was playing, and it plays on. Not if you chose that device ("Bring
  them here"), or took them straight back.
- **Every move is checked.** A move that says it worked must, within seconds, have the AirPods
  connected, playing out of them, and named by their broadcast. If not, it's tried once more.
- **Nothing stays stuck**: speakers left silent, a song left paused for a move that never came, a
  device that says forever that it's taking them, waits left over when the clock changed.
- **What it can't fix, it says**: "Your AirPods are connected but not playing here" or "Couldn't
  connect your AirPods to this phone", with a tap to try again. On a Mac or PC, the same words show
  in the AirPods' line, and "Bring them here" tries again.
- **Share hand-off log** (phone, in the hand-off settings) sends the log through the share sheet.
  It has no names or contents in it.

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
  - **PC:** recognises the AirPods by the keys your phone shares with the garden, and only counts
    a take once their broadcast says the PC has them.
- **A phone the AirPods haven't connected to yet** (new, or OpenGarden just installed) borrows the
  keys another device shared. If none has, it says so when you play something: connect the AirPods
  to it once in Bluetooth settings.
- **When devices aren't linked:** they still tell each other who has the AirPods, through
  encrypted Bluetooth beacons.

## On the phone's screen

- **Case card** when you open the case near the phone: batteries, a Connect button and a looping
  video. You can change its size, position, colours, battery style and border.
- **A banner, like an island,** when you put a bud in: name, battery, and optionally the
  listening-mode controls. Expanded and compact styles, with your own colours, font size and
  position.
- **An ongoing notification** with each bud's battery and the noise-mode buttons.
- **A battery widget** for the home screen.
- **Bluetooth scan settings** for battery-versus-speed trade-offs.

---

[Back to the README](../../README.md)
