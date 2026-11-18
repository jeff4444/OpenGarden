# Garden sync: every device ends up in the same garden

How a garden converges by itself, whatever happened to it, and how it stays safe while it does.
Built for 1.0.0-beta.4, in `core/`. The wire details are in [PROTOCOL.md](../PROTOCOL.md).

## What went wrong on 17 November

All devices were on 1.0.0-beta.3. The PC and the new Pixel 6a couldn't link; every other pair could.

- The Mac held keys 0 to 4. Key 2 was made by the new Pixel 10 Pro, keys 3 and 4 after it; key 4 was
  made by the new 6a.
- The PC held keys 0, 1 and a key 2 of its own. It made it at about the moment the Pixel made its key
  2, when four old devices were removed. The PC's key 2 doesn't list the new 6a: the PC had never
  met it.
- A device ahead handed a device behind **only its newest key**. The PC checked key 4's maker (the
  6a) against its own key 2's list. The 6a wasn't on it, so the PC refused key 4, every time. Key
  3, whose maker it did know, was never offered.
- So the PC stayed on its fork, and refused the 6a.

Two more things could do the same, and were fixed with it:

- A new key listed only the maker's current key's members plus devices that linked to the maker
  itself. A device that joined through another member and never met the maker was left off.
- Two devices could make a new key at once. Nothing settled which one won.

Both tests that rebuild the incident (below) show the PC refusing exactly as it did, then healing.

### And that evening: a fork after a merge

On beta 4, the 6a merged Jeff's garden into a throwaway Test Garden Mac's, then removed that Mac.

- **Every proof the Mac and the PC held of the others led back to the Test Mac.** The 6a's own proof
  was made by it, and the merge's proofs were made by the 6a. Removing it took their trust with it.
- **Each then knew only itself.** Each made a key listing only itself: a three-way fork with the
  6a's.
- **They counted the garden as strict.** Two minutes later each took every other member out for want
  of proof.

Fixed:

- A proof stays good when its maker is taken out later.
- A merge's consent anchors membership.
- A removal for want of proof is advisory.
- Nobody is taken out by a device that knows nobody but itself, nor any device once known.
- A key that doesn't list every known member is replaced.

The computers' files as they were left heal with the fixed build (tests below).

## What a converged garden is

Whatever happened before (forks, keys made at once, devices away, joins through any member):

1. Every phone, Mac and PC still in the garden ends on the **same newest key**.
2. Every member knows **every member's identity** (its own key, which no other device has).
3. Members that **can reach each other are linked**.
4. A device is a member only if **some member let it in**, and every member can check that.
5. Two gardens become one **only when the person says yes**.

## The mechanisms

### 1. Keys are handed on with the keys before them

- A member that is behind is handed **every key the giver holds** (up to 8), not just the newest.
- The receiver takes each one whose maker it knows, checked against the identity it knows that
  maker by. Each key it takes vouches for the devices it lists, so the next key's maker may be one
  of those. It goes round until nothing more checks out.
- The PC, on its own key 2, takes the Pixel's key 2 (made by the new Pixel 10 Pro, which the PC's
  own key 2 lists). Then key 3 (same maker), then key 4 (made by the 6a, which keys 2 and 3 list).
- A key that would give a member **another identity** is refused. Identities never change.

**Which key is in use.** Every device picks the same one from what it holds: the newest (highest
generation; between two of one generation, the larger id) that counts. Two keys made at once end in
one, whichever arrives first.

**A removed device's keys.** A removal now says how far that device's keys count: `upTo`, the
generation of the remover's key at the time. A key it says it made after that, it made with a key it
kept: refused everywhere. A device that took one before it heard of the removal stops using it once
it hears, and takes the garden's real key. (A removal made by beta 3 doesn't say. Keys already held
from that device keep counting, as before, and no new one is taken.)

**Making a new key.** The new key lists **every member the maker knows**: those on any key it holds,
those let in by a proof (below), and those that joined since. So a device that joined through another
member is listed, though the maker never met it.

**Taking turns.** The device that made a removal makes the new key at once. The others wait their
turn: linked members in order of id, 10 seconds apart, with a little chance on top. Correctness
doesn't depend on this; it only saves work.

### 2. Proof of admission, checked by every member

When a member lets a device in (by a one-time code, either way round), it signs an **admission
proof**:

- the garden;
- the device's id and the identity key it proved over the code;
- the code's one-time id (a hash of the code's key, never the key);
- the time, and who let it in.

Every member checks it on its own:

- signed by a member it knows, that hasn't been taken out;
- for this garden;
- giving the device the identity it already knows it by, if it knows it;
- no other device came in by the same code id. A replayed id makes the second device's proof forged.

Proofs go round on every link, with the keys' lists, before anything else is said. So whoever makes
the next key lists the device.

**A device nobody here knows** is on probation for 10 seconds. It may show its proof; nothing else is
said to it: no keys, no device list, no features. If what it shows lets this device know it, the link
is kept. If not, the link is closed, saying why.

**Bad or missing proofs end in removal, but only for devices nobody can vouch for.**

- A device that shows a **forged** proof is taken out at once.
- A phone, Mac or PC in the device list that **no member can show was let in** is taken out, once two
  minutes have passed and a member has shown this device what it knows since. That covers a device
  that got into one member somehow.
- The removal says why: `unproven` or `forged`. It is **advisory**. A device that can vouch for the
  device removed (a key's list, a proof, a consent), itself included, refuses it, and drops one it
  already holds.
- A device known only because it joined through a member, with nothing to show for it, is taken out
  everywhere, the member it reached included. The next key leaves it out, and the device that takes
  it out makes that key at once.
- A device that knows nobody but itself takes nobody out: it has lost track. A device it has ever
  known as a member is never taken out for want of proof.
- While it is on its way out it isn't shown as one of the garden's devices.

**What counts as proof** for a member:

- a key that lists it, from a maker that counts;
- an admission proof this device took;
- a merge consent this device followed or made (the merging device, and every member it carried).

One vouched for that way may vouch for the next.

**A member that is removed:** what it let in before stays everywhere its proofs were taken. Its word
given after the removal counts nowhere.

**Every member on a signed list.** A key that doesn't list every member this device knows calls for a
new one, by turns. Devices let in by proofs, or carried by a merge, are soon on a key's list. A key's
list outlasts whoever made it (up to its removal). Forks end on a key that lists everyone.

**Grandfathering beta 3.**

- Devices already on a signed key's list need no proof. That is every device in Jeff's garden now.
- A garden's first key now lists its first device. A garden from before keys listed anyone moves to a
  key that lists its members once every device runs this version.
- Until every member runs this version, a device given the newest key is let in as beta 3 did (one
  that joined since). The first member on this version it links to vouches for it with a proof of its
  own (`how: "key"`). So it stays a member once the garden is strict.
- The garden is **strict** once every member makes proofs. From then on no proof means no way in, and
  a beta 3 device can't join (the member scanning its code says to update it first).

### 3. Forks resolve the same way everywhere

Any two devices that hold each other's keys pick the same one (above). Taking turns makes forks rare.
When they happen, keys handed on with the keys before them, and members known through any key or
proof, heal them. The incident test makes the fork and shows it heal without anyone making a new key.

### 4. "Who are you linked to, and where?"

- On every link, once both ends are members, each says **where it listens**, and **where the members
  it is linked to are**. It says so again when that changes, and every 30 seconds.
- A member not linked to another it knows calls it there. So two members that can reach each other
  end up linked, even when Bonjour never shows them to each other.
- **Only members are ever called.** A device the garden's keys don't know is never dialled, and the
  link checks the key and the identity anyway.
- Where members were is kept beside the garden (`garden-where.json`), for a device that comes back
  after a while.
- Every 30 seconds each member also shows the others again its key, its device list's digest and its
  proofs, so whatever was lost on the way is made up.

**Link health.** The garden's state says, for each phone, Mac and PC, how its link stands:

- connected;
- connected, but on a different key (catching up);
- can't reach it;
- not found on this network;
- too far behind to catch up (no key in common);
- refused, by this device or by it, with the reason the refusing end gave: removed, not the device it
  says it is, nothing shows it was let in, a forged proof, an app too old.

The phone and the computers say it after "isn't connected", and on the device's row: "Five devices.
Desktop isn't connected: can't reach it."

### 5. The person sees every new device

When a device joins, every other device says so, through the activity notifications already on the
phone, the Mac and the PC: **"Jeff's Pixel 6a joined your garden"**, "Added by Jeff's MacBook Pro",
with **Remove**.

- Not said by the device that let it in, nor of devices already in the list a device was handed when
  it joined.
- A merge says "Brought in by …, with the rest of its garden".
- Remove takes the device out for 30 minutes. After that a stray press only clears the notice; the
  device's page, which asks first, is the way to take it out.
- This is the defence when a member is taken over and signs a fake admission: the person sees the
  device, wherever it was let in, and removes it.

A device this one takes out for want of a proof is said too ("… was taken out of your garden").

### 6. Merging two gardens, with consent

**On a phone** in a garden that scans another garden's code (Add a device → Another garden, or the
scanner as before), **this phone's garden goes into the other**:

- It first **looks** at that garden's devices. The code stays good, and nothing is handed over.
- Then it asks **"Merge your two gardens?"**, showing both device lists: Merge them, or Keep them
  apart.
- It names this garden's devices on an older version, which won't come along: "update them first".
- A code of its own garden says "already in your garden". An older device's code asks to update it.

**On a Mac or PC** in a garden: Add a device → Another garden → Move this garden into another. It asks
first, naming the devices that won't come along, then shows a code for a phone of the other garden to
scan (Add a device → A Mac or PC). **The computer's garden goes into the phone's.**

On yes, the merging device:

- joins the other garden **as itself** (its id and identity);
- signs a **merge consent**: the garden merged in, the garden it goes into, the key of the new garden
  it was let in on, and every member of its old garden with its identity;
- lets each of those members into the new garden with a proof of its own (`how: "merge"`), so the new
  garden's members know them (and say so: mechanism 5);
- brings their records and the **earbuds** along;
- keeps the old garden's keys, so its members can still link to it.

**Members of the old garden follow** when they next link to a device that has merged (on an old key):

- They check the consent is signed by a member of their garden they know.
- It must list them with their own identity.
- It must come with a chain of the new garden's keys that starts from the key it names.
- Then they're in the new garden, and they bring along the members they meet in turn.
- **One that was away follows when it's back.** Those that followed call it where it was last heard
  to be, and it calls them.
- Never back into a garden it left.
- Each device that follows says so: "Your garden was merged with another, by Pixel 10 Pro", "It now
  has Pixel 6a and Pixel Tablet too".

When the last member has followed, nobody is left in the old garden: it is retired.

## Threat analysis

### A stranger on the Wi-Fi (never held a garden key)

**It can:**

- see the Bonjour adverts (the garden's name, which reveals no key, a device id's start, a port);
- connect to the port.

**It can't:**

- get past the greeting, which needs a garden key;
- see the device list, the proofs or where members are, which are only said to members;
- make a device call it: devices call only ids the keys know, and any answer must prove the key and
  the identity;
- look at the garden through a code it hasn't seen;
- merge: that needs a consent signed by a member, and the person's yes on that member.

**Denial of service:** flooding connections or dropping traffic, as before.

### A holder of a stolen old invite (a photo of a code)

- **A one-time code (`OG2`)** lets in one device, while it is shown and for a minute after.
  - Used or stale: worth nothing.
  - Used first, while still shown: the thief joins. That race is inherent in QR codes. Every other
    device then says "… joined your garden, added by …" with Remove. The person's own device fails to
    join ("isn't good any more"), which is a sign in itself.
- **An older code (`OG1`)** holds a garden key. It works only on a key the garden hasn't left (beta 3
  already moved every garden off such keys, "sealed"), and only in a garden that isn't strict yet. In
  a strict garden the holder has no proof: refused, and taken out if it got into a member.
- **A copied admission proof** is useless: it names the device's identity, and every link proves the
  identity.
- **Reusing a code's id** for another device needs a member's signature. The second device's proof is
  then forged, and it is taken out.

### A removed device (it kept its garden file: keys and identity)

**It can't:**

- link: its id is removed everywhere that has heard, and it can't prove another device's identity;
- make keys anyone takes once they've heard of the removal (`upTo`). One a device took before it heard
  is dropped when it does;
- let devices in: its word after the removal counts nowhere;
- sign a merge consent anyone takes.

**In the window before a member hears of the removal**, that member still takes it for a member, as
before. What it gets in through that member:

- Others can't check it, so in a strict garden it is taken out, and the member drops it when it hears.
- Its accomplices on a key that member took: other members refuse them, since no proof they take
  lists them, and take them out.

**Residual:** removals made by beta 3 carry no `upTo`. Keys already held from such a device keep
counting until the garden moves on, as in beta 3.

### A taken-over member (an attacker controls a member and its identity)

It can do what a member can:

- read what members share;
- remove devices;
- make keys (it can't change anyone's identity in them);
- let devices in.

**Every device it lets in is seen:** "joined your garden, added by …", with Remove, on every other
device.

**It can sign a merge consent** that moves the garden's members into a garden of its own. Each device
that follows then says "Your garden was merged with another, by …", naming the other garden's
devices.

It can't hide what it did from the others' notices, nor sign for another member.

**The way out:** remove it, then remove what it let in. After its removal its word counts nowhere.

## Compatibility with 1.0.0-beta.3

- **Links** are unchanged. The new messages on channel 6 (proofs, why a link is refused, where, merged:
  types 5 to 8) are ignored by beta 3.
- **Keys:**
  - Beta 3 hands only its current key; this version takes that as before.
  - This version hands its whole chain; beta 3 reads only the current one in it.
  - The PC can't take key 4 from a beta 3 device: it can't check it. **The PC heals once it and one
    device that holds keys 2 to 4 run this version.**
- **Joining:**
  - Either end may be beta 3: then no proof is made.
  - The device is let in as before while the garden has beta 3 members, and vouched for by the first
    member on this version it links to.
  - A beta 3 device joining a fresh garden takes its first key, which now lists one device, as an
    ordinary key.
- **Removals** carry `upTo` and why in the record's details, signed with the rest. Beta 3 keeps them.
- **Jeff's garden** needs no proofs: every device is on a signed key's list. Its fork heals as above.
- **A merge** carries only devices on this version. A beta 3 member of the old garden can't follow:
  update it first, or add it to the new garden again.

## Test plan

### Unit tests (core, run on every build)

**The incident:**

- `GardenKeysTest`: the 17 November garden, built as it happened. The PC refuses the 6a, and can't
  take a lone key 4, as in beta 3. Handed the chain, it takes key 4, lets the 6a in, and every device
  knows every other by the same identity.
- `RekeyTest`: the 17 November garden over loopback. Five members open the incident's files and
  converge by themselves: one key, every pair linked, the PC with the 6a, no new key made.

**Keys:**

- keys made at once end in one;
- a removed device's forged keys are refused, and one taken before the removal was known is dropped;
- a key that swaps a member's identity is refused;
- a device let in by a member is on the next key, whoever makes it.

**Admission proofs:**

- a proof signed by anyone but its maker, of another garden, or by a removed member is refused;
- a replayed code id is refused;
- a beta 3 member's joiner is vouched for;
- a garden from before keys listed anyone moves to a listed key.

**Over loopback:**

- a forged proof ends in removal on every member (`RekeyTest`);
- a device in through one member without a proof is taken out everywhere, that member included
  (`RekeyTest`);
- members that never found each other link (`MemberTest`);
- the garden says why a member isn't connected (`MemberTest`, `NodeTest`).

**The evening of 17 November:**

- a garden merged into a lone Mac's, then that Mac removed, keeps knowing everyone, and new keys list
  everyone (`GardenKeysTest`);
- the same over loopback: one key listing all three, and nobody taken out (`RekeyTest`);
- the computers' files as the earlier build left them heal with the 6a started first, and don't
  without the fix (`RekeyTest`): every other member taken out, a key listing only themselves, proofs
  gone;
- a removal shaped like the PC's is refused by a device that can vouch, of itself too; a stranger's is
  taken (`SignedListTest`).

**Merges:**

- a consent forged, leaving the device out, naming another key, changed on the way, or for another
  garden is refused, and never back (`GardenKeysTest`);
- two gardens on one network stay apart, and a look changes nothing (`RekeyTest`);
- a merge with a PC away, which follows when back and says so, earbuds carried (`RekeyTest`);
- a Mac merging by showing a code (`RekeyTest`).

**Notices:** another member says "joined, added by"; the admitter and the newcomer don't; Remove takes
the device out (`MemberTest`, `ActivitiesTest`).

**Words:** `WordingTest`.

### On devices (the coordinator)

1. **Jeff's garden as it is**, PC still on its fork:
   - Update the PC and the Mac.
   - Within a minute the PC is on key 4 and linked to the 6a.
   - Then update the rest.
   - Nobody makes a new key just for that.
   - The panel's "isn't connected" lines say why while any pair isn't linked.
2. **Join notices:**
   - Add a device from the 6a.
   - The Mac, the PC and the Pixel 10 Pro each show "… joined your garden, added by Pixel 6a".
   - Remove on the PC's toast takes it out everywhere.
   - The PC's button says Remove only after the native layer is rebuilt (below); before that it says
     Stop, and still removes.
3. **Merge from the phone:**
   - Make a second garden on a spare phone (the 6a lab phone after "Leave").
   - Scan its code from the Pixel 10 Pro's Add a device → Another garden.
   - Check both lists, Merge them.
   - The Mac and PC follow within a minute and say so; the earbuds appear on the spare phone.
4. **Merge from a computer:**
   - The same with the Mac: Add a device → Another garden; a phone of the other garden scans it.
5. **One that was away:**
   - Turn the PC off before a merge, on again after.
   - It follows, called where it was. If it doesn't within two minutes, note it: see the decision
     about advertising old garden names below.
6. **A neighbour's garden on the same Wi-Fi:**
   - Two gardens side by side for a while.
   - They never link, never list each other, never merge.

## Decisions for Jeff

1. **A device with no proof is removed, not only refused**, as you asked. That happens only once every
   device runs this version, after two minutes, and only after a member has shown what it knows.
   *Recommendation: keep.*
2. **During the update, devices added by a beta 3 device are vouched for, not removed.** Removing them
   would throw out a device you added on purpose while updating.
   *Recommendation: keep.*
3. **Merges carry everyone automatically, including devices that were off.** A taken-over member could
   misuse that. Each device that follows says so.
   *Recommendation: keep it automatic, as you asked. If you'd rather each device ask first, it would
   be a "Follow" button on a notification. Phones can't show a question while asleep, so the merge
   would wait for you on each device.*
4. **Devices coming back after a merge find the others by calling where they were.** They don't
   find them by name: Bonjour still advertises only the new garden's name.
   *Recommendation: try it on devices first (test 5). If a returning device stays lost, add the old
   names to the adverts. That needs native work on the Mac and the PC.*
5. **Windows:** the toast's Remove label needs `windows/native` rebuilt (a three-line change in
   `notify.cpp`). Until then it says Stop and still removes.
