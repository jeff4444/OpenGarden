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
 * Which way round the phone is held, from its accelerometer: degrees clockwise from its natural
 * portrait, as the person facing its screen sees it turned (0 upright, 90 on its side with its
 * left edge up, 180 upside down, 270 its right edge up; OrientationEventListener's convention).
 *
 * A new way round counts once the phone has been within 25 degrees of it for 0.3 s: 20 degrees
 * either side of each diagonal belong to neither, so it can't flicker there. Lying flat (the
 * screen within about 27 degrees of level, as OrientationEventListener has it) or being shaken
 * (gravity off by more than a quarter) says nothing: the last way round stays. Until a first
 * clear reading, it is 0.
 *
 * Pure, for its tests; TurnSensor feeds it.
 */
final class PhoneTurn {
    static final double STANDARD_GRAVITY = 9.80665;
    /** A new way round only within this many degrees of it. */
    static final double WITHIN_DEGREES = 25;
    static final long HOLD_NS = 300_000_000L;

    private int turn;
    private boolean known;
    private int candidate = -1;
    private long candidateSince;
    /** The last reading's angle, degrees clockwise, or NaN while flat or moving. */
    private double angle = Double.NaN;

    int turn() {
        return turn;
    }

    /** Whether a reading has said which way round yet. */
    boolean known() {
        return known;
    }

    double angle() {
        return angle;
    }

    /**
     * One reading, m/s² along the phone's x (right), y (up) and z (out of the screen) as the
     * accelerometer gives them (+g on the side facing up), at [timestampNs]. True when the way
     * round changed.
     */
    boolean sample(float ax, float ay, float az, long timestampNs) {
        double g = Math.sqrt((double) ax * ax + (double) ay * ay + (double) az * az);
        double inPlane = (double) ax * ax + (double) ay * ay;
        if (Math.abs(g - STANDARD_GRAVITY) > 0.25 * STANDARD_GRAVITY || inPlane * 4 < (double) az * az) {
            angle = Double.NaN;
            candidate = -1;
            return false;
        }
        double a = Math.toDegrees(Math.atan2(-ax, ay));
        if (a < 0) a += 360;
        angle = a;
        int nearest = (int) (Math.round(a / 90) % 4) * 90;
        if (!known) {
            known = true;
            boolean changed = nearest != turn;
            turn = nearest;
            candidate = -1;
            return changed;
        }
        if (nearest == turn || off(a, nearest) > WITHIN_DEGREES) {
            candidate = -1;
            return false;
        }
        if (candidate != nearest) {
            candidate = nearest;
            candidateSince = timestampNs;
            return false;
        }
        if (timestampNs - candidateSince < HOLD_NS) return false;
        turn = nearest;
        candidate = -1;
        return true;
    }

    /** Degrees between two angles, 0 to 180. */
    static double off(double a, double b) {
        double d = Math.abs(a - b) % 360;
        return d > 180 ? 360 - d : d;
    }
}
