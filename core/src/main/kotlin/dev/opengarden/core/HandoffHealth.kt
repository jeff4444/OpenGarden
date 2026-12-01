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
 * One missing piece of a connection to the earbuds, which a device's health check asks the
 * platform to put right ([HandoffEngine.Hands.repair]). Each is asked for only after the gap has
 * lasted a few seconds, then again with longer waits, a few times at most.
 */
enum class Repair {
    /** The link is up and they're worn, but their sound isn't connected here (A2DP, or hands-free in a call): connect it. */
    AUDIO,

    /** Their sound is connected here but isn't this device's sound output: make it the output. */
    ROUTE,

    /** The link is up but the AirPods' own control channel isn't (a phone's): open it. */
    CONTROL,

    /** This device counts them as connected, but the system's Bluetooth link is down: drop that stale connection. */
    FORGET,
}

/**
 * Something hand-off couldn't put right by itself, for the person: a notification on a phone,
 * the earbuds' line in a computer's panel. Each comes with a way to try again
 * ([HandoffEngine.tryAgain]). [detail] is for the log, in plain words.
 */
data class Trouble(val kind: Kind, val detail: String) {
    enum class Kind {
        /** They're connected here, but the sound doesn't come out of them. */
        NOT_PLAYING_HERE,

        /** They couldn't be brought to this device. */
        NOT_CONNECTED,
    }

    /** What to tell the person, on [device] (a phone, a Mac, a PC). */
    fun title(device: DeviceKind): String = when (kind) {
        Kind.NOT_PLAYING_HERE -> "Your AirPods are connected but not playing here"
        Kind.NOT_CONNECTED -> "Couldn't connect your AirPods to ${thisOne(device)}"
    }

    /** A line under [title]. */
    fun text(device: DeviceKind): String = when (kind) {
        Kind.NOT_PLAYING_HERE -> "OpenGarden tried a few times to bring their sound to ${thisOne(device)}. Tap to try again."
        Kind.NOT_CONNECTED -> "OpenGarden tried to connect them and they didn't come. Tap to try again."
    }

    private fun thisOne(device: DeviceKind): String = when (device) {
        DeviceKind.MAC -> "this Mac"
        DeviceKind.PHONE -> "this phone"
        else -> "this PC"
    }
}

/**
 * One self-check: a problem that must last [after] ms before anything is done about it (so a
 * moment's gap never sets it off), then is acted on with growing waits ([waits]: the wait after
 * each try), and given up on once they've all passed. A problem gone for [SETTLED] counts as gone
 * (a flicker doesn't); gone for [FORGIVE_AFTER], its tries are forgotten. Given up, it is tried
 * again on its own after [GIVEN_UP_FOR], or at once when the person asks ([reset]).
 */
class HealthCheck(private val waits: List<Long>) {
    enum class Step {
        /** Nothing to do. */
        NONE,

        /** Put it right now (another try). */
        ACT,

        /** Every try is used up: tell the person, if it matters to them. */
        GIVE_UP,

        /** The problem, which was being put right, is gone. */
        FIXED,
    }

    private var badSince = NEVER
    private var goodSince = NEVER
    private var nextAt = NEVER
    private var gaveUpAt = NEVER
    private var hurryUntil = NEVER

    /** How many times it has been put right since it was last forgiven. */
    var tries = 0
        private set

    var gaveUp = false
        private set

    /**
     * One look. [bad]: the problem is there (true), isn't (false), or can't be judged now (null:
     * this check doesn't apply, which counts as gone, but never as fixed). [after]: how long it
     * must have lasted.
     */
    fun step(bad: Boolean?, now: Long, after: Long): Step {
        if (bad == true) {
            goodSince = NEVER
            if (badSince == NEVER) badSince = now
            val hurry = now < hurryUntil
            if (gaveUp) {
                if (!hurry && now - gaveUpAt < GIVEN_UP_FOR) return Step.NONE
                gaveUp = false
                tries = 0
                nextAt = NEVER
            }
            if (!hurry && (now - badSince < after || now < nextAt)) return Step.NONE
            hurryUntil = NEVER
            if (tries >= waits.size) {
                gaveUp = true
                gaveUpAt = now
                return Step.GIVE_UP
            }
            nextAt = now + waits[tries]
            tries++
            return Step.ACT
        }
        if (goodSince == NEVER) goodSince = now
        val goodFor = now - goodSince
        var step = Step.NONE
        if (badSince != NEVER && goodFor >= SETTLED) {
            badSince = NEVER
            if (bad == false && (tries > 0 || gaveUp)) step = Step.FIXED
        }
        if (goodFor >= FORGIVE_AFTER) {
            tries = 0
            gaveUp = false
            nextAt = NEVER
        }
        return step
    }

    /** Forget everything, and act at once if the problem is seen in the next few seconds: the person asked to try again. */
    fun reset(now: Long) {
        forget()
        hurryUntil = now + HURRY_FOR
    }

    /** Forget everything (the clock jumped): a problem starts its wait again. */
    fun forget() {
        badSince = NEVER
        goodSince = NEVER
        nextAt = NEVER
        gaveUpAt = NEVER
        hurryUntil = NEVER
        tries = 0
        gaveUp = false
    }

    companion object {
        private const val NEVER = Long.MIN_VALUE

        /** A problem must be gone this long to count as gone. */
        const val SETTLED = 1_000L

        /** Gone this long, its tries are forgotten. */
        const val FORGIVE_AFTER = 30_000L

        /** Given up, it is tried again by itself after this. */
        const val GIVEN_UP_FOR = 10 * 60_000L

        /** After the person asks to try again, a problem seen within this is acted on at once. */
        const val HURRY_FOR = 5_000L
    }
}
