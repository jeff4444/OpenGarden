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

import java.util.Arrays;

/**
 * The webcam's picture (an exact plan) made upright, unmirrored and exactly the size asked,
 * however the phone is held: the sums CameraFrames draws with and CameraCapture chooses and
 * focuses with. Pure, for its tests.
 *
 * "Turn" is how the phone is held, degrees clockwise from its natural portrait (PhoneTurn). A
 * camera's sensor sits at its own orientation (SENSOR_ORIENTATION): its picture, turned that
 * much clockwise, is upright on the phone held naturally. Held at a turn, the back camera's
 * picture wants that much more, a front camera's that much less (it faces the other way): the
 * same sum as the camera's JPEG_ORIENTATION. The output keeps its own size and shape, always:
 * the upright picture is cropped about its middle to that shape, never squashed or bordered.
 */
final class Upright {
    private Upright() {
    }

    /** Degrees clockwise the sensor's picture turns to stand upright, held at [turn]; a front camera's is then the true view, unmirrored. */
    static int total(int sensorOrientation, boolean front, int turn) {
        int t = front ? sensorOrientation - turn : sensorOrientation + turn;
        return ((t % 360) + 360) % 360;
    }

    /** The share of the upright picture kept, across and down (one of them 1), for an output of [outW] x [outH]. */
    static double[] keep(int streamW, int streamH, int total, int outW, int outH) {
        boolean turned = total % 180 != 0;
        double uw = turned ? streamH : streamW, uh = turned ? streamW : streamH;
        double kw = Math.min(uw, uh * outW / outH);
        double kh = kw * outH / outW;
        return new double[] {kw / uw, kh / uh};
    }

    /** The part of the stream kept, in its own pixels: {left, top, width, height}. */
    static double[] rect(int streamW, int streamH, int total, int outW, int outH) {
        double[] k = keep(streamW, streamH, total, outW, outH);
        boolean turned = total % 180 != 0;
        double rw = streamW * (turned ? k[1] : k[0]);
        double rh = streamH * (turned ? k[0] : k[1]);
        return new double[] {(streamW - rw) / 2, (streamH - rh) / 2, rw, rh};
    }

    /**
     * A point of the output (fractions, top left 0,0) as a point of the stream (fractions of its
     * own picture, top left 0,0), cropped by [keepX] x [keepY] and turned [total] (see above).
     */
    static float[] streamPoint(float u, float v, double keepX, double keepY, int total) {
        u = (float) (0.5 + (u - 0.5) * keepX);
        v = (float) (0.5 + (v - 0.5) * keepY);
        switch (total) {
            case 90: return new float[] {v, 1 - u};
            case 180: return new float[] {1 - u, 1 - v};
            case 270: return new float[] {1 - v, u};
            default: return new float[] {u, v};
        }
    }

    /**
     * Into [m] (4x4, column-major): what takes the output's texture coordinates (0 to 1, y up)
     * to the picture the camera marks upright for the phone held naturally, the input of
     * SurfaceTexture's matrix. That picture is the stream a quarter turned ([quarter]: its sides
     * swap) and, for a front camera, mirrored ([mirrored]). The output's point is turned [turn]
     * anticlockwise into it (the picture clockwise into the output), unmirrored and cropped
     * about the middle to fill [outW] x [outH].
     */
    static void glCrop(float[] m, boolean quarter, boolean mirrored, int turn, int inW, int inH, int outW, int outH) {
        float natural = quarter ? (float) inH / inW : (float) inW / inH;
        float upright = turn % 180 != 0 ? 1 / natural : natural;
        float outAspect = (float) outW / outH;
        float kx = 1, ky = 1;
        if (upright > outAspect) kx = outAspect / upright;
        else ky = upright / outAspect;
        float fx = mirrored ? -kx : kx;
        int c = cos(turn), s = sin(turn);
        // Turn anticlockwise (y up) after unmirroring and cropping in the output's own frame.
        float a00 = c * fx, a01 = -s * ky, a10 = s * fx, a11 = c * ky;
        Arrays.fill(m, 0);
        m[0] = a00;
        m[1] = a10;
        m[4] = a01;
        m[5] = a11;
        m[10] = 1;
        m[12] = 0.5f - 0.5f * (a00 + a01);
        m[13] = 0.5f - 0.5f * (a10 + a11);
        m[15] = 1;
    }

    private static int cos(int degrees) {
        switch (((degrees % 360) + 360) % 360) {
            case 0: return 1;
            case 180: return -1;
            default: return 0;
        }
    }

    private static int sin(int degrees) {
        switch (((degrees % 360) + 360) % 360) {
            case 90: return 1;
            case 270: return -1;
            default: return 0;
        }
    }

    /**
     * The camera's stream for an exact picture of [w] x [h] at [fps]: of [sizes] ({width, height,
     * top fps} each), the index of the smallest that, turned upright ([turned]: its sides swap)
     * and cropped to [w] x [h]'s shape, still has [w] pixels across, so it is only ever scaled
     * down, at the rate asked (30 at least); when none has enough, the one that comes nearest.
     * -1 for none. Held on its side, a landscape picture has the stream's long side across: the
     * Pixel 6a's 1280x720 and 1920x1080, which stream at 60 too. Held upright, 1280 across
     * needs a 4:3 stream's long side (1920x1440). Smallest, not one that streams at 60 when a
     * bigger one does: 2688x1512 for an upright 1280x720 managed 48.6 fps of 60 on the 6a.
     */
    static int choose(int[][] sizes, int w, int h, int fps, boolean turned) {
        int best = -1;
        double[] bestKey = null;
        for (int i = 0; i < sizes.length; i++) {
            int sw = sizes[i][0], sh = sizes[i][1], top = sizes[i][2];
            if (Math.max(sw, sh) > 4096 || (sw & 1) != 0 || (sh & 1) != 0) continue;
            double uw = turned ? sh : sw, uh = turned ? sw : sh;
            double keep = Math.min(uw, uh * w / h);
            boolean enough = keep >= w - 1;
            boolean quick = top >= Math.min(fps, 30);
            double area = (double) sw * sh;
            double[] key = {quick ? 0 : 1, enough ? 0 : 1, enough ? area : -keep};
            if (best < 0 || less(key, bestKey)) {
                best = i;
                bestKey = key;
            }
        }
        return best;
    }

    private static boolean less(double[] a, double[] b) {
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return a[i] < b[i];
        return false;
    }
}
