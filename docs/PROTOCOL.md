# What devices say to each other, v1

Implemented once, in `core/`. Where a part is planned and not yet written, it says so.

## Keys

A garden key is 32 random bytes. Every other key is derived from it with HKDF-SHA256, empty
salt, and `info = "opengarden v1 " + purpose`:

| Purpose | Used for |
|---|---|
| `garden id` (8 bytes) | Naming the garden without revealing the key (of the garden's first key only: see below) |
| `key id` (8 bytes) | Naming one garden key without revealing it |
| `link tag` (8 bytes) | Telling which key a connection is made with, in the greeting |
| `link` | Input to the per-connection keys |
| `beacon` | Making beacon UUIDs |

**Each device's identity.** Every phone, Mac and PC also has a key of its own: an EC P-256 key
pair made on the device when it joins (or when this version first opens a garden made by an
older one), never handed to anyone. Its public half, base64url of its X.509 encoding, is in the
device's record as the detail `identity`. Links prove it (below), so a device can't speak as
another.

**A new key when a device is taken out.** Holding the garden key is what makes a device a
member, and a device that was taken out may have kept it. So when a phone, a Mac or a PC is
removed (or leaves), the others move to a new key:

- The device where the removal was made makes a new key at once. If none has a few seconds
  later (a device that left, or one removed by a device that is now away), another does: each
  waits 10 to 20 seconds, at random, and makes one only if it still has no key that leaves the
  removed device out.
- A key comes with who it is for: its generation (the garden's first key is 0, and each new one
  is one more than any its maker has seen), its maker's id, and its **members**: every device the
  maker's current key was for (or, from the first key, every device in the list with an
  identity), and every device that joined since, less the devices taken out, each with its
  identity key. The maker signs, with its identity key and ECDSA-SHA256, the UTF-8 text
  `"opengarden v1 key\n" + garden id + "\n" + generation + "\n" + key id + "\n" + maker + "\n"`
  followed by the members as `id=identity` lines, sorted by id.
- It is handed over the links, on channel 6 (below), to each member; each member that takes it
  hands it on the same way, **with every other key it holds** (1.0.0-beta.4, `chain`). The
  receiver takes each key that was made by a member it knows, by the identity it knows it by, is
  signed with that identity key, and gives no member it knows another identity; each key taken
  vouches for the members it lists, so the next key's maker may be one of those. (Before, only the
  newest key was handed on, and one whose maker the receiver's own key didn't list was refused for
  ever: the incident of 17 November, see [design/garden-sync.md](design/garden-sync.md).)
- **The key in use** is the same on every device that holds the same keys: the newest (highest
  generation, then the larger key id) whose maker may have made it. A removal says how far the
  removed device's keys count, `upTo` in the removal's details (the generation of the remover's key
  then): a key it says it made after that is refused, and not used by a device that took it before
  it heard. A removal from 1.0.0-beta.3 says nothing: keys held from that device count, as before,
  and none is taken from it.
- A new key lists every member its maker knows: on any key it holds, let in with a proof of
  admission (below), or joined since; less the devices taken out. Its generation is one more than
  any key the maker has heard of. The device that made the removal makes it at once; the others
  wait their turn, the linked members in order of id, 10 seconds apart and a little at random.
- A device keeps the last 8 keys. Links are made on any of them (below), so a member that was
  away comes back on its older key, proves who it is, and is handed the newest one.

**Who is let in**, by the key a link was made with and the identity the other end proved:

| The other end | Let in |
|---|---|
| Taken out of the garden | Never |
| On a list of any key this device holds that counts | If it proves the identity listed for it, on any key this device holds |
| Listed by no key, but let in with a proof this device took | If it proves the identity in the proof, on any key |
| Neither | On probation (1.0.0-beta.4): it may show its proof (PROOFS) within 10 seconds; nothing else is said to it, and without one the link is closed (NO). While some member makes no proofs (1.0.0-beta.3), one on the newest key is taken as joined since, as before, and vouched for |
| An app from before identities (0.1), which proves none | Never (since 1.0.0-beta.3: anyone holding the key could say it was one) |

On its first key (generation 0, as every garden made by an older version is), the list is the
device list itself: a device must prove the identity in the record it last signed itself (never
one another member wrote for it), and one with none there is taken as joined since.

**Why each device has its own key.** With one shared key, anyone who ever held it can say it is
any device: a removed device could come back as a member that was away when it was removed, and
nobody could tell. A key per device makes a link say which device it is, and the list that comes
with each garden key says which devices it is for, so the way back for a member that was away is
closed to everyone else. The list, not the device list, is what counts after the first new key:
anyone who can still talk to a device can add records to its device list, but only a member can
add to a key's list, and only by joining on that key.

**Until every device has updated.** An app from before identities can't follow a new key, and
can no longer link either. While any phone, Mac or PC in the device list has no identity, the
garden keeps its key (the app's state lists them as `outdated`), so that it can follow once
updated; taking it out lets the garden move on. When the last of them updates or is taken out,
the garden moves to a new key if anything was removed meanwhile.

**Sealed keys.** Until 1.0.0-beta.3 an invite carried the garden key itself, so a photo of an
old code is a key that works until the garden moves on. A key made while every phone, Mac and PC
in the list (with an identity) signs its changes to the device list (feature `signs`, below) is
**sealed**: no version that put keys in invites ever held it. A garden whose key isn't sealed
moves to a new one once they all sign, by the same rule as after a removal (each waits 10 to 20
seconds at random). Being sealed is said beside a key as `"s": true` (key state, a key handed
over, a welcome, the garden file), and isn't signed: it only says whether to make one more key.
A new garden's first key is sealed.

**What a new key does not do.** A device that hasn't yet heard of a removal still takes the
removed device for a member, as it always did, and gives it what a member gets. When it next
links to a member that has heard, it learns of the removal, ends that link and takes the new key.
What the removed device did meanwhile through it may stick: a device it added through it is not
let in by the others (it isn't on the key's list) and has to join again, and a key of its own
making, if that device took one, means that device has to join again too. A device that joined
through a member that hadn't yet heard of a removal, or that is more than 8 keys behind, joins
again.

**Names.** The garden's name (`garden id`) is that of its first key and stays the same when the
key changes, so finding each other is unchanged. A device that joins by an invite holds only the
key in the code: it learns the garden's name, and which key it holds, from the first member it
links to.

## Proofs of admission

Since 1.0.0-beta.4 the member that lets a device in signs an **admission proof**:
`{garden, device, identity, invite, at, by, how, sig}`. The fields are the garden's name, the
device's id and the identity key it proved over the code, and the code's id. That id is hex of the
first 16 bytes of `SHA-256("opengarden v1 invite id" | one-time key)`; for a merge it is
`merge:<consent id>:<device>`, for a vouch `key:<device>`. Then when, who let it in, and how:
`invite`, `merge` or `key`. `sig` is `by`'s signature (ECDSA-SHA256, base64url) over the UTF-8 text
`"opengarden v1 admission\n" + garden + "\n" + device + "\n" + identity + "\n" + invite + "\n" + at + "\n" + by + "\n" + how`.

A member takes a proof if:

- `by` is a member it knows, by the identity it knows it by;
- `by` isn't taken out, or this device took it out (it carries over what that member let in);
- it is for this garden;
- it gives a device it knows the same identity;
- no other device came in by the same `invite`.

A proof that fails the signature, the identity or the `invite` is forged: the device it speaks of is
taken out, unless a key or another proof shows it is a member. A device may let in another; proofs of
makers not known yet wait.

A garden is **strict** once its keys list who they are for and every member it knows has the
feature `admits`. In a strict garden:

- a phone, Mac or PC in the device list that no key lists and no proof vouches for is taken out;
- that happens after two minutes, and only once a member has shown this device its proofs since;
- the removal's details say `why: "unproven"` (or `"forged"`).

A garden's first key lists its first device (1.0.0-beta.4). A garden whose keys list nobody moves to a
key that lists its members once every member has `admits`.

## Joining

A screen shows one of two codes, as a QR code. Both are a prefix followed by base64url of a
packed layout, kept small because a code with fewer squares is read sooner and from further
away: an invite is about 110 characters (a 45 to 49 square code), a join request about 140.

- `OG2.` **Invite**, shown by a member (1.0.0-beta.3). It holds a one-time key made for it,
  never the garden key, and where the member listens for the one device it lets in:

  ```
  layout = 1 | one-time key (32) | member's device id (16) | port (2) | addresses | member's name
  ```

  The scanner connects to one of the addresses and opens a version 1 encrypted link (below,
  with no identities) keyed by the one-time key. On channel 4 it says how it describes itself,
  `{device, identity}` (a device record, and since 1.0.0-beta.4 its identity key); the member
  answers with the same welcome as for a join request (below), with `admission`, the device's
  proof of admission, if it said its identity. The scanner answers `ok`, the member puts it in the
  device list and keeps the proof, and the scanner links to the member's node as any member would.
  A scanner already in a garden may first say `{device, peek: true}`: the member answers with the
  welcome less the key (`key` empty), and the code stays good. That is how a phone shows the other
  garden's devices before asking to merge (see "Merging gardens"). The member then closes its listener and forgets the
  key: the code lets in one device. It stays good while the screen showing it keeps asking for it
  (every few seconds) and for a minute after, and a new one is made each time the old is used,
  goes stale, or the member's addresses change. So a photo or screenshot of a code shown in the
  past is nothing.

- `OG1.` **Invite with the garden key** (before 1.0.0-beta.3), the same layout with the garden key
  in place of the one-time key. Scanning it was joining: the scanner then held the key. Still read,
  so a device on an older version can be joined from; never made.

- `OGJ1.` **Join request**, shown by a device that wants to join (a Mac or a PC).

  ```
  layout = 1 | one-time key (32) | device id (16) | kind (1) | port (2) | addresses | name | model | system
  ```

  A member that scans it connects to the new device at one of the addresses and opens a
  version 1 encrypted link (below, with no identities) keyed by the one-time key in place of a
  garden key. On channel 4 it sends `{key, records, port}`: the current garden key, the device
  list, and the port its own node listens on; a member that can change keys adds `v: 2`, the
  garden's name `garden`, and the key's generation `g`, maker `creator`, `members`, `sig` and
  whether it is sealed `s` (all but `v` left out while it doesn't know them itself). The new device answers `ok` on
  channel 4, the connection closes, and the new device links to the member as any member
  would. The one-time key is not used again. A member that makes proofs (`v: 3`) adds `ask: true`:
  a new device that makes them answers `{identity}` instead of `ok`, the member sends
  `{admission}`, and the new device answers `ok`. An older device answers `ok` straight away and
  gets no proof; in a strict garden the member then lets it in no further and says to update it.

Text is a length byte (at most 127) and UTF-8. Addresses are a count, then each as text, except
that an IPv4 address is the byte `0x84` and its four bytes. The codes are drawn with error
correction level Q, so a screen can cover the middle with a mark.

## The encrypted link (`SecureChannel`)

Runs over any connected pair of byte streams.

**Greeting**, in the clear, 45 bytes each way, the connecting side first:

```
"OGDN" | version = 1 | link tag (8) | device id (16) | nonce (16 random)
```

The link tag says which garden key the link is made with. Between members, the connecting side
offers its current key's tag; the answering side reads it before it greets, and answers with
the same tag if it holds that key (current or older), or else with its current key's. The
connecting side goes on with the key whose tag it was answered with, if it holds it; if not, it
hangs up and may call again offering its next older key, so two members whose keys went
different ways still meet on one they share. (An older app greets at once and has one key;
that works the same.) A tag neither end holds ends the connection: the other end is in another
garden. A join request's link and the phone's helper (below) have one key, and both ends greet at once.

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

**Who each end is** (version 2, between devices that have an identity), on channel 6, each
message one byte saying what it is and then JSON:

1. Each end sends HELLO (1) `{v: 2, e}`: `e` the public half (X.509, base64url) of a P-256 key
   pair made for this link alone. An older app doesn't know channel 6, ignores it and goes on to
   the device list; an end whose first frame after the proof isn't HELLO knows it is speaking to
   one, keeps that frame for the device list, and stops here. Since 1.0.0-beta.3 such a link is
   then closed: it proves no identity (see "Who is let in").
2. Both work out the shared secret `z` (ECDH) and
   `transcript = SHA-256("opengarden v2 link" | initiator greeting | responder greeting | e of initiator | e of responder)`.
   From the next frame on, in each direction, the key is
   `HKDF-SHA256(ikm = z || link key, salt = transcript, info = "v2 i2r" | "v2 r2i", 32 bytes)`,
   the counter starting again at 0. Someone who recorded the link, even holding the garden key,
   can't read anything after this.
3. Each end sends PROVE (2) `{k, s}`: its identity key, and its signature (ECDSA-SHA256, DER,
   base64url) over `"opengarden v2 prove i"` (the connecting end) or `"... prove r"` (the
   answering end) followed by the transcript. A signature that doesn't check ends the
   connection. Whether to keep the link, given who proved what on which key, is the rule under
   "Keys".

**Keys on the link**, also on channel 6, once both ends are in:

| # | Name | Body |
|---|---|---|
| 3 | STATE | `{g, kid, garden, creator, members, sig, s}`: the key this member is on, as under "Keys", without the key (`s`: sealed). Sent first on every link, and again whenever its key changes |
| 4 | KEY | the same, with `key` (base64url) and `records`, the sender's whole device list: sent to a member on the key's list whose STATE is older. The receiver takes the records first, so a removal they carry counts, then the key |

| 5 | PROOFS | `{entries, admissions}`: every key the sender holds without the key itself (as STATE), those others showed it, and every proof of admission it took, its own among them. Sent first on every link, before anything else, and again whenever they change and every 30 seconds |
| 6 | NO | `{why}`, just before an end closes a link it won't keep: `removed`, `not itself`, `unproven`, `forged`, `too old` |
| 7 | HERE | `{hosts, port, linked}`: where the sender listens, and where the members it is linked to were last heard to be (`{id: {hosts, port, at}}`). Once both ends are members, again when it changes, and every 30 seconds. A member not linked to another member it knows calls it there; only members are ever called |
| 8 | MERGED | `{consent, gift, proofs}`: for a member of a garden merged into this one that hasn't followed (see "Merging gardens") |

A member that hears an older STATE answers with KEY; one that hears a newer STATE answers with
its own STATE, so the other end knows to send KEY. A KEY that leaves the receiver ahead is answered
with KEY, once per link. A STATE whose key was made by a device the receiver has as taken out (past
its `upTo`) is behind, whatever its number. A device that joined by an invite and has yet to learn
which key it holds says no STATE; the first STATE it hears for its own key tells it. When a member
moves to a new key it ends its links with devices that aren't members.

## Merging gardens

A device already in a garden that scans another garden's code looks at it first (`peek`, above), and
on its person's yes (1.0.0-beta.4) it:

- joins that garden as itself: the same id and identity;
- signs a **merge consent** `{from, to, key, by, at, members, sig}`: the garden merged in, the garden
  it went into, the id of the key of `to` it was let in on, itself, when, and every member of `from`
  with its identity. The signature covers `"opengarden v1 merge\n" + from + "\n" + to + "\n" + key +
  "\n" + by + "\n" + at + "\n"` followed by the members as `id=identity` lines, sorted by id. The
  consent's id is hex of the first 8 bytes of SHA-256 of that text;
- lets each member in with a proof (`how: "merge"`);
- carries their records and the earbuds over;
- keeps `from`'s keys, offered last on its links.

A computer shows a join request for this, its person having said yes first.

A member of `from` that links on one of those keys says a STATE of `from`, and is answered with
MERGED. It follows only if:

- the consent is signed by a member of `from` it knows, not taken out;
- it lists the follower with its own identity;
- the gift's chain holds the key `key`, signed by its maker as its own list names it.

It then takes the chain from there as any KEY, takes the proofs, keeps `from`'s keys too, and keeps of
its device list the members carried over, the earbuds, and `to`'s list. It never follows into a
garden it left. Each device that follows hands MERGED on to the members of `from` it meets, and calls
them where they were last heard to be.

## Channels

| Channel | Feature | State |
|---|---|---|
| 0 | The link itself | Written |
| 1 | Device list | Written: see below |
| 2 | Clipboard | Written: see "The shared clipboard" |
| 3 | Hand-off | Written: see "Hand-off" |
| 4 | Joining | Written: used only on a link keyed by a join request's one-time key |
| 5 | Pictures of devices | Written: see "Pictures of devices" |
| 6 | Who each end is, and the garden's keys | Written: see "The encrypted link" and "Keys" |
| 16 | Device pages | Written: see "Device pages (channel 16)" |
| 17 | Live sessions | Written: see "Live sessions (channel 17)" |
| 18 and up | Future features | |

Channels 16 and up carry what only a proven member may see: they go only over a link whose
other end proved its identity, never over an older app's.

## Device list

A record: `{id, kind, name, model, system, bluetoothAddress, features, details, updatedAt,
updatedBy, removed, sig}`. `kind` is `PHONE`, `MAC`, `EARBUDS` or `PC` (a Windows PC, which also says
`"form": "laptop"` or `"desktop"` in its details); a join request carries it as its position in
that list. A version that doesn't know a kind leaves those records out of what it reads rather
than refusing the whole list. AirPods' records carry their identity key as `"irk"` (hex) once a
phone has it: a PC needs it to tell their broadcasts from anyone else's. A detail once given
for earbuds is kept when a member describes them again without it. On a difference the record with the later `updatedAt` wins; a tie goes to
the larger `updatedBy`. `updatedAt` comes from a counter that never goes back and jumps past any
value it sees, so a wrong wall clock on one device can't make it lose, or win, for ever. A removed
device stays as a record with `removed` set and its details emptied.

**Signed changes** (1.0.0-beta.3). `sig` is the signature (ECDSA-SHA256, base64url) of the
member that made the change, `updatedBy`, with its identity key, over the UTF-8 JSON of
`{"what":"opengarden v1 record", id, kind, name, model, system, bluetoothAddress, features,
details, updatedAt, updatedBy, removed}` in that order, every field present, `features` as a
sorted list and `details` with its keys sorted. A field added later goes in `details`, never
beside it, or versions that don't know it can't check the signature. A device that signs says
so with the feature `signs`. A record from another member is taken only if:

- its id is one devices make (hex, or a Bluetooth address), and its name, model and system have
  no control characters or characters that turn text around, and are at most 256 characters;
- `updatedAt` is at most a day ahead of this device's clock (so no change wins for ever);
- it is signed by `updatedBy`, whose identity this device takes from the current key's list,
  from a link it proved since, or from the record that device last signed itself (and, for a
  device describing itself that it knows no identity for yet, from the record itself);
- and `updatedBy` may make it: a phone, Mac or PC's record only that device itself, or, while
  the list doesn't know it yet, the member that let it in; earbuds and removals any member not
  taken out. A device's own record beats one the member that let it in wrote, whatever their
  times.

A record with no `sig`, from a version that didn't sign (1.0.0-beta.2 and earlier), is taken
only about the device that sends it, over its own link, carrying the identity it proved there.
A device that opens a garden saved before signing signs its own record, and signs again as its
own the removals and earbuds' records nobody signed.

On channel 1 each end opens with `{"digest": ...}`, the SHA-256 of its list. An end that hears a
digest unlike its own sends `{"records": [...]}` with its whole list; after that each end sends
the records it changes. A member passes on what it learns from one link over its others.

**Removing a phone or a Mac is final for that id**: its removal beats any other change to its
record, whenever each was made. Since 1.0.0-beta.4 a removal's details say `upTo` (see "Keys") and,
when it wasn't the person's doing, `why`. A device that sees itself removed forgets the garden; to come
back it joins afresh with a new id. Earbuds can be added again.

A member that learns of a removal ends its link with that device (after the news has had a
moment to reach it), and calls it no more. A removed device that kept the garden key, a lost
one say, is shut out by the new key the others move to (see "Keys"). A device's record carries
its identity key as `"identity"`; a member that finds its own record without it, or unsigned,
describes itself again.

## Staying linked

Each end sends a frame on channel 0 every 15 seconds, and a link that has said nothing for 45 is
closed. When two members connect to each other at the same moment, both keep the link made by
the member with the smaller device id and close the other. When one member makes two links to
the same member within 5 seconds (from the address in an invite and from the network, say),
both keep the one whose connecting nonce is larger; a link made later than that replaces the
old one (the other end has started again).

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

On a phone, the helper reads and writes the clipboard in the background. Without it (the Play
build, or a helper that isn't running) the phone still shares: what arrives is put on the
clipboard by the app itself (Android lets an app write it from the background, though not read
it), files as content URIs of the app's own FileProvider; and what is copied there is sent when
the person says so ("Send clipboard" in the notification, a Quick Settings tile or the app),
read in a moment's window of its own, since Android lets only the app in front read it. Its
HOLD says `awake` by the screen, as the helper's does.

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

## Device pages (channel 16)

What one device shows of another: its overview, files, photos, contacts, notifications and
messages, and copies between them. Each device serves what its sources hold and asks the others
for theirs. The shapes (catalogue, overview, file entries, photos and the rest) are the JSON of
`core/pages/Model.kt`; a field is only ever added, with a default, and one a device doesn't know
is ignored.

**Frames.** One byte saying what a frame is, two bytes (big endian) giving the length of a JSON
header, the header, and then raw bytes when there is content: a result, a picture, a piece of a
file. A frame is never more than the link's 1 MiB.

| # | Name | Header | Content |
|---|---|---|---|
| 1 | CATALOGUE | the catalogue itself: `{version, offers: [{category, readiness, needs, abilities}]}` | none |
| 2 | ASK | `{id, op, a: {arguments}}` | none |
| 3 | ANSWER | `{id}`; `{id, e, w}` for an error; `bin: true` when the content is a picture; `none: true` for "there is none"; `size` when the content goes on in MORE frames | the result as JSON, or the picture |
| 4 | MORE | `{id, at}` | the next part of a long answer, from byte `at` |
| 5 | CANCEL | `{id}`: stop working on that ask. `{s, keep, e, w}`: stop that stream; `keep` means it will be carried on later (paused), so what arrived stays; `e` and `w` say why | none |
| 6 | WATCH | `{c}`: this device's page of that category is open; send its changes | none |
| 7 | UNWATCH | `{c}` | none |
| 8 | EVENT | `{e, c}`: what changed | the change as JSON |
| 9 | PIECE | `{s, at}`: part of stream `s`, from byte `at` of the file | up to 256 KiB of the file |
| 10 | WINDOW | `{s, n, from}`: the sender may send `n` more pieces; the first window of a stream this device receives says `from`, where to start | none |
| 11 | END | `{s, size, sha}`: that was all of stream `s`: the file's whole size and the SHA-256 (hex) of all of it, from byte 0 | none |
| 12 | HELLO | `{}`: tell me your catalogue and overview. Sent on every new link alongside this device's own, since a catalogue sent unasked can arrive before the other end's feature is listening and be lost. Answered with CATALOGUE and the overview event; an older app ignores it | none |

A kind a device doesn't know is ignored. `id` numbers an ask; `s` numbers a stream, chosen at
random by the device that asks for it. A device answers only the asks it was sent, and takes
pieces only for streams it set up with the device they come from.

**The catalogue** goes to every member as each link is made, and again to all whenever it
changes: a sharing switch, a permission granted or withdrawn (the source says so), a page opening
(a good moment to notice). A category the device can't offer, or the person switched off there,
isn't in it at all; one that needs a permission is there with `readiness: "needs-permission"` and
`needs`, the words to show ("Contacts need a permission on Pixel 10 Pro"). The overview goes as an
EVENT `overview` to every linked member on linking and when it changes, at most once every three
seconds (the last word wins). Every other change goes only to members watching its category.

**Asks.** `a` holds the arguments. Lists come 200 at a time with an opaque `cursor`; the answer
is `{items, next, total}`, and `next` is null at the end. Pictures are answered with their bytes
(`bin`) or `none`.

| Op | Arguments | Answer |
|---|---|---|
| `overview.get` | | the overview |
| `media.control` | `action`: `play`, `pause`, `next`, `previous` | nothing |
| `device.ring` | | nothing |
| `permission.ask` | `c` | nothing: the person on that device is asked (a notification that opens the setting) |
| `files.roots` | | `[{path, name}]` |
| `files.list` | `path`, `sort` (`name`, `modified`, `size`), `cursor` | a page of file entries, folders first |
| `files.search` | `query`, `cursor` | a page of file entries |
| `files.stat` | `path` | a file entry |
| `files.thumb` | `path`, `size` (pixels) | a JPEG or PNG |
| `photos.albums` | | `[{id, name, count}]` |
| `photos.list` | `album` (none: everything), `cursor` | a page of photos, newest first |
| `photos.thumb` | `id`, `size` | a JPEG |
| `photos.preview` | `id`, `max` (the longer side, in pixels) | a JPEG; may be several frames long |
| `photos.stat` | `id` | a photo |
| `contacts.list` | `query`, `cursor` | a page of contacts, A to Z |
| `contacts.photo` | `id`, `size` | a JPEG or PNG |
| `notifications.list` | | the notifications showing now, newest first |
| `notifications.icon` | `app` | a PNG |
| `notifications.dismiss` | `key` | nothing |
| `notifications.reply` | `key`, `action`, `text` | nothing |
| `notifications.action` | `key`, `action` | nothing |
| `messages.conversations` | `cursor` | a page of conversations, newest first |
| `messages.thread` | `conversation`, `before` | a page of messages, newest first |
| `messages.send` | `conversation` or `to: [addresses]`, `text`, `attachments: [ids from stream.write]` | the message as it now stands |
| `messages.markRead` | `conversation` | nothing |
| `messages.attachmentThumb` | `id`, `size`, `mime`, `bytes` | a picture; a small image's own bytes where the system makes none |
| `messages.rcs` | | where RCS stands, or null |
| `messages.setRcs` | `on` | where RCS stands now |
| `stream.read` | `what: {kind: "file" \| "photo" \| "attachment", key}`, `offset`, `size`, `modified`, `s`, `w` | `{size, modified, from}`, then the stream (below) |
| `stream.write` | `transfer`, `name`, `size`, `mime`, `to` (`GALLERY`, `DOWNLOADS`, `FOLDER`), `folder`, `purpose` (`attachment` for a message), `restart`, `s` | when the stream has ended: the file entry as it is now listed there |
| `copy.start` | `transfer`, `what`, `name`, `size`, `to` (a device), `destination`, `folder` | `{transfer, state, done, size, problem}` |
| `copy.control` | `transfer`, `action`: `pause`, `resume`, `cancel` | nothing |

An op a device doesn't know is answered `not-offered`. Errors are `e`, one of `not-offered`,
`switched-off`, `needs-permission`, `not-found`, `away`, `too-large`, `busy` or `failed`, and `w`,
words the asking page shows as they are ("Photos are switched off on Pixel 10 Pro."). Anything
that goes wrong on the device that isn't one of these is answered `failed` with plain words, never
the system's own message. Every path handed back is checked to lie inside one of the device's roots
(no `..`, and no link that leads out of a root) before its source sees it. The device answers on a
pool of its own, four asks at a time, thumbnails four at a time, eight streams; one that is full
answers `busy`. A device that isn't linked is answered `away` by the asking device itself, at once;
one that doesn't answer within 20 seconds (thumbnails 30, previews and sends 60) is `busy`.

**Streams.** A file's bytes go in pieces of up to 256 KiB, each with its offset, then END with the
size and the SHA-256 of the whole file. The receiver says how many pieces may be on their way
(WINDOW): 16 to start; then, as it writes them, enough to keep about 100 ms of pieces on the link
at the rate it is taking them in (never fewer than 4), and never more than 16 in all, counting
those that arrived and wait to be written. So a slow receiver is never flooded, and a small frame
on another channel (the clipboard, hand-off) waits behind no more than about 100 ms of pieces.

- Fetching (`stream.read`): the asker gives the window (`w`) and, to carry on from where an
  earlier go got to, the `offset` it holds and the `size` and `modified` time the file had then.
  The device starts from `offset` only if the file is still that size and modified time;
  otherwise it says `from: 0` and the asker starts again. A file whose SHA-256 doesn't match at
  END is fetched once more from the start.
- Sending (`stream.write`): the device makes somewhere to put the file and answers with a WINDOW
  saying `from`, how much of it it already has from an earlier go of the same `transfer` that
  stopped part way (the link dropped, or it was paused); it keeps such a part for an hour. The
  sender sends from there. At END the device checks the size and SHA-256, puts the file in place,
  and answers the ask; if they don't match the answer says `again: true` and the sender starts
  over. A `transfer` put in place in the last hour is answered at once if asked for again (the
  link dropped before the sender heard), so nothing arrives twice.
- Either side may CANCEL a stream; a receiver that is sent more than the window allows, or pieces
  out of order, cancels it.

**Copies between two other devices.** A device arranging a copy from one device to another (a Mac
copying from a phone to a PC) asks the one with the file, `copy.start`. That device sends it to
the other with `stream.write`, as it would its own, keeping it in its own queue until done, and
tells the arranging device how it goes as EVENT `transfer`, `{transfer, state, done, size,
problem}`, a few times a second at most. Asking `copy.start` again for the same `transfer` (after
the arranging device was away) only gets the latest word.

**Events**

| `e` | Category | Content |
|---|---|---|
| `overview` | (all) | the overview |
| `note.posted` | notifications | the notification |
| `note.removed` | notifications | `{key}` |
| `message` | messages | the message |
| `conversation` | messages | the conversation |
| `rcs` | messages | where RCS stands |
| `photos.changed` | photos | none: pages ask what changed |
| `folder.changed` | files | `{path}` |
| `transfer` | (the arranging device) | `{transfer, state, done, size, problem}` |

**What viewers keep.** Catalogues, overviews, the first page of lists of files, photos and
contacts, and thumbnails are kept on disk in the app's own folder, so a page opens at once and a
device that is away still shows what it had; the lists and thumbnails share a cache of 500 MB,
the least lately used going first. Message and notification text is held in memory only. A device
taken out of the garden has everything kept of it deleted, on every other device.

**Not yet:** bulk pieces on a second connection of their own, as the plan has it. Until then
pieces share the link with the clipboard and hand-off, and the window keeps what queues ahead of
a small frame to about 100 ms of the link's time.

## Live sessions (channel 17)

A phone's screen on a Mac, one app's sound and picture moved to a Mac, a computer's screen on a
phone, a camera as a webcam. Asked for and granted on channel 17; the picture and sound then go
over a TCP connection of the session's own (below), never over the link, so they don't wait
behind a file. Code: `core/live` (`LiveService`, `LiveChannel`); the design is the Claude Doc
"OpenGarden screens and casting: design".

**Messages** on channel 17: one byte saying what it is, then JSON (`Wire.json`, unknown keys
ignored). Field names are those of the Kotlin types in `core/live/Live.kt`.

| # | Name | Body | Answered with |
|---|---|---|---|
| 1 | OFFER | `Offer`: what this device can send and show now | Sent on every link, and again when it changes |
| 2 | REQUEST | `{id, request: Request}`, `id` a number of the asker's own | GRANT or REFUSE with that `id` |
| 3 | GRANT | `{id, grant: Grant}` | The asker connects to the session |
| 4 | REFUSE | `{id, code, words}`: `code` the name of one of `LiveError.Code` (`"NOT_OFFERED"`), `words` to show as they are | |
| 5 | STOP | `{session, why?}`: either end, any time | Nothing: both ends close the session |
| 6 | OPEN | `{id, url, at?}`: open `url` there ("Open on Mac"), `at` seconds into a video | DONE or REFUSE with that `id` |
| 7 | DONE | `{id}`: it has been opened, or (to INVITE) it will ask | |
| 8 | INVITE | `{id, request: Request}`: watch what I send. For what starts at the source (a phone's "Play on" tile, "Show this Mac on a phone") | DONE at once, then a REQUEST with that `request`; REFUSE if it doesn't show that kind. Where it goes there is the watcher's: a window for a picture, nowhere for sound alone |
| 9 | ALLOW | `{kind}`: put what `kind` needs here to the person (a page's "Ask on …") | |
| 10 | WAIT | `{id, ms}`: the person at the source is being asked about the REQUEST with that `id`; wait up to `ms` more for the answer (1.0.0-beta.3) | GRANT or REFUSE, later |

A type a device doesn't know is ignored.

**Offers.** Each end sends OFFER on every link, and answers the first OFFER it hears on a link
with its own once more: one sent as the link came up can arrive before the other end's feature
is listening, and be lost. An offer is sent again to everyone linked whenever it changes. A kind
switched off on the device (`Live.share`: the Screen switch is `screen`, `app` and `computer`,
on at first; the Camera switch is `camera`, off at first) is left out of `sends` and `needs`
altogether, as a category switched off is left out of a catalogue; `separate` is false unless
the person allowed it on that device. A device with no live sessions in its app sends an empty
offer. An offer from a newer version is read for what this one knows: kinds, codecs and cameras
it doesn't know are left out, not the whole offer.

**Asking.** A device that has heard no OFFER from another (an older app) doesn't ask it, and one
that isn't linked is `AWAY` at once. Otherwise the asker sends REQUEST and leaves the deciding to
the source, whose words are better than any guess; an ask not answered in 20 s fails, `FAILED`,
"Pixel 10 Pro didn't answer." A source checks a REQUEST against its own offer and switches:
a kind switched off (`NOT_OFFERED`, "Screen sharing is switched off on Pixel 10 Pro."), one it
doesn't send now (`NEEDS_PERMISSION` with the offer's `needs` words if it has them, else
`NOT_OFFERED`), a separate screen (`display: "new"`) not allowed.

**The person at the source is asked** (1.0.0-beta.3) before another device sees a screen, an
app's picture or a camera: "Let Jeff's MacBook Pro see this phone's screen?", Don't allow /
Allow, as a notification on a phone and a window on a computer (`Live.questions`). Meanwhile the
source sends WAIT, and the asker waits that long more. No answer in a minute is a no; a no is
REFUSE `NOT_OFFERED`, "Pixel 10 Pro didn't allow it.", and that device isn't asked again for 15
s (a second REQUEST meanwhile is `BUSY`). Each device chooses, under "Shared with your garden",
to be asked every time, or once for each device (at first): then a yes is remembered for that
device until the person asks them all again. A request with `control` (to use the device, not
only watch it) is granted with control only where the device can be used now (its offer's
`control`: a phone's helper or its accessibility service, a Mac's Accessibility) and its "Let my
devices use it" switch is on (off at first), and asked about as such ("see and use"); otherwise
it is granted without, and GRANT says `control: false`. The source's platform then drops whatever
the watcher sends on the input track, and a window the person picked can't be switched to a
whole display. The watcher goes by GRANT's `control`, not its own ask: its window sends no input
and doesn't offer it. Where the device can't be used, its offer's `controlNeeds` says what to do
there, in words for the watcher ("To use it from here, turn on “Let my devices use it” on Pixel
10 Pro."), which its pages show under Show its screen. What the source invited the asker to
(INVITE, a minute before) isn't asked about, and keeps its `control` where the device can be used.
Then it makes the session id
(16 random bytes) and key (32 random bytes), has its platform listen (`LiveHost.send`, which may
refuse with its own code and words, `BUSY` say), and answers GRANT with `session` and `key`
both base64url without padding, the port, the codecs chosen, and `hosts`: its address on the
network its link to the asker runs on (the local address of that link's socket) first, then its
other local addresses, in case. A GRANT that comes after the asker gave up is answered with STOP.

**Keys.** The source's service forgets a session's key as soon as the GRANT is sent; the
platform's listener keeps its own copy until the watcher is in, and gives up 30 s after the
GRANT if none came (and the session ends, STOP).

**Ending.** STOP from either end ends a session at both; `why` is words for the person, absent
when the person simply closed it. When the link between the two ends goes, both end their
sessions with each other ("Pixel 10 Pro is away."). Switching a kind off ends the sessions of
that kind the device is sending, and disallowing separate screens ends those on a separate
screen, each with words saying so.

**Opening** (OPEN) takes only `http` and `https` links, and OpenGarden's own `opengarden:` links,
which the app there handles itself and never hands to the system: never a file, another app's
scheme or a script. A device whose app has no live sessions refuses it, `NOT_OFFERED`.

### The session's connection

TCP, to one of the GRANT's `hosts` and its `port`. `TCP_NODELAY`; small send buffers.

**Greeting**, in the clear, 40 bytes each way, the watcher first:

```
"OGLV" | version = 1 | role (1 = watcher, 2 = source) | 2 zero bytes | session id (16) | nonce (16 random)
```

The 2 zero bytes are sent as zeros and not looked at. An end that hears another magic,
version or role hangs up. A source that doesn't know the session id hangs up before it greets,
and goes on waiting for its watcher; one that has its watcher already isn't listening any more.
The session id in the greeting is the GRANT's `session`, decoded.

**Keys**, one per direction:

```
salt = watcher nonce || source nonce
k    = HKDF-SHA256(ikm = session key, salt, info = "opengarden live w2s" | "opengarden live s2w", 32 bytes)
```

**Frames** (as on the link, with a header inside):

```
length (uint32, big endian, of what follows) | AES-256-GCM( track (uint8) | flags (uint8) | pts (int64, big endian, µs) | payload ) | tag (16)
```

`length` counts the sealed header, payload and tag: 26 more than the payload. The GCM nonce is 4
zero bytes and a 64-bit counter from 0, big endian, separately for each direction. A payload is
at most 8 MiB. A frame that doesn't open ends the connection. The first frame each way is
`hello` on the control track, said straight after the greetings without waiting for the other's;
one that doesn't open means the other end hasn't the key, and a source that hears such a hello
stops listening for that session (it ends). docs/live-vectors.json has a session's opening and
first frames each way, byte for byte, for OpenGarden Media and the PC to check themselves
against (CryptoKit agrees with it).

A sender holds a frame that can't go yet rather than the kernel: the socket's send buffer is
small (64 KiB), and a source that finds much waiting (`LiveChannel.queued`) may drop pictures
until the next key frame.

| Track | Carries |
|---|---|
| 0 control | One JSON object, UTF-8: below |
| 1 video | One access unit, Annex-B (start codes), as Android's MediaCodec writes it. flags 1 = key frame, 2 = codec setup (SPS/PPS, and VPS for H.265) |
| 2 audio | One Opus packet (20 ms), one AAC frame, or PCM (16-bit LE, 48 kHz, stereo). flags 2 = codec setup (the Opus header or AAC's AudioSpecificConfig) |
| 3 input | One JSON object, UTF-8, watcher to source: below |

`pts` is the source's own clock, in microseconds; a screen's watcher shows each picture as soon
as it is decoded and uses `pts` only for its sums, a media watcher plays to it. Control and
input messages carry `pts` 0.

**Control and input messages** are each one JSON object whose `t` is its name and whose other
keys are those below: `{"t": "keyframe"}`, `{"t": "bitrate", "bps": 4000000}`. `hello` is
`{"t": "hello", "role": "watcher" | "source", "app": "OpenGarden 0.2.0 Android"}`, `app` saying
which program is at that end. A name or a track an end doesn't know is ignored by it, and
`LiveChannel` hands every frame after the hello to the platform as it is, so names added later
(the Camera feature's) pass through the core untouched.

**Control, source to watcher**: `hello {role, app}`; `format {width, height, rotation, mirrored,
codec, fps}` before the first picture and whenever it changes (setup and a key frame follow);
`audio {codec, rate, channels}`; `ended {why}`, then it closes. **Watcher to source**: `hello
{role, app}`; `keyframe` (send one now); `bitrate {bps}` (at most); `switch {display?, camera?,
exact?, maxSide?, fps?}` (restart the picture with these, same session); `divert {on}` (sound on
the watcher only, or on both); `pause {on}` (a source may stop sending pictures, keeping the
session, until `pause {on: false}`, which brings a key frame); `stop`. With `exact`, the picture
comes upright and unmirrored at exactly that size, `rotation` 0.

Names beginning `camera.` are the Camera feature's, both ways. Watcher to source:
`camera.zoom {ratio}`, `camera.torch {on}`, `camera.focus {x, y}`, `camera.photo {id, full,
flash, format, to: downloads|gallery}`. Source to watcher: `camera.taken {id, transfer?,
error?}` (the photo itself comes as an ordinary device-pages transfer), `camera.state {zoom,
torch}` whenever they change. The screens send and hear these through `Live.control` and `LiveListener.control`; on a Mac OpenGarden Media carries them, on a phone the app's relay, so the platform passes on the control messages it doesn't handle itself.

**Input**, watcher to source. Positions are fractions, 0 to 1, of the picture as last described
by `format`, top left 0,0:

- `touch {a: down|move|up|cancel, id, x, y, p?}`: a finger (`id` for several at once)
- `mouse {a: move|down|up, b?: left|right|middle, x?, y?, dx?, dy?}`: absolute (`x`, `y`) or
  relative (`dx`, `dy` in the source's points), for a computer
- `scroll {x?, y?, dx, dy}`: in lines, fractions allowed
- `key {a: down|up, code, mods?}`: `code` a W3C KeyboardEvent code (`KeyA`, `Enter`,
  `ArrowLeft`), `mods` any of `shift`, `ctrl`, `alt`, `meta`
- `text {s}`: typed text, as one piece
- `nav {k: back|home|recents|notifications|power|volume_up|volume_down}`: a phone's own keys

A phone without its helper takes input through its accessibility service, where the person
turned it on, for the screen it shares through Android's own screen sharing: a finger is a
gesture that stays down between messages (each part lasting as long as the watcher took between
them), `scroll` a drag from the pointer that rests before it lifts, `nav` and Escape Android's
own actions (`power` locks the phone), and `key` and `text` go into the field that has the focus
as text, at its cursor, by a US keyboard's layout (Enter is the keyboard's own action there,
Ctrl-A, C, X and V select all, copy, cut and paste). A point on the bars beside a phone turned
since the sharing began is no point on its screen.

## The system's share menus

Not between devices: how each platform's share menu reaches the garden. What is sent goes as any
copy from a device's page (`stream.write` on channel 16), so it shows in the app, waits for a
device that is away and survives the app closing. Every menu offers the same devices
(`ui/ShareTargets`): the other phones and computers whose catalogue has Files or Photos with
`write`, those linked first; a phone gets photos and videos in its gallery and the rest in
Download, a computer everything in Downloads.

**Android.** Each such device is a sharing shortcut (`send:` and its id, category
`dev.opengarden.category.SEND_TO_DEVICE`, long-lived) at the top of the share sheet; one that is
away says "(away)" and has a paler picture. Choosing one starts the share screen with that
shortcut's id, which hands what was shared to a foreground service (`dataSync`) and closes: the
service copies it into the app's folder (the sharing app's read permission lasts only while it
runs) and queues it; a notification says how it goes, then sent, waiting or why not, with Cancel
and Try again. The same shortcuts are on the home screen's long press of OpenGarden, where one
opens the file chooser for that device (Android 17 drops a share target kept off it).

**The Mac's Share menu.** An app extension inside the app (`OpenGarden Share.appex`, mac/share),
which macOS runs sandboxed with only `network.client`: it reaches the app over this Mac's loopback,
on the first of 47827, 47837, 47847 that answers. Each message is a line of JSON; a `send` is
followed by the files' bytes, one after the other.

| Message | Answer |
|---|---|
| `{hello: 2, nonce}` | `{ok: true, v: 2, nonce, proof}`: the app's own nonce, and its proof; or `{ok: false, words}` and the connection closes |
| `{proof}`: the extension's | `{ok: true}`, or `{ok: false, words}` and the connection closes |
| `{op: "devices", dark}` | `{inGarden, devices: [{id, name, kind, here, line, takesFiles, picture}]}`, `picture` a PNG (base64), drawn in the light look or the dark |
| `{op: "send", to, files: [{name, size}]}` and the bytes | `{ok, words, count}` once the app has them all |

The secret is 32 random bytes (hex) the extension keeps in its own container
(`Library/Application Support/OpenGarden/secret`), which no other sandboxed app can read; the app
reads the same file (macOS lets an app read the container of an extension by the same developer).
It never crosses the connection (1.0.0-beta.3): each end proves it holds it with HMAC-SHA256,
keyed by the secret (as text), over `"opengarden share <role>\n" + other end's nonce + "\n" + own
nonce`, as hex; nonces are 32 random bytes, as hex, made for the connection. The app proves itself
first, so the extension says nothing, and sends nothing, to a program that took the app's port
before it (it tries the next port); and the app answers nothing else to anyone who can't prove it. Names are cut to their last part and kept
apart within a share; the copies go into the app's own folder (`shared/`), each deleted once its
transfer is done. macOS lists a new Share extension only once it is switched on: the app
switches its own on (`pluginkit -e use`) the first time it runs with one, and never again.

**Windows' Send to.** Explorer's newer Share sheet takes only packaged apps, so the PC uses Send
to: a shortcut for each such device in the person's `SendTo` folder (named for the device, with
its picture as the icon), made by the installed app and kept in step with the garden. It starts
`OpenGarden.exe --send-to <device id> <files…>`; a copy already running is handed them over the
PC's loopback (`send`, the id and the paths, separated by tabs) and sends them where they are.

**Dragging out of a device's page.** A file or photo dragged out of a computer's page is the
system's own drag of a file that isn't here yet: on a Mac file promises (mac/drag; Finder names the
folder it was dropped in and waits), on Windows virtual files (windows/native/drag; Explorer asks
for the bytes after the drop, on its own thread). Either way the file is fetched with
`stream.read` into that folder (on Windows the app's `drag/` first), and the system is told when
it is in place.

## Beacons

A Bluetooth LE broadcast of one 128-bit service UUID:

```
UUID = first 16 bytes of HMAC-SHA256(beacon key, "v2/" + window + "/" + device id + "/" + earbuds id + "/" + state)
```

`window` is the five minutes it is said in: Unix time in milliseconds divided by 300 000, rounded
down, in decimal. A device says its beacon again as each five minutes begin, and a listener takes
those of the five minutes before its own and after it too (clocks differ a little). So the same
device saying the same thing has a new UUID every five minutes: nobody outside the garden can
follow it by its beacon, and one recorded and played back later than that means nothing
(1.0.0-beta.3; before, without the window, a beacon never changed, and those two versions don't
hear each other's).

States: `BUSY`, `IDLE`, `AWAY`, said by the device that has the earbuds, and `TAKING`, said by a
device about to take them from one that is playing.

The beacon key is that of the current garden key. When the garden moves to a new key every
member says its beacon again and listens for the others' new ones, so a device taken out can no
longer tell them apart from noise.

Windows doesn't let an app broadcast a bare service UUID, so a PC advertises a Bluetooth service
with that UUID instead (`GattServiceProvider`); a listener hears the same UUID either way.

## The phone and its helper

Not between devices: between the phone app and the small program that runs beside it as the
shell user, because only the shell may read the clipboard in the background and make a head
tracker. The helper listens on 127.0.0.1:47826 (47836, then 47846, if another app took it
first; the app tries them in turn) and every connection is a `SecureChannel` keyed by a 32-byte
token only the app and the helper hold. The app makes a new one each time it starts the helper,
and the helper asks the app for it through the app's own provider (`call` `helper-token` on
`<app id>.clips`), which answers the shell user alone; it is never in the command that starts
the helper, nor in its folder. A connection from any other app is closed at once (the helper
reads who made it from /proc/net), and anything else is dropped at the handshake.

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

**Live sessions through the helper** (being written). The helper captures and encodes, and puts
input in; the app relays each session to its `LiveChannel`. A session here has a `slot`, a
number from 1 to 255 the app picks, so several can run at once (a screen to a Mac, a camera to a
PC). The app can stop any of them, and they all stop when its connection does.

| Channel | Carries |
|---|---|
| 5 | Video out: `slot (uint8) | flags (uint8) | pts (int64, µs) | access unit (Annex-B)`, flags as on the session's video track |
| 6 | Sound out: `slot | flags | pts | packet`, as on the session's audio track |
| 7 | Input in: `slot (uint8) | one input JSON object`, as on the session's input track |
| 8 | A photo's bytes out, after its `live.photo`: `slot (uint8) | 0 | offset (int64) | JPEG piece` |

From the app: `live.start {slot, kind, display?, app?, camera?, video?, audio?, control}` with
`video` and `audio` as in `Request` (`VideoWant`, `AudioWant`); `live.keyframe {slot}`;
`live.bitrate {slot, bps}`; `live.switch {slot, display?, camera?, exact?, maxSide?, fps?}`;
`live.divert {slot, on}`; `live.stop {slot}`; `live.offer` (asks for `live.offer` back); the
watcher's `camera.*` as `live.camera.* {slot, ...}`, among them `live.camera.photo {slot, id, full,
flash}`.
From the helper: `live.started {slot, ok, error?, video?, audio?}` (`video`, `audio` the codecs
chosen); `live.format {slot, width, height, rotation, mirrored, codec, fps}`; `live.audio {slot,
codec, rate, channels}`; `live.ended {slot, why}`; `live.offer {displays, encodes, separate,
control, cameras}`: what it can do, for the app's `Offer`; `live.camera.state {slot, zoom,
torch}`; `live.photo {slot, id, size}` with the JPEG on channel 8 in pieces of up to 512 KiB, or
`live.photo {slot, id, error}`. The app sends the photo on as a transfer to the watcher and answers
it `camera.taken`. Kinds the helper serves: `screen`,
`app`, and `camera` (the Camera feature's).

## Finding each other

- Wi-Fi (written, on every app): each member listens on a TCP port (47830 if it is free) and
  advertises `_opengarden._tcp` by Bonjour/mDNS, named `OpenGarden-` and the first 12 characters
  of its device id, with two text attributes: `g`, the garden id (which stays the same when the
  key changes), and `d`, its device id. A member that hears another of its garden connects to
  it, unless that device was taken out.
- Bluetooth (planned): the phone advertises a channel a Mac can open when the two share no network.
