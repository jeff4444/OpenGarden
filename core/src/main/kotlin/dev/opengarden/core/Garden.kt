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

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.jsonArray

/**
 * A garden is one person's set of devices. What makes a device a member is holding the garden's
 * key: 32 random bytes made by the first device and handed to each new one when it joins (see
 * [Invite]). Everything the devices say to each other is encrypted with keys derived from it, so
 * there are no accounts and no servers. When a device is taken out, the others move to a new key
 * it doesn't have (see [GardenKeys]).
 */
class GardenKey(bytes: ByteArray) {
    private val bytes = bytes.copyOf()

    init {
        require(bytes.size == SIZE) { "a garden key is $SIZE bytes" }
    }

    /** A copy of the key itself, for storing or handing to a joining device. */
    fun export(): ByteArray = bytes.copyOf()

    /** The key for one purpose (links, beacons, ...), so the garden key itself is never used directly. */
    fun derive(purpose: String, length: Int = 32): ByteArray = Crypto.derive(bytes, "opengarden v1 $purpose", length)

    /** Names the garden without revealing its key: devices use it to tell their garden from a stranger's. */
    val id: String by lazy { derive("garden id", 8).toHex() }

    override fun equals(other: Any?) = other is GardenKey && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode()
    override fun toString() = "GardenKey($id)"

    companion object {
        const val SIZE = 32
        fun create() = GardenKey(Crypto.randomBytes(SIZE))
    }
}

/**
 * What a device is. New kinds go at the end: join requests carry the kind as its position here.
 * A version that doesn't know a kind leaves records of it out (see [ReadableRecords]).
 */
@Serializable
enum class DeviceKind {
    /** An Android phone or tablet running OpenGarden. */
    PHONE,
    /** A Mac running OpenGarden. */
    MAC,
    /** Earbuds or headphones: they can't run anything, so a member that knows them adds them. */
    EARBUDS,
    /** A Windows PC running OpenGarden. */
    PC,
}

/**
 * A list of device records that leaves out any it can't read, such as a kind of device added by a
 * newer version, so that one device this version doesn't know never stops the rest from being shared.
 */
internal object ReadableRecords : KSerializer<List<DeviceRecord>> {
    private val list = ListSerializer(DeviceRecord.serializer())
    override val descriptor: SerialDescriptor = list.descriptor

    override fun serialize(encoder: Encoder, value: List<DeviceRecord>) = list.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<DeviceRecord> {
        val json = decoder as? JsonDecoder ?: return list.deserialize(decoder)
        return json.decodeJsonElement().jsonArray.mapNotNull { element ->
            runCatching { json.json.decodeFromJsonElement(DeviceRecord.serializer(), element) }.getOrNull()
        }
    }
}

/**
 * One device in the garden, as every member knows it. Members describe themselves; earbuds are
 * described by whichever member is paired with them.
 *
 * @param id for a member, 16 random bytes as hex, made once on that device; for earbuds, their
 *   Bluetooth address.
 * @param features what the device can take part in ("clipboard", "handoff", ...), so a new feature
 *   only shows up between devices that both have it.
 * @param details anything else members need to know about it, by name. For AirPods, the keys that
 *   let a member recognise their broadcasts ("irk", "enc").
 * @param updatedAt when this record was last changed, on the garden's own clock (see [Registry]).
 * @param removed the device was taken out of the garden; kept so the removal reaches everyone.
 * @param sig the signature of the member that made this change ([updatedBy]) with its identity
 *   key, over every field above ([signedBytes]); null from versions before records were signed
 *   (1.0.0-beta.2 and earlier). A field added later goes in [details], never beside it, or
 *   versions that don't know it can't check the signature.
 */
@Serializable
data class DeviceRecord(
    val id: String,
    val kind: DeviceKind,
    val name: String,
    val model: String = "",
    val system: String = "",
    val bluetoothAddress: String? = null,
    val features: Set<String> = emptySet(),
    val details: Map<String, String> = emptyMap(),
    val updatedAt: Long = 0,
    val updatedBy: String = "",
    val removed: Boolean = false,
    val sig: String? = null,
) {
    /** What [updatedBy] signs: every field but [sig], in one fixed order, sets and maps sorted. */
    internal fun signedBytes(): ByteArray = signing.encodeToString(
        Signed.serializer(),
        Signed(id = id, kind = kind.name, name = name, model = model, system = system, bluetoothAddress = bluetoothAddress,
            features = features.sorted(), details = details.toSortedMap(), updatedAt = updatedAt, updatedBy = updatedBy, removed = removed),
    ).toByteArray(Charsets.UTF_8)

    @Serializable
    private data class Signed(
        val what: String = "opengarden v1 record",
        val id: String,
        val kind: String,
        val name: String,
        val model: String,
        val system: String,
        val bluetoothAddress: String?,
        val features: List<String>,
        val details: Map<String, String>,
        val updatedAt: Long,
        val updatedBy: String,
        val removed: Boolean,
    )

    /** This record with its words as a member may write them (see [DeviceText]). */
    fun tidied(): DeviceRecord {
        val name = DeviceText.clean(name, DeviceText.NAME)
        val model = DeviceText.clean(model, DeviceText.OTHER)
        val system = DeviceText.clean(system, DeviceText.OTHER)
        return if (name == this.name && model == this.model && system == this.system) this else copy(name = name, model = model, system = system)
    }

    /**
     * Whether a record another member sent is fit to keep: an id of the kind devices make, and
     * words without control characters or ones that turn text around. Names end up in places
     * that read them as more than words (a Windows shortcut, a file name), and look-alike names
     * mislead the person.
     */
    fun wellFormed(): Boolean =
        DeviceText.ID.matches(id) && DeviceText.fine(name) && DeviceText.fine(model) && DeviceText.fine(system) &&
            (bluetoothAddress == null || DeviceText.ID.matches(bluetoothAddress)) && DeviceText.ID.matches(updatedBy.ifEmpty { "-" })
}

/** How a record is written down to be signed: every field, always. */
private val signing = Json { encodeDefaults = true; explicitNulls = true }

/** Where records another member sent came from: the link to [peer], and the identity it proved there (null if none). */
class RecordSource(val peer: String, val identity: String?)

/** What the words in a [DeviceRecord] may be. */
object DeviceText {
    /** How long a name this version gives a device; what it accepts from others is [LONGEST]. */
    const val NAME = 64
    const val OTHER = 128
    const val LONGEST = 256

    /** A device id (16 bytes as hex) or a Bluetooth address. */
    internal val ID = Regex("[0-9A-Za-z:_-]{1,64}")

    // Control characters, and the ones that change which way text runs or hide in it.
    private val unwanted = Regex("[\\p{Cc}\\u200B\\u2028\\u2029\\u202A-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]")

    fun clean(text: String, max: Int): String {
        val clean = text.replace(unwanted, " ").replace(Regex(" {2,}"), " ").trim()
        if (clean.length <= max) return clean
        // Never half of a character made of two.
        val end = if (Character.isHighSurrogate(clean[max - 1])) max - 1 else max
        return clean.take(end).trim()
    }

    fun fine(text: String): Boolean = text.length <= LONGEST && !unwanted.containsMatchIn(text)
}

/**
 * The garden's list of devices, kept the same on every member without anyone being in charge.
 *
 * Each record carries when it was last changed and by whom; when two members compare lists, the
 * later change to a record wins (ties go to the larger device id, so both pick the same one),
 * except that a device's own description of itself beats one the member that let it in wrote.
 * "When" is not the wall clock but a counter that only moves forward and jumps past any time it
 * sees, so a member whose clock is wrong can't make its changes lose, or win forever.
 *
 * Taking a phone or a Mac out is final for that id: its removal beats any other change to its
 * record, whenever each was made, so a device that was away when it was removed can't put itself
 * back by describing itself again. It finds out when it next links, and leaves; to come back it
 * joins afresh, as a new device. Earbuds are different: they can be added again.
 *
 * Every change is signed by the member that made it, with its [Identity], and a change is taken
 * only from a member allowed to make it: a phone, Mac or PC's record from that device alone (or,
 * while the list doesn't know it yet, from the member that let it in); earbuds' records and
 * removals from any member. A change stamped more than [AHEAD_MS] ahead of this device's clock is
 * refused, so none can win forever. Records from versions that didn't sign (1.0.0-beta.2 and
 * before) are taken only about the device that sends them, over its own link, and never with an
 * identity other than the one it proved there.
 */
class Registry(private val selfId: String, private val signer: Identity? = null) {
    private val records = HashMap<String, DeviceRecord>()
    private var clock = 0L

    /** Who may sign for whom: the garden's keys, which know each member's identity. Set once the garden is put together. */
    @Volatile internal var authority: Authority? = null

    /** What a registry asks the garden's keys. */
    internal interface Authority {
        /** The identity key [device] is known by, if this device knows one it trusts. */
        fun identityOf(device: String): String?

        /** Whether this device can vouch for [device] by a key's list, a proof or a merge consent: a removal of it for want of proof is wrong. */
        fun vouchesFor(device: String): Boolean = false
    }

    /** Forgets a removal made for want of proof ([Removal.isKick]) of [id]: the device's own record comes back from the members that have it. */
    @Synchronized
    internal fun withdraw(id: String) {
        records[id]?.takeIf { Removal.isKick(it) }?.let { records.remove(id) }
    }

    /** Everything, removals included: what members exchange. */
    @Synchronized
    fun snapshot(): List<DeviceRecord> = records.values.sortedBy { it.id }

    /** The devices in the garden now. */
    @Synchronized
    fun devices(): List<DeviceRecord> = records.values.filter { !it.removed }.sortedBy { it.id }

    @Synchronized
    fun find(id: String): DeviceRecord? = records[id]?.takeIf { !it.removed }

    /** Whether this id was taken out of the garden. */
    @Synchronized
    fun removed(id: String): Boolean = records[id]?.removed == true

    /** Adds or changes a device, as this member. Returns the record as stored. */
    @Synchronized
    fun put(record: DeviceRecord): DeviceRecord {
        records[record.id]?.let { if (it.removed && it.kind != DeviceKind.EARBUDS) return it }
        val stamped = signed(record.tidied().copy(updatedAt = tick(), updatedBy = selfId, removed = false))
        records[record.id] = stamped
        return stamped
    }

    /**
     * Takes a device out of the garden, as this member. [details] say what the removal needs to:
     * how far the keys its device made still count ([Removal.UP_TO]), and why it was taken out.
     */
    @Synchronized
    fun remove(id: String, details: Map<String, String> = emptyMap()): DeviceRecord? {
        val old = records[id] ?: return null
        // Keep only what identifies it: its details may hold keys.
        val gone = signed(DeviceRecord(id = old.id, kind = old.kind, name = old.name, details = details, updatedAt = tick(), updatedBy = selfId, removed = true))
        records[id] = gone
        return gone
    }

    /**
     * Takes out a device this one has no record of (one that tried to link without being let in),
     * so that every member knows to refuse it.
     */
    @Synchronized
    fun refuse(id: String, kind: DeviceKind, name: String, details: Map<String, String>): DeviceRecord? {
        if (id in records) return remove(id, details)
        if (!DeviceText.ID.matches(id)) return null
        val gone = signed(DeviceRecord(id = id, kind = kind, name = DeviceText.clean(name, DeviceText.NAME), details = details, updatedAt = tick(), updatedBy = selfId, removed = true))
        records[id] = gone
        return gone
    }

    /** The record of [id]'s removal, if it was taken out. */
    @Synchronized
    fun removal(id: String): DeviceRecord? = records[id]?.takeIf { it.removed }

    /** Forgets every record but those [keep] says to: of a garden this device has followed into another. */
    @Synchronized
    internal fun keepOnly(keep: (DeviceRecord) -> Boolean) {
        records.values.removeAll { !keep(it) }
    }

    /**
     * Takes in records another member sent over its link ([from]). Returns the ones that changed
     * here. Each is taken only if it is signed by a member allowed to make it (see the class).
     */
    fun merge(theirs: Collection<DeviceRecord>, from: RecordSource? = null): List<DeviceRecord> {
        // Devices describing themselves first: a member's identity is then known for the rest.
        val (own, others) = theirs.partition { it.id == it.updatedBy && it.kind != DeviceKind.EARBUDS }
        // Checked without holding this registry: the keys are asked, and they ask this in turn.
        return apply(own.filter { acceptable(it, from) }) + apply(others.filter { acceptable(it, from) })
    }

    /**
     * Takes in records this device trusts as they are: its own garden file, or what the member
     * that let it in sent. Only what is malformed, or stamped far ahead (only an attack does
     * that), is left out.
     */
    @Synchronized
    fun restore(trusted: Collection<DeviceRecord>) {
        val latest = System.currentTimeMillis() + AHEAD_MS
        for (record in trusted) {
            if (!record.wellFormed() || record.updatedAt !in 0..latest) continue
            clock = maxOf(clock, record.updatedAt)
            val mine = records[record.id]
            if (mine == null || newer(record, mine)) records[record.id] = record
        }
    }

    /**
     * Signs, as this member, the records no member signed (made before records were signed) that
     * any member may make: removals and earbuds. Members that sign take only signed ones of
     * those, so a removal made before keeps reaching everyone. Returns the records it signed.
     */
    @Synchronized
    fun signUnsigned(): List<DeviceRecord> {
        if (signer == null) return emptyList()
        val unsigned = records.values.filter { it.sig == null && (it.removed || it.kind == DeviceKind.EARBUDS) }
        return unsigned.map { old ->
            signed(old.copy(updatedAt = tick(), updatedBy = selfId)).also { records[it.id] = it }
        }
    }

    private fun signed(record: DeviceRecord): DeviceRecord {
        val signer = signer ?: return record.copy(sig = null)
        val unsigned = record.copy(sig = null)
        return unsigned.copy(sig = signer.sign(unsigned.signedBytes()).toBase64Url())
    }

    @Synchronized
    private fun known(id: String): Boolean = id in records

    @Synchronized
    private fun apply(checked: List<DeviceRecord>): List<DeviceRecord> {
        val changed = ArrayList<DeviceRecord>()
        for (record in checked) {
            // A member that let a device in describes it only while the list doesn't know it.
            if (authority != null && introduced(record) && record.id in records) continue
            clock = maxOf(clock, record.updatedAt)
            val mine = records[record.id]
            if (mine == null || newer(record, mine)) {
                records[record.id] = record
                changed += record
            }
        }
        return changed
    }

    private fun introduced(record: DeviceRecord) =
        record.sig != null && !record.removed && record.kind != DeviceKind.EARBUDS && record.updatedBy != record.id

    /** Whether to take [record], from [from]: see the class. Never called holding this registry's lock. */
    private fun acceptable(record: DeviceRecord, from: RecordSource?): Boolean {
        if (!record.wellFormed()) return false
        if (record.updatedAt < 0 || record.updatedAt > System.currentTimeMillis() + AHEAD_MS) return false
        val authority = authority ?: return true
        val by = record.updatedBy
        val member = record.kind != DeviceKind.EARBUDS
        val signature = record.sig ?: return unsignedFromItself(record, from)
        val bytes = runCatching { signature.base64UrlToBytes() }.getOrNull() ?: return false
        if (by.isEmpty() || (by != record.id && removed(by))) return false
        // A removal for want of proof of a device this one can vouch for, itself included: the
        // device that made it couldn't see what this one sees.
        if (Removal.isKick(record) && record.kind != DeviceKind.EARBUDS && authority.vouchesFor(record.id)) return false
        val key = when {
            by == selfId -> signer?.publicKey
            else -> authority.identityOf(by)
                // A device describing itself whose identity this one doesn't know yet: its own key.
                ?: record.details[Identity.DETAIL]?.takeIf { by == record.id && member && !record.removed }
        } ?: return false
        if (!Identity.verify(key, bytes, record.signedBytes())) return false
        // Its own record, a removal, earbuds; or a device just let in, described by who let it in.
        return by == record.id || record.removed || !member || !known(record.id)
    }

    /**
     * A record from a version that didn't sign: only the sending device's own, over its own link,
     * with the identity it proved there, and not about a device taken out.
     */
    private fun unsignedFromItself(record: DeviceRecord, from: RecordSource?): Boolean {
        from ?: return false
        val proven = from.identity ?: return false
        return record.id == from.peer && record.updatedBy == from.peer && record.kind != DeviceKind.EARBUDS &&
            record.details[Identity.DETAIL] == proven && !removed(record.id)
    }

    /** The same on two members exactly when their lists are the same. */
    @Synchronized
    fun digest(): String = Crypto.sha256(encode().toByteArray(Charsets.UTF_8)).toHex()

    @Synchronized
    fun encode(): String = json.encodeToString(snapshot())

    private fun newer(a: DeviceRecord, b: DeviceRecord): Boolean {
        if (a.removed != b.removed && a.kind != DeviceKind.EARBUDS) return a.removed
        // A device's own word about itself beats what the member that let it in said of it.
        if (a.kind != DeviceKind.EARBUDS && !a.removed && (a.updatedBy == a.id) != (b.updatedBy == b.id)) return a.updatedBy == a.id
        return a.updatedAt > b.updatedAt || (a.updatedAt == b.updatedAt && a.updatedBy > b.updatedBy)
    }

    private fun tick(): Long {
        clock = maxOf(clock + 1, System.currentTimeMillis())
        return clock
    }

    companion object {
        /** How far ahead of this device's clock a change may be stamped: clocks differ, but not by days. */
        const val AHEAD_MS = 24 * 60 * 60 * 1000L

        private val json = Json { ignoreUnknownKeys = true }

        fun decode(text: String): List<DeviceRecord> = json.decodeFromString(ReadableRecords, text)

        /** A new id for this device, made once and kept. */
        fun newDeviceId(): String = Crypto.randomBytes(16).toHex()
    }
}

/**
 * This device's garden: its keys, which device this is and its own [Identity], and the device
 * list. One per device, kept in a file only the app can read (never backed up: the key is the
 * membership).
 */
class Garden private constructor(val selfId: String, val registry: Registry, val keys: GardenKeys) {

    init {
        registry.authority = object : Registry.Authority {
            override fun identityOf(device: String) = keys.identityOf(device)
            override fun vouchesFor(device: String) = keys.vouchesFor(device)
        }
    }

    /** The garden key in use now. It changes when a device is taken out (see [GardenKeys]). */
    val key: GardenKey get() = keys.current.key

    /** Names the garden without revealing its key. It stays the same when the key changes. */
    val id: String get() = keys.gardenId

    /** This device's own key: links prove it, so no other device can speak as this one. */
    val identity: Identity get() = keys.identity

    /** This device as the garden knows it. */
    val self: DeviceRecord? get() = registry.find(selfId)

    /** Changes how this device describes itself, keeping its id and its identity. */
    fun describe(self: DeviceRecord): DeviceRecord = registry.put(withIdentity(self.copy(id = selfId)))

    /**
     * Takes [id] out of the garden, as this member, saying how far the keys it made still count
     * ([Removal.UP_TO]) and, if it wasn't the person's doing, [why].
     */
    fun remove(id: String, why: String? = null): DeviceRecord? = registry.remove(id, removal(why))

    /**
     * This device has just been let into this garden, carrying [old] (the garden it was in) over
     * with its person's consent: it signs the consent, lets each of [old]'s members in with a proof
     * of its own, brings their records and the earbuds along, and keeps [old]'s keys for its
     * members to follow on (see [MergeConsent]).
     */
    internal fun absorb(old: Garden): MergeConsent {
        val carried = old.keys.members().filterKeys { it != selfId && !old.registry.removed(it) }.toSortedMap()
        val consent = MergeConsent(old.id, id, keys.current.id, selfId, System.currentTimeMillis(), carried).signed(identity)
        keys.retire(old.keys, consent)
        for ((device, key) in carried) keys.keep(keys.letIn(device, key, consent.invite(device), AdmissionProof.MERGE))
        // Their own records, as they signed them; the earbuds, as this device's word.
        registry.restore(old.registry.devices().filter { it.kind != DeviceKind.EARBUDS && it.id in carried })
        for (buds in old.registry.devices().filter { it.kind == DeviceKind.EARBUDS }) registry.put(buds)
        keys.joinedWith(carried.keys)
        return consent
    }

    /**
     * A device that merged this device's garden into another handed it [merged]: follow it there
     * ([GardenKeys.follow]). The device list keeps the members carried over and the earbuds, and
     * takes the new garden's. True if this device is now in the new garden.
     */
    internal fun follow(merged: Merged): Boolean {
        if (!keys.follow(merged)) return false
        val consent = merged.consent
        registry.keepOnly { it.id == selfId || (!it.removed && (it.kind == DeviceKind.EARBUDS || it.id in consent.members || it.id == consent.by)) }
        registry.merge(merged.gift.records)
        return true
    }

    internal fun removal(why: String?): Map<String, String> =
        mapOf(Removal.UP_TO to keys.current.generation.toString()) + (why?.let { mapOf(Removal.WHY to it) } ?: emptyMap())

    /**
     * [record] as this device describes itself: with its public identity key among its details,
     * and saying it signs its changes ([SIGNS]).
     */
    internal fun withIdentity(record: DeviceRecord): DeviceRecord =
        record.copy(details = record.details + (Identity.DETAIL to identity.publicKey), features = record.features + SIGNS + ADMITS)

    /**
     * Everything needed to open the garden again, as text. Holds the keys: store it privately.
     * `key` is always the current key, so an older version that reads the file still finds one.
     */
    fun save(): String {
        val saved = keys.saved()
        return json.encodeToString(Saved(VERSION, key.export().toBase64Url(), selfId, registry.snapshot(), saved.gardenId, identity.export(), saved.keys, saved.joiners, saved.proofs))
    }

    /**
     * What [save] adds to what an older version saved, on its own, for a file beside the garden
     * file. An older version that rewrites the garden file keeps only what it knows; given this
     * too, [load] still finds this device's identity and the garden's keys.
     */
    fun saveKeys(): String {
        val saved = keys.saved()
        return json.encodeToString(SavedKeys(selfId, saved.gardenId, identity.export(), saved.keys, saved.joiners, saved.proofs))
    }

    @Serializable
    private data class SavedKeys(
        val selfId: String,
        val garden: String? = null,
        val identity: String,
        val keys: List<SavedKey>,
        val joiners: Map<String, String> = emptyMap(),
        // Since proofs of admission (1.0.0-beta.4).
        val proofs: KeptProofs? = null,
    )

    @Serializable
    private data class Saved(
        val v: Int,
        val key: String,
        val selfId: String,
        @Serializable(with = ReadableRecords::class) val records: List<DeviceRecord>,
        // Since keys could change; a file from before has none of these.
        val garden: String? = null,
        val identity: String? = null,
        val keys: List<SavedKey>? = null,
        val joiners: Map<String, String>? = null,
        val proofs: KeptProofs? = null,
    )

    companion object {
        /**
         * The feature of a device whose changes to the device list are signed (1.0.0-beta.3 and
         * later). Once every phone, Mac and PC has it, the garden moves to a key no older version
         * ever put in an invite (see [GardenKeys.needsNew]).
         */
        const val SIGNS = "signs"

        /**
         * The feature of a device that makes and checks proofs of admission (1.0.0-beta.4 and
         * later, see [AdmissionProof]). Once every member has it, a device none of them can show
         * was let in is refused everywhere ([GardenKeys.strict]).
         */
        const val ADMITS = "admits"

        private const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * The first device makes the garden. Its key was never in an older version's invite, and
         * lists the device as its one member (1.0.0-beta.4): every other comes in with a proof.
         */
        fun start(self: DeviceRecord): Garden {
            val identity = Identity.create()
            val key = GardenKey.create()
            val members = sortedMapOf(self.id to identity.publicKey)
            val unsigned = KeyEntry(0, key, self.id, members, null)
            val signature = identity.sign(GardenKeys.signed(key.id, unsigned.public(key.id))).toBase64Url()
            return create(self, emptyList(), KeyEntry(0, key, self.id, members, signature, sealed = true), gardenId = key.id, identity = identity)
        }

        /**
         * A device that scanned an [Invite] is in the garden from that moment: it holds the key.
         * Which key that is, and the garden's name, it learns when it first links.
         */
        fun join(invite: Invite, self: DeviceRecord): Garden =
            create(self, emptyList(), KeyEntry(0, invite.gardenKey(), null, null, null, confirmed = false), gardenId = null)

        /** A device handed the garden's first key some other way (see [Join]). */
        fun open(key: GardenKey, self: DeviceRecord, known: Collection<DeviceRecord> = emptyList()): Garden =
            create(self, known, KeyEntry(0, key, null, null, null), gardenId = null)

        /**
         * A device let in by a member that said which key it gave and the garden's name (see
         * [Join]), with the identity it proved to it, and its [proof] of admission if it made one.
         */
        internal fun welcomed(
            self: DeviceRecord,
            known: Collection<DeviceRecord>,
            entry: KeyEntry,
            gardenId: String?,
            identity: Identity = Identity.create(),
            proof: AdmissionProof? = null,
        ): Garden = create(self, known, entry, gardenId, identity).also { garden ->
            garden.keys.joinedWith(known.map { it.id })
            proof?.let { garden.keys.own(it) }
        }

        private fun create(self: DeviceRecord, known: Collection<DeviceRecord>, entry: KeyEntry, gardenId: String?, identity: Identity = Identity.create()): Garden {
            val registry = Registry(self.id, identity)
            // From the member that let this device in, which it trusts as it trusts the key.
            registry.restore(known)
            val keys = GardenKeys(registry, self.id, identity, gardenId, listOf(entry), emptyMap(), provisional = gardenId == null && !entry.confirmed)
            return Garden(self.id, registry, keys).also { it.describe(self) }
        }

        /**
         * Opens what [save] wrote, or null if it isn't a garden this version understands.
         * [keyFile] is what [saveKeys] wrote, if there is such a file: used when the garden file
         * was last written by an older version.
         */
        fun load(text: String, keyFile: String? = null): Garden? = runCatching {
            val saved = json.decodeFromString<Saved>(text)
            if (saved.v != VERSION) return null
            val current = GardenKey(saved.key.base64UrlToBytes())
            val beside = keyFile?.let { runCatching { json.decodeFromString<SavedKeys>(it) }.getOrNull() }?.takeIf { it.selfId == saved.selfId }
            val identity = (saved.identity ?: beside?.identity)?.let(Identity::load) ?: Identity.create()
            val registry = Registry(saved.selfId, identity)
            registry.restore(saved.records)
            val savedKeys = saved.keys ?: beside?.keys
            // The keys up to the one in use; a garden saved before keys could change is on its first.
            val entries = savedKeys?.mapNotNull { it.entry() }
                ?.let { all -> all.take(all.indexOfLast { it.key == current } + 1) }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf(KeyEntry(0, current, null, null, null))
            val gardenId = saved.garden ?: beside?.garden
            val provisional = gardenId == null && !entries.first().confirmed
            val joiners = saved.joiners ?: beside?.joiners.orEmpty()
            val proofs = saved.proofs ?: beside?.proofs ?: KeptProofs()
            val keys = GardenKeys(registry, saved.selfId, identity, gardenId, entries, joiners, provisional, proofs)
            val garden = Garden(saved.selfId, registry, keys)
            // Opened by this version for the first time: this device has only now made its identity,
            // or signs its own record, and the removals and earbuds no member signed, only now.
            garden.self?.let { if (it.details[Identity.DETAIL] != identity.publicKey || it.sig == null || SIGNS !in it.features || ADMITS !in it.features) garden.describe(it) }
            registry.signUnsigned()
            // Removals for want of proof that this device can see were wrong (made by a version
            // that lost track of who let whom in) go.
            keys.withdrawWrongKicks()
            garden
        }.getOrNull()
    }
}
