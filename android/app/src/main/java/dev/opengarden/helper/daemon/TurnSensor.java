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

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Which way round the phone is held, from its accelerometer (PhoneTurn decides), read as the
 * shell: the screen may be off and the phone locked, a webcam on a stand. The shell's uid is
 * never idle to the sensor service, so the readings keep coming. 20 a second.
 */
final class TurnSensor implements SensorEventListener {
    private final SensorManager manager;
    private final Sensor sensor;
    private final Runnable turned;
    private final PhoneTurn decide = new PhoneTurn();
    private final CountDownLatch first = new CountDownLatch(1);
    private volatile int turn;
    private volatile float[] last;
    private volatile double angle = Double.NaN;

    private TurnSensor(SensorManager manager, Sensor sensor, Runnable turned) {
        this.manager = manager;
        this.sensor = sensor;
        this.turned = turned;
    }

    /**
     * Starts reading, calling [turned] on [handler]'s thread when the way round changes; null
     * where the phone has no accelerometer or won't let the shell read it.
     */
    static TurnSensor start(Context context, Handler handler, Runnable turned) {
        try {
            SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            Sensor acc = sm != null ? sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) : null;
            if (acc == null) return null;
            TurnSensor t = new TurnSensor(sm, acc, turned);
            if (!sm.registerListener(t, acc, 50_000, handler)) return null;
            return t;
        } catch (RuntimeException e) {
            Log.i("the phone's accelerometer can't be read: " + e.getClass().getSimpleName());
            return null;
        }
    }

    /** Waits up to [ms] for a first reading; whether one came. */
    boolean awaitFirst(long ms) {
        try {
            return first.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Degrees clockwise from natural portrait (PhoneTurn). */
    int turn() {
        return turn;
    }

    /** For the debug harness: the last reading, m/s² along x, y, z, or null. */
    float[] last() {
        return last;
    }

    /** For the debug harness: the last reading's angle, or NaN while flat or moving. */
    double angle() {
        return angle;
    }

    void stop() {
        manager.unregisterListener(this);
    }

    @Override public void onSensorChanged(SensorEvent e) {
        float[] v = e.values;
        last = new float[] {v[0], v[1], v[2]};
        boolean changed = decide.sample(v[0], v[1], v[2], e.timestamp);
        angle = decide.angle();
        turn = decide.turn();
        first.countDown();
        if (changed) turned.run();
    }

    @Override public void onAccuracyChanged(Sensor s, int accuracy) {
    }
}
