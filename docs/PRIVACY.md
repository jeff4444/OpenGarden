# OpenGarden privacy policy

<!-- DRAFT, not yet published. Before it goes up as a public web page (Google Play needs one):
     fill in the contact line, check every section against the release, and set the date. -->

*Last updated: [date]*

OpenGarden joins your own phones, computers and earbuds into one "garden". This policy says what
it reads on each device, where that goes, and what it never does.

## In short

- **Nothing goes to us, or to anyone else.** OpenGarden has no servers, no accounts, no ads, no
  analytics and no crash reporting. Its developer never receives anything from it.
- **What it reads goes only to your own devices**, the ones in your garden, directly over your
  local network (or Bluetooth when there's no Wi-Fi), encrypted end to end with your garden's key.
- **Each kind of data is off until you turn it on**, and OpenGarden tells you what it reads
  before Android asks for the permission. You can turn any of it off again in Sharing.

## Your garden

To join a garden, a device scans a code another of your devices shows. Each device keeps the
garden's list of devices (their names, kinds and keys) on itself. That list goes only to the other
devices in the garden. Removing a device, or uninstalling OpenGarden, removes it.

Devices talk over AES-256-GCM, with a fresh key for each direction and each connection, and each
end proves it belongs to the garden. Nothing is readable by anyone outside your garden, including
on the network it travels over.

## What each feature reads

Each of these happens only when you've turned it on, and only goes to devices in your garden.

| Feature | What OpenGarden reads | Where it goes |
|---|---|---|
| **Messages** | Your texts (SMS), to show them on your other devices, and texts you send from them. A device asks once before it first sends a text through your phone. | Your devices that open Messages. |
| **Contacts** | Names and numbers, to show who a text or call is from. | Your devices, with those texts and calls. |
| **Photos** | Your photos and videos. Originals keep where they were taken unless you turn that off. | Your devices that open Photos. |
| **Files** | The folders you let your devices see. | Your devices that open Files. |
| **Notifications** | What your phone's notifications say, and what's playing. | Your devices, as notifications. |
| **Clipboard** | What you copy, when you share it (on the Google Play version, when you tap Send clipboard). | Your other devices' clipboards. |
| **Screen and sound** | What's on your screen, and its sound, while you share it. You're asked each time. | The device you share it with, live. Nothing is recorded. |
| **Camera** | The camera's picture, while another of your devices uses it. | That device, live. Nothing is recorded. |
| **Control** | On Android, the accessibility service carries out the taps, swipes and typing your other devices send while you've allowed them to control the phone. It reads only the text field you're typing into, to type into it. It also moves the cursor for the AirPods head mouse. | Nowhere: it acts on the phone itself. |
| **Calls** | Whether the phone is ringing or in a call, so your earbuds go where the call is, and to answer with them. | Your devices, as "on a call". |

## Earbuds

OpenGarden talks to your AirPods and Pixel Buds over Bluetooth to show and change their settings,
battery and the like. To recognise your AirPods on every device, it shares their keys (which
identify them) with the devices in your garden, and with no one else.

**Heart rate** (AirPods Pro 3) stays on the phone. It is written to Health Connect only if you
allow that, and goes nowhere else. **Recordings** from the AirPods' microphone stay on the phone
until you share one.

OpenGarden doesn't use your location. Its Bluetooth scans are only for your own devices and
earbuds.

## Stored on your devices

Everything OpenGarden keeps is on your devices: the garden, your settings, files you've received,
and a log of what earbuds hand-off did and why, which leaves the phone only if you choose "Share
hand-off log". Uninstalling OpenGarden removes all of it from that device.

## Children

OpenGarden isn't made for children under 13.

## Changes

If this policy changes, the new one is posted here with its date.

## Contact

[Developer name and contact email, as on OpenGarden's Google Play page.]
