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
package dev.opengarden.helper.daemon;

/**
 * Whether a camera that can also run at 60 fps should, from what its results say: the camera
 * gets a picture to us about half as late at 60 (its processing keeps pace with the frames), and
 * the encoder still takes 30 of them a second. 60 fps leaves at most 16.6 ms to expose a picture,
 * so it is worth it only while the light needs less than that.
 *
 * Up to 60: while at the session's own rate, the exposure has stayed at most 15 ms with the gain
 * below 90% of the sensor's top analog gain, for 2 s (then 60 fps changes neither: the picture
 * stays as bright). Back: while at 60, the exposure has filled the frame (95% of 16.6 ms, so the
 * camera wanted longer) or the gain reached its top, for 1 s. The gap between those, the settling
 * time after a switch, and a wait that doubles each time 60 fps doesn't last 10 s (up to a minute)
 * keep it from going back and forth.
 *
 * Fed with every result, in order, on the camera's thread; pure, for its tests.
 */
final class CameraPace {
    /** The frame at 60 fps, ns. */
    static final long FAST_FRAME_NS = 1_000_000_000L / 60;
    /** Up only while the exposure at the session's rate fits 60 fps with room to spare. */
    static final long UP_EXPOSURE_NS = 15_000_000L;
    /** Back once the exposure at 60 fps fills this much of the frame: the camera wants more. */
    static final long DOWN_EXPOSURE_NS = FAST_FRAME_NS * 95 / 100;
    static final double UP_GAIN = 0.9, DOWN_GAIN = 0.97;
    static final long UP_HOLD_NS = 2_000_000_000L;
    static final long DOWN_HOLD_NS = 1_000_000_000L;
    /** After a switch, results at the new rate count only from this long after the first. */
    static final long SETTLE_NS = 500_000_000L;
    /** Back down sooner than this after going up doubles the next wait to go up. */
    static final long FLAP_NS = 10_000_000_000L;
    static final long MAX_UP_HOLD_NS = 64_000_000_000L;

    enum Move { STAY, UP, DOWN }

    private final int maxAnalog;
    private boolean fast;
    /** The first result at the current rate's time, or -1. */
    private long atRateFrom = -1;
    /** Since when the wish to switch has held, or -1. */
    private long since = -1;
    private long upHold = UP_HOLD_NS;
    private long fastFrom = -1;

    /** @param maxAnalogSensitivity the sensor's top analog gain (SENSOR_MAX_ANALOG_SENSITIVITY) */
    CameraPace(int maxAnalogSensitivity) {
        maxAnalog = maxAnalogSensitivity;
    }

    boolean fast() {
        return fast;
    }

    /** The wait to go up now, ns (it grows when 60 fps hasn't lasted). */
    long upHold() {
        return upHold;
    }

    /** Set to [fast] by the caller (a start, or a forced choice); counting starts afresh. */
    void set(boolean fast, long nowNs) {
        if (fast && !this.fast) fastFrom = nowNs;
        this.fast = fast;
        since = -1;
        atRateFrom = -1;
    }

    /**
     * One result: its sensor timestamp, exposure (ns), sensitivity (ISO), the ISP's digital boost
     * (100 = none) and whether it was taken at 60 fps. Says whether to switch now; on UP or DOWN
     * it has taken the new rate as its own, and the caller asks the camera for it.
     */
    Move result(long timestampNs, long exposureNs, int sensitivity, int boost, boolean takenFast) {
        // A switch's pictures already on their way, at the old rate: they say nothing.
        if (takenFast != fast) {
            since = -1;
            return Move.STAY;
        }
        if (atRateFrom < 0) atRateFrom = timestampNs;
        if (timestampNs - atRateFrom < SETTLE_NS) {
            since = -1;
            return Move.STAY;
        }
        // Digital boost comes after the analog gain is used up: count it with the gain.
        double gain = sensitivity * Math.max(100, boost) / 100.0;
        boolean wish = fast
                ? exposureNs >= DOWN_EXPOSURE_NS || gain >= DOWN_GAIN * maxAnalog
                : exposureNs <= UP_EXPOSURE_NS && gain < UP_GAIN * maxAnalog;
        if (!wish) {
            since = -1;
            return Move.STAY;
        }
        if (since < 0) since = timestampNs;
        if (timestampNs - since < (fast ? DOWN_HOLD_NS : upHold)) return Move.STAY;
        if (fast) {
            upHold = timestampNs - fastFrom < FLAP_NS ? Math.min(upHold * 2, MAX_UP_HOLD_NS) : UP_HOLD_NS;
        } else {
            fastFrom = timestampNs;
        }
        fast = !fast;
        since = -1;
        atRateFrom = -1;
        return fast ? Move.UP : Move.DOWN;
    }
}
