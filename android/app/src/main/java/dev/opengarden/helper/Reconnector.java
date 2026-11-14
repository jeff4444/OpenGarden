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

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;

import androidx.annotation.Nullable;

import dev.opengarden.helper.adb.WirelessHelper;
import io.github.muntashirakon.adb.AdbPairingRequiredException;

/**
 * Shared logic for bringing the helper back after it stops (reboot, or it was killed). (From
 * ClipBridge; what "running" means is new: the app's own {@link HelperLink} is connected to a
 * helper that was started from the app as it is installed now.)
 */
public final class Reconnector {
    private static final String TAG = "OpenGarden";
    static final int WATCHDOG_JOB = 4782601;
    static final int BOOT_JOB = 4782602;

    private Reconnector() {
    }

    /**
     * True if the helper is up and was started from the app as it is installed now. After an app
     * update the old helper carries on with the old code until it is restarted.
     */
    public static boolean helperCurrent(Context context) {
        return HelperLink.of(context).probe() == HelperLink.Probe.CURRENT;
    }

    /**
     * If set up and the helper is down or left over from an older version of the app, connect over
     * the on-device ADB and (re)launch it. Blocking; call off the main thread. Returns true if the
     * current helper is running afterwards.
     *
     * @param force start it even if a helper that isn't this app's is answering (a debug and a
     *              release build share one helper slot; the person asking for it may take it over,
     *              the watchdog may not, or the two would take it from each other for ever)
     */
    public static boolean ensureRunning(Context context, boolean force, WirelessHelper.Log log) {
        if (!HelperStore.isSetUp(context)) return false;
        HelperLink link = HelperLink.of(context);
        HelperLink.Probe found = link.probe();
        if (found == HelperLink.Probe.CURRENT) return true;
        if (found == HelperLink.Probe.FOREIGN && !force) {
            log.line("a helper that is not this app's is running; left alone");
            return false;
        }
        // One launch at a time, app-wide. The boot job, the periodic watchdog and a screen can all
        // notice the helper is down at the same moment; whoever comes second re-checks inside the
        // lock and finds it already running.
        synchronized (WirelessHelper.class) {
            if (link.probe() == HelperLink.Probe.CURRENT) return true;
            String why = null;
            try {
                WirelessHelper.connectAndLaunch(context, "127.0.0.1", 0, log);
            } catch (Throwable t) {
                log.line("reconnect failed: " + WirelessHelper.describe(context, t));
                why = explain(context, t);
            }
            // Trust the helper's own answer, not the launcher's output.
            boolean ok = false;
            for (int i = 0; i < 16 && !ok; i++) {
                ok = link.probe() == HelperLink.Probe.CURRENT;
                if (!ok) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
            link.launchResult(ok ? null : why != null ? why : HelperText.stoppedBecause("it did not answer"));
            return ok;
        }
    }

    /** Why the helper couldn't be started, and what to do about it, in the person's terms. */
    static String explain(Context context, Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof AdbPairingRequiredException) return HelperText.STOPPED_KEY_REFUSED;
        }
        if (t instanceof WirelessHelper.NotFoundException) {
            Boolean on = wirelessDebuggingOn(context);
            if (on != null && !on) return HelperText.STOPPED_WIRELESS_OFF;
            if (!mayFindDevices(context)) return HelperText.STOPPED_NOT_ALLOWED;
            return HelperText.STOPPED_NOT_FOUND;
        }
        return HelperText.stoppedBecause(WirelessHelper.describe(context, t));
    }

    /** Whether Wireless debugging is switched on, or null if Android won't say. */
    @Nullable
    static Boolean wirelessDebuggingOn(Context context) {
        try {
            // Settings.Global.ADB_WIFI_ENABLED: not in the public API, but readable.
            return Settings.Global.getInt(context.getContentResolver(), "adb_wifi_enabled") != 0;
        } catch (Throwable t) {
            return null;
        }
    }

    /** From Android 17 an app needs the person's say-so to look for services on the local network. */
    static boolean mayFindDevices(Context context) {
        return Build.VERSION.SDK_INT < 37
                || context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * A periodic, low-rate safety net: re-launch the helper whenever it is found down. No network
     * constraint: the helper is started over the on-device adb (localhost), which needs none.
     * Never lets a scheduling failure reach the caller.
     */
    public static void scheduleWatchdog(Context context) {
        try {
            JobScheduler js = context.getSystemService(JobScheduler.class);
            if (js == null) return;
            JobInfo job = new JobInfo.Builder(WATCHDOG_JOB, new ComponentName(context, WatchdogJob.class))
                    .setPersisted(true)              // survives reboot
                    .setPeriodic(20 * 60 * 1000L)    // ~every 20 minutes (OS may widen this)
                    .build();
            js.schedule(job);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "watchdog schedule failed: " + t);
        }
    }

    /**
     * One-off job that brings the helper back right after a reboot or an app update. Expedited so it
     * runs promptly; if it fails (Wireless debugging not up yet) JobScheduler retries with backoff.
     */
    public static void scheduleBootReconnect(Context context) {
        JobScheduler js = context.getSystemService(JobScheduler.class);
        if (js == null) return;
        ComponentName job = new ComponentName(context, WatchdogJob.class);
        try {
            JobInfo expedited = new JobInfo.Builder(BOOT_JOB, job)
                    .setExpedited(true)
                    .setBackoffCriteria(10_000L, JobInfo.BACKOFF_POLICY_LINEAR)
                    .build();
            if (js.schedule(expedited) == JobScheduler.RESULT_SUCCESS) return;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "expedited boot job refused: " + t);
        }
        try {
            JobInfo regular = new JobInfo.Builder(BOOT_JOB, job)
                    .setMinimumLatency(0)
                    .setOverrideDeadline(5_000L)
                    .setBackoffCriteria(10_000L, JobInfo.BACKOFF_POLICY_LINEAR)
                    .build();
            js.schedule(regular);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "boot job schedule failed: " + t);
        }
    }

    public static void cancelWatchdog(Context context) {
        JobScheduler js = context.getSystemService(JobScheduler.class);
        if (js != null) js.cancel(WATCHDOG_JOB);
    }
}
