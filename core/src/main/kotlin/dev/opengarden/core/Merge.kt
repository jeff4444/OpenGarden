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

/**
 * The person's yes, on one of their devices, to merging the garden it was in ([from]) into
 * another ([to]), signed by that device ([by]) with its identity key (1.0.0-beta.4).
 *
 * Two gardens never merge without it: a device joins another garden only when its person scans
 * that garden's code and says yes to "Merge your two gardens?" (or, on a computer, chooses to show
 * a code for merging). It then makes this consent, lists every member of its old garden by the
 * identity it knows each by ([members]), and names the key of the new garden it was let in on
 * ([key]). It lets each of them into the new garden with a proof of its own ([AdmissionProof.MERGE]),
 * so the new garden's members know them, and carries the earbuds over.
 *
 * Each member of the old garden follows when it next links to a device that has merged (on a key
 * of the old garden, which those keep for this, see [Retired]): it checks the consent is signed by
 * a member of its garden it knows, lists it with its own identity, and comes with a chain of the
 * new garden's keys that starts from the one the consent names. Then it is in the new garden too,
 * and brings along the members it meets in turn. A member that was away follows when it is back:
 * those that followed call it where it was last heard to be ([Whereabouts]). The old garden is then
 * gone: no member is left in it.
 *
 * A neighbour's garden on the same Wi-Fi never merges with this one: nobody here said yes to it,
 * and its devices can't sign a consent any device here would take.
 */
@Serializable
data class MergeConsent(
    /** The garden merged in, which is retired. */
    val from: String,
    /** The garden it went into. */
    val to: String,
    /** The id of the key of [to] that [by] was let in on: the new garden's keys are checked from it. */
    val key: String,
    /** The device the person said yes on. */
    val by: String,
    /** When, by [by]'s clock. */
    val at: Long,
    /** The members of [from] carried over, by id, each with its identity key. */
    val members: Map<String, String>,
    /** [by]'s signature, with its identity key, over all of the above. */
    val sig: String = "",
) {
    internal fun statement(): ByteArray =
        ("opengarden v1 merge\n$from\n$to\n$key\n$by\n$at\n" + members.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" })
            .toByteArray(Charsets.UTF_8)

    internal fun signed(with: Identity): MergeConsent = copy(sig = with.sign(statement()).toBase64Url())

    internal fun signedBy(byKey: String): Boolean =
        runCatching { Identity.verify(byKey, sig.base64UrlToBytes(), statement()) }.getOrDefault(false)

    /** Names this consent. */
    val id: String get() = Crypto.sha256(statement()).copyOf(8).toHex()

    /** The code id of the proof [by] makes for [device], carried over by this consent: one per device. */
    internal fun invite(device: String) = "merge:$id:$device"
}

/**
 * A garden this device's garden was merged out of: the keys this device held of it, still taken on
 * links from its members that haven't followed yet, and the consent they follow.
 */
@Serializable
internal data class Retired(
    val garden: String,
    val keys: List<SavedKey>,
    val consent: MergeConsent,
    /**
     * The identity key the consent's maker ([MergeConsent.by]) was known by when this device
     * checked it (1.0.0-beta.4, after the first merges); null in files from before, when the
     * maker is known again by the consent's signature as soon as it proves an identity on a link.
     */
    var byKey: String? = null,
)

/**
 * For a member of a retired garden that hasn't followed yet (message [GardenKeys.MERGED]): the
 * consent, and the new garden's keys, device list and proofs of who is a member.
 */
@Serializable
internal data class Merged(val consent: MergeConsent, val gift: KeyGift, val proofs: Proofs)
