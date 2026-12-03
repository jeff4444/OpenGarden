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

package dev.opengarden.helper;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * Brings the helper back when it is found down. Runs in two forms:
 *
 *  - a one-off job right after a reboot or app update ({@link Reconnector#BOOT_JOB}), which keeps
 *    trying for a little while because Wi-Fi and Wireless debugging take a moment to come up, and
 *    asks JobScheduler to retry with backoff if they are not up yet;
 *  - a low-rate periodic safety net ({@link Reconnector#WATCHDOG_JOB}).
 *
 * A job rather than a foreground service: Android 15+ does not allow a boot receiver to start a
 * dataSync foreground service. (From ClipBridge.)
 */
public final class WatchdogJob extends JobService {
    private static final String TAG = "OpenGarden";
    private volatile boolean stopped;

    @Override
    public boolean onStartJob(JobParameters params) {
        final boolean boot = params.getJobId() == Reconnector.BOOT_JOB;
        final String tag = boot ? "boot-reconnect: " : "watchdog: ";
        new Thread(() -> {
            boolean ok = false;
            boolean refused = false;
            try {
                if (!HelperStore.isSetUp(this)) {
                    ok = true; // nothing to do until setup has been completed
                    return;
                }
                int attempts = boot ? 5 : 1;
                for (int i = 0; i < attempts && !ok && !refused && !stopped; i++) {
                    if (i > 0) Thread.sleep(8_000);
                    ok = Reconnector.ensureRunning(this, false, m -> android.util.Log.i(TAG, tag + m));
                    // A key the phone no longer accepts stays refused: trying again only wakes the phone for nothing.
                    refused = !ok && HelperLink.of(this).keyRefused();
                }
                android.util.Log.i(TAG, tag + (ok ? "helper is running"
                    : refused ? "this phone no longer accepts the key; waiting to be set up again"
                    : "not yet (is Wireless debugging on?)"));
            } catch (InterruptedException ignored) {
            } catch (Throwable t) {
                android.util.Log.w(TAG, tag + t.getClass().getSimpleName());
            } finally {
                // For the boot job, ask for a retry (with backoff) if we could not bring it up, unless
                // the phone refused the key: then nothing changes until it is set up again.
                jobFinished(params, boot && !ok && !refused);
            }
        }, boot ? "boot-reconnect" : "watchdog").start();
        return true; // work continues on the thread
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        stopped = true;
        return true; // reschedule if the system cut us off
    }
}
