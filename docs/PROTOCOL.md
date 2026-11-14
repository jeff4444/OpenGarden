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

A screen shows one of two codes, as a QR code. Both are a prefix followed by base64url JSON.

- `OG1.` **Invite**, shown by a member: `{key, fromId, fromName, hosts, port}`. Scanning it is
  joining: the scanner now holds the key and knows where to find the member.
- `OGJ1.` **Join request**, shown by a device that wants to join: `{oneTimeKey, device, hosts,
  port}`. A member scans it, connects to the new device with a channel keyed by `oneTimeKey`,
  and sends the garden key and the device list. (The connection step is planned.)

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
| 1 | Device list | Planned: each end sends its list's digest, then the records the other lacks |
| 2 | Clipboard | Planned: ClipBridge's CLIP / DATA / END messages |
| 3 | Hand-off | Planned: settings and anything too large for a beacon |
| 16 and up | Future features | |

## Device list

A record: `{id, kind, name, model, system, bluetoothAddress, features, details, updatedAt,
updatedBy, removed}`. On a difference the record with the later `updatedAt` wins; a tie goes to
the larger `updatedBy`. `updatedAt` comes from a counter that never goes back and jumps past any
value it sees, so a wrong wall clock on one device can't make it lose, or win, for ever. A removed
device stays as a record with `removed` set and its details emptied.

## Beacons

A Bluetooth LE broadcast of one 128-bit service UUID:

```
UUID = first 16 bytes of HMAC-SHA256(beacon key, device id + "/" + earbuds id + "/" + state)
```

States: `BUSY`, `IDLE`, `AWAY`, said by the device that has the earbuds, and `TAKING`, said by a
device about to take them from one that is playing.

## Finding each other (planned)

- Wi-Fi: each member advertises `_opengarden._tcp` by Bonjour/mDNS with its garden id and device
  id, and listens on a TCP port.
- Bluetooth: the phone advertises a channel a Mac can open when the two share no network.
