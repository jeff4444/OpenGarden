# What devices say to each other, v1

Implemented once, in `core/`. Where a part is planned and not yet written, it says so.

## Keys

The garden key is 32 random bytes. Every other key is derived from it with HKDF-SHA256, empty
salt, and `info = "opengarden v1 " + purpose`:

| Purpose | Used for |
|---|---|
| `garden id` (8 bytes) | Naming the garden without revealing the key |
| `link tag` (8 bytes) | Telling this garden's connections from a stranger's, in the greeting |
| `link` | Input to the per-connection keys |
| `beacon` | Making beacon UUIDs |

## Joining

A screen shows one of two codes, as a QR code. Both are a prefix followed by base64url of a
packed layout, kept small because a code with fewer squares is read sooner and from further
away: an invite is about 110 characters (a 45 to 49 square code), a join request about 140.

- `OG1.` **Invite**, shown by a member. Scanning it is joining: the scanner now holds the key
  and knows where to find the member.

  ```
  layout = 1 | garden key (32) | member's device id (16) | port (2) | addresses | member's name
  ```

- `OGJ1.` **Join request**, shown by a device that wants to join (a Mac or a PC).

  ```
  layout = 1 | one-time key (32) | device id (16) | kind (1) | port (2) | addresses | name | model | system
  ```

  A member that scans it connects to the new device at one of the addresses and opens an
  ordinary encrypted link (below) keyed by the one-time key in place of a garden key. On
  channel 4 it sends `{key, records, port}`: the garden key, the device list, and the port its
  own node listens on. The new device answers `ok` on channel 4, the connection closes, and the
  new device links to the member as any member would. The one-time key is not used again.

Text is a length byte (at most 127) and UTF-8. Addresses are a count, then each as text, except
that an IPv4 address is the byte `0x84` and its four bytes. The codes are drawn with error
correction level Q, so a screen can cover the middle with a mark.

## The encrypted link (`SecureChannel`)

Runs over any connected pair of byte streams.

**Greeting**, in the clear, 45 bytes each way, the connecting side first:

```
"OGDN" | version = 1 | link tag (8) | device id (16) | nonce (16 random)
```

A different link tag ends the connection: the other end is in another garden.

**Keys**, one per direction, new for every connection:

```
salt = initiator nonce || responder nonce
k    = HKDF-SHA256(ikm = link key, salt, info = ("i2r" | "r2i") || initiator id || responder id, 32 bytes)
```

**Frames**:

```
length (uint32, big endian) | AES-256-GCM( channel (uint16) | body ) | tag (16)
```

The GCM nonce is 4 zero bytes and a 64-bit counter that starts at 0 and goes up by one per
frame, separately for each direction. A body is at most 1 MiB. A frame that doesn't open ends the
connection.

**Proof**: straight after the greeting each end sends the body `opengarden` on channel 0 and
checks the other's. Only a holder of the garden key can produce it.

## Channels

| Channel | Feature | State |
|---|---|---|
| 0 | The link itself | Written |
| 1 | Device list | Written: see below |
| 2 | Clipboard | Written: see "The shared clipboard" |
| 3 | Hand-off | Written: see "Hand-off" |
| 4 | Joining | Written: used only on a link keyed by a join request's one-time key |
| 5 | Pictures of devices | Written: see "Pictures of devices" |
| 16 | Device pages | Being written: the shapes are in core/pages (Model.kt), the messages follow here |
| 17 and up | Future features | |

## Device list

A record: `{id, kind, name, model, system, bluetoothAddress, features, details, updatedAt,
updatedBy, removed}`. `kind` is `PHONE`, `MAC`, `EARBUDS` or `PC` (a Windows PC, which also says
`"form": "laptop"` or `"desktop"` in its details); a join request carries it as its position in
that list. A version that doesn't know a kind leaves those records out of what it reads rather
than refusing the whole list. AirPods' records carry their identity key as `"irk"` (hex) once a
phone has it: a PC needs it to tell their broadcasts from anyone else's. A detail once given
for earbuds is kept when a member describes them again without it. On a difference the record with the later `updatedAt` wins; a tie goes to
the larger `updatedBy`. `updatedAt` comes from a counter that never goes back and jumps past any
value it sees, so a wrong wall clock on one device can't make it lose, or win, for ever. A removed
device stays as a record with `removed` set and its details emptied.

On channel 1 each end opens with `{"digest": ...}`, the SHA-256 of its list. An end that hears a
digest unlike its own sends `{"records": [...]}` with its whole list; after that each end sends
the records it changes. A member passes on what it learns from one link over its others.

**Removing a phone or a Mac is final for that id**: its removal beats any other change to its
record, whenever each was made. A device that sees itself removed forgets the garden; to come
back it joins afresh with a new id. Earbuds can be added again.

What this does not do: a removed device still holds the garden key until it hears it was
removed. Taking a lost device out for good needs a new key for everyone else, which is not
written yet.

## Staying linked

Each end sends a frame on channel 0 every 15 seconds, and a link that has said nothing for 45 is
closed. When two members connect to each other at the same moment, both keep the link made by
the member with the smaller device id and close the other.

## The shared clipboard (channel 2)

Each message is one byte saying what it is, then its body (JSON unless said otherwise):

| # | Name | Body |
|---|---|---|
| 1 | HOLD | `{id, time, has, awake, sharing}`: the stamp of what this member holds, whether it still has the contents, whether it is awake (a phone with its screen off is not), and whether it shares its clipboard at all (a phone that hasn't done its one-time step doesn't; absent means yes). Screens say "shared with" only of members that do |
| 2 | WANT | `{id}`: send me that |
| 3 | CLIP | `{stamp: {id, time}, items: [{kind, mime, name, size}], sensitive, digest}`: a copy is coming |
| 4 | DATA | stamp id (8 bytes), item number (4 bytes), then up to 256 KiB of that item's bytes |
| 5 | END | `{id}`: that was all of it; put it on the clipboard |
| 6 | SKIP | `{id}`: stop sending it, I have it or don't want it |

A copy made on a device goes at once (CLIP, DATA, END) to every linked member that is awake.
Everyone, on linking and whenever what they hold changes, says HOLD; a member that hears of a
newer copy than its own asks for it with WANT, and a member that hears an older one from an
awake member answers with its own HOLD. So a copy reaches members the copying device isn't
linked to, a device that was asleep or away catches up, and nobody is sent a copy twice.

A stamp's `time` only moves forward and jumps past any it has seen, so wrong clocks don't
reorder copies. Whatever is on a clipboard when the app starts is stamped "now" with no
contents: a restart neither sends old contents nor is handed them. `digest` is the SHA-256 of
the items (kind, mime, name, bytes): a local copy whose digest equals what the device already
holds is not a new copy. A copy is at most 100 MB and 20 items; `kind` is TEXT, HTML (beside
text) or FILE (an image is a file with an image type).

On Windows, a copy marked `ExcludeClipboardContentFromMonitorProcessing`, `Clipboard Viewer
Ignore`, or with `CanIncludeInClipboardHistory` or `CanUploadToCloudClipboard` set to 0 is
sensitive. What the garden delivers is marked `CanUploadToCloudClipboard` 0, so Windows' own
cloud clipboard doesn't hand it on a second time, and a sensitive one is kept out of clipboard
history too.

On a Mac, a copy the garden delivers is written for this Mac only (`.currentHostOnly`), so
Apple's own clipboard sharing doesn't pass it on to other Apple devices a second time, and a
clipboard that Apple's sharing brought from another Mac (`com.apple.is-remote-clipboard`) is
not treated as a copy made here: the Mac it was copied on shares it with the garden itself.

## Hand-off (channel 3)

`{"e": earbuds, "s": state}`: what the sender is doing with those earbuds (their Bluetooth
address). `s` is `BUSY`, `IDLE` or `AWAY` from the device that has them, `TAKING` from a device
about to take them from one that is playing, and absent for "nothing to say any more". A
member repeats what it is saying once a second; one not heard for three seconds is taken to
have stopped. The same four words go out as beacons (below) for devices with no link.

More than one member can say it has the earbuds at once: AirPods stay linked to every Mac on
the same Apple account, and a Mac that is only linked says AWAY while the one playing them says
BUSY. A listener goes by the busiest word it hears (BUSY over IDLE over AWAY), and takes the
earbuds as free, to follow the device in use, only when every member that says it has them
says AWAY.

## Pictures of devices (channel 5)

A Mac knows what it looks like (macOS has a picture of every model); a phone doesn't know what a
Mac looks like. So every member passes on the pictures it holds: its own, and those it was
given. One PNG per device, at most 512 KiB, kept by the device's id.

The first byte says what a message is:

| Byte | Message | Body |
|---|---|---|
| 1 | HAVE | JSON list of `{d: device id, h: first 16 hex digits of the PNG's SHA-256}` |
| 2 | WANT | JSON `{d}` |
| 3 | PIC | one byte, the length of the device id; the id; then the PNG |

A member says HAVE to each member it links to, and to everyone linked when it gains a picture.
One that lacks a picture it is offered, or holds a different one, says WANT and is sent PIC. A
picture is kept only for a device in the garden, never for the receiving device itself (nobody
draws a device better than it does), and it goes when the device is taken out. A device that has
just joined is offered pictures a moment before it learns who is in the garden, so it remembers
what each linked member offered and asks again when its device list changes.

## Beacons

A Bluetooth LE broadcast of one 128-bit service UUID:

```
UUID = first 16 bytes of HMAC-SHA256(beacon key, device id + "/" + earbuds id + "/" + state)
```

States: `BUSY`, `IDLE`, `AWAY`, said by the device that has the earbuds, and `TAKING`, said by a
device about to take them from one that is playing.

Windows doesn't let an app broadcast a bare service UUID, so a PC advertises a Bluetooth service
with that UUID instead (`GattServiceProvider`); a listener hears the same UUID either way.

## The phone and its helper

Not between devices: between the phone app and the small program that runs beside it as the
shell user, because only the shell may read the clipboard in the background and make a head
tracker. The helper listens on 127.0.0.1:47826 and every connection is a `SecureChannel` keyed
by a 32-byte token only the app and the helper hold (the app writes it into the helper's
private folder when it starts it); anything else that connects is dropped at the handshake.

| Channel | Carries |
|---|---|
| 1 | JSON messages, each with a type `t` |
| 2 | The bytes of a copy's items, in order, between its header and its `end` |
| 3 | Head poses: seven 32-bit numbers |

From the helper: `hello {version, apk, pid, awake}` once; `awake {on}` when the screen turns on
or off; `copied {id, sensitive, items}`, the bytes, `end {id}` (or `cancel {id}` when a newer
copy overtakes it); `wrote {id, ok}`; `head.started {ok}`; `head.host {state}`.
From the app: `share {on}` (until it says yes, the helper reads nothing that is copied);
`write {id, sensitive, items}`, the bytes, `end {id}`; `head.start {mac}`; `head.stop`.

A helper started from an older copy of the app notices the app file has moved and starts again
from the new one. The head tracker goes when the app's connection does.

## Finding each other

- Wi-Fi (written, on every app): each member listens on a TCP port (47830 if it is free) and
  advertises `_opengarden._tcp` by Bonjour/mDNS, named `OpenGarden-` and the first 12 characters
  of its device id, with two text attributes: `g`, the garden id, and `d`, its device id. A
  member that hears another of its garden connects to it.
- Bluetooth (planned): the phone advertises a channel a Mac can open when the two share no network.
