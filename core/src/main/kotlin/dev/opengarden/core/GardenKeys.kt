/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package dev.opengarden.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One garden key, and who it was made for.
 *
 * @param generation 0 for a garden's first key; each new key is one more than any its maker knew of.
 * @param creator the device that made it; null for the first key of a garden made before 1.0.0-beta.4.
 * @param members the devices it was made for, by id, each with its identity key; null for the first
 *   key of a garden made before 1.0.0-beta.4 (then anyone holding it is a member, as before keys changed).
 * @param confirmed false for a key learnt from an invite, until a member says which one it is.
 * @param sealed made when every phone, Mac and PC in the garden signed its changes (1.0.0-beta.3
 *   and later), so no version that put the garden key itself in its invites ever held it. A key
 *   that isn't is replaced once every device signs (see [GardenKeys.needsNew]).
 */
class KeyEntry internal constructor(
    val generation: Int,
    val key: GardenKey,
    val creator: String?,
    val members: Map<String, String>?,
    internal val signature: String?,
    val confirmed: Boolean = true,
    val sealed: Boolean = false,
) {
    /** Names this key without revealing it. */
    val id: String = key.derive("key id", 8).toHex()

    /** All of it but the key itself: what a member says of the key it is on, and shows as proof of who it lists. */
    internal fun public(garden: String) = KeyState(generation, id, garden, creator, members, signature, sealed)

    internal fun saved() = SavedKey(generation, key.export().toBase64Url(), creator, members, signature, confirmed, sealed)

    override fun toString() = "KeyEntry($generation, $id)"
}

/**
 * The garden's keys as this device holds them, and the rules for changing them.
 *
 * Holding the garden key is what lets a device link at all, so a device taken out of the garden is
 * shut out by moving everyone else to a new key it doesn't have. The device where the removal is
 * made does that at once (the others wait their turn, see [Member]): it makes a key, lists every
 * member it knows ([known]) with each one's [Identity], signs the list, and hands the key over every
 * link to a member. Each member that takes it hands it on the same way.
 *
 * **Which key is in use.** Every device picks the same one from what it holds: the newest (the
 * highest generation, and between two of one generation the larger id) that was made by a device
 * not taken out. So two devices that made a key at the same moment end on the same one once they
 * have both, and a key made by a device after it was taken out (with a key it kept) is never used
 * by anyone who knows of the removal.
 *
 * **Keys are handed on with the keys before them** ([offer]). The receiver takes each one whose
 * maker it knows, by the identity it knows it by, and learns from each one's list who the next one's
 * maker may be. So a device that went another way (two keys of one generation, made at once) still
 * finds its way to the garden's newest key, through whichever of the keys before it it can check.
 *
 * **Who is a member.** A device is known by the identity a key this device holds lists for it
 * ([known]); a member that was away still holds an older key, links on it, proves its identity,
 * and is handed the newest. A removed device can't: its id is removed, and it can't prove another
 * device's identity. A device listed nowhere is let in only on the newest key, which only a member
 * could have given it: it joined since, and is listed by the next key this device makes ([joiners]).
 *
 * Every link proves an identity: an app from before identities (0.1) is no longer let in. While
 * one is in the list ([outdated] says which), the garden keeps its key, so that it can still
 * follow once it is updated; taking it out lets the garden move on. Until every phone, Mac and PC
 * signs its changes to the device list, a key may be one an older version showed in an invite
 * (the garden key itself, in a QR code): once they all do, the garden moves to a new key, once.
 */
class GardenKeys internal constructor(
    private val registry: Registry,
    private val selfId: String,
    /** This device's own key. */
    val identity: Identity,
    gardenId: String?,
    entries: List<KeyEntry>,
    joiners: Map<String, String>,
    // The garden's name was guessed from an invite's key, and is learnt properly on linking.
    private var provisional: Boolean,
) {
    private val entries = ArrayList(entries.sortedWith(OLDEST_FIRST))
    private val joiners = HashMap(joiners)
    @Volatile private var name: String = gardenId ?: this.entries.first().key.id

    /** Names the garden without revealing any key. It stays the same when the key changes. */
    val gardenId: String get() = name

    /** The key in use now: links are offered on it and beacons made with it. */
    val current: KeyEntry
        @Synchronized get() = chosen()

    /** Every key this device holds, the one in use first and then the newest: a link may be opened with any of them. */
    @Synchronized
    fun all(): List<GardenKey> {
        val now = chosen()
        return listOf(now.key) + entries.filter { it !== now }.sortedWith(OLDEST_FIRST.reversed()).map { it.key }
    }

    /** Devices that joined since a key listing them was made, with the identity each proved. */
    @Synchronized
    fun joiners(): Map<String, String> = HashMap(joiners)

    enum class Admission {
        /** Not a member, not the device it says it is, or an app too old to say who it is. */
        REFUSED,
        /** A member, proven. */
        MEMBER,
        /** A device that holds the newest key but isn't on its list: it joined since. */
        JOINED,
    }

    /**
     * Whether to keep a link with [peer], which proved the identity [proven] (null for an app from
     * before identities, which is refused: anyone holding the key could say they were one) on the
     * key [used].
     */
    @Synchronized
    internal fun admit(peer: String, proven: String?, used: GardenKey): Admission {
        if (registry.removed(peer) || proven == null) return Admission.REFUSED
        val expected = known()[peer]
        if (expected != null) return if (expected == proven) Admission.MEMBER else Admission.REFUSED
        // Unknown to every key here: only a device given the newest key since it was made.
        if (used != chosen().key) return Admission.REFUSED
        joiners[peer] = proven
        return Admission.JOINED
    }

    /** Whether [peer], which proved [proven] on a link, should be handed the garden's keys. */
    @Synchronized
    fun eligible(peer: String, proven: String?): Boolean =
        proven != null && !registry.removed(peer) && known()[peer] == proven

    /**
     * The identity key [device] signs its changes to the device list with, as far as this device
     * can trust it: this device's own; the one a key here lists, or that the device proved on a
     * link since; else the one in the record it last signed itself.
     */
    @Synchronized
    internal fun identityOf(device: String): String? {
        if (device == selfId) return identity.publicKey
        return known()[device] ?: ownWord(device)
    }

    /**
     * The members this device knows, by id, each with its identity key: those listed by the keys it
     * holds (the newest key's word first) and those that joined since, less the devices taken out.
     * On a garden's first key from before keys listed anyone, the device list itself: each device
     * by the identity in the record it last signed itself.
     */
    @Synchronized
    fun members(): Map<String, String> = known()

    /**
     * The garden should move to a new key: a device the current one was made for has been taken
     * out, or every phone, Mac and PC now signs its changes and the key may be one an older
     * version showed in an invite.
     */
    @Synchronized
    fun needsNew(): Boolean {
        val now = chosen()
        return now.confirmed && (stale().isNotEmpty() || (!now.sealed && everyoneSigns()))
    }

    /** This device made one of the removals that call for a new key, so it makes the key at once. */
    @Synchronized
    fun removedHere(): Boolean = stale().any { it.updatedBy == selfId }

    /**
     * Phones, Macs and PCs with no identity in the list: an app too old to link at all, which needs
     * updating (or taking out). While there are any, no new key is made: one made now couldn't
     * list them, and once updated they could never follow it.
     */
    @Synchronized
    fun outdated(): Set<String> =
        registry.devices().filter { it.kind != DeviceKind.EARBUDS && it.details[Identity.DETAIL] == null }.map { it.id }.toSet()

    /** Whether this device may make a new key now. */
    @Synchronized
    fun mayMakeNew(): Boolean = chosen().confirmed && outdated().isEmpty()

    // Every phone, Mac and PC in the list that can still link (has an identity) signs its changes.
    private fun everyoneSigns(): Boolean =
        registry.devices().filter { it.kind != DeviceKind.EARBUDS && it.details[Identity.DETAIL] != null }
            .all { it.sig != null && Garden.SIGNS in it.features }

    /**
     * Makes a new key for every member this device knows, less the devices taken out, and moves to
     * it. Its generation is one more than any key this device has heard of, so it is the newest.
     */
    @Synchronized
    internal fun rotate(): KeyEntry {
        val members = known().filterKeys { it != selfId && !registry.removed(it) }
            .plus(selfId to identity.publicKey)
            .toSortedMap()
        val generation = entries.maxOf { it.generation } + 1
        val key = GardenKey.create()
        val unsigned = KeyEntry(generation, key, selfId, members, null)
        val entry = KeyEntry(generation, key, selfId, members, identity.sign(signed(gardenId, unsigned.public(gardenId))).toBase64Url(), sealed = everyoneSigns())
        take(listOf(entry))
        return entry
    }

    enum class Order {
        SAME, MINE_NEWER, THEIRS_NEWER,
        /** A key of another garden altogether (or one this device has left). */
        OTHER,
    }

    /** Which of this device's key and the one [theirs] speaks of is newer. */
    @Synchronized
    internal fun compare(theirs: KeyState): Order {
        val mine = chosen()
        return when {
            !provisional && theirs.garden != gardenId -> Order.OTHER
            theirs.kid == mine.id -> Order.SAME
            // A key a device taken out made with a key it kept: it is behind, whatever its number says.
            !mayHaveMade(theirs.creator, theirs.g, held = entries.any { it.id == theirs.kid }) -> Order.MINE_NEWER
            // One this device holds and doesn't use is older than the one it does.
            entries.any { it.id == theirs.kid } -> Order.MINE_NEWER
            newer(mine.generation, mine.id, theirs.g, theirs.kid) -> Order.MINE_NEWER
            else -> Order.THEIRS_NEWER
        }
    }

    /**
     * A member on the same key said what it is. A device that joined by an invite learns from
     * that which key it holds, and the garden's name. True if that changed anything here.
     */
    @Synchronized
    internal fun confirm(theirs: KeyState): Boolean {
        val mine = chosen()
        if (mine.confirmed || theirs.kid != mine.id) return false
        val entry = KeyEntry(theirs.g, mine.key, theirs.creator, theirs.members?.toSortedMap(), theirs.sig, sealed = theirs.s == true)
        // A key made after the first comes with who it is for: taken only as its maker signed it,
        // with the identity the list itself gives the maker (security #20). This device knows no
        // one yet, so that is all it can check; it learns the rest as it links.
        if (entry.members != null && !selfSigned(theirs.garden, entry.public(theirs.garden))) return false
        entries.remove(mine)
        entries += entry
        entries.sortWith(OLDEST_FIRST)
        if (provisional) {
            name = theirs.garden
            provisional = false
        }
        return true
    }

    /**
     * Another member handed this device the keys it holds ([KeyGift.chain]; a version before
     * 1.0.0-beta.4 hands only its current one). Takes each that was made and signed by a member
     * this device knows, by the identity it knows it by, and isn't taken out; each one taken
     * vouches for the members it lists, so the next one's maker may be one of those. A key whose
     * list gives a member this device knows a different identity is refused: identities never
     * change. Merge the records that came with it first, so a removal they carry counts.
     *
     * True if any key was taken; the one in use may then be another ([current]).
     */
    @Synchronized
    internal fun offer(gift: KeyGift): Boolean {
        if (!provisional && gift.garden != gardenId) return false
        val offered = (gift.chain ?: listOf(SavedKey(gift.g, gift.key, gift.creator, gift.members, gift.sig, sealed = gift.s == true)))
            .mapNotNull { it.entry() }
            .filter { held -> entries.none { it.id == held.id } }
        val known = HashMap(known())
        val taken = ArrayList<KeyEntry>()
        val waiting = offered.toMutableList()
        // Each key taken may name the maker of another: go round until nothing more can be checked.
        while (true) {
            val next = waiting.firstOrNull { checks(it, gift.garden, known) } ?: break
            waiting -= next
            taken += next
            for ((id, key) in next.members.orEmpty()) if (!registry.removed(id)) known.putIfAbsent(id, key)
        }
        if (taken.isEmpty()) return false
        if (provisional) {
            name = gift.garden
            provisional = false
        }
        take(taken)
        return true
    }

    /** Whether [entry], said to be of [garden], was made and signed by a member [known] lists, and lists nobody as another identity. */
    private fun checks(entry: KeyEntry, garden: String, known: Map<String, String>): Boolean {
        val creator = entry.creator ?: return false
        val members = entry.members ?: return false
        if (!mayHaveMade(creator, entry.generation, held = false)) return false
        val creatorKey = (if (creator == selfId) identity.publicKey else known[creator]) ?: return false
        val signature = entry.signature?.let { runCatching { it.base64UrlToBytes() }.getOrNull() } ?: return false
        if (!Identity.verify(creatorKey, signature, signed(garden, entry.public(garden)))) return false
        return members.all { (id, key) -> known[id]?.let { it == key } ?: true }
    }

    /** What this device says of its key on a new link: the public part of it. Null while it doesn't know. */
    @Synchronized
    internal fun state(): KeyState? = chosen().takeIf { it.confirmed }?.public(gardenId)

    /**
     * The current key, to hand to a member that is behind, with every other key this device holds
     * (so it can check its way to the current one) and the device list (so removals arrive first).
     */
    @Synchronized
    internal fun gift(): KeyGift {
        val now = chosen()
        return KeyGift(
            now.generation, now.id, gardenId, now.creator, now.members, now.signature, now.key.export().toBase64Url(), registry.snapshot(), now.sealed,
            chain = entries.filter { it.confirmed }.map { it.saved() },
        )
    }

    internal fun stateMessage(): ByteArray? = state()?.let { SecureChannel.message(STATE, json.encodeToString(it)) }

    internal fun giftMessage(): ByteArray = SecureChannel.message(KEY, json.encodeToString(gift()))

    /** The garden's name to give a device being let in, or null if this device has yet to learn it. */
    @Synchronized
    internal fun knownGardenId(): String? = gardenId.takeIf { !provisional }

    @Synchronized
    internal fun saved(): Triple<String?, List<SavedKey>, Map<String, String>> =
        Triple(knownGardenId(), entries.map { it.saved() }, HashMap(joiners))

    /**
     * Whether [creator] could have made a key of [generation] as a member. A device taken out made
     * its keys as a member up to the generation the key of the member that removed it had then
     * ([Removal.UP_TO]); any key it says it made after that it made with a key it kept, and is
     * refused. A removal from a version before 1.0.0-beta.4 doesn't say: keys this device already
     * [held] from such a device still count, as they did, and no new one is taken.
     */
    private fun mayHaveMade(creator: String?, generation: Int, held: Boolean): Boolean {
        if (creator == null || creator == selfId) return true
        val removal = registry.removal(creator) ?: return true
        val upTo = removal.details[Removal.UP_TO]?.toIntOrNull() ?: return held
        return generation <= upTo
    }

    private fun counts(entry: KeyEntry) = mayHaveMade(entry.creator, entry.generation, held = true)

    /**
     * The key in use: the newest that counts ([mayHaveMade]). A key a removed device made with a
     * key it kept stays held, if it was taken before the removal was heard of, but isn't used.
     */
    private fun chosen(): KeyEntry = entries.filter(::counts).ifEmpty { entries }.maxWith(OLDEST_FIRST)

    // See [members].
    private fun known(): Map<String, String> {
        val known = HashMap<String, String>()
        val counting = entries.filter(::counts)
        for (entry in counting.sortedWith(OLDEST_FIRST.reversed())) {
            for ((id, key) in entry.members.orEmpty()) if (!registry.removed(id)) known.putIfAbsent(id, key)
        }
        for ((id, key) in joiners) if (!registry.removed(id)) known.putIfAbsent(id, key)
        // A garden whose keys have never listed anyone: its device list, as before keys did.
        if (counting.all { it.members == null }) {
            for (record in registry.devices()) {
                if (record.kind == DeviceKind.EARBUDS || record.updatedBy != record.id) continue
                record.details[Identity.DETAIL]?.let { known.putIfAbsent(record.id, it) }
            }
        }
        known[selfId] = identity.publicKey
        return known
    }

    // The identity in the record [device] last wrote about itself: never one another member wrote for it.
    private fun ownWord(device: String): String? =
        registry.find(device)?.takeIf { it.kind != DeviceKind.EARBUDS && it.updatedBy == device }?.details?.get(Identity.DETAIL)

    // Devices taken out that may still hold the current key.
    private fun stale(): List<DeviceRecord> {
        val now = chosen()
        val records = registry.snapshot().filter { it.removed && it.kind != DeviceKind.EARBUDS && it.id != selfId }
        if (now.members == null) return records
        val holders = now.members.keys + joiners.keys
        return records.filter { it.id in holders }
    }

    /** Holds [taken] too, keeping the newest [MAX_KEYS]. */
    private fun take(taken: List<KeyEntry>) {
        val before = chosen()
        entries += taken
        entries.sortWith(OLDEST_FIRST)
        while (entries.size > MAX_KEYS) entries.removeAt(0)
        val now = chosen()
        if (now !== before) {
            // Those who joined on an older key and are on this one's list are known by it now;
            // those taken out are left out of the next key whoever makes it.
            joiners.keys.removeAll { id -> registry.removed(id) || now.members?.containsKey(id) == true }
        }
    }

    private fun newer(g1: Int, id1: String, g2: Int, id2: String) = g1 > g2 || (g1 == g2 && id1 > id2)

    companion object {
        /** On [SecureChannel.KEYS]: which key the sender is on ([KeyState]). */
        const val STATE: Byte = 3
        /** On [SecureChannel.KEYS]: a newer key, for a member that is behind ([KeyGift]). */
        const val KEY: Byte = 4

        /** Keys kept, the current one among them: a device further behind than this must join again. */
        const val MAX_KEYS = 8

        /** Oldest first: by generation, then by id, so every device orders keys alike. */
        private val OLDEST_FIRST: Comparator<KeyEntry> = compareBy<KeyEntry>({ it.generation }, { it.id })

        private val json = Json { ignoreUnknownKeys = true }

        internal fun readState(text: String): KeyState? = runCatching { json.decodeFromString<KeyState>(text) }.getOrNull()
        internal fun readGift(text: String): KeyGift? = runCatching { json.decodeFromString<KeyGift>(text) }.getOrNull()

        /** What a key's maker signs: the garden, the key's generation and id, the maker, and who it is for. */
        internal fun signed(gardenId: String, entry: KeyState): ByteArray {
            val members = entry.members.orEmpty().toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
            return "opengarden v1 key\n$gardenId\n${entry.g}\n${entry.kid}\n${entry.creator}\n$members".toByteArray(Charsets.UTF_8)
        }

        /** Whether [entry]'s maker signed it with the identity its own list gives the maker. */
        internal fun selfSigned(gardenId: String, entry: KeyState): Boolean {
            val creator = entry.creator ?: return false
            val creatorKey = entry.members?.get(creator) ?: return false
            val signature = entry.sig?.let { runCatching { it.base64UrlToBytes() }.getOrNull() } ?: return false
            return Identity.verify(creatorKey, signature, signed(gardenId, entry))
        }
    }
}

/** What the record of a phone, Mac or PC's removal says, in its details (signed with the rest). */
object Removal {
    /**
     * The generation of the key the member that made the removal had then. Keys the removed device
     * says it made after that are refused everywhere: it made them with a key it kept.
     */
    const val UP_TO = "upTo"

    /** Why it was taken out, when it wasn't the person's doing. */
    const val WHY = "why"

    /** [WHY]: no member could show it had been let in. */
    const val UNPROVEN = "unproven"

    /** [WHY]: what it showed to say it had been let in was forged, or used for another device. */
    const val FORGED = "forged"
}

/** Which key a member is on (message [GardenKeys.STATE]), or any key without the key itself. */
@Serializable
internal data class KeyState(
    val g: Int,
    val kid: String,
    val garden: String,
    val creator: String? = null,
    val members: Map<String, String>? = null,
    val sig: String? = null,
    /** [KeyEntry.sealed]; absent from versions before it. */
    val s: Boolean? = null,
)

/** A key handed to a member that is behind (message [GardenKeys.KEY]), with the giver's device list. */
@Serializable
internal data class KeyGift(
    val g: Int,
    val kid: String,
    val garden: String,
    val creator: String? = null,
    val members: Map<String, String>? = null,
    val sig: String? = null,
    val key: String,
    @Serializable(with = ReadableRecords::class) val records: List<DeviceRecord> = emptyList(),
    /** [KeyEntry.sealed]; absent from versions before it. */
    val s: Boolean? = null,
    /** Every key the giver holds, the current one among them (1.0.0-beta.4); absent from versions before it. */
    val chain: List<SavedKey>? = null,
)

/** One key in a garden file, or handed on. */
@Serializable
internal data class SavedKey(
    val g: Int,
    val key: String,
    val creator: String? = null,
    val members: Map<String, String>? = null,
    val sig: String? = null,
    val confirmed: Boolean = true,
    val sealed: Boolean = false,
) {
    fun entry(): KeyEntry? = runCatching { KeyEntry(g, GardenKey(key.base64UrlToBytes()), creator, members, sig, confirmed, sealed) }.getOrNull()
}
