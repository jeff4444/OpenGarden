package dev.opengarden.core

/**
 * Jeff's garden on 17 November 2026, all on 1.0.0-beta.3 (no proofs of admission: a device given
 * the newest key is taken as one that joined since), built the way it happened (see
 * docs/design/garden-sync.md): the PC can't take the garden's newest key and won't link to the new
 * Pixel 6a, while every other pair links.
 *
 * - A garden made by an older version (its first key lists nobody): the old Pixel 10 Pro, the PC,
 *   the old Pixel 6a, the Mac and a tablet.
 * - Gen 1, made by the old Pixel 10 Pro, for those five.
 * - The new Pixel 10 Pro joins through the Mac on gen 1 and links to the Mac, the PC and the tablet, which take
 *   it for one that joined since. The new Pixel 6a joins through the new Pixel 10 Pro and links to
 *   it and the Mac, never to the PC.
 * - The old Pixel 10 Pro is removed: the new Pixel 10 Pro makes gen 2 at once. The PC, not linked
 *   to it then, hears of that removal and of the old 6a's, waits its turn and makes a gen 2 of its
 *   own, which doesn't list the new 6a: a fork.
 * - Gen 3 is made by the new Pixel 10 Pro for the old 6a's removal, gen 4 by the new 6a. The Mac,
 *   the tablet and the two new Pixels take each; the PC is never handed them.
 */
internal class Incident {
    private fun device(name: String, kind: DeviceKind = DeviceKind.PHONE) = DeviceRecord(id = Registry.newDeviceId(), kind = kind, name = name)

    private val first = GardenKey.create()
    val old10: Garden = Garden.open(first, device("Old Pixel 10 Pro")).asBeta3()
    val pc: Garden = Garden.open(first, device("Desktop", DeviceKind.PC)).asBeta3()
    val old6a: Garden = Garden.open(first, device("Old Pixel 6a")).asBeta3()
    val mac: Garden = Garden.open(first, device("MacBook Pro", DeviceKind.MAC)).asBeta3()
    val tablet: Garden = Garden.open(first, device("Pixel Tablet")).asBeta3()
    val new10: Garden
    val new6a: Garden

    /** The keys as they were made: gen 1, the Pixel's gen 2, the PC's gen 2, gen 3, gen 4. */
    val gen1: KeyEntry
    val pixelGen2: KeyEntry
    val pcGen2: KeyEntry
    val gen3: KeyEntry
    val gen4: KeyEntry

    /** Every device still in the garden. */
    val members: List<Garden>

    init {
        sync(old10, pc, old6a, mac, tablet)
        gen1 = old10.keys.rotate()
        for (g in listOf(pc, old6a, mac, tablet)) check(hand(old10, g))

        new10 = Garden.welcomed(device("Pixel 10 Pro"), mac.registry.snapshot(), copy(mac.keys.current), mac.id).asBeta3()
        for (g in listOf(mac, pc, tablet)) link(new10, g)
        sync(new10, mac, pc, tablet, old10, old6a)

        new6a = Garden.welcomed(device("Pixel 6a"), new10.registry.snapshot(), copy(new10.keys.current), new10.id).asBeta3()
        for (g in listOf(new10, mac)) link(new6a, g)
        sync(new6a, new10, mac, tablet)

        // The old Pixel 10 Pro goes. The new one makes gen 2 and hands it round; the PC isn't linked to it.
        new10.registry.remove(old10.selfId)
        sync(new10, mac, tablet, new6a)
        pixelGen2 = new10.keys.rotate()
        for (g in listOf(mac, tablet, new6a)) check(hand(new10, g))
        // The old 6a goes too; the PC hears of both removals and makes a gen 2 of its own.
        new10.registry.remove(old6a.selfId)
        sync(new10, mac, tablet, new6a, pc)
        pcGen2 = pc.keys.rotate()
        gen3 = new10.keys.rotate()
        for (g in listOf(mac, tablet, new6a)) check(hand(new10, g))
        gen4 = new6a.keys.rotate()
        for (g in listOf(mac, tablet, new10)) check(hand(new6a, g))
        members = listOf(pc, mac, tablet, new10, new6a)
    }

    /** What [from] hands a member that is behind, as it arrives. */
    fun gift(from: Garden): KeyGift {
        val message = from.keys.giftMessage()
        return GardenKeys.readGift(message.copyOfRange(1, message.size).toString(Charsets.UTF_8))!!
    }

    /** [from] hands [to] its keys over a link, the device list first. True if [to] took any. */
    fun hand(from: Garden, to: Garden, gift: KeyGift = gift(from)): Boolean {
        to.registry.merge(gift.records)
        return to.keys.offer(gift)
    }

    /** [x] and [y] link, on the key they are both on: each lets the other in, as a member or one that joined since. */
    private fun link(x: Garden, y: Garden) {
        fun takes(a: Garden, b: Garden) = when (a.keys.admit(b.selfId, b.identity.publicKey, a.key)) {
            GardenKeys.Admission.MEMBER -> true
            // Beta 3 took a device it didn't know, holding the newest key, as one that joined since.
            GardenKeys.Admission.PENDING -> a.keys.joinedSince(b.selfId, b.identity.publicKey, a.key)
            GardenKeys.Admission.REFUSED -> false
        }
        check(takes(x, y))
        check(takes(y, x))
    }

    private fun copy(entry: KeyEntry) = KeyEntry(entry.generation, entry.key, entry.creator, entry.members, entry.signature, sealed = entry.sealed)

    private fun sync(vararg gardens: Garden) {
        repeat(2) { for (x in gardens) for (y in gardens) x.registry.merge(y.registry.snapshot()) }
    }
}
