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
 * @param generation 0 for a garden's first key; each new key is one more than any before it.
 * @param creator the device that made it; null for a garden's first key.
 * @param members the devices it was made for, by id, each with its identity key; null for a
 *   garden's first key (then anyone holding it is a member, as before keys changed).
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

    override fun toString() = "KeyEntry($generation, $id)"
}

/**
 * The garden's keys as this device holds them, and the rules for changing them.
 *
 * Holding the garden key is what makes a device a member, so a device taken out of the garden is
 * shut out by moving everyone else to a new key it doesn't have. The device where the removal is
 * made does that at once (another does it if nobody has, a little later): it makes a key, lists
 * the members it is for with each one's [Identity], signs the list, and hands the key over every
 * link to a member on the list. Each member that takes it hands it on the same way, so it spreads
 * as the device list does.
 *
 * A member that was away still holds an older key. Links open on any key both ends hold, so it
 * links on the older one; it proves its identity, the other end finds it on the new key's list,
 * and hands it the new key. A removed device can't do the same: its id is removed, and it can't
 * prove another device's identity. A device that isn't on the list may link only on the newest
 * key, which only a member could have given it: that is a device that joined since the key was
 * made, and it is added to [joiners] (and so to the list of the next key this device makes).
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
    private val entries = ArrayList(entries)
    private val joiners = HashMap(joiners)
    @Volatile private var name: String = gardenId ?: entries.first().key.id

    /** Names the garden without revealing any key. It stays the same when the key changes. */
    val gardenId: String get() = name

    /** The key in use now: links are offered on it and beacons made with it. */
    val current: KeyEntry
        @Synchronized get() = entries.last()

    /** Every key this device holds, the newest first: a link may be opened with any of them. */
    @Synchronized
    fun all(): List<GardenKey> = entries.reversed().map { it.key }

    /** Devices that joined since the current key was made, with the identity each proved. */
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
        val now = current
        val expected = expected(peer)
        if (expected != null) return if (expected == proven) Admission.MEMBER else Admission.REFUSED
        // Unknown to this key: only a device given the newest key since it was made.
        if (used != now.key) return Admission.REFUSED
        joiners[peer] = proven
        return Admission.JOINED
    }

    /** Whether [peer], which proved [proven] on a link, should be handed the current key. */
    @Synchronized
    fun eligible(peer: String, proven: String?): Boolean =
        proven != null && !registry.removed(peer) && expected(peer) == proven

    /**
     * The identity key [device] signs its changes to the device list with, as far as this device
     * can trust it: this device's own; the one the current key lists, or that the device proved
     * on a link since; else the one in the record it last signed itself.
     */
    @Synchronized
    internal fun identityOf(device: String): String? {
        if (device == selfId) return identity.publicKey
        return current.members?.get(device) ?: joiners[device] ?: ownWord(device)
    }

    /**
     * The garden should move to a new key: a device the current one was made for has been taken
     * out, or every phone, Mac and PC now signs its changes and the key may be one an older
     * version showed in an invite.
     */
    @Synchronized
    fun needsNew(): Boolean = current.confirmed && (stale().isNotEmpty() || (!current.sealed && everyoneSigns()))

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
    fun mayMakeNew(): Boolean = current.confirmed && outdated().isEmpty()

    // Every phone, Mac and PC in the list that can still link (has an identity) signs its changes.
    private fun everyoneSigns(): Boolean =
        registry.devices().filter { it.kind != DeviceKind.EARBUDS && it.details[Identity.DETAIL] != null }
            .all { it.sig != null && Garden.SIGNS in it.features }

    /** Makes a new key for everyone the current one is for, less the devices taken out, and moves to it. */
    @Synchronized
    internal fun rotate(): KeyEntry {
        val now = current
        val first = registry.devices().filter { it.kind != DeviceKind.EARBUDS && it.updatedBy == it.id }
            .mapNotNull { record -> record.details[Identity.DETAIL]?.let { record.id to it } }.toMap()
        val members = ((now.members ?: first) + joiners)
            .filterKeys { it != selfId && !registry.removed(it) }
            .plus(selfId to identity.publicKey)
            .toSortedMap()
        val generation = entries.maxOf { it.generation } + 1
        val key = GardenKey.create()
        val unsigned = KeyEntry(generation, key, selfId, members, null)
        val entry = KeyEntry(generation, key, selfId, members, identity.sign(signed(gardenId, unsigned)).toBase64Url(), sealed = everyoneSigns())
        adopt(entry)
        return entry
    }

    enum class Order { SAME, MINE_NEWER, THEIRS_NEWER }

    /** Which of this device's key and the one [theirs] speaks of is newer. */
    @Synchronized
    internal fun compare(theirs: KeyState): Order {
        val mine = current
        return when {
            theirs.kid == mine.id -> Order.SAME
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
        val mine = current
        if (mine.confirmed || theirs.kid != mine.id) return false
        val entry = KeyEntry(theirs.g, mine.key, theirs.creator, theirs.members?.toSortedMap(), theirs.sig, sealed = theirs.s == true)
        // A key made after the first comes with who it is for: taken only as its maker signed it,
        // with the identity the list itself gives the maker (security #20). This device knows no
        // one yet, so that is all it can check; it learns the rest as it links.
        if (entry.members != null) {
            val creator = entry.creator ?: return false
            val creatorKey = entry.members[creator] ?: return false
            val signature = entry.signature?.let { runCatching { it.base64UrlToBytes() }.getOrNull() } ?: return false
            if (!Identity.verify(creatorKey, signature, signed(theirs.garden, entry))) return false
        }
        entries[entries.size - 1] = entry
        if (provisional) {
            name = theirs.garden
            provisional = false
        }
        return true
    }

    /**
     * Another member handed this device a key. Takes it if it is newer than the current one and
     * was made and signed by a member this device knows, that hasn't been taken out. Merge the
     * records that came with it first, so a removal they carry counts. True if it was taken.
     */
    @Synchronized
    internal fun offer(gift: KeyGift): Boolean {
        val key = runCatching { GardenKey(gift.key.base64UrlToBytes()) }.getOrNull() ?: return false
        val entry = KeyEntry(gift.g, key, gift.creator, gift.members?.toSortedMap(), gift.sig, sealed = gift.s == true)
        if (entry.id != gift.kid || entries.any { it.id == entry.id }) return false
        val now = current
        if (!newer(entry.generation, entry.id, now.generation, now.id)) return false
        if (!provisional && gift.garden != gardenId) return false
        val creator = entry.creator ?: return false
        if (entry.members == null || registry.removed(creator)) return false
        val creatorKey = (if (creator == selfId) identity.publicKey else expected(creator)) ?: return false
        val signature = entry.signature?.let { runCatching { it.base64UrlToBytes() }.getOrNull() } ?: return false
        if (!Identity.verify(creatorKey, signature, signed(gift.garden, entry))) return false
        if (provisional) {
            name = gift.garden
            provisional = false
        }
        adopt(entry)
        return true
    }

    /** What this device says of its key on a new link: the public part of it. Null while it doesn't know. */
    @Synchronized
    internal fun state(): KeyState? = current.takeIf { it.confirmed }?.let { KeyState(it.generation, it.id, gardenId, it.creator, it.members, it.signature, it.sealed) }

    /** The current key, to hand to a member that is behind, with the device list so its removals arrive first. */
    @Synchronized
    internal fun gift(): KeyGift {
        val now = current
        return KeyGift(now.generation, now.id, gardenId, now.creator, now.members, now.signature, now.key.export().toBase64Url(), registry.snapshot(), now.sealed)
    }

    internal fun stateMessage(): ByteArray? = state()?.let { SecureChannel.message(STATE, json.encodeToString(it)) }

    internal fun giftMessage(): ByteArray = SecureChannel.message(KEY, json.encodeToString(gift()))

    /** The garden's name to give a device being let in, or null if this device has yet to learn it. */
    @Synchronized
    internal fun knownGardenId(): String? = gardenId.takeIf { !provisional }

    @Synchronized
    internal fun saved(): Triple<String?, List<SavedKey>, Map<String, String>> = Triple(
        knownGardenId(),
        entries.map { SavedKey(it.generation, it.key.export().toBase64Url(), it.creator, it.members, it.signature, it.confirmed, it.sealed) },
        HashMap(joiners),
    )

    // What the current key says this device's identity should be, if anything.
    private fun expected(peer: String): String? {
        val now = current
        return now.members?.get(peer) ?: joiners[peer] ?: if (now.members == null) ownWord(peer) else null
    }

    // The identity in the record [device] last wrote about itself: never one another member wrote for it.
    private fun ownWord(device: String): String? =
        registry.find(device)?.takeIf { it.kind != DeviceKind.EARBUDS && it.updatedBy == device }?.details?.get(Identity.DETAIL)

    // Devices taken out that may still hold the current key.
    private fun stale(): List<DeviceRecord> {
        val now = current
        val records = registry.snapshot().filter { it.removed && it.kind != DeviceKind.EARBUDS && it.id != selfId }
        if (now.members == null) return records
        val holders = now.members.keys + joiners.keys
        return records.filter { it.id in holders }
    }

    private fun adopt(entry: KeyEntry) {
        entries += entry
        while (entries.size > MAX_KEYS) entries.removeAt(0)
        // Those who joined on the old key are on the new one's list if its maker knew of them.
        joiners.clear()
    }

    private fun newer(g1: Int, id1: String, g2: Int, id2: String) = g1 > g2 || (g1 == g2 && id1 > id2)

    companion object {
        /** On [SecureChannel.KEYS]: which key the sender is on ([KeyState]). */
        const val STATE: Byte = 3
        /** On [SecureChannel.KEYS]: a newer key, for a member that is behind ([KeyGift]). */
        const val KEY: Byte = 4

        /** Keys kept, the current one among them: a device further behind than this must join again. */
        const val MAX_KEYS = 8

        private val json = Json { ignoreUnknownKeys = true }

        internal fun readState(text: String): KeyState? = runCatching { json.decodeFromString<KeyState>(text) }.getOrNull()
        internal fun readGift(text: String): KeyGift? = runCatching { json.decodeFromString<KeyGift>(text) }.getOrNull()

        /** What a key's maker signs: the garden, the key's generation and id, the maker, and who it is for. */
        internal fun signed(gardenId: String, entry: KeyEntry): ByteArray {
            val members = entry.members.orEmpty().toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
            return "opengarden v1 key\n$gardenId\n${entry.generation}\n${entry.id}\n${entry.creator}\n$members".toByteArray(Charsets.UTF_8)
        }
    }
}

/** Which key a member is on (message [GardenKeys.STATE]). */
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
)

/** One key in a garden file. */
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
