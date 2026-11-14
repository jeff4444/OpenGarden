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

## Before building any screen

- Draw it first (the garden screen, a device page, each setup step, on both phone and Mac) and
  agree on it.
- Write its words with it, including the empty, busy and error states.
- Build the parts both platforms share once.

## What this replaces

ClipBridge's setup grew step by step and it shows: separate screens that don't feel related,
instructions that changed as bugs were found, a Mac app that is only a menu. LibrePods' screens
are good but know only earbuds. Neither is carried over as it is; both are redrawn to this.
