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
 * Hand-off: which device should have the earbuds. The rules live here, once, and the phone, the
 * Mac and the PC all run exactly this; each only supplies what it can observe and carries out the
 * answer.
 *
 * Earbuds such as AirPods stay connected to one of our devices at a time and let the newest
 * connection win, so "taking" them is connecting to them. Which device should have them is a
 * ladder, highest first:
 *
 * 1. **A call.** A device ringing or in a call takes them, unless the one that has them is on a
 *    call too. Nothing takes them from a call.
 * 2. **Media the person started**: music, a video, a podcast, a game. It takes them from a device
 *    that is idle at once (the person just pressed play). From a device that is playing too, the
 *    newest wins, but only if the person is using this device, it keeps going 1.5 s, and that
 *    device didn't just take them straight back (then not for two minutes: the person meant it).
 * 3. **Notifications and other short sounds never move them**: a chime plays where it is. A sound
 *    the device can't tell is media must keep going 1.5 s first, which chimes don't.
 * 4. **Idle: they stay where they are.** On any device of the garden the earbuds stay put until
 *    another device needs them (a call, media the person starts there); a device merely being
 *    used is no reason to move them. (Following the device in use is a switch, off unless the
 *    person turns it on; then it applies only when the device that has them says nobody is using
 *    it.)
 * 5. **Worn, and no device has them** (in the ears, or a bud just out of the case as a phone saw,
 *    their broadcast naming no device, for a few seconds): exactly one device connects them. Each
 *    device waits its turn, so two never try at once, and says TAKING when it starts, which stops
 *    the rest (they say they stand down); if it fails, the next in turn tries. First the device
 *    playing (or on a call), then the device in use, then the device that had them last, then any
 *    device, phones first, a Mac next, a PC last. (A phone used to connect at once on seeing a bud
 *    leave the case; two phones both did, and the AirPods went to whichever won.)
 *
 * What the device that has them is doing comes from that device itself (its word over the garden,
 * or its beacon) and from the earbuds' own broadcast, which says whether their device plays or is
 * on a call and which device it is. When the broadcast names a device that hasn't said anything,
 * nothing is assumed: they're never "free", and a sound here must win as over a playing device.
 *
 * **Beside the rules, every device checks itself** every look ([HandoffEngine], [HealthCheck]),
 * and puts right what it finds, each gap only once it has lasted a few seconds, with growing waits
 * and a few tries at most, every step written to the hand-off log:
 * - **Connected means fully connected.** Counted as connected with the system's link down: the
 *   stale connection is dropped. Link up and worn but no sound connected: the sound is connected.
 *   Sound connected but not the output, just after they came: made the output. Link up but the
 *   AirPods' control channel down (a phone): opened.
 * - **The holder is real.** The earbuds' broadcast names the device that has their sound. A device
 *   with only a link, while the broadcast names another, stops counting them as its own (so a
 *   sound there can still take them); one the broadcast names counts them as here.
 * - **The right device has them.** Taken mid-song, unasked, by a device that then does nothing
 *   with them, the device that was playing takes them back and plays on, unless the person chose
 *   that device ("Bring them here") or it took them straight back (the overrule).
 * - **Every take is checked.** A take that says it worked must, within seconds, have them here,
 *   as the output, and named by their broadcast; if not, it is tried once more, then given up.
 * - **Nothing stays stuck**: a device saying TAKING for longer than any take lasts, speakers left
 *   silent, a song held for a give-way that never happened, waits left over when the clock went back.
 * - **What can't be fixed is said**, with a way to try again ([Trouble]).
 */
object Handoff {
    /** What the device that has the earbuds is doing, from the best information to hand. */
    enum class Host { NONE, IDLE, PLAYING, ON_CALL }

    /** The person's switches for this. */
    data class Settings(
        /** Take the earbuds when something starts playing here. */
        val switchOnPlay: Boolean = true,
        /** ...even while the other device is playing. */
        val takeFromBusy: Boolean = true,
        /**
         * Bring them to the device in use while nothing plays. Off unless the person turns it on:
         * on a device of their garden the earbuds stay put until another one needs them (a call,
         * media they start), so a device merely being used is no reason to move them.
         */
        val follow: Boolean = false,
        /** Connect them when they're worn and no device has them (rung 5). */
        val connectWhenFree: Boolean = true,
    )

    /** What one device can see at one moment. Times are in milliseconds. */
    data class Situation(
        /** The earbuds are connected to this device. */
        val here: Boolean,
        /** They are in someone's ears, as far as recent information says. */
        val worn: Boolean,
        val host: Host,
        /** The device that has them says nobody is using it (its beacon is [Beacon.State.AWAY]). */
        val hostAway: Boolean = false,
        /** Media or a call is sounding on this device, and for how long it has been. */
        val soundHere: Boolean = false,
        val soundFor: Long = 0,
        /** The person started that sound: they touched this device just before it began, or since. */
        val startedByPerson: Boolean = false,
        /**
         * They pressed something (a click, a tap, a key) at most [PRESSED_WITHIN] before the sound
         * began, or a moment after. Only that lets it interrupt a device that is playing: a page's
         * preview plays when the pointer rests on a video, a few seconds after the click that
         * opened the page. Null when the device can't tell a press from moving the pointer:
         * [startedByPerson] stands alone then.
         */
        val pressedToStart: Boolean? = null,
        /**
         * The sound is known to be media: a player's or a browser's, not a notification's or an
         * app's chime. Only then does a touch just before it make it take at once; a device that
         * can't tell says false, and its sounds must last [SUSTAIN_OTHERWISE] first.
         */
        val soundIsMedia: Boolean = false,
        /** The person is using this device right now. */
        val inUse: Boolean = false,
        /** The other device took the earbuds straight back a few minutes ago ([Overrule]). */
        val overruled: Boolean = false,
        /** How long since this device last brought the earbuds over ahead of time. */
        val sinceFollowed: Long = Long.MAX_VALUE,
    )

    enum class Why {
        ALREADY_HERE, NOT_WORN, NOTHING_PLAYING, SWITCHED_OFF,
        HOST_ON_CALL, HOST_PLAYING, NOT_STARTED_BY_PERSON, OVERRULED, DID_NOT_COME, ANOTHER_TAKING,
        PLAY_STARTED, SOUND_LASTED, NEWEST_PLAY, IN_USE_HERE,
        /** Worn, and no device has them (rung 5). */
        NOBODY_HAS_THEM,
        /** Taken from this device mid-song by one that then did nothing with them. */
        TAKE_BACK,
        /** Their broadcast hasn't been heard lately, so nothing is known of where they are. */
        NOT_HEARD,
        /** Another Mac is playing them: between two Macs that's macOS's to decide. */
        MACOS_DECIDES,
    }

    sealed interface Decision {
        /** Leave the earbuds where they are. */
        data class Leave(val why: Why) : Decision

        /**
         * On course to take them once the sound has lasted [more] ms longer. Keep this device's
         * own speakers quiet meanwhile, so nothing plays out loud if the answer becomes [Take].
         */
        data class Wait(val more: Long, val why: Why) : Decision

        /** Take them now. [interrupting]: the other device is playing, so tell it first. */
        data class Take(val why: Why, val interrupting: Boolean = false) : Decision
    }

    /** A sound must last this long before it moves the earbuds when the person just started it... */
    const val SUSTAIN_STARTED = 150L
    /** ...and this long when they didn't, or when it would interrupt the other device. */
    const val SUSTAIN_OTHERWISE = 1_500L
    /** A touch this close before a sound began counts as starting it. */
    const val STARTED_WITHIN = 5_000L
    /**
     * To interrupt a device that is playing, a press must come at most this long before the sound
     * began: a click on play, a key, a video opened from a list. Opening YouTube and resting the
     * pointer on a video starts its preview only after the page has loaded and the pointer has
     * rested a moment, a few seconds after the click.
     */
    const val PRESSED_WITHIN = 2_500L
    /** ...or at most this long after it was first seen: a look at this device comes every so often. */
    const val PRESSED_AFTER = 1_000L
    /** A device says it is in use for this long after the last touch... */
    const val IN_USE_FOR = 10_000L
    /** ...and offers the earbuds ("away") only once it has also been silent this long: a press on a stem may be about to resume what was paused there. */
    const val AWAY_AFTER_SILENT = 60_000L
    /** Bring the earbuds over ahead of time no more often than this. */
    const val FOLLOW_EVERY = 20_000L

    fun decide(now: Situation, settings: Settings = Settings()): Decision {
        if (now.here) return Decision.Leave(Why.ALREADY_HERE)
        if (!now.worn) return Decision.Leave(Why.NOT_WORN)
        if (!now.soundHere) {
            val free = now.host == Host.IDLE && now.hostAway
            return if (settings.follow && now.inUse && free && now.sinceFollowed >= FOLLOW_EVERY) {
                Decision.Take(Why.IN_USE_HERE)
            } else {
                Decision.Leave(Why.NOTHING_PLAYING)
            }
        }
        if (!settings.switchOnPlay) return Decision.Leave(Why.SWITCHED_OFF)
        return when (now.host) {
            Host.ON_CALL -> Decision.Leave(Why.HOST_ON_CALL)
            Host.PLAYING -> when {
                !settings.takeFromBusy -> Decision.Leave(Why.HOST_PLAYING)
                !now.startedByPerson || now.pressedToStart == false -> Decision.Leave(Why.NOT_STARTED_BY_PERSON)
                now.overruled -> Decision.Leave(Why.OVERRULED)
                else -> after(SUSTAIN_OTHERWISE, now, Why.NEWEST_PLAY, interrupting = true)
            }
            Host.NONE, Host.IDLE ->
                // A chime while the person types counts as "started by the person" too: only media
                // gets the quick take; anything else must last longer than a notification does.
                if (now.startedByPerson && now.soundIsMedia) after(SUSTAIN_STARTED, now, Why.PLAY_STARTED, interrupting = false)
                else after(SUSTAIN_OTHERWISE, now, Why.SOUND_LASTED, interrupting = false)
        }
    }

    private fun after(sustain: Long, now: Situation, why: Why, interrupting: Boolean): Decision =
        if (now.soundFor >= sustain) Decision.Take(why, interrupting) else Decision.Wait(sustain - now.soundFor, why)

    /** What a device that has the earbuds should say about itself (see [Beacon]). */
    fun beacon(busy: Boolean, sinceTouched: Long, sinceSound: Long): Beacon.State = when {
        busy -> Beacon.State.BUSY
        sinceTouched < IN_USE_FOR || sinceSound < AWAY_AFTER_SILENT -> Beacon.State.IDLE
        else -> Beacon.State.AWAY
    }

    /**
     * What AirPods say their host is doing: one byte of flags in their Bluetooth LE broadcast.
     * Seen on firmware 9B47: 00 no host; 04, 08 and 0C a host that is silent; 05, 09 and 0D the
     * same with media playing (bit 0); 06 and 07 a call (bit 1).
     */
    fun hostFromAirPods(state: Int): Host = when {
        state == 0 -> Host.NONE
        state and 0x02 != 0 -> Host.ON_CALL
        state and 0x01 != 0 -> Host.PLAYING
        else -> Host.IDLE
    }

    /**
     * Remembers being overruled: this device took the earbuds from one that was playing, and
     * that device took them straight back mid-song. That take was wrong, so don't interrupt
     * again for a while.
     */
    class Overrule {
        private var tookFromBusyAt = Long.MIN_VALUE
        private var until = Long.MIN_VALUE

        /** This device just took the earbuds from a device that was playing. */
        fun tookFromBusy(now: Long) {
            tookFromBusyAt = now
        }

        /** The earbuds just left this device; [stillPlaying]: it was in the middle of playing. Returns whether that counts as being overruled. */
        fun lost(now: Long, stillPlaying: Boolean): Boolean {
            val overruled = stillPlaying && tookFromBusyAt != Long.MIN_VALUE && now - tookFromBusyAt < WITHIN
            tookFromBusyAt = Long.MIN_VALUE
            if (overruled) until = now + FOR
            return overruled
        }

        fun active(now: Long): Boolean = now < until

        /** Forgets it all (the clock went back, and "until" may be far ahead). */
        fun reset() {
            tookFromBusyAt = Long.MIN_VALUE
            until = Long.MIN_VALUE
        }

        companion object {
            /**
             * Taken back within this counts. Devices fighting over them do it in a second or two;
             * a person switching back and forth on purpose takes longer (16 s, seen on a 6a and a
             * Mac), and shouldn't be held to the first device for minutes.
             */
            const val WITHIN = 8_000L
            const val FOR = 120_000L
        }
    }
}
