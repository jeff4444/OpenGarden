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

/**
 * Hand-off for one device and one pair of earbuds: the earbuds move, by themselves, to the
 * device the person is using. The rules are [Handoff]'s; this is what turns them into action
 * over time: it remembers when a sound began, waits out the short ones, keeps the speakers quiet
 * meanwhile, tells the others before interrupting them, gives way when another device says it is
 * taking, and backs off after being overruled.
 *
 * It sees and does nothing itself. The platform tells it what it sees ([tick], [heard]) about
 * ten times a second, and carries out what it asks through [Hands]. The phone and the Mac run
 * this same class, so they can no longer disagree about the rules.
 *
 * With more than two devices nothing changes: whichever device holds the earbuds says how busy
 * it is, the others hear it, and each decides for itself. One exception: between two Macs,
 * macOS moves AirPods itself, so a Mac leaves another Mac's AirPods to macOS.
 */
class HandoffEngine(private val self: DeviceKind, private val hands: Hands, @Volatile var settings: Handoff.Settings = Handoff.Settings()) {

    /** What the platform can do. Each returns at once; how a take ended is reported with [takeEnded]. */
    interface Hands {
        /** Connect the earbuds to this device and make them its sound output. */
        fun take()

        /** Let the earbuds go (disconnect them from this device). */
        fun release()

        /** Pause whatever is playing on this device. */
        fun pause()

        /** Keep this device's own speakers silent ([on]) or let them sound again. */
        fun quiet(on: Boolean)

        /**
         * Tell the rest of the garden what this device is doing with the earbuds: [Beacon.State.BUSY],
         * IDLE or AWAY while it holds them, TAKING when it is about to take them from a device
         * that is playing, null when it has nothing to say. Called only when it changes.
         */
        fun say(state: Beacon.State?)

        /** Something worth a line in the log; never anything private. */
        fun note(text: String) {}
    }

    /** What the platform sees right now. */
    data class Seen(
        /** The earbuds are connected to this device. */
        val here: Boolean,
        /** How long ago the earbuds' own broadcast was last heard; null if never. */
        val heardEarbudsAgo: Long?,
        /** At least one of them is in an ear. */
        val worn: Boolean,
        /** The earbuds' host-state byte from that broadcast (see [Handoff.hostFromAirPods]). */
        val hostState: Int,
        /** The person's own sound (music, video, a game: not a notification) is playing on this device. */
        val playing: Boolean,
        /** How long since the person last touched this device. */
        val sinceTouched: Long,
        /** This device is ringing or in a call. */
        val callHere: Boolean = false,
        /**
         * What plays is known to be media (a player, a browser, a game), not a notification or an
         * app's chime: see [Handoff.Situation.soundIsMedia]. False when the device can't tell.
         */
        val media: Boolean = false,
        /**
         * Who the earbuds' own broadcast says has them: the last three bytes of that device's
         * Bluetooth address, as hex (AirPods: bytes 4-6 of the decrypted broadcast). Null when
         * this device can't read it (no status key) or they say no device has them.
         */
        val holder: String? = null,
    )

    /** What a member says; [tag] is how the earbuds name it when it has them ([Seen.holder]), if it told us. */
    private class Said(val kind: DeviceKind, val state: Beacon.State, var at: Long, val since: Long, var tag: String? = null)

    /**
     * How the earbuds name this device when it has them ([Seen.holder] while they're here), learnt
     * the first time they are here; told to the other members with every word ([HandoffChannel]),
     * so each can tell which member the earbuds are really with.
     */
    @Volatile var ownTag: String? = null
        private set
    private var ownTagSeen: String? = null
    private var ownTagSince = 0L

    private val said = HashMap<String, Said>()
    private val overrule = Handoff.Overrule()

    private var was: Seen? = null
    private var playingSince = 0L
    private var wornSince = 0L
    private var silentSince = 0L
    /** There is a fresh reason to take: a sound began, or the earbuds went in while one played. Used up by a take. */
    private var armed = false
    private var saying: Beacon.State? = null
    private var takingSaidUntil = 0L
    private var taking = false
    private var takeStarted = 0L
    private var releasingUntil = 0L
    private var quietWhileWaiting = false
    private var quietAfterLoss = false
    private var lostAt = 0L
    private var leftAt = 0L
    private var followedAt = 0L
    private var yieldedAt = 0L
    private var explained = false
    private var ticked = 0L
    /** The member this device is giving way to, until it has them, and how long it waits for that. */
    private var givingTo: String? = null
    private var givingWait = TAKE_TIMEOUT
    private var takeForSound = false
    private var takeInterrupting = false
    private var settlingUntil = 0L
    // When a take last ended without the earbuds coming.
    private var failedAt = Long.MIN_VALUE / 2
    /** When bringing the earbuds over ahead of time (nothing playing) last failed: only that waits after it. */
    private var followFailedAt = Long.MIN_VALUE / 2

    /** A short account of what the engine last decided, for a screen or a log. */
    @Volatile var last: String = ""
        private set

    /**
     * Another member said what it is doing with the earbuds (over the garden link or by beacon), or
     * with null that it has stopped saying anything. Whoever holds them keeps saying so, about
     * once a second; a member not heard from for [HEARD_FOR] is taken to have nothing to say.
     */
    @Synchronized
    fun heard(member: String, kind: DeviceKind, state: Beacon.State?, now: Long, tag: String? = null) {
        if (state == null) {
            said.remove(member)
            return
        }
        val before = said[member]
        if (before != null && before.state == state && now - before.at <= GAP) {
            before.at = now
            if (tag != null) before.tag = tag
        } else said[member] = Said(kind, state, now, now, tag ?: before?.tag)
    }

    /** The member that says it holds the earbuds right now, and what it says; null if nobody does. */
    @Synchronized
    fun holding(now: Long): Pair<String, Beacon.State>? =
        said.entries.filter { it.value.state != Beacon.State.TAKING && now - it.value.at <= HEARD_FOR }
            .maxWithOrNull(compareBy<Map.Entry<String, Said>>({ rank(it.value.state) }, { it.value.at }))?.let { it.key to it.value.state }

    /** The person asked for the earbuds here, now. */
    @Synchronized
    fun takeNow(now: Long) {
        if (!taking) startTake(now, interrupting = false, why = "asked for")
    }

    /** The person sent the earbuds away from this device. */
    @Synchronized
    fun releaseNow(now: Long) {
        releasingUntil = now + RELEASING_FOR
        hands.release()
    }

    /** The take the engine asked for has ended. */
    @Synchronized
    fun takeEnded(success: Boolean, detail: String? = null) {
        taking = false
        if (quietWhileWaiting) {
            quietWhileWaiting = false
            hands.quiet(false)
        }
        last = if (success) "Connected" else "Couldn't connect"
        // A take for a sound that failed holds off the next one (it would only pause the song again);
        // one that tried to bring them over ahead of time only holds off more of those. Seen on a PC:
        // a failed follow made the person's own press of play a moment later wait a whole minute.
        if (!success) if (takeForSound) failedAt = ticked else followFailedAt = ticked
        if (success && takeForSound) settlingUntil = ticked + SETTLE_FOR
        hands.note("take ended: $last${detail?.let { " ($it)" } ?: ""}")
    }

    @Synchronized
    fun tick(seen: Seen, now: Long) {
        val before = was
        was = seen
        learnOwnTag(seen, now)
        ticked = now
        said.values.removeAll { now - it.at > HEARD_FOR }

        // What changed since last time.
        if (before == null || seen.here != before.here) {
            if (seen.here) silentSince = now else if (before != null) lost(seen, now)
        }
        if (seen.playing && before?.playing != true) {
            playingSince = now
            // Just after the earbuds left, a sound here is their aftermath, not the person: Chrome
            // opens its paused output again on the speakers, which looks like playing, a fraction
            // of a second later. Touching the device proves nothing (the person may be typing on it).
            armed = now - leftAt >= AFTERMATH
            explained = false
        }
        if (!seen.playing) {
            if (before?.playing == true) silentSince = now
            armed = false
        }
        if (seen.worn && before?.worn != true) {
            wornSince = now
            if (seen.playing) armed = true
        }
        if (quietAfterLoss && (!seen.playing || seen.here) && now - lostAt > UNQUIET_AFTER) {
            quietAfterLoss = false
            hands.quiet(false)
        }

        val holder = holder(now)
        val someoneTaking = said.values.any { it.state == Beacon.State.TAKING }

        // Give way to a device that says it is taking them: nothing plays on here meanwhile, and
        // once it has them, this lets go of its own connection. Not before: let go first, and the
        // earbuds are free for a moment, which macOS's own auto-connect takes as its cue to grab
        // them (seen with a PC and a Mac). The taker doesn't need it: earbuds follow the newest
        // connection (a PC too, as long as it brings its Bluetooth link up first: seen with a 10
        // Pro, dropped within a second of the PC's link). Between two Macs macOS does all this itself. Not in the middle of a take of
        // its own: two devices each giving way to the other leaves the earbuds with neither.
        if (seen.here && someoneTaking && !taking && givingTo == null && now >= releasingUntil && now - yieldedAt > YIELD_EVERY &&
            !(self == DeviceKind.MAC && said.values.any { it.state == Beacon.State.TAKING && it.kind == DeviceKind.MAC })
        ) {
            yieldedAt = now
            // The song here was the reason this device took them; it isn't a reason to take them
            // back (a pause takes a moment to land, and it would look like it is still playing).
            armed = false
            if (seen.playing) hands.pause()
            val taker = said.entries.firstOrNull { it.value.state == Beacon.State.TAKING }
            givingTo = taker?.key
            givingWait = takeTimeout(taker?.value?.kind)
            // Leaving while giving way is letting go, not being taken from.
            releasingUntil = now + givingWait + RELEASING_FOR
            hands.note("giving way to a device that is taking them; ${situation(now)}")
        }
        givingTo?.let { taker ->
            val says = said[taker]?.state
            when {
                // They went over by themselves.
                !seen.here -> {
                    givingTo = null
                    releasingUntil = now + RELEASING_FOR
                }
                // It has them: let go of this device's connection now.
                says != null && says != Beacon.State.TAKING -> {
                    givingTo = null
                    releasingUntil = now + RELEASING_FOR
                    hands.note("the device taking them has them; letting go")
                    hands.release()
                }
                // It never got them: they stay here.
                now - yieldedAt > givingWait -> {
                    givingTo = null
                    releasingUntil = 0L
                    hands.note("the device taking them didn't get them; keeping them; ${situation(now)}")
                }
            }
        }

        say(
            when {
                // For the whole of a take from a playing device: until it ends they are on their
                // way here, not free. (A take from an idle device isn't announced.)
                taking && takeInterrupting -> Beacon.State.TAKING
                // Taken for a sound, which is held until they arrive: busy while it starts again.
                seen.here && now < settlingUntil -> Beacon.State.BUSY
                seen.here -> Handoff.beacon(seen.playing || seen.callHere, seen.sinceTouched, now - silentSince)
                now < takingSaidUntil -> Beacon.State.TAKING
                else -> null
            },
        )

        if (taking) {
            if (now - takeStarted > takeTimeout(self)) takeEnded(false, "no answer in ${takeTimeout(self) / 1000} s")
            return
        }

        val fresh = seen.heardEarbudsAgo != null && seen.heardEarbudsAgo <= EARBUDS_HEARD_FOR
        // Between two Macs, macOS decides.
        val applesBusiness = self == DeviceKind.MAC && holder?.kind == DeviceKind.MAC
        val decision = when {
            seen.here || !fresh || applesBusiness -> Handoff.Decision.Leave(Handoff.Why.ALREADY_HERE)
            // They didn't come a moment ago. Trying again at once would only pause the song again
            // (a take holds what is playing until they arrive); the person can still ask for them.
            now - failedAt < RETRY_AFTER -> Handoff.Decision.Leave(Handoff.Why.DID_NOT_COME)
            now - followFailedAt < RETRY_AFTER && !seen.playing && !seen.callHere -> Handoff.Decision.Leave(Handoff.Why.DID_NOT_COME)
            // Another device is in the middle of taking them: let it finish (two takes at once
            // pull them back and forth). A call here still goes ahead.
            someoneTaking && !seen.callHere -> Handoff.Decision.Leave(Handoff.Why.ANOTHER_TAKING)
            else -> decide(seen, holder, someoneTaking, now)
        }

        when (decision) {
            is Handoff.Decision.Wait -> {
                if (!quietWhileWaiting) {
                    quietWhileWaiting = true
                    hands.quiet(true)
                }
            }
            is Handoff.Decision.Take -> {
                if (decision.why == Handoff.Why.IN_USE_HERE) followedAt = now
                startTake(now, decision.interrupting, decision.why.name)
            }
            is Handoff.Decision.Leave -> {
                if (quietWhileWaiting) {
                    quietWhileWaiting = false
                    hands.quiet(false)
                }
                // Say once why a sound isn't bringing them over, for whoever reads the log.
                if (!seen.here && fresh && seen.worn && armed && !explained && now - playingSince > 500) {
                    explained = true
                    last = decision.why.name
                    hands.note("leaving them: ${decision.why}; ${situation(now)}")
                }
            }
        }
    }

    private fun decide(seen: Seen, holder: Said?, someoneTaking: Boolean, now: Long): Handoff.Decision {
        // A call here outranks everything but a call there.
        val earbudsSay = Handoff.hostFromAirPods(seen.hostState)
        if (seen.callHere && seen.worn && earbudsSay != Handoff.Host.ON_CALL) return Handoff.Decision.Take(Handoff.Why.PLAY_STARTED, interrupting = earbudsSay == Handoff.Host.PLAYING)

        val since = maxOf(playingSince, wornSince)
        val touchedAt = now - seen.sinceTouched
        // Which member the earbuds themselves say they're with, when they say and it told us its
        // name for them. When they name a device that hasn't (a member this one can't hear, a
        // computer outside the garden), nothing is known of what it's doing: a PC doesn't even
        // tell the earbuds it's playing. So never treat them as free, and a sound here must win
        // as over a playing device. Seen: a phone that couldn't hear the PC took the AirPods
        // from it mid-song, because the only member it heard (a Mac with a link) said "away".
        val named = seen.holder?.takeIf { earbudsSay != Handoff.Host.NONE && it != ownTag }
        val realHolder = named?.let { tag -> said.values.filter { it.tag == tag && it.state != Beacon.State.TAKING }.maxByOrNull { it.at } }
        val unknownHolder = named != null && realHolder == null
        val situation = Handoff.Situation(
            here = false,
            worn = seen.worn,
            host = when {
                unknownHolder -> if (earbudsSay == Handoff.Host.ON_CALL) Handoff.Host.ON_CALL else Handoff.Host.PLAYING
                realHolder != null -> host(earbudsSay, realHolder, someoneTaking, now)
                else -> host(earbudsSay, holder, someoneTaking, now)
            },
            // Free only if everyone who says they have them says nobody is using them; when the
            // earbuds name their device, only if that device says so.
            hostAway = when {
                unknownHolder -> false
                realHolder != null -> realHolder.state == Beacon.State.AWAY && now - realHolder.at <= AWAY_HEARD_FOR
                else -> holder?.state == Beacon.State.AWAY && now - holder.at <= AWAY_HEARD_FOR &&
                    said.values.none { it.state != Beacon.State.AWAY && it.state != Beacon.State.TAKING }
            },
            soundHere = seen.playing && armed,
            soundFor = now - since,
            startedByPerson = touchedAt - since > -Handoff.STARTED_WITHIN,
            soundIsMedia = seen.media,
            inUse = seen.sinceTouched < IN_USE_NOW,
            overruled = overrule.active(now),
            sinceFollowed = now - maxOf(followedAt, leftAt),
        )
        return Handoff.decide(situation, settings)
    }

    /**
     * What the device that has the earbuds is doing. The earbuds say so themselves, but late: a
     * phone's keep saying "playing" for about five seconds after a pause. So the holder's own word
     * counts for more: "busy" or "taking" at once, and "idle" over the earbuds' "playing" for
     * the first [TRUST_IDLE_FOR] after it began saying so.
     */
    private fun host(earbudsSay: Handoff.Host, holder: Said?, someoneTaking: Boolean, now: Long): Handoff.Host = when {
        earbudsSay == Handoff.Host.ON_CALL -> Handoff.Host.ON_CALL
        someoneTaking || holder?.state == Beacon.State.BUSY -> Handoff.Host.PLAYING
        holder != null && earbudsSay == Handoff.Host.PLAYING && now - holder.since <= TRUST_IDLE_FOR -> Handoff.Host.IDLE
        else -> earbudsSay
    }

    /**
     * The member that says it holds the earbuds, if one does. More than one can say so: AirPods
     * stay linked to every Mac on the same Apple account, and a Mac that is linked but not playing
     * them says "away" while the one playing them says "busy". The busiest word counts, so a Mac
     * that only has a link can't make the earbuds look free.
     */
    private fun holder(now: Long): Said? =
        said.values.filter { it.state != Beacon.State.TAKING }.maxWithOrNull(compareBy<Said>({ rank(it.state) }, { it.at }))

    private fun rank(state: Beacon.State): Int = when (state) {
        Beacon.State.BUSY -> 3
        Beacon.State.IDLE -> 2
        Beacon.State.AWAY -> 1
        Beacon.State.TAKING -> 0
    }

    private fun startTake(now: Long, interrupting: Boolean, why: String) {
        armed = false
        taking = true
        takeForSound = why != Handoff.Why.IN_USE_HERE.name
        takeInterrupting = interrupting
        takeStarted = now
        if (interrupting) {
            overrule.tookFromBusy(now)
            takingSaidUntil = now + SAY_TAKING_FOR
            say(Beacon.State.TAKING)
        }
        last = "Connecting"
        hands.note("taking them: $why${if (interrupting) ", interrupting" else ""}; ${situation(now)}")
        hands.take()
    }

    /** What the engine sees right now, in one line, for its notes. Member ids are cut short. */
    /** While the earbuds are here, the tag they broadcast is this device's: learnt once it holds for [OWN_TAG_AFTER]. */
    private fun learnOwnTag(seen: Seen, now: Long) {
        val tag = seen.holder?.takeIf { seen.here && Handoff.hostFromAirPods(seen.hostState) != Handoff.Host.NONE } ?: run {
            ownTagSeen = null
            return
        }
        if (tag != ownTagSeen) {
            ownTagSeen = tag
            ownTagSince = now
        }
        if (now - ownTagSince >= OWN_TAG_AFTER && ownTag != tag) {
            ownTag = tag
            hands.note("the earbuds call this device $tag")
        }
    }

    private fun situation(now: Long): String {
        val seen = was ?: return "nothing seen yet"
        val others = said.entries.joinToString(", ") { (id, s) -> "${id.take(6)} (${s.kind}) says ${s.state} since ${(now - s.since) / 1000} s" }.ifEmpty { "no member says anything" }
        return listOf(
            if (seen.here) "here" else "not here",
            seen.heardEarbudsAgo?.let { "earbuds heard ${it / 1000} s ago" } ?: "earbuds not heard",
            if (seen.worn) "worn" else "not worn",
            "earbuds say host %02x".format(seen.hostState) + (seen.holder?.let { tag ->
                when {
                    tag == ownTag -> " (this device)"
                    else -> said.entries.firstOrNull { it.value.tag == tag }?.let { " (with ${it.key.take(6)})" } ?: " (with $tag, not heard)"
                }
            } ?: ""),
            if (seen.playing) "sound here for ${(now - playingSince) / 1000.0} s" else "silent here",
            "touched ${seen.sinceTouched / 1000} s ago",
            if (seen.callHere) "call here" else null,
            others,
        ).filterNotNull().joinToString(", ")
    }

    /** The earbuds left this device. If it wasn't this device's doing, don't let its sound burst out of the speakers. */
    private fun lost(seen: Seen, now: Long) {
        leftAt = now
        hands.note("they left this device${if (now < releasingUntil) " (let go)" else ""}; ${situation(now)}")
        if (overrule.lost(now, seen.playing)) hands.note("taken straight back: not taking from a playing device for a while")
        armed = false
        if (now < releasingUntil) return
        if (seen.playing) {
            lostAt = now
            hands.pause()
            quietAfterLoss = true
            hands.quiet(true)
        }
    }

    private fun say(state: Beacon.State?) {
        if (state == saying) return
        saying = state
        hands.say(state)
    }

    /**
     * Says again what this device is saying, if anything. For when the garden has moved to a new
     * key ([Member.State.keyId]): a beacon made with the old one is no longer heard by the others.
     */
    @Synchronized
    fun sayAgain() {
        saying?.let(hands::say)
    }

    companion object {
        /** The earbuds' broadcast counts as current for this long. */
        const val EARBUDS_HEARD_FOR = 10_000L
        /** A member's word about the earbuds counts for this long after it was last heard. */
        const val HEARD_FOR = 3_000L
        /** Heard again within this of the last time, a member has been saying the same thing all along. */
        private const val GAP = 3_000L
        /** A holder's "idle" outweighs the earbuds' "playing" for this long after it began saying so. */
        const val TRUST_IDLE_FOR = 8_000L
        /** "Away" must have been heard this recently to bring the earbuds over ahead of time. */
        private const val AWAY_HEARD_FOR = 2_000L
        /** The person is using this device right now: touched within this. */
        private const val IN_USE_NOW = 2_000L
        const val TAKE_TIMEOUT = 10_000L
        /**
         * A PC's take: Windows connects the earbuds' sound about 10 s after it first asks (seen on
         * a Windows 11 PC with AirPods Pro 3, however long after the old device let go it asked),
         * and when the link itself comes up late (11 s, seen) its native take keeps trying until 14 s
         * after it, 25 s at most: wait that long, plus a moment for the answer.
         */
        const val PC_TAKE_TIMEOUT = 26_000L

        /** How long a take by a device of [kind] may run. */
        fun takeTimeout(kind: DeviceKind?): Long = if (kind == DeviceKind.PC) PC_TAKE_TIMEOUT else TAKE_TIMEOUT
        /** After a take that didn't bring them, a sound doesn't try again for this long. */
        const val RETRY_AFTER = 60_000L
        /** The earbuds' name for this device must hold this long while they're here before it's believed. */
        const val OWN_TAG_AFTER = 2_000L
        /** A device about to take the earbuds from one that is playing says so for this long. */
        const val SAY_TAKING_FOR = 4_000L
        private const val RELEASING_FOR = 3_000L
        private const val YIELD_EVERY = 5_000L
        private const val UNQUIET_AFTER = 600L
        /** After the earbuds leave, a sound starting here doesn't count for this long. */
        const val AFTERMATH = 5_000L
        /** After a take for a sound, the device says it is busy for this long while the sound starts again. */
        private const val SETTLE_FOR = 3_000L
    }
}
