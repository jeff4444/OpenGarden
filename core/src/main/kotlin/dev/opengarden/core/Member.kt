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

import java.io.Closeable
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * One device's whole part in its garden, for as long as the app runs: it keeps the garden on
 * disk, runs the [Node] that links to other members, has the platform find them on the network,
 * and says what there is to show whenever that changes. The phone app and the Mac app each hold
 * one, and differ only in the [Platform] they give it.
 */
class Member(private val platform: Platform, private val changed: (State) -> Unit = {}) : Closeable {

    /** What only the platform can supply. */
    interface Platform {
        /** A folder only this app can read, and that is never backed up or synced: it holds the key. */
        val folder: File

        /** How this device describes itself now. [joined] is when it joined, to keep in its details. */
        fun describe(id: String, joined: Long): DeviceRecord

        /** Whether the person has let this app talk to devices on the local network. */
        fun mayUseNetwork(): Boolean = true

        /** This device's addresses on local networks, the best first. */
        fun addresses(): List<String> = localAddresses()

        /**
         * Starts announcing this device on the network and listening for other members of the
         * garden, calling [found] for each. Null if the platform has no way to.
         */
        fun discover(gardenId: String, selfId: String, port: Int, found: (deviceId: String, hosts: List<String>, port: Int) -> Unit): Discovery?
    }

    interface Discovery : Closeable {
        /** Members heard so far and where they were, for trying again after a link drops. */
        fun known(): Map<String, Pair<List<String>, Int>>
    }

    /** What the screens need to know, as it changes. */
    data class State(
        /** Null until the saved garden has been read; then whether this device is in one. */
        val inGarden: Boolean? = null,
        val selfId: String = "",
        val devices: List<DeviceRecord> = emptyList(),
        /** Members this device is linked to right now. */
        val linked: Set<String> = emptySet(),
        /** When each member was last linked, by this device's clock. */
        val lastHere: Map<String, Long> = emptyMap(),
        /**
         * Names the garden key in use. It changes when the garden moves to a new key, and then
         * the beacons made with the old one ([beacon], [beacons]) are no longer heard: make them again.
         */
        val keyId: String = "",
        /**
         * Phones, Macs and PCs whose app is too old to move to a new key. While any is in the
         * garden it keeps its first key, so a device taken out could still link by posing as one
         * of these: updating them (or taking them out) shuts it out.
         */
        val outdated: Set<String> = emptySet(),
        /**
         * How this device's link with each other phone, Mac and PC stands, and why it isn't
         * linked when it isn't: for "Pixel 6a isn't connected: can't reach it".
         */
        val health: Map<String, LinkHealth> = emptyMap(),
    ) {
        val self: DeviceRecord? get() = devices.firstOrNull { it.id == selfId }
    }

    /**
     * Something built on the garden: the shared clipboard, hand-off, whatever comes next. It has a
     * channel of its own on every link, and hears when members come and go. All its calls arrive
     * one at a time on one thread, in the order things happened.
     */
    interface Feature {
        /** Its channel on the garden's links (see docs/PROTOCOL.md). */
        val channel: Int

        /** This device has just been linked to [member]: say whatever a new link needs to hear. */
        fun linked(member: String) {}

        fun unlinked(member: String) {}

        /** The list of devices in the garden changed. */
        fun devicesChanged() {}

        /** [member] sent this on the feature's channel. */
        fun received(member: String, body: ByteArray)
    }

    /**
     * What every device tells the person about the garden itself, as it happens (see [listen]).
     * Called on the features' thread; be quick.
     */
    interface Notices {
        /**
         * [device] ([name]) joined the garden, let in by [by] ([byName], if this device knows it)
         * as [how] says ([AdmissionProof]). Said once per device, of devices that join while this
         * one is in the garden, and not of those this device let in itself.
         */
        fun joined(device: String, name: String, by: String, byName: String?, how: String) {}

        /** [device] isn't in the garden any more. */
        fun left(device: String) {}

        /** This device took [device] ([name]) out: it couldn't show it was let in ([why], one of [Removal]'s). */
        fun turnedAway(device: String, name: String, why: String) {}

        /**
         * This device's garden was merged into another by [by] ([byName]) and it followed: it is
         * now with [others], the new garden's devices that weren't in its own.
         */
        fun followed(by: String, byName: String?, others: List<String>) {}
    }

    private val noticeListeners = java.util.concurrent.CopyOnWriteArrayList<Notices>()
    // Raised before anyone listened (the app's screens start after the garden): told to the first that does.
    private val untold = ArrayList<(Notices) -> Unit>()

    /**
     * Tells [notices] what happens to the garden from now on, until the returned [Closeable] is
     * closed; the first to listen also hears what happened before it did.
     */
    fun listen(notices: Notices): Closeable {
        val earlier = synchronized(untold) {
            noticeListeners += notices
            untold.toList().also { untold.clear() }
        }
        for (block in earlier) featureTurn.execute { runCatching { block(notices) } }
        return Closeable { noticeListeners -= notices }
    }

    private fun notice(block: (Notices) -> Unit) {
        synchronized(untold) {
            if (noticeListeners.isEmpty()) {
                untold += block
                while (untold.size > UNTOLD_KEPT) untold.removeAt(0)
                return
            }
        }
        for (listener in noticeListeners) featureTurn.execute { runCatching { block(listener) } }
    }

    /** Devices that joined, waiting for their record (and so their name) before they are told of. */
    private val joining = HashMap<String, Pair<AdmissionProof, Long>>()

    /**
     * Tells of the devices in [joining] whose record has arrived, or that have waited
     * [NAME_WAIT_MS] for it: those taken out since are left out.
     */
    private fun tellJoins(garden: Garden) {
        val now = System.currentTimeMillis()
        for ((id, waiting) in joining.entries.toList()) {
            if (garden.registry.removed(id)) {
                joining.remove(id)
                continue
            }
            val record = garden.registry.find(id)
            if (record == null && now - waiting.second < NAME_WAIT_MS) continue
            // Known so far only by its key: a better proof, naming who let it in, is likely on its
            // way (seen on a PC: the notice said "a device on an older version" though the 6a that
            // let the phone in runs this one). Wait for it as long as for a name.
            if (waiting.first.how == AdmissionProof.KEY && now - waiting.second < NAME_WAIT_MS) continue
            joining.remove(id)
            val proof = waiting.first
            val byName = garden.registry.find(proof.by)?.name
            notice { it.joined(id, record?.name ?: "A new device", proof.by, byName, proof.how) }
        }
        if (joining.isNotEmpty()) runCatching { turn.schedule({ runCatching { this.garden?.let(::tellJoins) } }, NAME_WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    /** Earbuds this device is paired with, as its earbuds code knows them. */
    data class Earbuds(val address: String, val name: String, val model: String, val details: Map<String, String> = emptyMap())

    @Volatile
    var state = State()
        private set

    // One thing at a time: every change to the garden happens on this thread.
    private val turn = Executors.newSingleThreadScheduledExecutor { Thread(it, "garden").apply { isDaemon = true } }

    // Features hear about the garden on a thread of their own, so a slow one can't hold it up.
    private val featureTurn = Executors.newSingleThreadExecutor { Thread(it, "garden-features").apply { isDaemon = true } }
    private val features = java.util.concurrent.ConcurrentHashMap<Int, Feature>()

    private val gardenFile = File(platform.folder, "garden.json")
    /** Where members were last heard to be ([Whereabouts]). */
    private val whereFile = File(platform.folder, "garden-where.json")
    private val whereabouts = Whereabouts()
    /** This device's identity and the garden's keys, which an older version would leave out of the garden file. */
    private val keysFile = File(platform.folder, "garden-keys.json")
    private val seenFile = File(platform.folder, "garden-seen.txt")

    @Volatile private var garden: Garden? = null
    @Volatile private var node: Node? = null
    private var discovery: Discovery? = null
    /** The garden name [discovery] looks for: a device that joined by an invite learns the real one on linking. */
    private var discoveryFor: String? = null
    private var rekeyLater: ScheduledFuture<*>? = null

    /**
     * How long a device that didn't make a removal waits before making a new key for it, so the
     * one that made it (if it is about) goes first; the wait is between this and twice this.
     */
    internal var rekeyAfterMs = REKEY_AFTER_MS
    private val lastHere = HashMap<String, Long>()
    /** The links features were last told of. */
    private var linkedBefore: Set<String> = emptySet()
    /** Where the member that let this device in is, until this device has linked to anyone once. */
    private var inviter: Pair<List<String>, Int>? = null
    private var waiting: Join.Waiting? = null

    private val events = object : Node.Events {
        override fun linksChanged(linked: Set<String>) {
            turn.execute {
                // The last word of a node this device closed on leaving its garden.
                if (garden == null) return@execute
                val now = System.currentTimeMillis()
                // Not state.linked: another change may have published the new links already.
                val before = linkedBefore
                linkedBefore = linked
                // Stamp both those here now and those that just left.
                for (id in linked + before) lastHere[id] = now
                for (feature in features.values) {
                    for (id in linked - before) featureTurn.execute { runCatching { feature.linked(id) } }
                    for (id in before - linked) featureTurn.execute { runCatching { feature.unlinked(id) } }
                }
                if (linked.isNotEmpty()) inviter = null
                // One member a line: its id, a space, when it was last here.
                runCatching { seenFile.writeText(lastHere.entries.joinToString("\n") { "${it.key} ${it.value}" }) }
                publish()
            }
        }

        override fun received(from: String, channel: Int, body: ByteArray) {
            val feature = features[channel] ?: return
            // Waits for the feature, so a member sending faster than this device can take it in is slowed down.
            runCatching { featureTurn.submit { feature.received(from, body) }.get() }
        }

        override fun devicesChanged(changed: List<DeviceRecord>) {
            turn.execute {
                val garden = garden ?: return@execute
                // Another device may have taken this one out of the garden.
                if (garden.registry.removed(garden.selfId)) forget() else {
                    withdrawWrongKicks(garden)
                    keepIdentity(garden)
                    // The maker of the key in use may have been taken out: an older key is in use now.
                    if (garden.keys.current.id != state.keyId) node?.rekeyed()
                    save()
                    publish()
                    for (feature in features.values) featureTurn.execute { runCatching { feature.devicesChanged() } }
                    rekeyIfNeeded()
                    checkProofs()
                    for (record in changed) if (record.removed && record.kind != DeviceKind.EARBUDS) notice { it.left(record.id) }
                    tellJoins(garden)
                }
            }
        }

        override fun joined(proofs: List<AdmissionProof>) {
            turn.execute {
                val garden = garden ?: return@execute
                val now = System.currentTimeMillis()
                // Devices that join while this one is in the garden: not those already there when it
                // joined, nor those it hears of only long after.
                val before = garden.keys.joinedWith()
                for (proof in proofs) {
                    if (proof.device == garden.selfId || proof.by == garden.selfId || proof.device in before) continue
                    if (now - proof.at > Registry.AHEAD_MS) continue
                    // The device may first be heard of only by holding the newest key (the
                    // "older version" path, [AdmissionProof.KEY]); the member that let it in sends
                    // its real proof a moment later. That one names who let it in: it replaces it.
                    val waiting = joining[proof.device]
                    if (waiting == null) joining[proof.device] = proof to now
                    else if (waiting.first.how == AdmissionProof.KEY && proof.how != AdmissionProof.KEY) joining[proof.device] = proof to waiting.second
                }
                tellJoins(garden)
            }
        }

        override fun followed(consent: MergeConsent, byName: String?, others: List<String>) {
            notice { it.followed(consent.by, byName, others) }
        }

        override fun better(proofs: List<AdmissionProof>) {
            turn.execute {
                val garden = garden ?: return@execute
                // A notice still waiting, made from the weak proof: it says who really let it in.
                for (proof in proofs) {
                    val waiting = joining[proof.device] ?: continue
                    if (waiting.first.how == AdmissionProof.KEY) joining[proof.device] = proof to waiting.second
                }
                tellJoins(garden)
            }
        }

        override fun forged(proofs: List<AdmissionProof>) {
            turn.execute {
                val garden = garden ?: return@execute
                // Unless a key or another proof shows it is a member after all, or it was once.
                val members = garden.keys.members()
                if (members.size <= 1) return@execute
                val out = proofs.map { it.device }.distinct()
                    .filter { it !in members && it != garden.selfId && !garden.registry.removed(it) && !garden.keys.knownOnce(it) }
                if (out.isNotEmpty()) turnAway(garden, out, Removal.FORGED)
            }
        }

        override fun keysChanged() {
            turn.execute {
                val garden = garden ?: return@execute
                withdrawWrongKicks(garden)
                save()
                // A device that joined by an invite has just learnt the garden's real name.
                if (discovery != null && discoveryFor != garden.id) {
                    discovery?.close()
                    discovery = null
                    discover(garden)
                }
                // A newer key, or a member known since: devices that couldn't be linked to may be now.
                if (garden.keys.current.id != state.keyId || garden.keys.members().keys != knownBefore) reach()
                knownBefore = garden.keys.members().keys
                publish()
                rekeyIfNeeded()
                checkProofs()
            }
        }

        override fun healthChanged() {
            turn.execute { if (garden != null) publish() }
        }

        override fun whereaboutsChanged() {
            turn.execute {
                if (garden == null) return@execute
                write(whereFile, whereabouts.encode())
                // A member this device isn't linked to may have been heard of: call it.
                reach()
            }
        }
    }

    /** The members the garden's keys knew of when they last changed. */
    private var knownBefore: Set<String> = emptySet()

    init {
        turn.execute {
            platform.folder.mkdirs()
            runCatching {
                seenFile.readLines().forEach { line ->
                    val (id, at) = line.split(' ')
                    lastHere[id] = at.toLong()
                }
            }
            val saved = runCatching { gardenFile.readText() }.getOrNull()?.let { Garden.load(it, runCatching { keysFile.readText() }.getOrNull()) }
            runCatching { whereabouts.restore(whereFile.readText()) }
            if (saved != null) {
                garden = saved
                refreshSelf(saved)
                save()
                open(saved)
                rekeyIfNeeded()
            }
            publish()
        }
        // Every so often: links that dropped while the other member is still there are made again
        // from here, members show each other what they know again, and devices nobody can show
        // were let in are taken out.
        tickLater(FIRST_TICK_MS)
    }

    /** How often [tick] runs; tests make it quicker. */
    internal var retryEveryMs = RETRY_EVERY_MS

    /** How long a device no one here knows has to show it was let in ([Node]); tests make it quicker. */
    @Volatile internal var probationMs = Node.PROBATION_MS

    /**
     * How long a phone, Mac or PC may be in the device list without any member showing it was let
     * in, once every member makes proofs ([GardenKeys.strict]), before this device takes it out.
     */
    internal var unprovenAfterMs = UNPROVEN_AFTER_MS

    private fun tickLater(after: Long) {
        runCatching { turn.schedule({ runCatching { tick() }; tickLater(retryEveryMs) }, after, TimeUnit.MILLISECONDS) }
    }

    private fun tick() {
        reach()
        node?.reconcile()
        checkProofs()
    }

    /**
     * Drops removals made for want of proof of devices this one can vouch for ([GardenKeys.withdrawWrongKicks]),
     * and asks the members for those devices' records again.
     */
    private fun withdrawWrongKicks(garden: Garden) {
        if (garden.keys.withdrawWrongKicks().isEmpty()) return
        save()
        node?.reconcile()
    }

    /** Since when each device in the list that no member has shown was let in has been so, by this device's clock. */
    private val unproven = HashMap<String, Long>()

    /**
     * Takes out the phones, Macs and PCs in the device list that no member can show were let in:
     * on no key's list, with no proof of admission (see [AdmissionProof]). Only once every member
     * makes proofs, only after [unprovenAfterMs], and only once a member has shown this device what
     * it knows since, so a device's proof still on its way, or one this device just hasn't heard,
     * isn't taken for a missing one.
     */
    private fun checkProofs() {
        val garden = garden ?: return
        val node = node ?: return
        if (!garden.keys.strict()) {
            unproven.clear()
            return
        }
        val members = garden.keys.members()
        // A device that can vouch for nobody but itself has lost track, and concludes nothing.
        if (members.size <= 1) {
            unproven.clear()
            return
        }
        val now = System.currentTimeMillis()
        // Never a device this one has known as a member: if its proof can't be seen here now, this
        // device lost track of it, not the other way round.
        val unknown = garden.registry.devices()
            .filter { it.kind != DeviceKind.EARBUDS && it.id != garden.selfId && it.id !in members && !garden.keys.knownOnce(it.id) }
            .map { it.id }.toSet()
        unproven.keys.retainAll(unknown)
        for (id in unknown) {
            if (id !in unproven) {
                unproven[id] = now
                runCatching { turn.schedule({ runCatching { checkProofs() } }, unprovenAfterMs + 50, TimeUnit.MILLISECONDS) }
            }
        }
        val due = unproven.filter { (_, since) -> now - since >= unprovenAfterMs && node.heardProofs > since }.keys
        if (due.isNotEmpty()) turnAway(garden, due.toList(), Removal.UNPROVEN)
    }

    /**
     * Takes out devices that couldn't show they were let in ([why]): every member hears of it, the
     * one each reached included, and drops it too; and the next key leaves them out.
     */
    private fun turnAway(garden: Garden, ids: List<String>, why: String) {
        val gone = ids.mapNotNull { id ->
            val record = garden.registry.find(id)
            garden.keys.mayHold(id)
            garden.registry.refuse(id, record?.kind ?: DeviceKind.PHONE, record?.name ?: "", garden.removal(why))
                ?.also { notice { n -> n.turnedAway(id, record?.name ?: "", why) } }
        }
        unproven.keys.removeAll(ids.toSet())
        if (gone.isEmpty()) return
        save()
        node?.announce(gone)
        node?.prune()
        if (garden.keys.current.id != state.keyId) node?.rekeyed()
        rekeyIfNeeded()
        publish()
        for (feature in features.values) featureTurn.execute { runCatching { feature.devicesChanged() } }
    }

    /** Makes a new garden with this device as its first. */
    fun start() = inTurn {
        if (garden != null) return@inTurn
        stopWaiting()
        become(Garden.start(platform.describe(Registry.newDeviceId(), joined = System.currentTimeMillis())), from = null)
    }

    /**
     * Joins the garden of a scanned invite. The device is a member from here on; linking follows.
     * An `OG2.` code is a one-time key: the member showing it hands the garden over (throws
     * [java.io.IOException] if it can't be reached or the code isn't good any more). An `OG1.`
     * code, from an older device, holds the garden key itself.
     */
    fun join(invite: Invite) = inTurn {
        if (garden != null) return@inTurn
        stopWaiting()
        val self = platform.describe(Registry.newDeviceId(), joined = System.currentTimeMillis())
        if (invite.oneTime) {
            val joined = Join.accept(invite, self, Identity.create())
            become(joined.garden, from = listOf(joined.memberHost) to joined.memberPort)
        } else {
            become(Garden.join(invite, self), from = invite.hosts to invite.port)
        }
    }

    /**
     * For a device that joins by showing a code (a Mac): starts waiting to be let in and returns
     * the code to show. When a member scans it this device becomes a member, and [changed] says
     * so. Asking again makes a new code and the old one stops working.
     */
    fun request(): String = inTurn {
        check(garden == null) { "already in a garden" }
        stopWaiting()
        val waiting = Join.wait(platform.describe(Registry.newDeviceId(), joined = System.currentTimeMillis()), platform.addresses())
        this.waiting = waiting
        thread(name = "garden-waiting", isDaemon = true) {
            val joined = runCatching { waiting.await() }.getOrNull() ?: return@thread
            turn.execute {
                if (this.waiting === waiting && garden == null) {
                    this.waiting = null
                    become(joined.garden, from = listOf(joined.memberHost) to joined.memberPort)
                }
            }
        }
        waiting.request.encode()
    }

    /** Stops waiting to be let in; the code shown stops working. */
    fun stopRequest() = inTurn { stopWaiting() }

    /**
     * For a device already in a garden that scanned another's code ([invite], an `OG2.` code):
     * that garden's devices, so its person can say whether to merge the two, and whether it is
     * this device's own garden after all ([Join.Preview.gardenId]). Nothing changes; the code stays
     * good. Throws [java.io.IOException] if the member can't be reached or the code isn't good.
     */
    fun peek(invite: Invite): Join.Preview {
        val self = inTurn { garden?.self } ?: error("not in a garden")
        return Join.peek(invite, self)
    }

    /** The name of the garden this device is in, or null; for telling whether a code is its own garden's. */
    val gardenId: String? get() = garden?.id

    /**
     * The person said yes to "Merge your two gardens?" for [invite]: this device joins that garden
     * as itself (its id and identity), and carries its own garden over: every member, let in with
     * a proof it signs, follows when it next links to a device that has merged; the earbuds come
     * along; the old garden is retired (see [MergeConsent]). Throws [java.io.IOException] if the
     * member showing the code can't be reached, and [IllegalStateException] for a code of this
     * device's own garden, or of one merged into it before.
     */
    fun merge(invite: Invite) = inTurn {
        val old = checkNotNull(garden) { "not in a garden" }
        val self = checkNotNull(old.self) { "no record of this device" }
        stopWaiting()
        val joined = Join.accept(invite, self, old.identity)
        mergeInto(old, joined)
    }

    /**
     * For a computer already in a garden whose person chose to merge it with another: the code to
     * show a phone of that garden, as [request] makes for a device in none. When the phone lets it
     * in, this device merges its garden into the phone's ([merge]). Asking again makes a new code.
     */
    fun requestMerge(): String = inTurn {
        val old = checkNotNull(garden) { "not in a garden" }
        val self = checkNotNull(old.self) { "no record of this device" }
        stopWaiting()
        val waiting = Join.wait(self.copy(details = emptyMap(), features = emptySet()), platform.addresses(), old.identity)
        this.waiting = waiting
        thread(name = "garden-merging", isDaemon = true) {
            val joined = runCatching { waiting.await() }.getOrNull() ?: return@thread
            turn.execute {
                if (this.waiting === waiting && garden === old) {
                    this.waiting = null
                    runCatching { mergeInto(old, joined) }
                }
            }
        }
        waiting.request.encode()
    }

    /** This device was let into [joined]'s garden, carrying [old] over: it moves there, and calls [old]'s members to follow. */
    private fun mergeInto(old: Garden, joined: Join.Joined) {
        val fresh = joined.garden
        check(fresh.id != old.id) { "that code is of this device's own garden" }
        check(fresh.id !in old.keys.retired()) { "that garden was merged into this one" }
        fresh.absorb(old)
        // The old garden's node and finding go; the new one's take their place. Where members were
        // heard to be stays: the old garden's are called there, to follow.
        hosting?.close()
        hosting = null
        rekeyLater?.cancel(false)
        rekeyLater = null
        discovery?.close()
        discovery = null
        node?.close()
        node = null
        for (feature in features.values) for (id in linkedBefore) featureTurn.execute { runCatching { feature.unlinked(id) } }
        linkedBefore = emptySet()
        garden = fresh
        inviter = listOf(joined.memberHost) to joined.memberPort
        save()
        open(fresh)
        publish()
        reach()
        for (feature in features.values) featureTurn.execute { runCatching { feature.devicesChanged() } }
    }

    /** Lets in a device whose join request was scanned. Throws if it can't be reached. */
    fun admit(request: JoinRequest): DeviceRecord = inTurn {
        val garden = checkNotNull(garden) { "not in a garden" }
        val node = checkNotNull(node)
        val record = Join.admit(request, garden, node.port)
        // It was just here, even if the link proper takes a moment more.
        lastHere[record.id] = System.currentTimeMillis()
        save()
        // Its proof first, so the others know it when its record arrives.
        node.announceProofs()
        node.announce(listOf(record))
        publish()
        record
    }

    /**
     * Takes another device out of the garden. It hears so if it is linked, and its link ends; and
     * for a phone, a Mac or a PC the garden moves to a new key it doesn't have, so that it can't
     * link again even if it kept the old one (see [GardenKeys]).
     */
    fun remove(id: String) = inTurn {
        val garden = garden ?: return@inTurn
        if (garden.registry.removed(id)) return@inTurn
        val gone = garden.remove(id) ?: return@inTurn
        notice { it.left(id) }
        save()
        node?.announce(listOf(gone))
        node?.prune()
        if (garden.keys.current.id != state.keyId) node?.rekeyed()
        rekeyIfNeeded()
        publish()
        for (feature in features.values) featureTurn.execute { runCatching { feature.devicesChanged() } }
    }

    /** Takes this device out of its garden and forgets the garden. */
    fun leave() = inTurn {
        val garden = garden ?: return@inTurn
        garden.remove(garden.selfId)?.let { gone ->
            node?.announce(listOf(gone))
            Thread.sleep(300) // let the goodbye leave before the links close
        }
        forget()
    }

    /**
     * The code another device scans to join, or null if this device has no address to give. It
     * holds a key made for it alone, never the garden key ([Join.Hosting]): one device may join
     * with it, while it is asked for (the screen showing it asks every few seconds) and for
     * [Join.KEPT_MS] after. Asked for again while it is good, it is the same code.
     */
    fun invite(): String? = inTurn {
        val garden = garden ?: return@inTurn null
        if (garden.self == null) return@inTurn null
        val port = node?.port?.takeIf { it != 0 } ?: return@inTurn null
        val hosts = platform.addresses().ifEmpty { return@inTurn null }
        hosting?.takeIf { it.open && it.hosts == hosts }?.let {
            it.keep()
            return@inTurn it.code
        }
        hosting?.close()
        Join.host(garden, port, hosts) { device, proof -> turn.execute { joinedHere(garden, device, proof) } }.also { hosting = it }.code
    }

    /** The code [invite] made, from an older version: the garden key itself. For tests that must reach the node directly. */
    internal fun inviteWithKey(): String? = inTurn {
        val garden = garden ?: return@inTurn null
        val self = garden.self ?: return@inTurn null
        val port = node?.port?.takeIf { it != 0 } ?: return@inTurn null
        Invite.create(garden.key, self, platform.addresses().ifEmpty { return@inTurn null }, port).encode()
    }

    /** Where this device's garden node listens; 0 before it does. */
    val nodePort: Int get() = node?.port ?: 0

    /** The invite being shown now, if any. */
    private var hosting: Join.Hosting? = null

    /** [device] joined through this device's invite: it goes in the list, as one let in by a scanned request, with its [proof]. */
    private fun joinedHere(garden: Garden, device: DeviceRecord, proof: AdmissionProof?) {
        if (this.garden !== garden) return
        proof?.let(garden.keys::keep)
        val record = garden.registry.put(device)
        lastHere[record.id] = System.currentTimeMillis()
        save()
        node?.announceProofs()
        node?.announce(listOf(record))
        publish()
    }

    /** The platform knows these earbuds: put them in the garden, or update how they're described. */
    fun earbuds(known: List<Earbuds>) {
        turn.execute {
            val garden = garden ?: return@execute
            val changed = known.mapNotNull { buds ->
                val old = garden.registry.find(buds.address)
                // A detail once known is kept: a description made before everything was read (a
                // key the earbuds code hasn't loaded yet) says less, not something different.
                val details = old?.details.orEmpty() + buds.details
                val described = old != null && old.name == DeviceText.clean(buds.name, DeviceText.NAME) && old.model == DeviceText.clean(buds.model, DeviceText.OTHER) && old.details == details
                // Once another member has described them better (a model, say), don't overwrite with less.
                if (described || (old != null && buds.model.isEmpty() && old.model.isNotEmpty())) return@mapNotNull null
                garden.registry.put(
                    DeviceRecord(id = buds.address, kind = DeviceKind.EARBUDS, name = buds.name, model = buds.model, bluetoothAddress = buds.address, details = details),
                )
            }
            if (changed.isEmpty()) return@execute
            save()
            node?.announce(changed)
            publish()
        }
    }

    /** Adds a feature. Members already linked are announced to it as if they had just linked. */
    fun add(feature: Feature) {
        features[feature.channel] = feature
        turn.execute { for (id in state.linked) featureTurn.execute { runCatching { feature.linked(id) } } }
    }

    /** Sends a feature's message to one member. False if this device isn't linked to it. */
    fun send(to: String, channel: Int, body: ByteArray): Boolean = node?.send(to, channel, body) ?: false

    /**
     * This device's address on its link to [member], as text ("192.168.1.20"), or null if it isn't
     * linked. A link-local IPv6 address comes without its zone, which means nothing to the other end.
     */
    fun localAddress(member: String): String? {
        val address = node?.localAddress(member) ?: return null
        if (address.isAnyLocalAddress) return null
        return address.hostAddress?.substringBefore('%')
    }

    /** This device's addresses on local networks, the best first, as the platform knows them. */
    fun addresses(): List<String> = runCatching { platform.addresses() }.getOrDefault(emptyList())

    /** Sends a feature's message to every linked member; returns who it went to. */
    fun sendAll(channel: Int, body: ByteArray): Set<String> = state.linked.filter { send(it, channel, body) }.toSet()

    /** The beacon by which this device says [state] about [earbuds] to members it has no link to; null outside a garden. */
    fun beacon(earbuds: String, state: Beacon.State): java.util.UUID? = garden?.let { Beacon.uuid(it.key, it.selfId, earbuds, state) }

    /** Every beacon another member might broadcast about [earbuds], and what each one means. */
    fun beacons(earbuds: String): Map<java.util.UUID, Pair<String, Beacon.State>> {
        val garden = garden ?: return emptyMap()
        val others = state.devices.filter { it.kind != DeviceKind.EARBUDS && it.id != garden.selfId }.map { it.id }
        return Beacon.table(garden.key, others, earbuds)
    }

    /** Call when the person has just allowed the local network: finding and linking can begin. */
    fun allowed() {
        turn.execute {
            garden?.let(::discover)
            reach()
        }
    }

    override fun close() {
        inTurn {
            rekeyLater?.cancel(false)
            rekeyLater = null
            stopWaiting()
            hosting?.close()
            hosting = null
            discovery?.close()
            discovery = null
            node?.close()
            node = null
        }
        turn.shutdown()
        featureTurn.shutdown()
    }

    private fun become(garden: Garden, from: Pair<List<String>, Int>?) {
        this.garden = garden
        inviter = from
        save()
        open(garden)
        publish()
        reach()
    }

    private fun open(garden: Garden) {
        node = Node(garden, events, probationMs = { probationMs }, whereabouts = whereabouts, addresses = ::addresses).also { it.start(Node.DEFAULT_PORT) }
        discover(garden)
    }

    private fun discover(garden: Garden) {
        val node = node ?: return
        if (discovery != null || !platform.mayUseNetwork()) return
        // By the garden's name, which stays the same when its key changes.
        discoveryFor = garden.id
        discovery = platform.discover(garden.id, garden.selfId, node.port) { id, hosts, port -> node.found(id, hosts, port) }
    }

    /**
     * Moves the garden to a new key if a device the current one was made for has been taken out:
     * at once if the removal was made here, otherwise after a while, if no member has handed over
     * a key by then. Members wait their turn, so two seldom make one at once: the linked members
     * in order of their ids, each [rekeyAfterMs] after the one before, with a little chance on top.
     * Two keys made at once are no harm, only extra work: every device ends on the same one (see
     * [GardenKeys.current]).
     */
    private fun rekeyIfNeeded() {
        val garden = garden ?: return
        val keys = garden.keys
        if (!keys.needsNew() || !keys.mayMakeNew()) return
        if (keys.removedHere()) {
            rekey(garden)
            return
        }
        if (rekeyLater != null) return
        val members = keys.members()
        val place = ((node?.linked().orEmpty() + garden.selfId).filter { it in members }.sorted().indexOf(garden.selfId)).coerceAtLeast(0)
        val wait = rekeyAfterMs * (1 + place) + Random.nextLong(rekeyAfterMs + 1)
        rekeyLater = turn.schedule({
            rekeyLater = null
            if (this.garden === garden && keys.needsNew() && keys.mayMakeNew()) rekey(garden)
        }, wait, TimeUnit.MILLISECONDS)
    }

    private fun rekey(garden: Garden) {
        garden.keys.rotate()
        save()
        node?.rekeyed()
        publish()
    }

    /** This device's record must carry its identity key: a member that let it in may have written one without. */
    private fun keepIdentity(garden: Garden) {
        val self = garden.self ?: return
        if (self.details[Identity.DETAIL] == garden.identity.publicKey) return
        node?.announce(listOf(garden.describe(self)))
    }

    /**
     * Tries every member this device knows the whereabouts of and isn't linked to: where the
     * network's own finding last saw it, and where members linked to it say it is.
     */
    private fun reach() {
        val node = node ?: return
        val garden = garden ?: return
        if (!platform.mayUseNetwork()) return
        inviter?.let { (hosts, port) -> thread(name = "garden-reach", isDaemon = true) { node.connect(hosts, port) } }
        val linked = node.linked()
        val found = discovery?.known().orEmpty()
        for ((id, where) in found) if (id !in linked) node.found(id, where.first, where.second)
        // Only members: a device the garden's keys don't know is never called.
        val members = garden.keys.members()
        for ((id, place) in whereabouts.all()) {
            if (id in linked || id in found || id !in members || garden.registry.removed(id)) continue
            node.found(id, place.hosts, place.port)
        }
    }

    private fun stopWaiting() {
        waiting?.close()
        waiting = null
    }

    private fun forget() {
        rekeyLater?.cancel(false)
        rekeyLater = null
        hosting?.close()
        hosting = null
        discovery?.close()
        discovery = null
        node?.close()
        node = null
        garden = null
        inviter = null
        linkedBefore = emptySet()
        lastHere.clear()
        gardenFile.delete()
        keysFile.delete()
        seenFile.delete()
        whereFile.delete()
        whereabouts.retain(emptySet())
        publish()
    }

    private fun save() {
        val garden = garden ?: return
        // The keys on their own first: an older version given this device would rewrite the garden file without them.
        write(keysFile, garden.saveKeys())
        write(gardenFile, garden.save())
    }

    private fun write(file: File, text: String) {
        runCatching {
            val fresh = File(platform.folder, file.name + ".new")
            fresh.writeText(text)
            // Only the person whose device this is may read it.
            fresh.setReadable(false, false); fresh.setReadable(true, true)
            fresh.setWritable(false, false); fresh.setWritable(true, true)
            // In one step, replacing the old file. (File.renameTo won't replace a file on Windows.)
            java.nio.file.Files.move(
                fresh.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        }
    }

    private fun publish() {
        val garden = garden
        state = if (garden == null) {
            State(inGarden = false)
        } else {
            val node = node
            // A phone, Mac or PC that no member can show was let in isn't shown as one of the
            // garden's: it is on its way out (see checkProofs).
            val strict = garden.keys.strict()
            val members = garden.keys.members()
            val devices = garden.registry.devices().filter { it.kind == DeviceKind.EARBUDS || !strict || it.id in members }
            State(
                true, garden.selfId, devices, node?.linked() ?: emptySet(), HashMap(lastHere),
                keyId = garden.keys.current.id,
                outdated = garden.keys.outdated(),
                health = devices.filter { it.kind != DeviceKind.EARBUDS && it.id != garden.selfId }
                    .associate { it.id to (node?.health(it.id) ?: LinkHealth(LinkHealth.State.NOT_FOUND)) },
            )
        }
        runCatching { changed(state) }
    }

    /** The device's name or system version may have changed since it last described itself. */
    private fun refreshSelf(garden: Garden) {
        val old = garden.self ?: return
        val now = garden.withIdentity(platform.describe(old.id, joined = old.details["joined"]?.toLongOrNull() ?: System.currentTimeMillis()))
        if (old.sig == null || now.tidied().copy(updatedAt = old.updatedAt, updatedBy = old.updatedBy, sig = old.sig) != old) {
            garden.describe(now)
            save()
        }
    }

    private fun <T> inTurn(block: () -> T): T = try {
        turn.submit(Callable(block)).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    companion object {
        private const val RETRY_EVERY_MS = 30_000L
        private const val FIRST_TICK_MS = 1_000L
        private const val UNPROVEN_AFTER_MS = 120_000L
        /** How long a notice that a device joined waits for its record, to say its name. */
        private const val NAME_WAIT_MS = 10_000L
        /** Notices kept for the first to listen. */
        private const val UNTOLD_KEPT = 20
        private const val REKEY_AFTER_MS = 10_000L

        /** This device's IPv4 addresses on local networks, Wi-Fi and Ethernet before anything else. */
        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("en")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
    }
}
