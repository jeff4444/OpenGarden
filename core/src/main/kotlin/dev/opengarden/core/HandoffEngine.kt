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
 * Beside the rules it checks itself, every look: that "connected" means connected (link, sound,
 * output, control channel), that the device the earbuds' broadcast names is the one that counts
 * them as its own, that worn earbuds nobody has get connected, that a device that took them while
 * idle gives them back to the one that was playing, that every take really landed, and that
 * nothing (a TAKING, silent speakers, a held song, a wait) stays stuck. Each gap is acted on only
 * once it has lasted a few seconds, with growing waits and a few tries at most ([HealthCheck]),
 * and what can't be fixed is told to the person ([Hands.trouble]).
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

        /**
         * Like [take], for a sound here that the decision may have read a moment late: the
         * platform may call the take off at once ([takeCalledOff]) if that sound has already
         * stopped. The same as [take] by default.
         */
        fun takeForSound() = take()

        /** Let the earbuds go (disconnect them from this device). */
        fun release()

        /** Pause whatever is playing on this device. */
        fun pause()

        /** Keep this device's own speakers silent ([on]) or let them sound again. */
        fun quiet(on: Boolean)

        /**
         * Tell the rest of the garden what this device is doing with the earbuds: [Beacon.State.BUSY],
         * IDLE or AWAY while it holds them, TAKING when it is about to take them from a device
         * that is playing, null when it has nothing to say. Called only when it changes (or
         * [chosen] does).
         */
        fun say(state: Beacon.State?)

        /** Something worth a line in the log; never anything private. */
        fun note(text: String) {}

        /**
         * Put right one missing piece of the connection ([Repair]). Returns at once; the next looks
         * show whether it worked, and it is asked for again, later, if not. Nothing by default.
         */
        fun repair(what: Repair) {}

        /** Carry on what this device paused when the earbuds left it: they're back. Nothing by default. */
        fun resume() {}

        /**
         * Tell the person something hand-off couldn't put right by itself, with a way to try again
         * ([tryAgain]); null: nothing to tell any more. Nothing by default.
         */
        fun trouble(trouble: Trouble?) {}
    }

    /**
     * What the platform sees right now. Everything after [holder] is for the health checks; a
     * platform that can't tell leaves it null, and the checks that need it don't run.
     */
    data class Seen(
        /** The earbuds are connected to this device. */
        val here: Boolean,
        /** How long ago the earbuds' own broadcast was last heard; null if never, or if they're to be left alone. */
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
        /** The system's Bluetooth link to them is up (Android's ACL, IOBluetooth's connection, Windows' link). */
        val linkUp: Boolean? = null,
        /** Their sound is connected here: the media profile (A2DP), or in a call the hands-free one. */
        val audioUp: Boolean? = null,
        /** They are this device's sound output now (Android's active device, the default output on a Mac or PC). */
        val outputHere: Boolean? = null,
        /** The AirPods' own control channel (AACP) is open: only a phone has one. */
        val controlUp: Boolean? = null,
        /** This device's speakers are silenced by hand-off right now ([Hands.quiet]). */
        val quieted: Boolean? = null,
        /** [holder] is this device: for a platform that knows its own Bluetooth address (a Mac, a PC). */
        val holderIsMe: Boolean? = null,
        /**
         * How long since the person last pressed something here: a click, a tap, a key. Moving the
         * pointer or scrolling isn't pressing: a video that plays when the pointer rests on it
         * (YouTube's previews) isn't the person pressing play. Null when the platform can't tell;
         * [sinceTouched] stands in for it then.
         */
        val sincePressed: Long? = null,
    )

    /**
     * What a member says; [tag] is how the earbuds name it when it has them ([Seen.holder]), if it
     * told us; [chosen]: the person chose it for them by hand.
     */
    private class Said(val kind: DeviceKind, val state: Beacon.State, var at: Long, val since: Long, var tag: String? = null, var chosen: Boolean = false, var call: Boolean? = null)

    /**
     * How the earbuds name this device when it has them ([Seen.holder] while they're here), learnt
     * the first time they are here; told to the other members with every word ([HandoffChannel]),
     * so each can tell which member the earbuds are really with.
     */
    @Volatile var ownTag: String? = null
        private set
    private var ownTagSeen: String? = null
    private var ownTagSince = 0L

    /** This device's id in the garden: breaks the tie between devices that would connect free earbuds at the same moment. */
    @Volatile var me: String = ""

    /**
     * The person chose this device for the earbuds by hand ("Bring them here"), and they're here.
     * Said with every word ([HandoffChannel]), so no other device takes them back.
     */
    @Volatile var chosen: Boolean = false
        private set

    /**
     * This device holds the earbuds for a call (not only something playing). Said with every word
     * ([HandoffChannel]): the earbuds' own broadcast says "call" whenever their hands-free sound is
     * up, which apps like WhatsApp for Mac bring up for plain sound too, so the holder's word on it
     * counts for more.
     */
    @Volatile var onCall: Boolean = false
        private set

    /** What the person is being told it couldn't fix ([Hands.trouble]), if anything. */
    @Volatile var trouble: Trouble? = null
        private set

    /**
     * The earbuds' broadcast says another device has their sound (or names a device this one doesn't
     * know while another member says it has them): whatever link this device has to them, their
     * sound isn't its to switch on. A platform asks before turning their sound on by itself, so that
     * it agrees with the health checks.
     */
    @Volatile var namedElsewhere: Boolean = false
        private set

    /** A check is counting down or a take is being checked: worth looking often. */
    @Volatile var watching: Boolean = false
        private set

    private val said = HashMap<String, Said>()
    /**
     * How the earbuds name each other member, as it last said. Kept after it falls silent: a PC
     * says nothing between takes, then takes them without a word for a few seconds, and the device
     * it takes from, still linked, learnt its tag as its own meanwhile (the rig, 2 Dec, on almost
     * every PC take). A tag is one device's: a member saying it drops it from any other.
     */
    private val tagsOf = HashMap<String, String>()
    /** When each member was last heard saying it has them, for "the device that had them last". */
    private val heldAt = HashMap<String, Long>()
    private val overrule = Handoff.Overrule()

    private var was: Seen? = null
    /** When the person pressed something here lately, oldest first ([Seen.sincePressed]). */
    private val presses = ArrayDeque<Long>()
    private var playingSince = 0L
    private var wornSince = 0L
    private var silentSince = 0L
    /** There is a fresh reason to take: a sound began, or the earbuds went in while one played. Used up by a take. */
    private var armed = false
    private var saying: Beacon.State? = null
    private var takingSaidUntil = 0L
    private var taking = false
    private var takeStarted = 0L
    /** When, during a PC's take, their broadcast first named this PC ([NONE] until it does). */
    private var takeNamedMeAt = NONE
    /** When, during a PC's take, its link to them was first seen up ([NONE] until it is). */
    private var takeLinkUpAt = NONE
    private var releasingUntil = 0L
    private var quietWhileWaiting = false
    private var quietWaitSince = 0L
    private var noQuietUntil = 0L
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
    private var givingKind: DeviceKind? = null
    /** What was playing here was paused to give way: carried on if the other device never takes them. */
    private var pausedForGiving = false
    private var takeForSound = false
    /** The last take here didn't bring them, and may have left their link up here with no sound. */
    private var failedTakeLink = false
    private var takeInterrupting = false
    /** This take says TAKING (from a playing device, by hand, rung 5, a take-back, or a PC's from a phone that holds on). */
    private var takeAnnounced = false
    /** This take's failure is worth telling the person about. */
    private var takeTells = false
    private var takeWhy = ""
    private var settlingUntil = 0L
    // When a take last ended without the earbuds coming.
    private var failedAt = LONG_AGO
    /** No take starts before this: one that just ended without them isn't asked for again at once. */
    private var takeAgainAfter = LONG_AGO
    /** When bringing the earbuds over ahead of time (nothing playing) last failed: only that waits after it. */
    private var followFailedAt = LONG_AGO

    // For the health checks.
    private var lastHereAt = LONG_AGO
    private var arrivedAt = LONG_AGO
    private var forgotAt = LONG_AGO
    /** When the earbuds were taken from this device, unasked, while its media played. */
    private var lostPlayingAt = LONG_AGO
    private var releasedByHandAt = LONG_AGO
    private var chosenHere = false
    private var resumeAfterTake = false
    /** Since when a take that said it worked is being checked; [NONE] when none is. */
    private var verifyingSince = NONE
    private var landRetries = 0
    private var otherNamedSince = NONE
    private var meNamedSince = NONE
    private var onlyLinked = false
    private var namedHere = false
    private var troubleAt = 0L
    private val staleTaking = HashMap<String, Long>()
    private var outOfCaseAt = LONG_AGO
    /** Rung 5 is counting down here: what was last said about it, so it is said once. */
    private var freeSaid = ""

    private val stale = HealthCheck(listOf(10_000L, 30_000L))
    private val audio = HealthCheck(listOf(10_000L, 30_000L, 60_000L))
    private val route = HealthCheck(listOf(8_000L, 20_000L))
    private val control = HealthCheck(listOf(15_000L, 60_000L))
    private val nobody = HealthCheck(listOf(20_000L, 60_000L))
    private val takeBack = HealthCheck(listOf(60_000L))
    private val quietStuck = HealthCheck(listOf(10_000L, 30_000L))
    private val checks = listOf(stale, audio, route, control, nobody, takeBack, quietStuck)

    /** A short account of what the engine last decided, for a screen or a log. */
    @Volatile var last: String = ""
        private set

    /**
     * Another member said what it is doing with the earbuds (over the garden link or by beacon), or
     * with null that it has stopped saying anything. Whoever holds them keeps saying so, about
     * once a second; a member not heard from for [HEARD_FOR] is taken to have nothing to say.
     * [chosen]: it says the person chose it for them by hand; null when the word doesn't say.
     */
    @Synchronized
    fun heard(member: String, kind: DeviceKind, state: Beacon.State?, now: Long, tag: String? = null, chosen: Boolean? = null, call: Boolean? = null) {
        if (state == null) {
            said.remove(member)
            return
        }
        if (state != Beacon.State.TAKING) heldAt[member] = now
        // Another member names itself with this device's tag: one of them learnt it while it only had
        // a link (seen in the 6a's log, "host 0c (this device)" while the 10 Pro said BUSY). Unless the
        // earbuds' sound is here and the output now, it is this device's that is wrong: forget it.
        if (tag != null && tag == ownTag && member != me) {
            // Sure when its sound is here, or when this platform knows its own address and they name it.
            val surely = was?.let {
                (it.holderIsMe == true && it.holder == tag) || (it.here && it.audioUp != false && it.outputHere != false && it.holderIsMe != false)
            } == true
            if (!surely) {
                ownTag = null
                hands.note("check: ${member.take(6)} says the earbuds call it $tag, the name this device had learnt for itself; forgetting it")
            }
        }
        if (tag != null && member != me) {
            tagsOf.values.removeAll { it == tag }
            tagsOf[member] = tag
        }
        val before = said[member]
        if (before != null && before.state == state && now - before.at <= GAP) {
            before.at = now
            if (tag != null) before.tag = tag
            if (chosen != null) before.chosen = chosen
            if (call != null) before.call = call
        } else said[member] = Said(kind, state, now, now, tag ?: before?.tag, chosen ?: (before?.chosen == true && state != Beacon.State.TAKING), call ?: before?.call)
    }

    /** The member that says it holds the earbuds right now, and what it says; null if nobody does. */
    @Synchronized
    fun holding(now: Long): Pair<String, Beacon.State>? =
        said.entries.filter { it.value.state != Beacon.State.TAKING && now - it.value.at <= HEARD_FOR }
            .maxWithOrNull(compareBy<Map.Entry<String, Said>>({ rank(it.value.state) }, { it.value.at }))?.let { it.key to it.value.state }

    /** The person asked for the earbuds here, now. */
    @Synchronized
    fun takeNow(now: Long) {
        if (taking) return
        chosenHere = true
        releasedByHandAt = LONG_AGO
        untroubled("the person asked for them here")
        // Said, so the device that has them gives way (and doesn't take them back as if they'd been stolen).
        startTake(now, interrupting = false, why = "asked for", announce = true, tells = true)
    }

    /**
     * A bud just came out of the case (or the earbuds were just found nearby, out of it), as this
     * device's own Bluetooth saw. For the next [OUT_OF_CASE_FOR] that counts as worn for rung 5,
     * so connecting them goes by the same turns on every device: this used to connect at once on
     * every phone that saw it, and the AirPods went to whichever won.
     */
    @Synchronized
    fun outOfCase(now: Long) {
        outOfCaseAt = now
    }

    /** The person sent the earbuds away from this device. */
    @Synchronized
    fun releaseNow(now: Long) {
        releasingUntil = now + RELEASING_FOR
        releasedByHandAt = now
        chosenHere = false
        hands.release()
    }

    /**
     * The person asked to try again, from what they were told ([Hands.trouble]): every check starts
     * afresh and acts at once, and if the earbuds aren't here, they're asked for.
     */
    @Synchronized
    fun tryAgain(now: Long) {
        hands.note("trying again, as the person asked; ${situation(now)}")
        checks.forEach { it.reset(now) }
        failedAt = LONG_AGO
        followFailedAt = LONG_AGO
        takeAgainAfter = LONG_AGO
        landRetries = 0
        releasedByHandAt = LONG_AGO
        untroubled("the person asked to try again")
        if (was?.here != true) takeNow(now)
    }

    /**
     * The take the engine asked for didn't begin: the sound it was for had already stopped
     * ([Hands.takeForSound]). Not a failure: nothing holds off the next take, nobody is told.
     */
    @Synchronized
    fun takeCalledOff(detail: String? = null) {
        if (!taking) return
        taking = false
        takingSaidUntil = 0L
        if (quietWhileWaiting) {
            quietWhileWaiting = false
            hands.quiet(false)
        }
        last = "Called off"
        takeAgainAfter = ticked + TAKE_AGAIN_AFTER
        verifyingSince = NONE
        chosenHere = false
        resumeAfterTake = false
        hands.note("take called off${detail?.let { ": $it" } ?: ""}")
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
        if (!success) takeAgainAfter = ticked + TAKE_AGAIN_AFTER
        if (success && takeForSound) settlingUntil = ticked + SETTLE_FOR
        failedTakeLink = !success
        hands.note("take ended: $last${detail?.let { " ($it)" } ?: ""}")
        if (success) {
            // Believed only once it's seen to have landed (see verify).
            verifyingSince = ticked
            if (resumeAfterTake) {
                resumeAfterTake = false
                hands.note("they're back: carrying on what was paused when they were taken")
                hands.resume()
            }
        } else {
            verifyingSince = NONE
            chosenHere = false
            resumeAfterTake = false
            if (takeTells) troubled(Trouble.Kind.NOT_CONNECTED, detail ?: "they didn't come", ticked)
        }
    }

    @Synchronized
    fun tick(raw: Seen, now: Long) {
        if (ticked != 0L && now < ticked - CLOCK_BACK) clockWentBack(ticked - now, now)
        val before = was
        learnOwnTag(raw, now)
        // What the platform says, with "here" put right by what the earbuds' broadcast says.
        val seen = raw.copy(here = hereReally(raw, now))
        was = seen
        ticked = now
        said.values.removeAll { now - it.at > HEARD_FOR }

        // What changed since last time.
        // A device in the middle of its own take isn't being taken from: a flicker of "here" then
        // "gone" while it waits for them is the take's own doing (the rig, 2 Dec 15:15: a PC's
        // leftover sound endpoint and one broadcast naming it read as here for half a second
        // during its take, then as them leaving mid-song, which pauses the sound here).
        if (before == null || seen.here != before.here) {
            if (seen.here) arrived(now) else if (before != null && !taking) lost(seen, now)
        }
        if (seen.here) lastHereAt = now
        // Each press, once: the same press reads a few milliseconds apart from one look to the next.
        seen.sincePressed?.takeIf { it <= PRESSES_KEPT }?.let { ago ->
            val at = now - ago
            if (presses.isEmpty() || at - presses.last() > SAME_PRESS) presses.addLast(at)
        }
        while (presses.isNotEmpty() && now - presses.first() > PRESSES_KEPT) presses.removeFirst()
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
        val takers = takers(now)
        val someoneTaking = takers.isNotEmpty()

        // Give way to a device that says it is taking them: nothing plays on here meanwhile, and
        // once it has them, this lets go of its own connection. Not before: let go first, and the
        // earbuds are free for a moment, which macOS's own auto-connect takes as its cue to grab
        // them (seen with a PC and a Mac). The taker doesn't need it: earbuds follow the newest
        // connection (a PC too, as long as it brings its Bluetooth link up first: seen with a 10
        // Pro, dropped within a second of the PC's link). Not another Mac: the earbuds stay with a
        // Mac while it holds them, whatever the other connects, so a Mac taking them from this Mac
        // gets them only once this one lets go, and it does at once (the rig, 2 Dec 15:07: a MacBook's
        // take connected in 0.9 s, but their broadcast went on naming the idle MacBook that had them,
        // and the take was given up). Not in the middle of a take of its own: two devices each giving
        // way to the other leaves the earbuds with neither.
        // Never during a call here: a call isn't given up for anything (seen on the rig, 2 Dec: a 6a
        // on a call gave them to a PC whose take was failing, three times in 6 s).
        if (seen.here && someoneTaking && !taking && givingTo == null && now >= releasingUntil && now - yieldedAt > YIELD_EVERY &&
            !seen.callHere
        ) {
            yieldedAt = now
            // The song here was the reason this device took them; it isn't a reason to take them
            // back (a pause takes a moment to land, and it would look like it is still playing).
            armed = false
            pausedForGiving = seen.playing
            if (seen.playing) hands.pause()
            val taker = takers.firstOrNull()
            givingTo = taker?.key
            givingKind = taker?.value?.kind
            givingWait = longestTake(givingKind)
            // Leaving while giving way is letting go, not being taken from.
            releasingUntil = now + givingWait + RELEASING_FOR
            hands.note("giving way to a device that is taking them; ${situation(now)}")
            if (self == DeviceKind.MAC && givingKind == DeviceKind.MAC) {
                hands.note("letting go now: another Mac gets them only once this one does")
                hands.release()
            } else if (self == DeviceKind.PHONE && givingKind == DeviceKind.PC && !seen.playing) {
                // A PC says it's taking them from an idle phone only once they've stayed with the
                // phone well after its link came up (see [sayTakingIfAPhoneHoldsOn]): the earbuds
                // won't leave the phone by themselves for up to 40 s, so it lets go now. Not a phone
                // that was playing: its song is paused, and it lets go once the PC has them.
                hands.note("letting go now: a PC whose link they don't take gets them only once this phone lets go")
                hands.release()
            }
        }
        givingTo?.let { taker ->
            val says = said[taker]?.state
            when {
                // They went over by themselves (the system's link is gone: the broadcast naming the
                // taker isn't enough, this device's own link is still to let go of).
                !raw.here -> {
                    givingTo = null
                    pausedForGiving = false
                    releasingUntil = now + RELEASING_FOR
                }
                // It has them: let go of this device's connection now.
                says != null && says != Beacon.State.TAKING -> {
                    givingTo = null
                    pausedForGiving = false
                    releasingUntil = now + RELEASING_FOR
                    hands.note("the device taking them has them; letting go")
                    hands.release()
                }
                // It never got them: they stay here, and what was paused for it carries on. A PC's
                // take may run longer than usual once they've gone to it late; one that has stopped
                // saying it's taking, past the usual limit, has ended without them.
                now - yieldedAt > givingWait || (says == null && now - yieldedAt > takeTimeout(givingKind)) -> {
                    givingTo = null
                    releasingUntil = 0L
                    hands.note("the device taking them didn't get them; keeping them${if (pausedForGiving) ", and carrying on what was paused for it" else ""}; ${situation(now)}")
                    if (pausedForGiving) hands.resume()
                    pausedForGiving = false
                }
            }
        }

        say(
            when {
                // For the whole of a take from a playing device (or by hand, or of free earbuds):
                // until it ends they are on their way here, not free.
                taking && takeAnnounced -> Beacon.State.TAKING
                // Taken for a sound, which is held until they arrive: busy while it starts again.
                seen.here && now < settlingUntil -> Beacon.State.BUSY
                seen.here -> Handoff.beacon(seen.playing || seen.callHere, seen.sinceTouched, now - silentSince)
                now < takingSaidUntil -> Beacon.State.TAKING
                else -> null
            },
            call = seen.here && seen.callHere,
        )

        health(raw, seen, holder, someoneTaking, now)

        if (taking) {
            if (takeNamedMeAt == NONE && namesMe(raw, namedHolder(raw)) == true) {
                takeNamedMeAt = now
                val limit = takeLimit()
                if (limit > takeTimeout(self)) hands.note("their broadcast names this device ${(now - takeStarted) / 1000} s into the take; waiting up to ${limit / 1000} s in all for their sound")
            }
            sayTakingIfAPhoneHoldsOn(raw, now)
            val limit = takeLimit()
            if (now - takeStarted > limit) takeEnded(false, "no answer in ${limit / 1000} s")
            return
        }

        val fresh = seen.heardEarbudsAgo != null && seen.heardEarbudsAgo <= EARBUDS_HEARD_FOR
        // Between two Macs, macOS decides while the other Mac is playing them. Not from an idle Mac:
        // there macOS doesn't move them for a sound here (the rig, 2 Dec: a 30 s tone never did, from
        // either MacBook; a Now Playing app got them linked only after 28 s), so this Mac takes them
        // as any device does. Nor for a call: macOS doesn't move them to a Mac in the middle of one
        // (Jeff, 2 Dec: on a Meet call on one MacBook, the AirPods stayed on the other, idle).
        val otherMacPlays = holder?.state == Beacon.State.BUSY || holder?.state == Beacon.State.TAKING
        val applesBusiness = self == DeviceKind.MAC && holder?.kind == DeviceKind.MAC && otherMacPlays && !seen.callHere
        val decision = when {
            seen.here -> Handoff.Decision.Leave(Handoff.Why.ALREADY_HERE)
            applesBusiness -> Handoff.Decision.Leave(Handoff.Why.MACOS_DECIDES)
            // Their broadcast isn't heard: where they are and whether they're worn is a guess.
            !fresh -> Handoff.Decision.Leave(Handoff.Why.NOT_HEARD)
            // A take ended without them a moment ago (called off, or failed): not again on the next
            // tick. The rig, 2 Dec: a silent call on the PC was taken for a sound, called off at once
            // ("the sound here had stopped"), and asked for again ten times a second for 24 s.
            now < takeAgainAfter -> Handoff.Decision.Leave(Handoff.Why.DID_NOT_COME)
            // They didn't come a moment ago. Trying again at once would only pause the song again
            // (a take holds what is playing until they arrive); the person can still ask for them.
            // A call here isn't a song: it tries at once (the rig, 2 Dec: a call on the PC 50 s
            // after a failed take for a tone never asked for them).
            now - failedAt < RETRY_AFTER && !seen.callHere -> Handoff.Decision.Leave(Handoff.Why.DID_NOT_COME)
            now - followFailedAt < RETRY_AFTER && !seen.playing && !seen.callHere -> Handoff.Decision.Leave(Handoff.Why.DID_NOT_COME)
            // Another device is in the middle of taking them: let it finish (two takes at once
            // pull them back and forth). A call here still goes ahead.
            someoneTaking && !seen.callHere -> Handoff.Decision.Leave(Handoff.Why.ANOTHER_TAKING)
            else -> decide(seen, holder, someoneTaking, now)
        }

        when (decision) {
            is Handoff.Decision.Wait -> {
                if (!quietWhileWaiting && now >= noQuietUntil) {
                    quietWhileWaiting = true
                    quietWaitSince = now
                    hands.quiet(true)
                }
            }
            is Handoff.Decision.Take -> {
                if (decision.why == Handoff.Why.IN_USE_HERE) followedAt = now
                // From another Mac, said aloud even when it's idle: it has to let go (see giving way).
                val fromMac = self == DeviceKind.MAC && holder?.kind == DeviceKind.MAC
                startTake(now, decision.interrupting, decision.why.name, announce = decision.interrupting || fromMac, call = seen.callHere)
            }
            is Handoff.Decision.Leave -> {
                if (quietWhileWaiting) {
                    quietWhileWaiting = false
                    hands.quiet(false)
                }
                // Say once why a sound isn't bringing them over, for whoever reads the log. Not hearing
                // them at all is said too, once the sound has lasted long enough to have taken them
                // (seen on the rig, 2 Dec: a Mac played for 27 s and said nothing).
                val unheard = decision.why == Handoff.Why.NOT_HEARD && seen.heardEarbudsAgo != null && now - playingSince > Handoff.SUSTAIN_OTHERWISE
                if (!seen.here && (fresh && seen.worn || unheard) && armed && !explained && now - playingSince > 500) {
                    explained = true
                    last = decision.why.name
                    hands.note("leaving them: ${decision.why}; ${situation(now)}")
                }
            }
        }
    }

    private fun decide(seen: Seen, holder: Said?, someoneTaking: Boolean, now: Long): Handoff.Decision {
        // A call here outranks everything but a call there, and a device the person chose by hand
        // ("Bring them here": they moved them there during the call, and meant it).
        val named = seen.holder?.takeIf { Handoff.hostFromAirPods(seen.hostState) != Handoff.Host.NONE && it != ownTag && seen.holderIsMe != true }
        val realHolder = named?.let { tag -> said.values.filter { it.tag == tag && it.state != Beacon.State.TAKING }.maxByOrNull { it.at } }
        val earbudsSay = believedHost(seen.hostState, realHolder ?: holder)
        if (seen.callHere && seen.worn && earbudsSay != Handoff.Host.ON_CALL && holder?.chosen != true) return Handoff.Decision.Take(Handoff.Why.PLAY_STARTED, interrupting = earbudsSay == Handoff.Host.PLAYING)

        val since = maxOf(playingSince, wornSince)
        val touchedAt = now - seen.sinceTouched
        // Where the platform can tell, only pressing something starts a sound: on a Mac (3 Dec)
        // YouTube's preview of a video the pointer rested on played 1.5 s under a moving pointer,
        // which read as the person starting it, and took the AirPods from the 10 Pro mid-song.
        val startedAt = seen.sincePressed?.let { now - it } ?: touchedAt
        // Interrupting a device that plays takes a press just before the sound began, not one a
        // while before: opening the page (a click) comes a few seconds before its preview plays.
        val pressedToStart = seen.sincePressed?.let { presses.any { it - since in -Handoff.PRESSED_WITHIN..Handoff.PRESSED_AFTER } }
        // Which member the earbuds themselves say they're with, when they say and it told us its
        // name for them. When they name a device that hasn't (a member this one can't hear, a
        // computer outside the garden), nothing is known of what it's doing: a PC doesn't even
        // tell the earbuds it's playing. So never treat them as free, and a sound here must win
        // as over a playing device. Seen: a phone that couldn't hear the PC took the AirPods
        // from it mid-song, because the only member it heard (a Mac with a link) said "away".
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
            startedByPerson = startedAt - since > -Handoff.STARTED_WITHIN,
            pressedToStart = pressedToStart,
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
    /**
     * What the earbuds' host byte says, except a "call" that the device they're with says isn't
     * one: their hands-free sound is up, which apps like WhatsApp for Mac bring up for plain sound
     * (seen on the rig, 2 Dec: the other MacBook's test tones read as a call, so the PC never took
     * them). Something plays there, so it counts as playing. A device that doesn't say (an older
     * version, a beacon heard without a link) leaves the earbuds' word as it is.
     */
    private fun believedHost(hostState: Int, holder: Said?): Handoff.Host {
        val earbudsSay = Handoff.hostFromAirPods(hostState)
        return if (earbudsSay == Handoff.Host.ON_CALL && holder?.call == false) Handoff.Host.PLAYING else earbudsSay
    }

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

    /**
     * The members saying they're taking the earbuds. One that has said so for longer than any take
     * lasts is stuck (its app died mid-take, or the word is stale): it's noted once and no longer
     * waited on, or given way to.
     */
    private fun takers(now: Long): List<Map.Entry<String, Said>> = said.entries.filter { (id, s) ->
        if (s.state != Beacon.State.TAKING) return@filter false
        val stuck = now - s.since > longestTake(s.kind) + TAKING_GRACE
        if (stuck && staleTaking[id] != s.since) {
            staleTaking[id] = s.since
            hands.note("check: ${id.take(6)} has said it is taking them for ${(now - s.since) / 1000} s, longer than any take; not waiting on it")
        }
        !stuck
    }

    private fun rank(state: Beacon.State): Int = when (state) {
        Beacon.State.BUSY -> 3
        Beacon.State.IDLE -> 2
        Beacon.State.AWAY -> 1
        Beacon.State.TAKING -> 0
    }

    /**
     * How long this take may run: [takeTimeout], or for a PC whose earbuds came late,
     * [PC_SOUND_AFTER_NAMED] from when their broadcast named it, up to [PC_TAKE_MOST].
     */
    private fun takeLimit(): Long {
        val usual = takeTimeout(self)
        if (self != DeviceKind.PC || takeNamedMeAt == NONE) return usual
        return (takeNamedMeAt - takeStarted + PC_SOUND_AFTER_NAMED).coerceIn(usual, PC_TAKE_MOST)
    }

    /**
     * A PC's take from an idle phone isn't said aloud, and a phone lets go only once the taker has
     * them: the earbuds follow the newest link. But not from a phone whose hands-free has just come
     * up: there they stayed with the phone 6, 12, 28 and about 40 s after the PC's link (the rig, 2 Dec
     * 17:30–17:33 and 14:55; a take of 41 s), however long the PC waited. So once this PC's link has
     * been up [PC_SAY_TAKING_AFTER] and their broadcast still names a phone, the take is said aloud,
     * and an idle phone lets go at once (see giving way). Not a Mac: the earbuds leave a Mac for a
     * PC's link by themselves (the rig: 13–23 s from the playing Mac, every time).
     */
    private fun sayTakingIfAPhoneHoldsOn(raw: Seen, now: Long) {
        if (self != DeviceKind.PC || takeAnnounced) return
        // A platform that can't tell its link counts from the take's start.
        if (takeLinkUpAt == NONE && raw.linkUp != false) takeLinkUpAt = now
        if (takeLinkUpAt == NONE || now - takeLinkUpAt < PC_SAY_TAKING_AFTER) return
        val named = namedHolder(raw) ?: return
        if (namesMe(raw, named) != false) return
        val holder = said.values.filter { it.tag == named && it.state != Beacon.State.TAKING }.maxByOrNull { it.at } ?: return
        if (holder.kind != DeviceKind.PHONE) return
        takeAnnounced = true
        takingSaidUntil = now + SAY_TAKING_FOR
        say(Beacon.State.TAKING)
        hands.note("their broadcast still names a phone ${(now - takeLinkUpAt) / 1000} s after this device's link came up; saying it is taking them, so the phone lets go")
    }

    private fun startTake(
        now: Long,
        interrupting: Boolean,
        why: String,
        announce: Boolean = interrupting,
        tells: Boolean = why != Handoff.Why.IN_USE_HERE.name,
        again: Boolean = false,
        call: Boolean = false,
    ) {
        armed = false
        taking = true
        takeWhy = why
        takeForSound = why != Handoff.Why.IN_USE_HERE.name && why != Handoff.Why.NOBODY_HAS_THEM.name
        takeInterrupting = interrupting
        takeAnnounced = announce
        takeTells = tells
        if (!again) landRetries = 0
        verifyingSince = NONE
        takeStarted = now
        takeNamedMeAt = NONE
        takeLinkUpAt = NONE
        if (interrupting) overrule.tookFromBusy(now)
        if (announce) {
            takingSaidUntil = now + SAY_TAKING_FOR
            say(Beacon.State.TAKING)
        }
        last = "Connecting"
        hands.note("taking them: $why${if (call) ", for a call" else ""}${if (interrupting) ", interrupting" else ""}${if (again) ", once more" else ""}; ${situation(now)}")
        // Decided on a sound here, read a moment ago: the platform may find it has stopped since
        // (seen on the rig, 2 Dec: a PC began a take a second after its sound stopped, and pulled
        // the earbuds from a Mac that was playing). Not once more: a take holds what plays. Not for
        // a call: a call with nobody talking is silent, and is still a call.
        val forASound = !again && !call && why in FOR_A_SOUND
        if (forASound) hands.takeForSound() else hands.take()
    }

    /**
     * While the earbuds are here (connected, their sound connected, and the output), the tag they
     * broadcast is this device's: learnt once it holds for [OWN_TAG_AFTER]. A platform that knows
     * its own address learns it at once, whenever they name it. A device with only a link to them
     * (their sound with another device) never learns that device's tag as its own.
     */
    private fun learnOwnTag(seen: Seen, now: Long) {
        val named = seen.holder?.takeIf { Handoff.hostFromAirPods(seen.hostState) != Handoff.Host.NONE }
        // A platform that knows its own address knows the tag is its own whenever they name it,
        // their sound up or not: a PC whose take linked them but got no sound (the rig, 2 Dec) was
        // named by them for a minute, and no other device knew who that was.
        if (named != null && seen.holderIsMe == true) {
            if (ownTag != named) learnt(named)
            return
        }
        // Not a tag another member says is its own: for the 2 to 3 s a device stays linked after
        // they've moved to another, they already name that one (the rig, 2 Dec: the 6a learnt the
        // PC's, and the PC, sure of it by its address, was told to forget it).
        val tag = named?.takeIf {
            seen.here && seen.holderIsMe != false && seen.outputHere != false && seen.audioUp != false &&
                tagsOf.none { (member, other) -> member != me && other == it } &&
                said.none { (member, word) -> member != me && word.tag == it }
        } ?: run {
            ownTagSeen = null
            return
        }
        if (tag != ownTagSeen) {
            ownTagSeen = tag
            ownTagSince = now
        }
        if (now - ownTagSince >= OWN_TAG_AFTER && ownTag != tag) learnt(tag)
    }

    /**
     * The garden hears this device's tag only with what it says, and the platform passes it on only
     * when it says something: so say it again now. Waiting for the next change left a PC that had
     * just learnt its tag unknown to the others for 50 s (the rig, 2 Dec), and an unknown holder
     * counts as playing, so no other device took them for a sound the person hadn't started.
     */
    private fun learnt(tag: String) {
        ownTag = tag
        hands.note("the earbuds call this device $tag")
        saying?.let(hands::say)
    }

    /** The device the earbuds' broadcast (heard lately) says has them, as its tag; null when it names none or can't be read. */
    private fun namedHolder(seen: Seen): String? = seen.holder?.takeIf {
        seen.heardEarbudsAgo != null && seen.heardEarbudsAgo <= EARBUDS_HEARD_FOR && Handoff.hostFromAirPods(seen.hostState) != Handoff.Host.NONE
    }

    /** Whether the broadcast names this device: true, false (another device), or null (no device, or which one isn't known). */
    private fun namesMe(seen: Seen, named: String?): Boolean? {
        if (named == null) return null
        seen.holderIsMe?.let { return it }
        ownTag?.let { return it == named }
        return if (said.values.any { it.tag == named } || named in tagsOf.values) false else null
    }

    /**
     * Whether the earbuds are really here: what the platform says, put right by their broadcast
     * once it has said otherwise for [HOLDER_STABLE]. Connected while the broadcast names another
     * device: this device only has a link (the sound is with that device), so it doesn't count them
     * as its own, say it has them, or decline to take them for a sound. Not connected while the
     * broadcast names this device, with the link not known to be down: they're here. Between two
     * Macs too: both list them as their output while each has a link, and the one the broadcast
     * doesn't name only has a link (the rig, 2 Dec 14:38: a MacBook counted them as here while they
     * played from the other, and never took them for its own sound).
     */
    private fun hereReally(raw: Seen, now: Long): Boolean {
        val named = namedHolder(raw)
        val me = namesMe(raw, named)
        otherNamedSince = if (raw.here && me == false) (if (otherNamedSince == NONE) now else otherNamedSince) else NONE
        meNamedSince = if (!raw.here && me == true && raw.linkUp != false) (if (meNamedSince == NONE) now else meNamedSince) else NONE
        val linkOnly = otherNamedSince != NONE && now - otherNamedSince >= HOLDER_STABLE
        val namedNow = meNamedSince != NONE && now - meNamedSince >= HOLDER_STABLE
        if (linkOnly != onlyLinked) {
            onlyLinked = linkOnly
            hands.note(
                if (linkOnly) "check: connected here, but their broadcast says another device ($named) has their sound; not counting them as here"
                else "check: their broadcast no longer says another device has them"
            )
        }
        if (namedNow != namedHere) {
            namedHere = namedNow
            if (namedNow) hands.note("check: their broadcast says this device has them, though it doesn't look connected; counting them as here")
        }
        return when {
            linkOnly -> false
            namedNow -> true
            else -> raw.here
        }
    }

    // ---- Health: the checks that run beside the rules ----

    private fun health(raw: Seen, seen: Seen, holder: Said?, someoneTaking: Boolean, now: Long) {
        val fresh = raw.heardEarbudsAgo != null && raw.heardEarbudsAgo <= EARBUDS_HEARD_FOR
        // Left alone (the person disconnected them, or both are in their case): nothing to put right.
        val minded = raw.heardEarbudsAgo != null
        val earbudsSay = Handoff.hostFromAirPods(raw.hostState)
        val named = namedHolder(raw)
        val namesMe = namesMe(raw, named)
        val namedWord = named?.let { tag -> said.values.filter { it.tag == tag && it.state != Beacon.State.TAKING }.maxByOrNull { it.at } }
        val othersClaim = said.values.any { it.state == Beacon.State.BUSY || it.state == Beacon.State.IDLE }
        // This device's to put right: the broadcast names it, or doesn't say and no other member says it has them.
        val mine = namesMe == true || (namesMe == null && !othersClaim)
        namedElsewhere = namesMe == false || (namesMe == null && named != null && othersClaim)
        // Not in the middle of a take, a give-way or a letting go.
        val calm = now >= releasingUntil && !taking && givingTo == null

        // 1. Counted as connected, with the system's link down: a stale connection. Drop it; if
        // they're worn and nobody has them, rung 5 connects them again, this device first.
        when (stale.step(if (calm) raw.here && raw.linkUp == false && raw.audioUp != true else null, now, STALE_AFTER)) {
            HealthCheck.Step.ACT -> {
                forgotAt = now
                hands.note("check: counted as connected, but the Bluetooth link to them is down; dropping that (try ${stale.tries}); ${situation(now)}")
                hands.repair(Repair.FORGET)
            }
            HealthCheck.Step.GIVE_UP -> hands.note("check: still counted as connected with the link down; leaving it")
            HealthCheck.Step.FIXED -> hands.note("check: no longer counted as connected without a link")
            HealthCheck.Step.NONE -> {}
        }

        // 2. Here and worn, but their sound isn't connected (seen: the phone took their sound down
        // with both buds in the case, and nothing brought it back when they went in). Not when the
        // link is what's left of a take that didn't bring them and nothing plays here any more: the
        // sound it was for is over, so it's let go instead (seen on the rig, 2 Dec: a PC connected
        // their sound that way 4 s after its failed take, taking them from a Mac that was playing).
        if (raw.audioUp == true || !raw.here) failedTakeLink = false
        val leftover = failedTakeLink && !seen.playing && !seen.callHere
        if (calm && leftover && raw.here && raw.audioUp == false) {
            failedTakeLink = false
            releasingUntil = now + RELEASING_FOR
            hands.note("check: a take that didn't bring them left their link up here, and nothing plays here now; letting it go; ${situation(now)}")
            hands.release()
        }
        val audioApplies = calm && seen.here && seen.worn && minded && mine && raw.linkUp != false && raw.audioUp != null && !leftover
        when (audio.step(if (audioApplies) raw.audioUp == false else null, now, AUDIO_AFTER)) {
            HealthCheck.Step.ACT -> {
                hands.note("check: they're here and worn, but their sound isn't connected; connecting it (try ${audio.tries}); ${situation(now)}")
                hands.repair(Repair.AUDIO)
            }
            HealthCheck.Step.GIVE_UP -> troubled(Trouble.Kind.NOT_PLAYING_HERE, "their sound wouldn't connect", now)
            HealthCheck.Step.FIXED -> {
                hands.note("check: their sound is connected now")
                untroubled("their sound is connected", Trouble.Kind.NOT_PLAYING_HERE)
            }
            HealthCheck.Step.NONE -> {}
        }

        // 3. Their sound is connected but isn't the output, in the minute after they came (later
        // the person may have chosen another output on purpose).
        val routeApplies = calm && seen.here && seen.worn && minded && mine && raw.audioUp == true && raw.outputHere != null && now - arrivedAt <= ROUTE_WINDOW
        when (route.step(if (routeApplies) raw.outputHere == false else null, now, ROUTE_AFTER)) {
            HealthCheck.Step.ACT -> {
                hands.note("check: their sound is connected but isn't this device's output; making it the output (try ${route.tries})")
                hands.repair(Repair.ROUTE)
            }
            HealthCheck.Step.GIVE_UP -> troubled(Trouble.Kind.NOT_PLAYING_HERE, "they wouldn't become the sound output", now)
            HealthCheck.Step.FIXED -> {
                hands.note("check: they're the sound output now")
                untroubled("they're the output", Trouble.Kind.NOT_PLAYING_HERE)
            }
            HealthCheck.Step.NONE -> {}
        }

        // 4. The link is up but the AirPods' own channel isn't (a phone's).
        val controlApplies = calm && raw.linkUp == true && raw.controlUp != null && minded
        when (control.step(if (controlApplies) raw.controlUp == false else null, now, CONTROL_AFTER)) {
            HealthCheck.Step.ACT -> {
                hands.note("check: the link is up but their control channel isn't; opening it (try ${control.tries})")
                hands.repair(Repair.CONTROL)
            }
            HealthCheck.Step.GIVE_UP -> hands.note("check: their control channel wouldn't open; leaving it")
            HealthCheck.Step.FIXED -> hands.note("check: their control channel is open")
            HealthCheck.Step.NONE -> {}
        }

        // 5. Worn, and no device has them: one device connects them (rung 5). Each waits its turn,
        // and the first says TAKING, which stops the rest.
        val outOfCase = seen.worn || now - outOfCaseAt <= OUT_OF_CASE_FOR
        val nobodyHasThem = !seen.here && fresh && outOfCase && earbudsSay == Handoff.Host.NONE && raw.holder == null
        val nobodyApplies = settings.connectWhenFree && !taking && !someoneTaking && givingTo == null && now - releasedByHandAt >= MANUAL_FOR
        val turn = freeTurn(seen, now)
        val wait = FREE_AFTER + turn * FREE_STAGGER + kindOrder() * KIND_STAGGER + tieBreak()
        freeCourse(seen, nobodyHasThem, nobodyApplies, named, namedWord, turn, wait, now)
        when (nobody.step(if (seen.here) false else if (nobodyHasThem && nobodyApplies) true else null, now, wait)) {
            HealthCheck.Step.ACT -> {
                val claims = said.entries.filter { it.value.state != Beacon.State.TAKING }
                if (claims.isNotEmpty()) hands.note("check: ${claims.joinToString { it.key.take(6) }} say${if (claims.size == 1) "s" else ""} it has them, but their broadcast says no device does")
                hands.note("check: worn, and no device has them; connecting them here (${FREE_TURNS[turn]}, try ${nobody.tries})")
                startTake(now, interrupting = false, why = Handoff.Why.NOBODY_HAS_THEM.name, announce = true, tells = false) // told only once its tries are used up (another device may take its turn)
            }
            HealthCheck.Step.GIVE_UP ->
                if (turn <= 1) troubled(Trouble.Kind.NOT_CONNECTED, "they're worn and nothing would connect them", now)
                else hands.note("check: worn, nobody has them, and they wouldn't connect here; leaving them")
            HealthCheck.Step.FIXED -> hands.note("check: they're connected here now")
            HealthCheck.Step.NONE -> {}
        }

        // 6. Taken from this device mid-song, unasked, by a device that then does nothing with
        // them (it said nothing first: an auto-connect, the system grabbing them on waking): the
        // device that was playing takes them back, and plays on. Not when the person chose that
        // device by hand, nor once it took them straight back from this one (the overrule).
        val lostLately = now - lostPlayingAt <= TAKE_BACK_WITHIN
        val holderWord = namedWord ?: holder?.takeIf { named == null }
        val takeBackApplies = lostLately && !seen.here && fresh && seen.worn && settings.switchOnPlay && !taking && !someoneTaking &&
            now - releasedByHandAt >= MANUAL_FOR
        val idleThief = holderWord != null && (holderWord.state == Beacon.State.IDLE || holderWord.state == Beacon.State.AWAY) &&
            !holderWord.chosen && earbudsSay != Handoff.Host.PLAYING && earbudsSay != Handoff.Host.ON_CALL && !overrule.active(now) &&
            !(self == DeviceKind.MAC && holderWord.kind == DeviceKind.MAC)
        when (takeBack.step(if (takeBackApplies) idleThief else null, now, TAKE_BACK_AFTER)) {
            HealthCheck.Step.ACT -> {
                lostPlayingAt = LONG_AGO
                resumeAfterTake = true
                hands.note("check: taken from this device mid-song by one that's doing nothing with them; taking them back")
                // As a take from a playing device: taken straight back, it was the person's doing.
                overrule.tookFromBusy(now)
                startTake(now, interrupting = false, why = Handoff.Why.TAKE_BACK.name, announce = true, tells = false)
            }
            HealthCheck.Step.GIVE_UP -> hands.note("check: not taking them back again")
            else -> {}
        }

        // 7. Every take is checked.
        verify(raw, seen, named, namesMe, namedWord, now)

        // 8. Nothing stays stuck. Speakers silent with nothing to wait for:
        val wantQuiet = quietWhileWaiting || quietAfterLoss
        when (quietStuck.step(raw.quieted?.let { it && !wantQuiet && !taking }, now, QUIET_STUCK_AFTER)) {
            HealthCheck.Step.ACT -> {
                hands.note("check: this device's speakers are still silent with nothing to wait for; letting them sound")
                hands.quiet(false)
            }
            HealthCheck.Step.GIVE_UP -> hands.note("check: the speakers stay silent; leaving them")
            else -> {}
        }
        // ...silent since the earbuds left, while something kept playing (the pause didn't take):
        if (quietAfterLoss && now - lostAt > QUIET_AFTER_LOSS_MOST) {
            quietAfterLoss = false
            hands.note("check: something kept playing for ${QUIET_AFTER_LOSS_MOST / 1000} s after they left; letting the speakers sound")
            hands.quiet(false)
        }
        // ...a wait for a sound to last that went on far longer than any does (a sound that keeps
        // stopping and starting): let the speakers sound, and don't silence them again at once.
        if (quietWhileWaiting && !taking && now - quietWaitSince > QUIET_WAIT_MOST) {
            quietWhileWaiting = false
            noQuietUntil = now + QUIET_WAIT_MOST * 2
            hands.note("check: silent for ${QUIET_WAIT_MOST / 1000} s waiting for a sound to last; letting the speakers sound")
            hands.quiet(false)
        }

        // What the person was told, once it no longer holds.
        trouble?.let { t ->
            when (t.kind) {
                Trouble.Kind.NOT_PLAYING_HERE -> if (!seen.here) untroubled("they left this device")
                Trouble.Kind.NOT_CONNECTED -> when {
                    seen.here && verifyingSince == NONE && raw.outputHere != false -> untroubled("they're here now")
                    now - troubleAt > TROUBLE_FOR -> untroubled("it was a while ago")
                }
            }
        }

        watching = taking || verifyingSince != NONE || nobodyHasThem || (takeBackApplies && idleThief)
    }

    /**
     * A take that said it worked is believed only once it's seen to have landed: here, the sound
     * connected and the output, and the broadcast not naming another device. Not within
     * [VERIFY_WITHIN]: tried once more, then given up with the reason. Not tried again when another
     * member that says it has them won a race to them.
     */
    private fun verify(raw: Seen, seen: Seen, named: String?, namesMe: Boolean?, namedWord: Said?, now: Long) {
        if (verifyingSince == NONE || taking) return
        val landed = seen.here && raw.outputHere != false && raw.audioUp != false && namesMe != false
        if (landed) {
            verifyingSince = NONE
            landRetries = 0
            return
        }
        if (now - verifyingSince < VERIFY_WITHIN) return
        verifyingSince = NONE
        val why = when {
            !raw.here -> "they aren't connected here"
            namesMe == false -> "their broadcast says another device ($named) has them"
            raw.audioUp == false -> "their sound didn't connect"
            raw.outputHere == false -> "they aren't this device's sound output"
            else -> "they didn't stay"
        }
        val lostRace = namesMe == false && namedWord != null
        if (landRetries < 1 && !lostRace) {
            landRetries++
            hands.note("check: the take said it worked, but $why; trying once more")
            startTake(now, takeInterrupting, takeWhy, takeAnnounced, takeTells, again = true)
            return
        }
        landRetries = 0
        chosenHere = false
        resumeAfterTake = false
        last = "Couldn't connect"
        hands.note("check: the take said it worked, but $why; giving up${if (lostRace) " (that device has them)" else ""}")
        if (takeForSound) failedAt = now else followFailedAt = now
        failedTakeLink = true
        if (takeTells && !lostRace) troubled(Trouble.Kind.NOT_CONNECTED, why, now)
    }

    /**
     * Says, once each, how rung 5 goes on this device: that it's waiting its turn (and which), that
     * it stands down because another device is connecting them, and where they went.
     */
    private fun freeCourse(seen: Seen, nobodyHasThem: Boolean, applies: Boolean, named: String?, namedWord: Said?, turn: Int, wait: Long, now: Long) {
        val taker = takers(now).firstOrNull()?.key
        val next = when {
            freeSaid.isEmpty() && !nobodyHasThem -> ""
            seen.here || taking -> ""
            nobodyHasThem && applies -> "waiting"
            nobodyHasThem && taker != null -> "standing down for $taker"
            named != null -> "went to $named"
            else -> freeSaid
        }
        if (next == freeSaid) return
        freeSaid = next
        when {
            next == "waiting" -> hands.note("check: ${if (seen.worn) "worn" else "out of the case"}, and no device has them; this device's turn: ${FREE_TURNS[turn]}, after ${wait / 100 / 10.0} s; ${situation(now)}")
            next.startsWith("standing") -> hands.note("check: ${taker?.take(6)} is connecting them; standing down")
            next.startsWith("went") -> {
                hands.note("check: they went to ${namedWord?.let { w -> said.entries.firstOrNull { it.value === w }?.key?.take(6) } ?: "the device called $named"}")
                freeSaid = ""
            }
        }
    }

    /** Whose turn it is to connect free earbuds: 0 playing or on a call, 1 in use, 2 had them last, 3 anyone. */
    private fun freeTurn(seen: Seen, now: Long): Int = when {
        seen.callHere || (seen.playing && seen.media) -> 0
        seen.sinceTouched < Handoff.IN_USE_FOR -> 1
        now - forgotAt < LAST_HOLDER_FOR || (lastHereAt != LONG_AGO && heldAt.values.all { it <= lastHereAt }) -> 2
        else -> 3
    }

    private fun kindOrder(): Int = when (self) {
        DeviceKind.PHONE -> 0
        DeviceKind.MAC -> 1
        else -> 2
    }

    private fun tieBreak(): Long = ((me.hashCode() and 0x7fffffff) % 500).toLong()

    private fun troubled(kind: Trouble.Kind, detail: String, now: Long) {
        if (trouble?.kind == kind) return
        val told = Trouble(kind, detail)
        trouble = told
        troubleAt = now
        hands.note("telling the person \"${told.title(self)}\" ($detail)")
        hands.trouble(told)
    }

    private fun untroubled(why: String, kind: Trouble.Kind? = null) {
        val told = trouble ?: return
        if (kind != null && told.kind != kind) return
        trouble = null
        hands.note("no longer telling the person \"${told.title(self)}\": $why")
        hands.trouble(null)
    }

    /**
     * The clock went back (set by hand, or by the network): every "until" and "since" may now be far
     * ahead, and would hold things off for as long. Everything waiting is cleared.
     */
    private fun clockWentBack(by: Long, now: Long) {
        hands.note("check: the clock went back ${by / 1000} s; clearing every wait")
        failedAt = LONG_AGO
        followFailedAt = LONG_AGO
        takeAgainAfter = LONG_AGO
        settlingUntil = LONG_AGO
        releasingUntil = LONG_AGO
        takingSaidUntil = LONG_AGO
        followedAt = LONG_AGO
        leftAt = LONG_AGO
        lostAt = now
        noQuietUntil = LONG_AGO
        yieldedAt = if (givingTo != null) now else LONG_AGO
        lostPlayingAt = LONG_AGO
        releasedByHandAt = LONG_AGO
        forgotAt = LONG_AGO
        arrivedAt = LONG_AGO
        outOfCaseAt = LONG_AGO
        lastHereAt = if (was?.here == true) now else LONG_AGO
        playingSince = now
        wornSince = now
        silentSince = now
        quietWaitSince = now
        troubleAt = now
        if (taking) takeStarted = now
        if (takeNamedMeAt != NONE) takeNamedMeAt = now
        if (takeLinkUpAt != NONE) takeLinkUpAt = now
        if (verifyingSince != NONE) verifyingSince = now
        otherNamedSince = NONE
        meNamedSince = NONE
        overrule.reset()
        said.clear()
        tagsOf.clear()
        heldAt.clear()
        staleTaking.clear()
        checks.forEach { it.forget() }
    }

    /** What the engine sees right now, in one line, for its notes. Member ids are cut short. */
    private fun situation(now: Long): String {
        val seen = was ?: return "nothing seen yet"
        val others = said.entries.joinToString(", ") { (id, s) -> "${id.take(6)} (${s.kind}) says ${s.state}${if (s.chosen) " (chosen)" else ""} since ${(now - s.since) / 1000} s" }.ifEmpty { "no member says anything" }
        return listOf(
            if (seen.here) "here" else "not here",
            seen.linkUp?.let { "link ${if (it) "up" else "down"}" },
            seen.audioUp?.let { "sound ${if (it) "connected" else "not connected"}" },
            seen.outputHere?.let { if (it) "the output" else "not the output" },
            seen.controlUp?.let { "control ${if (it) "up" else "down"}" },
            seen.heardEarbudsAgo?.let { "earbuds heard ${it / 1000} s ago" } ?: "earbuds not heard",
            if (seen.worn) "worn" else "not worn",
            "earbuds say host %02x".format(seen.hostState) + (seen.holder?.let { tag ->
                when {
                    tag == ownTag || seen.holderIsMe == true -> " (this device)"
                    else -> said.entries.firstOrNull { it.value.tag == tag }?.let { " (with ${it.key.take(6)})" } ?: " (with $tag, not heard)"
                }
            } ?: ""),
            if (seen.playing) "sound here for ${(now - playingSince) / 1000.0} s" else "silent here",
            "touched ${seen.sinceTouched / 1000} s ago",
            // When the last press came, against when the sound here began.
            seen.sincePressed?.let { ago ->
                val at = now - ago
                if (ago > PRESSES_KEPT) "not pressed lately"
                else if (seen.playing) "pressed %.1f s %s it began".format(java.util.Locale.ROOT, kotlin.math.abs(playingSince - at) / 1000.0, if (at <= playingSince) "before" else "after")
                else "pressed ${ago / 1000} s ago"
            },
            if (seen.callHere) "call here" else null,
            others,
        ).filterNotNull().joinToString(", ")
    }

    /** The earbuds came to this device. */
    private fun arrived(now: Long) {
        silentSince = now
        arrivedAt = now
    }

    /** The earbuds left this device. If it wasn't this device's doing, don't let its sound burst out of the speakers. */
    private fun lost(seen: Seen, now: Long) {
        // The aftermath is the sound that was playing here when they left; a device that had been
        // silent has none. The rig, 2 Dec 13:40: a PC's leftover link dropped 17 s after the earbuds
        // had gone to a phone, which read as leaving again, and the PC's own 30 s tone 4.5 s later
        // never took them.
        if (seen.playing || now - silentSince < AFTERMATH) leftAt = now
        chosenHere = false
        hands.note("they left this device${if (now < releasingUntil) " (let go)" else ""}; ${situation(now)}")
        if (overrule.lost(now, seen.playing)) hands.note("taken straight back: not taking from a playing device for a while")
        armed = false
        if (now < releasingUntil) return
        if (seen.playing) {
            lostAt = now
            // Taken mid-song, unasked: if the device that took them does nothing with them, they come back (check 6).
            if (seen.media) lostPlayingAt = now
            hands.pause()
            quietAfterLoss = true
            hands.quiet(true)
        }
    }

    private fun say(state: Beacon.State?, call: Boolean = false) {
        val choosing = chosenHere && state != null && state != Beacon.State.TAKING
        val calling = call && state == Beacon.State.BUSY
        if (state == saying && choosing == chosen && calling == onCall) return
        saying = state
        chosen = choosing
        onCall = calling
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
        private const val NONE = Long.MIN_VALUE
        private const val LONG_AGO = Long.MIN_VALUE / 4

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
         * A PC's take. On a PC with AMD Bluetooth audio offload (the rig's, 2 Dec), Windows swaps the
         * earbuds' sound endpoint for its offload one 9–15 s after the link comes up, and connects
         * their sound 20–21 s after that, by itself: 30–36 s after the link, and asking again doesn't
         * hurry it. The native take waits up to 40 s after starting: wait that long, plus a moment
         * for the answer. (On 17 Nov the same PC connected 10–13 s after asking; why is unknown.)
         */
        const val PC_TAKE_TIMEOUT = 42_000L

        /**
         * A PC's take whose earbuds went to it late keeps going until this long after their
         * broadcast first named the PC: Windows brings their sound up 30–35 s after they come,
         * whenever that is. The rig, 2 Dec: after a phone took them from the PC without the PC
         * letting go, the PC's leftover link held them off for about 20 s (until Windows dropped
         * it), and once the earbuds dropped the PC's new link and came back 13.5 s in; both takes
         * gave up at 42 s and the sound came about 5 s later.
         */
        const val PC_SOUND_AFTER_NAMED = 38_000L
        /** The longest a PC's take runs, however late they came. */
        const val PC_TAKE_MOST = 60_000L
        /** How long a PC's link to them is up, with their broadcast still naming a phone, before its take is said aloud. */
        const val PC_SAY_TAKING_AFTER = 5_000L

        /** How long a take by a device of [kind] runs when the earbuds come at once. */
        fun takeTimeout(kind: DeviceKind?): Long = if (kind == DeviceKind.PC) PC_TAKE_TIMEOUT else TAKE_TIMEOUT
        /** The longest a take by a device of [kind] can run: what the others wait on, at most. */
        fun longestTake(kind: DeviceKind?): Long = if (kind == DeviceKind.PC) PC_TAKE_MOST else TAKE_TIMEOUT
        /** After a take that didn't bring them, a sound doesn't try again for this long. */
        const val RETRY_AFTER = 60_000L
        /** After any take that ended without them, nothing starts another for this long. */
        const val TAKE_AGAIN_AFTER = 2_000L
        /** The takes decided on a sound here ([Hands.takeForSound]). */
        private val FOR_A_SOUND = setOf(Handoff.Why.PLAY_STARTED.name, Handoff.Why.SOUND_LASTED.name, Handoff.Why.NEWEST_PLAY.name)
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

        // The health checks' timings. Each gap must last its time before anything is done.
        /** The broadcast must say another device (or this one) has them this long before "here" is put right. */
        const val HOLDER_STABLE = 3_000L
        /** Counted as connected with the link down. */
        const val STALE_AFTER = 3_000L
        /** Here and worn without their sound. */
        const val AUDIO_AFTER = 4_000L
        /** Their sound here but not the output. */
        const val ROUTE_AFTER = 3_000L
        /** ...looked at only this long after they came. */
        const val ROUTE_WINDOW = 60_000L
        /** The link up without the control channel. */
        const val CONTROL_AFTER = 5_000L
        /** Worn and free, before the first turn (playing here) to connect them... */
        const val FREE_AFTER = 3_000L
        /** ...each later turn this much after ([FREE_TURNS])... */
        const val FREE_STAGGER = 1_500L
        /** ...a Mac this much after a phone, a PC twice it, and the same kinds apart by up to half a second by their ids. */
        const val KIND_STAGGER = 700L
        private val FREE_TURNS = listOf("playing here", "in use here", "this device had them last", "nobody else did")
        /** A bud seen leaving the case counts as worn, for rung 5, for this long. */
        const val OUT_OF_CASE_FOR = 60_000L
        /** A device that dropped a stale connection to them counts as having had them last for this long. */
        private const val LAST_HOLDER_FOR = 60_000L
        /** Taken from this device mid-song: taken back only within this... */
        const val TAKE_BACK_WITHIN = 30_000L
        /** ...once the device that took them has done nothing with them for this long. */
        const val TAKE_BACK_AFTER = 3_000L
        /** Presses are remembered this long ([Seen.sincePressed]). */
        private const val PRESSES_KEPT = 60_000L
        /** Two presses read this close together are one. */
        private const val SAME_PRESS = 150L
        /** After the person sent them away from this device by hand, it doesn't connect them by itself for this long. */
        const val MANUAL_FOR = 5 * 60_000L
        /** A take that said it worked must have landed within this. */
        const val VERIFY_WITHIN = 6_000L
        /** A member saying TAKING longer than its kind's take timeout plus this is stuck. */
        const val TAKING_GRACE = 5_000L
        /** Speakers silenced by hand-off with nothing to wait for, this long. */
        const val QUIET_STUCK_AFTER = 4_000L
        /** Silent after they left, while something keeps playing, at most this long. */
        const val QUIET_AFTER_LOSS_MOST = 20_000L
        /** Silent waiting for a sound to last, at most this long. */
        const val QUIET_WAIT_MOST = 5_000L
        /** What the person was told about a take that failed is taken back after this. */
        const val TROUBLE_FOR = 10 * 60_000L
        /** The clock going back by more than this clears every wait. */
        const val CLOCK_BACK = 2_000L
    }
}
