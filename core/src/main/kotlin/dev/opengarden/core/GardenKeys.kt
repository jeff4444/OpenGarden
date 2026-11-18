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
    kept: KeptProofs = KeptProofs(),
) {
    private val entries = ArrayList(entries.sortedWith(OLDEST_FIRST))
    private val joiners = HashMap(joiners)
    @Volatile private var name: String = gardenId ?: this.entries.first().key.id

    // Proofs of admission taken, each with the identity its maker was known by when it was checked.
    private val admissions = ArrayList(kept.admissions)
    // Other members' keys, without the keys themselves: each vouches for the members it lists.
    private val shown = LinkedHashMap<String, KeyState>().apply { for (it in kept.shown) put(it.kid, it) }
    // This device's own proof of admission, shown on every link.
    private var own: AdmissionProof? = kept.own
    // Devices let in (by a proof taken here) since the key in use was made: they may hold it.
    private val since = HashSet(kept.since)
    // The devices in the list this device was handed when it joined: there before it.
    private val before = HashSet(kept.before)
    // Gardens this one was merged out of: their keys, for their members to link on and follow.
    private val retired = ArrayList(kept.retired)
    // Every device this one has known as a member: never taken out for want of proof.
    private val once = HashSet(kept.once)

    /** The devices in the list this device was handed when it joined: there before it, so not news to it. */
    @Synchronized
    fun joinedWith(): Set<String> = HashSet(before)

    internal fun joinedWith(ids: Collection<String>) = synchronized(this) { before += ids }
    // Proofs whose maker this device doesn't know yet: tried again whenever it learns more.
    private val waiting = ArrayList<AdmissionProof>()

    /** Names the garden without revealing any key. It stays the same when the key changes. */
    val gardenId: String get() = name

    /** The key in use now: links are offered on it and beacons made with it. */
    val current: KeyEntry
        @Synchronized get() = chosen()

    /** Every key this device holds, the one in use first and then the newest: a link may be opened with any of them. */
    @Synchronized
    fun all(): List<GardenKey> {
        val now = chosen()
        val held = listOf(now.key) + entries.filter { it !== now }.sortedWith(OLDEST_FIRST.reversed()).map { it.key }
        // Last, the keys of gardens merged into this one: their members that haven't followed yet link on them.
        return held + retired.flatMap { old -> old.keys.mapNotNull { it.entry()?.key } }.filter { it !in held }
    }

    /** The gardens this one was merged out of, by name. */
    @Synchronized
    fun retired(): Set<String> = retired.map { it.garden }.toSet()

    /**
     * This device's garden was merged into this one with [consent], out of [old]: its keys are
     * kept to let its members that haven't followed yet link and follow, as are those of the
     * gardens merged into it before.
     */
    @Synchronized
    internal fun retire(old: GardenKeys, consent: MergeConsent) {
        val (theirs, keys) = synchronized(old) { old.retired.toList() to old.entries.filter { it.confirmed }.map { it.saved() } }
        retired += theirs.filter { gone -> retired.none { it.garden == gone.garden } }
        retired += Retired(old.gardenId, keys, consent, identity.publicKey)
    }

    /**
     * What to hand a member of [garden], a garden this one was merged out of, that hasn't followed:
     * the consent, this garden's keys and its proofs ([Merged]). Null if it isn't such a garden.
     */
    @Synchronized
    internal fun mergedFor(garden: String): Merged? =
        retired.lastOrNull { it.garden == garden }?.let { Merged(it.consent, gift(), proofs()) }

    /**
     * A device that merged this device's garden into another handed it [merged]: follow, if the
     * consent is signed by a member this device knows that isn't taken out, is for this garden,
     * lists this device with its own identity, and comes with a chain of the new garden's keys
     * that starts from the one it names (checked as that key's maker signed it, as [confirm] does,
     * then each next one as [offer] does). Never back into a garden this one was merged out of.
     * True if this device is now in the new garden; what it held of the old one is kept, so its
     * members can follow in turn.
     */
    @Synchronized
    internal fun follow(merged: Merged): Boolean {
        val consent = merged.consent
        if (provisional || consent.from != gardenId || consent.to == gardenId || retired.any { it.garden == consent.to }) return false
        val byKey = known()[consent.by] ?: return false
        if (registry.removed(consent.by) || !consent.signedBy(byKey)) return false
        if (consent.members[selfId] != identity.publicKey) return false
        if (merged.gift.garden != consent.to) return false
        val anchor = merged.gift.chain.orEmpty().mapNotNull { it.entry() }.firstOrNull { it.id == consent.key } ?: return false
        if (!selfSigned(consent.to, anchor.public(consent.to))) return false
        retired += Retired(gardenId, entries.filter { it.confirmed }.map { it.saved() }, consent, byKey)
        name = consent.to
        entries.clear()
        entries += anchor
        joiners.clear()
        since.clear()
        shown.clear()
        admissions.clear()
        waiting.clear()
        own = null
        offer(merged.gift)
        learn(merged.proofs.entries, merged.proofs.admissions)
        own = admissions.firstOrNull { it.proof.device == selfId }?.proof
        // Nothing of either garden is news here.
        before += consent.members.keys + merged.gift.records.map { it.id }
        return true
    }

    /** Devices that joined since a key listing them was made, with the identity each proved. */
    @Synchronized
    fun joiners(): Map<String, String> = HashMap(joiners)

    enum class Admission {
        /** Not a member, not the device it says it is, or an app too old to say who it is. */
        REFUSED,
        /** A member, proven. */
        MEMBER,
        /**
         * Unknown here: it may show its proof of admission ([learn]) before anything else is said.
         * If that doesn't let this device know it, or it is an older app that shows nothing,
         * [joinedSince] says whether to take it all the same.
         */
        PENDING,
    }

    /**
     * Whether to keep a link with [peer], which proved the identity [proven] (null for an app from
     * before identities, which is refused: anyone holding the key could say they were one) on the
     * key [used].
     */
    @Synchronized
    internal fun admit(peer: String, proven: String?, used: GardenKey): Admission {
        if (proven == null) return Admission.REFUSED
        val removal = registry.removal(peer)
        if (removal != null) {
            // Taken out only for want of a proof, and this device can vouch for it after all
            // (the merging device, say, known again by the consent it signed): that was wrong.
            if (!Removal.isKick(removal) || !vouchesFor(peer, proven)) return Admission.REFUSED
            registry.withdraw(peer)
        }
        identifies(peer, proven)
        val expected = known()[peer]
        if (expected != null) return if (expected == proven) Admission.MEMBER else Admission.REFUSED
        // Unknown to every key and proof here: it is heard out first. A device with a proof shows
        // it, and is never taken on the weaker rule below (which would say a device on an older
        // version let it in, though one on this version did).
        return Admission.PENDING
    }

    /**
     * Whether to take [peer], unknown here and with no proof that lets this device know it, as one
     * that joined since, by 1.0.0-beta.3's rule: it holds the newest key ([used]), which only a
     * member could have given it, and some member makes no proofs ([strict] is false). If so it is
     * taken, and this device vouches for it ([vouch]).
     */
    @Synchronized
    internal fun joinedSince(peer: String, proven: String?, used: GardenKey): Boolean {
        if (proven == null || registry.removed(peer) || peer in known() || used != chosen().key || strict()) return false
        joiners[peer] = proven
        return true
    }

    /**
     * Whether every member must show it was let in: the garden's keys list who they are for, and
     * every member this device knows runs a version that makes proofs of admission ([Garden.ADMITS]).
     * Until then a device given the newest key is taken as one that joined since, as before.
     */
    @Synchronized
    fun strict(): Boolean = !legacy() && everyoneAdmits()

    // Every member known here makes proofs (one whose record hasn't arrived is taken to).
    private fun everyoneAdmits(): Boolean =
        known().keys.all { id -> id == selfId || registry.find(id)?.let { Garden.ADMITS in it.features } ?: true }

    // No key that counts lists anyone: a garden from before keys did, on its first key.
    private fun legacy(): Boolean = entries.filter(::counts).all { it.members == null }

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
        return now.confirmed && (stale().isNotEmpty() || (!now.sealed && everyoneSigns()) || (legacy() && everyoneAdmits()) || unlisted().isNotEmpty())
    }

    /**
     * Members this device knows that the key in use doesn't list: let in since, carried over by a
     * merge, or left off by a key made by a device that knew fewer (two keys made at once). The
     * garden moves to a key that lists them, so every member is on a signed list, which outlasts
     * whoever let it in being taken out.
     */
    @Synchronized
    fun unlisted(): Set<String> {
        val members = chosen().members ?: return emptySet()
        return known().keys - members.keys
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
            val next = waiting.firstOrNull { checks(it.public(gift.garden), known) } ?: break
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

    /** Whether [entry] was made and signed by a member [known] lists, and lists nobody as another identity. */
    private fun checks(entry: KeyState, known: Map<String, String>): Boolean {
        val creator = entry.creator ?: return false
        val members = entry.members ?: return false
        if (!mayHaveMade(creator, entry.g, held = false)) return false
        val creatorKey = (if (creator == selfId) identity.publicKey else known[creator]) ?: return false
        val signature = entry.sig?.let { runCatching { it.base64UrlToBytes() }.getOrNull() } ?: return false
        if (!Identity.verify(creatorKey, signature, signed(entry.garden, entry))) return false
        return members.all { (id, key) -> known[id]?.let { it == key } ?: true }
    }

    /** What [learn] took. */
    internal class Learnt(
        /** Proofs of devices this device didn't know before. */
        val joined: List<AdmissionProof>,
        /** Proofs that are forged: signed by no one their maker is, giving a device another identity, or of a code another device came in by. */
        val forged: List<AdmissionProof>,
        /**
         * Proofs taken of devices known before only as joined since ([AdmissionProof.KEY]): they
         * say who really let the device in.
         */
        val better: List<AdmissionProof>,
        /** Whether anything was taken, to save and pass on. */
        val changed: Boolean,
    )

    /**
     * Takes what another member showed of who is a member: its keys without the keys themselves
     * ([entries]) and proofs of admission ([proofs]). Each key is taken as [offer] takes one; each
     * proof once its maker is known here and hasn't been taken out (or was by this device), signed
     * by it, for this garden, giving the device the identity it is known by if it is known, and of
     * a code no other device came in by. One known by a key or proof taken may make the next:
     * round until nothing more can be checked. Proofs of makers not known yet wait.
     */
    @Synchronized
    internal fun learn(entries: List<KeyState>, proofs: List<AdmissionProof>): Learnt {
        val before = known().keys
        val startedWith = admissions.size
        for (proof in proofs) {
            if (!proof.wellFormed() || proof.garden != gardenId) continue
            if (admissions.any { it.proof.key == proof.key } || waiting.any { it.key == proof.key }) continue
            waiting += proof
        }
        val offered = entries.filter { e -> e.garden == gardenId && this.entries.none { it.id == e.kid } && e.kid !in shown }.toMutableList()
        val forged = ArrayList<AdmissionProof>()
        var changed = false
        while (true) {
            val known = known()
            offered.firstOrNull { checks(it, known) }?.let {
                offered -= it
                shown[it.kid] = it
                changed = true
                continue
            }
            var progress = false
            for (proof in waiting.toList()) {
                if (registry.removed(proof.device) || !admitterCounts(proof.by)) {
                    waiting -= proof
                    continue
                }
                val byKey = known[proof.by] ?: continue
                waiting -= proof
                when {
                    !proof.signedBy(byKey) -> forged += proof
                    known[proof.device]?.let { it != proof.identity } == true -> forged += proof
                    admissions.any { it.proof.invite == proof.invite && it.proof.device != proof.device } -> forged += proof
                    else -> {
                        admissions += KeptAdmission(proof, byKey)
                        if (chosen().members?.containsKey(proof.device) != true) since += proof.device
                        progress = true
                        changed = true
                    }
                }
            }
            if (!progress) break
        }
        while (waiting.size > MAX_WAITING) waiting.removeAt(0)
        while (shown.size > MAX_SHOWN) shown.remove(shown.values.minWith(compareBy<KeyState> { it.g }.thenBy { it.kid }).kid)
        val now = known()
        // Of each device newly known, the proof that best says who let it in: one that names the
        // member, rather than one that says only that it held the key.
        val joined = admissions.map { it.proof }.filter { it.device in now && it.device !in before && it.device != selfId }
            .groupBy { it.device }.map { (_, theirs) -> theirs.firstOrNull { it.how != AdmissionProof.KEY } ?: theirs.first() }
        val taken = admissions.drop(startedWith).map { it.proof }
        val better = taken.filter { it.how != AdmissionProof.KEY && it.device in before && it.device != selfId }
            .filter { proof -> admissions.any { it.proof.device == proof.device && it.proof.how == AdmissionProof.KEY } }
            .distinctBy { it.device }
        return Learnt(joined, forged, better, changed)
    }

    /**
     * What this device shows of who is a member, on every link: its keys without the keys
     * themselves, those others showed it, every proof of admission it took, and its own.
     */
    @Synchronized
    internal fun proofs(): Proofs = Proofs(
        entries = (entries.filter { it.confirmed && it.members != null }.map { it.public(name) } + shown.values).distinctBy { it.kid },
        admissions = (admissions.map { it.proof } + listOfNotNull(own)).distinctBy { it.key },
    )

    /**
     * Signs, as this member, that [device] with [identity] came in by the code [invite]. Kept here
     * only once the device has the garden ([keep]).
     */
    @Synchronized
    internal fun letIn(device: String, identity: String, invite: String, how: String = AdmissionProof.INVITE): AdmissionProof =
        AdmissionProof(gardenId, device, identity, invite, System.currentTimeMillis(), selfId, how).signed(this.identity)

    /** Keeps a proof this device made ([letIn]). */
    @Synchronized
    internal fun keep(proof: AdmissionProof) {
        if (proof.by != selfId || admissions.any { it.proof.key == proof.key }) return
        admissions += KeptAdmission(proof, identity.publicKey)
        if (chosen().members?.containsKey(proof.device) != true) since += proof.device
    }

    /** This device's own proof of admission, as the member that let it in gave it. */
    @Synchronized
    internal fun own(proof: AdmissionProof) {
        if (proof.device != selfId || proof.identity != identity.publicKey) return
        own = proof
        learn(emptyList(), listOf(proof))
    }

    /**
     * [device] got into the garden without being let in, as far as anyone can show, and is being
     * turned away: it may hold the key in use, so the next key must leave it out.
     */
    @Synchronized
    internal fun mayHold(device: String) {
        since += device
    }

    /** As 1.0.0-beta.3 took a device that joined since: for tests that play a member on that version. */
    @Synchronized
    internal fun takeAsJoined(peer: String, proven: String) {
        joiners[peer] = proven
    }

    /**
     * [peer], which proved [proven], was taken as one that joined since ([joinedSince]): this
     * device says so, so that every member knows it once all make proofs.
     */
    @Synchronized
    internal fun vouch(peer: String, proven: String): AdmissionProof? {
        if (admissions.any { it.proof.device == peer && it.proof.identity == proven }) return null
        val proof = letIn(peer, proven, "key:$peer", AdmissionProof.KEY)
        keep(proof)
        joiners[peer] = proven
        return proof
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

    /** What the garden file keeps of the keys, and of the proofs of who is a member. */
    internal class Saved(val gardenId: String?, val keys: List<SavedKey>, val joiners: Map<String, String>, val proofs: KeptProofs)

    @Synchronized
    internal fun saved() = Saved(
        knownGardenId(), entries.map { it.saved() }, HashMap(joiners),
        KeptProofs(
            admissions.filter { kept -> registry.removal(kept.proof.device)?.let { Removal.isKick(it) } ?: true },
            shown.values.toList(), own, since.toSet(), before.toSet(), retired.toList(), once.toSet(),
        ),
    )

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

    // See [members]. Devices in [ignoring] are taken as not taken out; [joined] leaves out those
    // known only as joined since, by 1.0.0-beta.3's rule, which nothing here can show.
    private fun known(ignoring: Set<String> = emptySet(), joined: Boolean = true): Map<String, String> {
        val known = HashMap<String, String>()
        fun out(id: String) = id !in ignoring && registry.removed(id)
        val counting = entries.filter(::counts)
        val lists = counting.map { it.public(name) } + shown.values.filter { mayHaveMade(it.creator, it.g, held = false) }
        for (list in lists.sortedWith(compareByDescending<KeyState> { it.g }.thenByDescending { it.kid })) {
            for ((id, key) in list.members.orEmpty()) if (!out(id)) known.putIfAbsent(id, key)
        }
        // The gardens merged into this one: the device the person said yes on, and every member it
        // carried over, by the consent it signed. They stay known whoever is taken out of this
        // garden since, even the device that let the merging one in.
        for (old in retired) {
            val consent = old.consent
            old.byKey?.let { if (!out(consent.by)) known.putIfAbsent(consent.by, it) }
            for ((id, key) in consent.members) if (!out(id)) known.putIfAbsent(id, key)
        }
        if (joined) for ((id, key) in joiners) if (!out(id)) known.putIfAbsent(id, key)
        // A garden whose keys have never listed anyone: its device list, as before keys did.
        if (counting.all { it.members == null }) {
            for (record in registry.devices()) {
                if (record.kind == DeviceKind.EARBUDS || record.updatedBy != record.id) continue
                record.details[Identity.DETAIL]?.let { known.putIfAbsent(record.id, it) }
            }
        }
        known[selfId] = identity.publicKey
        // Devices let in by a member known here, as it was known when its proof was checked: each
        // may have let in another. A proof taken stays good when its maker is taken out later, as
        // a key does (up to its removal): what the maker let in was let in while it was a member.
        // A proof a removed device signs after this one heard of its removal is never taken (learn).
        var grew = true
        while (grew) {
            grew = false
            for (kept in admissions) {
                val proof = kept.proof
                if (proof.device in known || out(proof.device)) continue
                if (!registry.removed(proof.by) && known[proof.by] != kept.checkedWith) continue
                known[proof.device] = proof.identity
                grew = true
            }
        }
        once += known.keys
        return known
    }

    /** Whether a new proof by [by] may be taken: it isn't taken out. */
    private fun admitterCounts(by: String): Boolean = by == selfId || !registry.removed(by)

    /**
     * Whether this device can vouch for [device] by more than its say: on a key's list, by a
     * proof, or by a merge consent, its removal for want of proof (if any) set aside.
     */
    @Synchronized
    internal fun vouchesFor(device: String, identity: String? = null): Boolean {
        if (device == selfId) return identity == null || identity == this.identity.publicKey
        if (identity != null && identifies(device, identity)) return true
        val known = known(ignoring = setOf(device), joined = false)[device] ?: return false
        return identity == null || known == identity
    }

    /**
     * [device] proved [identity] on a link: if it is the maker of a merge consent this device
     * followed, from a file of before makers were noted, and the consent is signed with it, it is
     * that maker: noted, and known by it from here on.
     */
    private fun identifies(device: String, identity: String): Boolean {
        val old = retired.firstOrNull { it.consent.by == device } ?: return false
        if (old.byKey != null) return old.byKey == identity
        if (!old.consent.signedBy(identity)) return false
        old.byKey = identity
        return true
    }

    /**
     * Drops the removals made for want of proof ([Removal.isKick]) of devices this device can
     * vouch for: they were wrong, made by a device (this one, or another) that couldn't see what
     * this one sees. Their records come back from the members that have them. Returns the ids.
     */
    @Synchronized
    internal fun withdrawWrongKicks(): List<String> {
        val kicked = registry.snapshot().filter { Removal.isKick(it) && it.kind != DeviceKind.EARBUDS }.map { it.id }.toSet()
        if (kicked.isEmpty()) return emptyList()
        val known = known(ignoring = kicked, joined = false)
        val wrong = kicked.filter { it == selfId || it in known }
        for (id in wrong) registry.withdraw(id)
        return wrong
    }

    /** Whether this device has ever known [device] as a member (since 1.0.0-beta.4's fixes): one it never takes out for want of proof. */
    @Synchronized
    internal fun knownOnce(device: String): Boolean = device in once

    // The identity in the record [device] last wrote about itself: never one another member wrote for it.
    private fun ownWord(device: String): String? =
        registry.find(device)?.takeIf { it.kind != DeviceKind.EARBUDS && it.updatedBy == device }?.details?.get(Identity.DETAIL)

    // Devices taken out that may still hold the current key.
    private fun stale(): List<DeviceRecord> {
        val now = chosen()
        val records = registry.snapshot().filter { it.removed && it.kind != DeviceKind.EARBUDS && it.id != selfId }
        if (now.members == null) return records
        val holders = now.members.keys + joiners.keys + since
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
            since.removeAll { id -> registry.removed(id) || now.members?.containsKey(id) == true }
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
        /** On [SecureChannel.KEYS]: who is a member, and how this device knows ([Proofs]). */
        const val PROOFS: Byte = 5
        /** On [SecureChannel.KEYS]: why this end won't keep the link, just before it closes it ([Refusal]). */
        const val NO: Byte = 6
        /** On [SecureChannel.KEYS]: where the sender is, and the members it is linked to ([Here]). */
        const val HERE: Byte = 7
        /** On [SecureChannel.KEYS]: the garden the receiver's was merged into, for it to follow ([Merged]). */
        const val MERGED: Byte = 8

        /** Other members' keys kept as proof of who they list. */
        private const val MAX_SHOWN = 16
        /** Proofs kept until their maker is known. */
        private const val MAX_WAITING = 64

        /** Oldest first: by generation, then by id, so every device orders keys alike. */
        private val OLDEST_FIRST: Comparator<KeyEntry> = compareBy<KeyEntry>({ it.generation }, { it.id })

        private val json = Json { ignoreUnknownKeys = true }

        internal fun readState(text: String): KeyState? = runCatching { json.decodeFromString<KeyState>(text) }.getOrNull()
        internal fun readGift(text: String): KeyGift? = runCatching { json.decodeFromString<KeyGift>(text) }.getOrNull()
        internal fun readProofs(text: String): Proofs? = runCatching { json.decodeFromString<Proofs>(text) }.getOrNull()
        internal fun readRefusal(text: String): Refusal? = runCatching { json.decodeFromString<Refusal>(text) }.getOrNull()
        internal fun readHere(text: String): Here? = runCatching { json.decodeFromString<Here>(text) }.getOrNull()
        internal fun hereMessage(here: Here): ByteArray = SecureChannel.message(HERE, json.encodeToString(here))
        internal fun readMerged(text: String): Merged? = runCatching { json.decodeFromString<Merged>(text) }.getOrNull()
        internal fun mergedMessage(merged: Merged): ByteArray = SecureChannel.message(MERGED, json.encodeToString(merged))

        internal fun proofsMessage(proofs: Proofs): ByteArray = SecureChannel.message(PROOFS, json.encodeToString(proofs))
        internal fun refusalMessage(why: String): ByteArray = SecureChannel.message(NO, json.encodeToString(Refusal(why)))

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

    /**
     * Whether [record] is a removal made for want of proof ([UNPROVEN], [FORGED]): what the device
     * that made it couldn't see. It is advisory: a device that can vouch for the device removed
     * refuses it, and drops it if it holds it ([GardenKeys.withdrawWrongKicks]).
     */
    fun isKick(record: DeviceRecord): Boolean = record.removed && record.details[WHY].let { it == UNPROVEN || it == FORGED }
}

/** Who is a member, and how the sender knows (message [GardenKeys.PROOFS]). */
@Serializable
internal data class Proofs(
    /** Keys without the keys themselves: each signed by its maker, listing who it is for. */
    val entries: List<KeyState> = emptyList(),
    val admissions: List<AdmissionProof> = emptyList(),
)

/** Why an end won't keep a link (message [GardenKeys.NO]): one of [Refusal]'s words. */
@Serializable
data class Refusal(val why: String) {
    companion object {
        /** Taken out of the garden. */
        const val REMOVED = "removed"
        /** Not the device it says it is: another identity than the one it is known by. */
        const val NOT_ITSELF = "not itself"
        /** No member could show it was let in. */
        const val UNPROVEN = "unproven"
        /** What it showed to say it was let in was forged. */
        const val FORGED = "forged"
        /** An app too old to say who it is. */
        const val TOO_OLD = "too old"
    }
}

/** What a garden file keeps of the proofs of who is a member. */
@Serializable
internal data class KeptProofs(
    val admissions: List<KeptAdmission> = emptyList(),
    val shown: List<KeyState> = emptyList(),
    val own: AdmissionProof? = null,
    /** Devices let in since the key in use was made. */
    val since: Set<String> = emptySet(),
    /** The devices in the list this device was handed when it joined. */
    val before: Set<String> = emptySet(),
    /** Gardens this one was merged out of. */
    val retired: List<Retired> = emptyList(),
    /** Every device this one has known as a member. */
    val once: Set<String> = emptySet(),
)

/** A proof of admission taken, with the identity its maker was known by when it was checked. */
@Serializable
internal data class KeptAdmission(val proof: AdmissionProof, val checkedWith: String)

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
