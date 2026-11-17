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
) {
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
 * later change to a record wins (ties go to the larger device id, so both pick the same one).
 * "When" is not the wall clock but a counter that only moves forward and jumps past any time it
 * sees, so a member whose clock is wrong can't make its changes lose, or win forever.
 *
 * Taking a phone or a Mac out is final for that id: its removal beats any other change to its
 * record, whenever each was made, so a device that was away when it was removed can't put itself
 * back by describing itself again. It finds out when it next links, and leaves; to come back it
 * joins afresh, as a new device. Earbuds are different: they can be added again.
 */
class Registry(private val selfId: String) {
    private val records = HashMap<String, DeviceRecord>()
    private var clock = 0L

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
        val stamped = record.tidied().copy(updatedAt = tick(), updatedBy = selfId, removed = false)
        records[record.id] = stamped
        return stamped
    }

    /** Takes a device out of the garden, as this member. */
    @Synchronized
    fun remove(id: String): DeviceRecord? {
        val old = records[id] ?: return null
        // Keep only what identifies it: its details may hold keys.
        val gone = DeviceRecord(id = old.id, kind = old.kind, name = old.name, updatedAt = tick(), updatedBy = selfId, removed = true)
        records[id] = gone
        return gone
    }

    /** Takes in another member's records. Returns the ones that changed here. */
    @Synchronized
    fun merge(theirs: Collection<DeviceRecord>): List<DeviceRecord> {
        val changed = ArrayList<DeviceRecord>()
        for (record in theirs) {
            if (!record.wellFormed()) continue
            clock = maxOf(clock, record.updatedAt)
            val mine = records[record.id]
            if (mine == null || newer(record, mine)) {
                records[record.id] = record
                changed += record
            }
        }
        return changed
    }

    /** The same on two members exactly when their lists are the same. */
    @Synchronized
    fun digest(): String = Crypto.sha256(encode().toByteArray(Charsets.UTF_8)).toHex()

    @Synchronized
    fun encode(): String = json.encodeToString(snapshot())

    private fun newer(a: DeviceRecord, b: DeviceRecord): Boolean {
        if (a.removed != b.removed && a.kind != DeviceKind.EARBUDS) return a.removed
        return a.updatedAt > b.updatedAt || (a.updatedAt == b.updatedAt && a.updatedBy > b.updatedBy)
    }

    private fun tick(): Long {
        clock = maxOf(clock + 1, System.currentTimeMillis())
        return clock
    }

    companion object {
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

    /** [record] as this device describes itself: with its public identity key among its details. */
    internal fun withIdentity(record: DeviceRecord): DeviceRecord = record.copy(details = record.details + (Identity.DETAIL to identity.publicKey))

    /**
     * Everything needed to open the garden again, as text. Holds the keys: store it privately.
     * `key` is always the current key, so an older version that reads the file still finds one.
     */
    fun save(): String {
        val (gardenId, saved, joiners) = keys.saved()
        return json.encodeToString(Saved(VERSION, key.export().toBase64Url(), selfId, registry.snapshot(), gardenId, identity.export(), saved, joiners))
    }

    /**
     * What [save] adds to what an older version saved, on its own, for a file beside the garden
     * file. An older version that rewrites the garden file keeps only what it knows; given this
     * too, [load] still finds this device's identity and the garden's keys.
     */
    fun saveKeys(): String {
        val (gardenId, saved, joiners) = keys.saved()
        return json.encodeToString(SavedKeys(selfId, gardenId, identity.export(), saved, joiners))
    }

    @Serializable
    private data class SavedKeys(
        val selfId: String,
        val garden: String? = null,
        val identity: String,
        val keys: List<SavedKey>,
        val joiners: Map<String, String> = emptyMap(),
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
    )

    companion object {
        private const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true }

        /** The first device makes the garden. */
        fun start(self: DeviceRecord): Garden = open(GardenKey.create(), self)

        /**
         * A device that scanned an [Invite] is in the garden from that moment: it holds the key.
         * Which key that is, and the garden's name, it learns when it first links.
         */
        fun join(invite: Invite, self: DeviceRecord): Garden =
            create(self, emptyList(), KeyEntry(0, invite.gardenKey(), null, null, null, confirmed = false), gardenId = null)

        /** A device handed the garden's first key some other way (see [Join]). */
        fun open(key: GardenKey, self: DeviceRecord, known: Collection<DeviceRecord> = emptyList()): Garden =
            create(self, known, KeyEntry(0, key, null, null, null), gardenId = null)

        /** A device let in by a member that said which key it gave and the garden's name (see [Join]). */
        internal fun welcomed(self: DeviceRecord, known: Collection<DeviceRecord>, entry: KeyEntry, gardenId: String?): Garden =
            create(self, known, entry, gardenId)

        private fun create(self: DeviceRecord, known: Collection<DeviceRecord>, entry: KeyEntry, gardenId: String?): Garden {
            val registry = Registry(self.id)
            registry.merge(known)
            val keys = GardenKeys(registry, self.id, Identity.create(), gardenId, listOf(entry), emptyMap(), provisional = gardenId == null && !entry.confirmed)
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
            val registry = Registry(saved.selfId)
            registry.merge(saved.records)
            val current = GardenKey(saved.key.base64UrlToBytes())
            val beside = keyFile?.let { runCatching { json.decodeFromString<SavedKeys>(it) }.getOrNull() }?.takeIf { it.selfId == saved.selfId }
            val savedKeys = saved.keys ?: beside?.keys
            // The keys up to the one in use; a garden saved before keys could change is on its first.
            val entries = savedKeys?.mapNotNull { it.entry() }
                ?.let { all -> all.take(all.indexOfLast { it.key == current } + 1) }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf(KeyEntry(0, current, null, null, null))
            val identity = (saved.identity ?: beside?.identity)?.let(Identity::load) ?: Identity.create()
            val gardenId = saved.garden ?: beside?.garden
            val provisional = gardenId == null && !entries.first().confirmed
            val joiners = saved.joiners ?: beside?.joiners.orEmpty()
            val keys = GardenKeys(registry, saved.selfId, identity, gardenId, entries, joiners, provisional)
            val garden = Garden(saved.selfId, registry, keys)
            // Opened by this version for the first time: this device has only now made its identity.
            garden.self?.let { if (it.details[Identity.DETAIL] != identity.publicKey) garden.describe(it) }
            garden
        }.getOrNull()
    }
}
