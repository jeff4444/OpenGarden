# How it should look and feel

OpenGarden has to feel like one finished product, on the phone and on the Mac. This is a
requirement, not a polish pass at the end: screens are designed before they are built, and a
screen that works but feels assembled isn't done.

## Principles

1. **One product.** The same words, shapes, colours and motion on the phone and the Mac. A
   device looks the same wherever you see it. One design language: Material 3 Expressive, as
   LibrePods' screens already use.
2. **The garden is the home screen.** Every device you own, at a glance: what it is, whether it's
   here, its battery, what it's doing ("Playing on Pixel 10 Pro", "Clipboard shared"). Earbuds,
   phones and Macs sit side by side as equals.
3. **Every device page has the same shape.** Header with the device and its state, then what you
   can do with it, then its settings. Features appear as sections on the devices they concern,
   never as separate apps inside the app.
4. **Setup is one guided path.** One thing per screen, said plainly, with the control for it right
   there. Progress is visible. Each step ends by showing that it worked. Nothing is left for the
   person to work out, and they can stop and pick up where they left off.
5. **Tell, don't detect.** When the person has to do something elsewhere (turn on a system
   setting, type a code), say exactly what and give them the place to do it straight away. Don't
   make the screen wait until the app has noticed what they did.
6. **Always say what is happening.** Connecting, connected, taking the AirPods, waiting for
   Wi-Fi: a state is never a blank or a spinner without words.
7. **Problems come with the way out.** An error says what happened in ordinary words and offers
   the one action that fixes it.
8. **Quiet when it's working.** Once set up, OpenGarden stays out of the way: no notifications
   for things that went right, no screens to visit to make it do its job.

## The first five minutes

The measure of the product. On a new device:

1. Open OpenGarden. One screen: *Start a garden* or *Join a garden*.
2. Join: one scan (or, on a Mac, a code on screen for the phone to scan). The device appears in
   the garden on every other device, with a welcome on this one.
3. Anything the platform needs (permissions; on the phone, the one-time Wireless debugging step
   that lets the clipboard work in the background) is asked for once, in order, each with one
   sentence on why, and each can be skipped and done later from the device's page.
4. The garden screen, with everything already there: the other devices, the earbuds they know,
   and what is switched on.

## The agreed design

Mockups approved on 14 Nov 2026: https://claude.ai/artifact/8SVg1GbqULQ9fRTykZ7Qeg (private).
Eleven screens: on the phone, the garden, an earbuds page, a Mac's page, adding a device and
the three-step setup path; on the Mac, joining, the garden window and the menu-bar panel.

- **Ground and cards:** a light neutral ground (`#F2F2F7`), white cards with 24 px corners, pill
  buttons, hairlines `#EDEDF2`. Text `#111113`, secondary text `#5B5B66`. This is LibrePods' look.
- **Type:** Inter. Screen titles 30 to 36 px bold, section labels 13 px semibold in the secondary
  colour, body 15 px.
- **One accent:** garden green `#1A7F45`, with `#DCEFE3` behind it and `#0F4D2A` on that. It marks
  what is live (where the earbuds are, what is connected) and the one main action on a screen.
- **Real pictures of devices, never placeholder icons.** AirPods and Pixel Buds use the renders
  LibrePods already has. A Mac shows the system's own picture of that model, which the Mac app
  reads and shares with the garden. Pixel phones use their device frames with a dark screen.
- **The earbuds header** shows left, right and case side by side, each with its battery level.
- **Setup** is three numbered steps with a progress bar: scan the code, allow what it needs, and
  (optional) the one-time step for the background clipboard.

Dark mode and the states in between (connecting, taking the earbuds, errors) are still to draw.

### Where the built screens differ from the drawings, and why

- **Four things to allow, not three.** Phone calls is asked for too: without it earbuds can't
  answer a call, and hand-off can't tell that a call is on.
- **The clipboard step has one thing the drawing didn't:** on a phone whose Developer options
  are still off (every new phone), it says so first and its button opens About phone, where
  they are turned on. A phone that started the garden gets the step too, without the step bar.
- **This phone's page has a Clipboard section,** above what it allows: the switch and who it is
  shared with; before the one-time step, "Needs a one-time step" and Set up; when it has
  stopped, why, and Reconnect.
- **A copy that won't arrive is said before it is missed.** "Shared with" names only the devices
  that really share; a device that is nearby but not sharing (a phone whose one-time step isn't
  done, a Mac with the switch off) is named under it, with what to do. A phone's own row on its
  garden screen says "Clipboard not set up" until the step is done.
- **Under a pointer, everything that can be pressed says so.** The drawings showed no pointer.
  The pointer turns into a hand; a tile or a button standing on the ground gets a line round it
  (darkened, it would sink into the ground); a row, a filled button or a switch darkens a
  little, less than it does for a press.
- **The pages brought from LibrePods wear the garden's colours** (since 14 Nov 2026): the earbuds'
  own pages and everything under them, and settings. They keep LibrePods' layouts and take the
  garden's palette, Inter and green. Their look is Material 3 Expressive (separate rounded rows,
  Material switches and icons), as above; Settings › Appearance offers LibrePods' Apple look
  (single cards with hairlines, iOS-style switches) as the alternative, and the colour called
  Default there is the garden's green. The earbuds page has not been redrawn to the agreed
  drawing yet. A row's long second
  line goes under its title (a short one, like "Automatic", stays beside it); the chosen
  listening mode is the garden's green tint; the AirPods' switching page is called "Moving
  between your devices", as on the Mac.
- **Hand-off's choices on the phone are the Mac's three,** in the same words (on the AirPods'
  "Configure automatic connections" page).
- **No "Adding a Mac instead?" on the join screen.** A phone that isn't in a garden can't let a
  Mac into one; adding a Mac is on the add-a-device screen.
- **A Mac is a plain drawing of a laptop** until its picture arrives: a Mac gives the garden
  macOS's picture of its model, and members pass it on. Pixel 6 to Pixel 10 phones have their
  own fronts; any other phone is a plain drawing.
- **Dark mode exists** (the same design with the colours turned over) because the rest of the
  app follows the phone's setting. It was not drawn first: treat it as a proposal.
- **On the Mac,** the mark and name sit clear of the window's own three buttons, which the
  drawings left out. The menu-bar panel ends in "Quit OpenGarden" where the drawing had "Pause
  everything": each feature has its own switch, and a way to quit was missing.
- **A device that is linked is "Connected", not "Nearby"** (the user's word, 14 Nov 2026; the drawings were changed to match): "Connected · Wi-Fi" on its row, "Five devices. Pixel 6a isn't connected." under "Your garden". Earbuds that are heard close by stay "Nearby", and Android's own permission keeps its name, "Nearby devices".
- **Words written with the screens:** the empty earbuds section, the summary under "Your
  garden", "Last here ...", the confirmations for removing a device and leaving, the camera
  question, and what the scanner says when it reads the wrong kind of code. All in `ui/`.

### Device pages (drawn 14 Nov 2026), and where they differ

The device-page rows of the canvas are built as drawn: the rail, the side panel, every tab, the
states in between, and the phone's pages. `./gradlew :mac:snapshots` draws each one
(`mac-page-*`, `phone-page-*`, and on the PC `pc-page-*`) from made-up data (`FakeDevicePages` in
`ui/`). Where they differ:

- **The rail's mark stands on its own,** without its green box, as the garden window's does, and
  starts under the Mac window's own buttons. Phones and computers keep the sidebar's order (this
  computer first, then by name).
- **Photos has no search button.** No device can search its photos yet; Files has one only where
  the device can search its own index.
- **A PC's Overview has no Clipboard and Earbuds sections yet.** A computer has no settings for
  another computer today; the page takes them as sections when there are some. The storage card
  says "Free of 1 TB", without the disk's name, which the overview doesn't carry.
- **Faces take a colour by name,** so a person keeps theirs everywhere; the drawing's were
  picked by hand. A bare number gets a plain person instead of digits.
- **A time sits under the last message of each run,** on the phone as on the computer; the
  phone's drawing showed fewer. The send arrow is quieter until something is typed.
- **"Stop sharing contacts from Pixel 10 Pro" says where the switch is.** A page can't switch
  another device's sharing (that device's own page has the switch), so it says how, there.
- **The phone's tabs carry no counts,** as drawn; the computer's list of tabs has them.
- **A phone's first Files screen counts what is in each place,** and Recent is the newest files
  among the places' first pages.
- **Choosing photos on a phone** starts from Select beside the albums (the drawing showed only
  the choosing itself), and hides the albums while choosing, as drawn.
- **Designed here, in the same look, as they weren't drawn:** Contacts (A to Z beside the open
  contact), Notifications (by app, with the apps' buttons and reply), the photo viewer (dark, as
  photos are best seen, with Save to), the narrow window's folded header, a new conversation,
  RCS that stopped ("Pair again"), a folder that needs a permission on a Mac (Ask on that Mac),
  loading words with a green dot, errors in the device's own words with Try again, and this
  device's own page: "Shared with your garden" with a switch per category, the question before
  Messages is shared ("Let your other devices read and send your messages?"), Who looked, and
  "Kept from your other devices" with Clear.
- **A video opens as its picture,** with "Save the video to play it": playing while it streams
  needs a player Compose's own parts don't have.
- **No drag out yet** (stage 3): every file and photo has Save to instead, and Send to… sends
  straight to another device.
- **Dark mode** is the same pages with the palette turned over, like the rest.

## Before building any screen

- Draw it first (the garden screen, a device page, each setup step, on both phone and Mac) and
  agree on it.
- Write its words with it, including the empty, busy and error states.
- Build the parts both platforms share once.

## What this replaces

ClipBridge's setup grew step by step and it shows: separate screens that don't feel related,
instructions that changed as bugs were found, a Mac app that is only a menu. LibrePods' screens
are good but know only earbuds. Neither is carried over as it is; both are redrawn to this.
