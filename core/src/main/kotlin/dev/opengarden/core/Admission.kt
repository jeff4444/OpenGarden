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
 * A member's signed word that it let a device into the garden (1.0.0-beta.4): which garden, which
 * device and the identity key it proved over the one-time code it came in by, that code's id, when,
 * and who let it in.
 *
 * Every member checks it on its own ([GardenKeys]): it is signed by [by], whom that member knows
 * and who hasn't been taken out, for this garden, and no other device came in by the same code. A
 * device that has one is a member everywhere, whoever it links to first, and the next key lists it
 * whoever makes it. A phone, Mac or PC with none, and on no key's list, is refused by every member,
 * and taken out if it got into the device list (see [Member]).
 *
 * Proofs go round like the device list: each end of a link says those it holds, and passes on any
 * it learns. Every device says when one is new ("Pixel 6a joined your garden, added by MacBook
 * Pro"), with Remove: the person sees every device that comes in, whoever let it in.
 */
@Serializable
data class AdmissionProof(
    /** The garden it was let into ([Garden.id]). */
    val garden: String,
    /** The device let in. */
    val device: String,
    /** The identity key it proved it holds, over the code it came in by. */
    val identity: String,
    /** The one-time id of that code ([inviteId]); for a merge or a vouch, one made for this device alone. */
    val invite: String,
    /** When, by [by]'s clock. */
    val at: Long,
    /** The member that let it in. */
    val by: String,
    /** How it came in: [INVITE], [MERGE] or [KEY]. */
    val how: String = INVITE,
    /** [by]'s signature, with its identity key, over all of the above ([statement]). */
    val sig: String = "",
) {
    /** What [by] signs. */
    internal fun statement(): ByteArray =
        "opengarden v1 admission\n$garden\n$device\n$identity\n$invite\n$at\n$by\n$how".toByteArray(Charsets.UTF_8)

    internal fun signed(with: Identity): AdmissionProof = copy(sig = with.sign(statement()).toBase64Url())

    /** Whether [sig] is [by]'s, if [byKey] is the identity [by] is known by. */
    internal fun signedBy(byKey: String): Boolean =
        runCatching { Identity.verify(byKey, sig.base64UrlToBytes(), statement()) }.getOrDefault(false)

    /** Ids of the kind devices make, and the rest of a size a proof has. */
    internal fun wellFormed(): Boolean =
        DeviceText.ID.matches(device) && DeviceText.ID.matches(by) && invite.length in 1..160 &&
            identity.length in 1..400 && garden.length in 1..64 && how.length in 1..16 && sig.length in 1..400

    /** The same word, whatever was learnt of it since. */
    internal val key: String get() = "$device $by $invite"

    companion object {
        /** Scanned a one-time code a member showed, or showed one a member scanned. */
        const val INVITE = "invite"
        /** Carried in by a device of its garden that merged it into this one, with the person's consent. */
        const val MERGE = "merge"
        /**
         * Held the garden's newest key, given it by a member on a version before proofs (the rule
         * of 1.0.0-beta.3), and vouched for by the first member on this version it linked to. Taken
         * only while the garden has such members.
         */
        const val KEY = "key"

        /** Names a one-time code's key without revealing it: the [invite] of the device that comes in by it. */
        fun inviteId(oneTimeKey: ByteArray): String =
            Crypto.sha256("opengarden v1 invite id".toByteArray(Charsets.US_ASCII), oneTimeKey).copyOf(16).toHex()
    }
}
