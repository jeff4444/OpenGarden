# The garden

How your devices join, find and trust each other, and the shared clipboard, the panel, setup and the look.

## Joining and security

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
- **Every device is let in by one of yours, and all of them check.** The device that lets one in
  signs a proof every other device checks. A device none of yours can show was let in is taken out
  of every device, the one it reached included.
- **You see every device that joins.** "Pixel 6a joined your garden, added by MacBook Pro", on every
  other device, with Remove.
- **Your devices find their way to each other.** Each tells the others where it and the devices it's
  linked to are, so devices that never saw each other on the network still link. When two went
  different ways (a new key made on each at once, say), every device ends on the same one.
- **Two gardens merge, if you say so.** Scan the other garden's code from Add a device, check both
  lists, and say yes; on a Mac or PC, show a code from Add a device. Every device of both ends up in
  one garden, earbuds too, and devices that were off follow when they're back. A neighbour's garden
  on the same Wi-Fi stays apart.
- **When a device isn't connected, it says why**: can't reach it, refused and why, or on a
  different key.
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

[Back to the README](../../README.md)
