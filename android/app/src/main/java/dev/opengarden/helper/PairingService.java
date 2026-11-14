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

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.RemoteInput;
import androidx.core.app.ServiceCompat;

import java.net.ConnectException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.opengarden.helper.adb.AdbKeyStore;
import dev.opengarden.helper.adb.WirelessHelper;
import dev.opengarden.helper.adb.WirelessHelper.SetupException;
import me.kavishdevar.librepods.R;

/**
 * Runs the one-time wireless pairing. (From ClipBridge.)
 *
 * It puts up a notification with a reply field straight away. The person opens Android's "Pair
 * device with pairing code" dialog, swipes down the shade (which, unlike switching apps, leaves the
 * dialog and its pairing server alive) and types the code into the notification. Only then does the
 * app look up the dialog's port, pair, connect and launch the helper. Nothing here waits for or
 * reacts to the dialog appearing: the port is random per dialog, so it is looked up fresh for every
 * attempt and never remembered.
 *
 * Where it stands is told through {@link HelperLink#getState()}; this class has no screen.
 */
public final class PairingService extends Service {
    public static final String ACTION_START = "dev.opengarden.helper.START_PAIRING";
    public static final String ACTION_CODE = "dev.opengarden.helper.PAIRING_CODE";
    public static final String KEY_CODE = "code";

    private static final String TAG = "OpenGarden";
    private static final String CHANNEL = "helper_pairing";
    private static final int NOTIF = 47826;
    private static final long SESSION_MS = 10 * 60 * 1000;
    /** "123456", or "123456 34967" (code, then the port shown in the dialog). */
    private static final Pattern REPLY = Pattern.compile("^\\D*(\\d{6})(?:\\D+(\\d{4,5}))?\\D*$");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean pairing = new AtomicBoolean(false);
    private final Runnable timeout = this::onTimeout;
    private volatile boolean finished;
    private HelperLink link;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        link = HelperLink.of(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_CODE.equals(action)) {
            onReply(extractReply(intent));
            return START_NOT_STICKY;
        }
        // Start, or start again after a failed attempt: same thing either way.
        ServiceCompat.startForeground(this, NOTIF,
                buildNotification(HelperText.TYPE_CODE_TITLE, HelperText.HOW, true, true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        finished = false;
        if (!pairing.get()) link.pairingWaiting();
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, SESSION_MS);
        tryExistingKey();
        return START_NOT_STICKY;
    }

    /**
     * If this app's key is already authorised on the phone (an earlier attempt paired but then
     * failed to start the helper, or the app is being set up again), no code is needed at all.
     */
    private void tryExistingKey() {
        if (!AdbKeyStore.exists(this)) return;
        new Thread(() -> {
            try {
                WirelessHelper.connectAndLaunch(this, "127.0.0.1", 0, m -> log("existing key: " + m));
                log("existing key: already authorised, no code needed");
                main.post(this::succeed);
            } catch (Throwable t) {
                log("existing key: not usable yet (" + WirelessHelper.describe(this, t) + ")");
            }
        }, "pairing-existing-key").start();
    }

    private void onReply(@Nullable String reply) {
        if (finished) return;
        Matcher m = reply != null ? REPLY.matcher(reply) : null;
        if (m == null || !m.matches()) {
            notifyNow(HelperText.NOT_A_CODE_TITLE, HelperText.NOT_A_CODE, true);
            return;
        }
        final String code = m.group(1);
        final int port = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
        if (!pairing.compareAndSet(false, true)) return;
        link.pairingRunning();
        notifyNow(HelperText.PAIRING_TITLE, HelperText.PAIRING, false);
        new Thread(() -> {
            try {
                WirelessHelper.pairAndLaunch(this, code, port, msg -> log("pair: " + msg));
                main.post(this::succeed);
            } catch (Throwable t) {
                log("pairing failed: " + WirelessHelper.describe(this, t));
                final String why = explain(t);
                main.post(() -> {
                    pairing.set(false);
                    if (finished) return;
                    link.pairingFailed(why);
                    notifyNow(HelperText.FAILED_TITLE, why, true);
                });
            }
        }, "pairing").start();
    }

    private void succeed() {
        if (finished) return;
        finished = true;
        pairing.set(false);
        main.removeCallbacks(timeout);
        HelperStore.markSetUp(this);
        Reconnector.scheduleWatchdog(this); // keep it alive across reboots from now on
        link.pairingSucceeded();
        // Not ongoing: it stays behind when the service lets go of it, and should be swiped away.
        getSystemService(NotificationManager.class).notify(NOTIF,
                buildNotification(HelperText.DONE_TITLE, HelperText.DONE, false, false));
        main.postDelayed(() -> {
            stopForeground(Service.STOP_FOREGROUND_DETACH);
            stopSelf();
        }, 2500);
    }

    private void onTimeout() {
        if (finished || pairing.get()) return;
        giveUp(HelperText.TIMED_OUT);
    }

    /** Android's own limit on this kind of service ran out (it can't in ten minutes, but it must be answered). */
    @Override
    public void onTimeout(int startId, int fgsType) {
        if (!finished) giveUp(HelperText.TIMED_OUT);
    }

    private void giveUp(String why) {
        finished = true;
        main.removeCallbacks(timeout);
        link.pairingFailed(why);
        stopForeground(Service.STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        // If Android ended the service in the middle, don't leave "waiting for the code" showing.
        link.pairingEnded();
        super.onDestroy();
    }

    /** What went wrong, and what to do about it, in the person's terms. */
    private String explain(Throwable t) {
        if (!(t instanceof SetupException)) return HelperText.somethingWentWrong(WirelessHelper.describe(this, t));
        SetupException e = (SetupException) t;
        switch (e.stage) {
            case NO_DIALOG:
                return Reconnector.mayFindDevices(this) ? HelperText.NO_DIALOG : HelperText.NO_DIALOG_NOT_ALLOWED;
            case PAIR:
                return refused(e) ? HelperText.DIALOG_CLOSED : HelperText.CODE_REFUSED;
            case LAUNCH:
            default:
                return HelperText.pairedButNotStarted(WirelessHelper.describe(this, e.getCause()));
        }
    }

    private static boolean refused(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof ConnectException) return true;
            String m = c.getMessage();
            if (m != null && (m.contains("ECONNREFUSED") || m.contains("refused"))) return true;
        }
        return false;
    }

    private static void log(String message) {
        android.util.Log.i(TAG, "setup: " + message);
    }

    // notifications ---------------------------------------------------------

    private Notification buildNotification(String title, String text, boolean withReply, boolean ongoing) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, HelperText.CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription(HelperText.CHANNEL_DESCRIPTION);
            nm.createNotificationChannel(ch);
        }
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_opengarden)
                .setColor(0xFF1A7F45)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setOnlyAlertOnce(true);
        if (!ongoing) b.setTimeoutAfter(30_000);
        if (withReply) {
            RemoteInput remoteInput = new RemoteInput.Builder(KEY_CODE).setLabel(HelperText.REPLY_LABEL).build();
            Intent replyIntent = new Intent(this, PairReplyReceiver.class).setAction(ACTION_CODE);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, replyIntent, flags);
            NotificationCompat.Action action = new NotificationCompat.Action.Builder(
                    R.drawable.ic_opengarden, HelperText.REPLY_ACTION, pi)
                    .addRemoteInput(remoteInput)
                    .setAllowGeneratedReplies(false)
                    .build();
            b.addAction(action);
        }
        return b.build();
    }

    private void notifyNow(String title, String text, boolean withReply) {
        getSystemService(NotificationManager.class).notify(NOTIF, buildNotification(title, text, withReply, true));
    }

    @Nullable
    private static String extractReply(Intent intent) {
        android.os.Bundle results = RemoteInput.getResultsFromIntent(intent);
        if (results != null) {
            CharSequence c = results.getCharSequence(KEY_CODE);
            if (c != null) return c.toString().trim();
        }
        String direct = intent.getStringExtra(KEY_CODE); // also accept a plain extra (testing)
        return direct != null ? direct.trim() : null;
    }

    /**
     * Deliver a reply to the running service (from PairReplyReceiver). The service is already in the
     * foreground when a real reply arrives, so this start is allowed; we guard anyway so a stray
     * reply after the service has stopped can never crash the app.
     */
    public static void deliverCode(Context context, @Nullable String code) {
        Intent i = new Intent(context, PairingService.class).setAction(ACTION_CODE).putExtra(KEY_CODE, code);
        try {
            context.startService(i);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "pairing reply ignored (service not running): " + t.getClass().getSimpleName());
        }
    }

    public static void start(Context context) {
        context.startForegroundService(new Intent(context, PairingService.class).setAction(ACTION_START));
    }
}
