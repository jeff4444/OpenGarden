package dev.opengarden.core

/**
 * [device], let into [this] garden as by a scanned code: it holds the key in use and its proof of
 * admission, which the member keeps too; each has the other's record.
 */
internal fun Garden.letIn(device: DeviceRecord): Garden {
    val identity = Identity.create()
    val proof = keys.letIn(device.id, identity.publicKey, AdmissionProof.inviteId(Crypto.randomBytes(GardenKey.SIZE)))
    keys.keep(proof)
    val now = keys.current
    val entry = KeyEntry(now.generation, now.key, now.creator, now.members, now.signature, sealed = now.sealed)
    val joined = Garden.welcomed(device, registry.snapshot(), entry, id, identity, proof)
    registry.merge(joined.registry.snapshot())
    return joined
}

/** [this] hears what [other] would tell it over a link: its proofs of who is a member, then its device list. */
internal fun Garden.hear(other: Garden) {
    val shown = other.keys.proofs()
    keys.learn(shown.entries, shown.admissions)
    registry.merge(other.registry.snapshot())
}

/** As a device on 1.0.0-beta.3 describes itself: it signs its changes, and makes no proofs of admission. */
internal fun Garden.asBeta3(): Garden {
    registry.put(self!!.copy(features = self!!.features - Garden.ADMITS))
    return this
}

/**
 * [other], a member of another garden, let into [this] one as itself (its id and identity), as a
 * device does to merge its garden into this one.
 */
internal fun Garden.letInAs(other: Garden): Garden {
    val proof = keys.letIn(other.selfId, other.identity.publicKey, AdmissionProof.inviteId(Crypto.randomBytes(GardenKey.SIZE)))
    keys.keep(proof)
    val now = keys.current
    val entry = KeyEntry(now.generation, now.key, now.creator, now.members, now.signature, sealed = now.sealed)
    val joined = Garden.welcomed(other.self!!.copy(details = emptyMap(), features = emptySet()), registry.snapshot(), entry, id, other.identity, proof)
    registry.merge(joined.registry.snapshot())
    return joined
}
