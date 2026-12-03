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

import android.content.ClipData;
import android.content.ClipDescription;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dev.opengarden.core.Clipboard;
import dev.opengarden.core.GardenKey;
import dev.opengarden.core.SecureChannel;

/**
 * OpenGarden's helper: the app's hands as the shell user. Started from the installed app file:
 *
 *   CLASSPATH=<apk> app_process / --nice-name=opengardend dev.opengarden.helper.daemon.Main <state dir>
 *
 * It listens for clipboard changes and reads and writes the clipboard, which an ordinary app
 * cannot do in the background. It decides nothing and talks to no other device: the app holds the
 * links to the garden, and this serves the app over one local connection (127.0.0.1), which is
 * authenticated and encrypted with core's SecureChannel under a token only the app and this hold
 * (asked of the app itself, see {@link AppToken}). Nothing is ever sent outside that channel. It
 * has no UI and no Android Context.
 *
 * On the channel, channel 1 carries one JSON object per frame and channel 2 raw item bytes:
 *
 *   to the app    {"t":"hello","version","apk","pid","awake"}      once, right after the handshake
 *                 {"t":"awake","on"}                               the screen turned on or off
 *                 {"t":"copied","id","sensitive","items":[...]}    the person copied something;
 *                   then the items' bytes on channel 2, then {"t":"end","id"}; a newer copy before
 *                   "end" abandons this one with {"t":"cancel","id"}
 *   from the app  {"t":"write","id","sensitive","items":[...]}, bytes on channel 2, {"t":"end","id"}
 *                   answered with {"t":"wrote","id","ok"}
 *                 {"t":"share","on"}   whether the person wants what they copy shared. While they
 *                   don't (and until the app has said), a copy isn't even read.
 *
 * It also holds the virtual head tracker that lets Android's own spatial audio follow the head
 * through AirPods: only the shell may make one (through /dev/uhid).
 *   from the app  {"t":"head.start","mac"}    answered with {"t":"head.started","ok"}
 *                 poses on channel 3: seven 32-bit numbers (see UhidHeadTracker.sendPose)
 *                 {"t":"head.stop"}
 *   to the app    {"t":"head.host","state"}   what Android last asked of the sensor, when it changes
 * The head tracker goes when the app's connection does.
 *
 * And it can make the AirPods' mic the phone's microphone for other apps (see MicInjector): only
 * the shell may change where recordings come from.
 *   from the app  {"t":"mic.on","rate"}   answered with {"t":"mic.ready","ok"}
 *                 the AirPods' mic, decoded, on channel 4: 16-bit mono at that rate
 *                 {"t":"mic.off"}
 *   to the app    {"t":"mic.wanted","on"}   an app started or stopped recording through it
 * The microphone goes back to the phone's own when the app's connection does.
 *
 * And live sessions (see LiveHub): the phone's screen, mirrored or on a separate display, one
 * app's sound and picture, and input, for the app to relay to a watcher. Only the shell may
 * capture the screen without asking every time, take other apps' sound, and put input in.
 *   from the app  {"t":"live.start","slot","kind",...}, live.stop, live.keyframe, live.bitrate,
 *                 live.switch, live.divert, live.pause, live.offer; input on channel 7
 *   to the app    live.started, live.format, live.audio, live.ended, live.offer;
 *                 pictures on channel 5, sound on channel 6
 * They all stop when the app's connection does.
 *
 * And the camera window (see CameraWindows): another garden device's camera as the front camera
 * of one app, run on a display of a virtual device's own inside OpenGarden's window. Only the
 * shell may make the virtual device. The window's Surfaces and touches go over Binders, handed
 * through the app's provider.
 *   from the app  {"t":"camwin.open","nonce",...}, {"t":"camwin.close"}
 * A window lasts as long as the app's Binder does.
 *
 * Most of the clipboard handling is ClipBridge's helper, kept as it was.
 */
public final class Main {
    static final String VERSION = me.kavishdevar.librepods.BuildConfig.VERSION_NAME;
    /** The app file this helper was started from. It moves whenever the app is updated. */
    static final String APK = System.getenv("CLASSPATH");
    /** Where the app connects. Binding it is also the single-instance lock. (ClipBridge's own helper has 47824.) */
    static final int PORT = 47826;
    /**
     * Where it listens, in order: the first unless an app took it first (security #16). Another
     * helper on one of them (the shell's own uid) means this one isn't needed. HelperStore.PORTS
     * is the same list, which the app tries in turn.
     */
    static final int[] PORTS = {PORT, 47836, 47846};
    /** This end's name on the channel; the app is ...02. */
    static final String SELF_ID = "00000000000000000000000000000001";
    static final int CH_JSON = 1;
    static final int CH_DATA = 2;
    static final int CH_HEAD = 3;
    static final int CH_MIC = 4;
    /** Live sessions: pictures out, sound out, input in (see LiveHub). */
    static final int CH_VIDEO = 5;
    static final int CH_SOUND = 6;
    static final int CH_INPUT = 7;
    /** A photo's bytes, for live.photo: `slot | 0 | offset (int64) | bytes`. */
    static final int CH_PHOTO = 8;
    static final int CHUNK = 256 * 1024;
    static final String LABEL = "OpenGarden";
    static final String EXTRA_SUPPRESS_OVERLAY = "com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY";
    static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";
    static final int MAX_FILES = Clipboard.MAX_FILES;
    static final long MAX_BYTES = Clipboard.MAX_BYTES;
    /** How long a copy made while no app is connected is kept for it. */
    private static final long KEEP_UNSENT_MS = 60_000;
    /** Connections still proving who they are, at most; any app on the phone can open one. */
    private static final int MAX_HANDSHAKES = 4;

    static final String TEXT = "TEXT";
    static final String HTML = "HTML";
    static final String FILE = "FILE";

    static final class Item {
        String kind; // TEXT | HTML | FILE
        String mime;
        String name;
        long size;
        byte[] data; // text / html
        File file;   // file
    }

    static final class Clip {
        String id;
        boolean sensitive;
        String sig;
        final List<Item> items = new ArrayList<>();

        long total() {
            long t = 0;
            for (Item i : items) t += i.size;
            return t;
        }

        /** Sizes and types only: safe to log. */
        String describe() {
            StringBuilder sb = new StringBuilder();
            for (Item i : items) sb.append(i.kind).append('(').append(i.mime).append(',').append(i.size).append(") ");
            return sb.toString().trim();
        }
    }

    /** The one connection to the app. */
    static final class Session {
        final Socket socket;
        final SecureChannel channel;
        volatile boolean closed;

        Session(Socket socket, SecureChannel channel) {
            this.socket = socket;
            this.channel = channel;
        }

        void send(JSONObject message) throws IOException {
            channel.send(CH_JSON, bytes(message));
        }

        void sendData(byte[] data, int off, int len) throws IOException {
            channel.send(CH_DATA, off == 0 && len == data.length ? data : Arrays.copyOfRange(data, off, off + len));
        }

        void close() {
            closed = true;
            Io.closeQuietly(socket);
        }
    }

    private final File dir;
    private final File tmp;
    private final File configFile;
    private Config config;
    private AppToken token;
    private ShellClipboard clipboard;
    private Power power;

    private final Object lock = new Object();
    private Session session;         // guarded by lock
    private Clip current;            // guarded by lock: what the clipboard holds, as far as we know
    private Clip outbox;             // guarded by lock: the newest copy made here that the app hasn't been given
    private long outboxAt;           // guarded by lock: when it was made (elapsedRealtime)
    private volatile boolean interactive = true;
    /** A clip from the app that was applied while the phone was locked; checked again after unlock. */
    private volatile ClipData pendingVerify;
    private volatile Clip pendingVerifyClip;
    private long lastVerifyAt;

    private final AtomicInteger captureGeneration = new AtomicInteger();
    private final AtomicInteger handshakes = new AtomicInteger();
    private final AtomicInteger refused = new AtomicInteger();
    private volatile long lastRefusedLogAt;
    private final AtomicBoolean awakeQueued = new AtomicBoolean();

    private final ScheduledExecutorService clipExec = Executors.newSingleThreadScheduledExecutor();
    /** Sends copies to the app, and is the only thread that deletes a copy's files. */
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    /** Sends the small notices, so a large copy on its way never holds the main loop up. */
    private final ExecutorService notifier = Executors.newSingleThreadExecutor();

    public static void main(String[] args) {
        File dir = new File(args.length > 0 ? args[0] : "/data/local/tmp/opengarden");
        dir.mkdirs();
        Log.init(dir);
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            Log.e("uncaught on " + t.getName(), e);
            System.exit(1); // the wrapper loop restarts us
        });
        try {
            new Main(dir).run();
        } catch (Throwable t) {
            Log.e("fatal", t);
            System.exit(1);
        }
    }

    private Main(File dir) {
        this.dir = dir;
        this.tmp = new File(dir, "tmp");
        this.configFile = new File(dir, "config.json");
    }

    private void run() throws Exception {
        // The port doubles as a single-instance lock: another helper (the shell's uid) holding
        // one means this one isn't needed. An app holding one doesn't stop it: the next is taken.
        ServerSocket server = null;
        for (int port : PORTS) {
            try {
                server = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
                break;
            } catch (IOException e) {
                int holder = PeerUid.listening(port);
                if (holder == android.os.Process.SHELL_UID || (holder < 0 && port == PORT)) {
                    Log.i("another instance is already running; exiting");
                    System.exit(0);
                    return;
                }
                Log.i("port " + port + " is held by another app (uid " + holder + "); trying the next");
            }
        }
        if (server == null) {
            // Every one taken by apps: the wrapper tries again in a moment.
            Log.i("no port free; trying again later");
            System.exit(1);
            return;
        }
        Io.writeString(new File(dir, "pid"), String.valueOf(android.os.Process.myPid()));
        Io.deleteRecursively(tmp);
        tmp.mkdirs();
        try {
            config = Config.load(configFile);
            token = new AppToken(config.pkg, config.authority);
        } catch (Throwable t) {
            // Nothing here can mend it, and restarting every few seconds would only drain the
            // battery: stop for good (exit 0 ends the wrapper loop). The app writes a fresh config
            // the next time it starts the helper.
            Log.i("config.json is missing or unusable (" + t.getClass().getSimpleName() + "); stopping until the app starts the helper again");
            System.exit(0);
            return;
        }
        power = new Power();
        interactive = power.interactive();
        cameraWindows = new CameraWindows(config.pkg);
        cameraWindows.cleanUpLater();
        clipboard = new ShellClipboard();

        // Whatever is on the clipboard at startup is known but has no contents here, so a helper
        // restart never reports stale contents as a new copy.
        Clip initial = new Clip();
        initial.id = randomId();
        initial.sig = quickSignature(clipboard.get());
        current = initial;

        clipboard.listen(this::onClipboardChanged);
        final ServerSocket listening = server;
        Thread accept = new Thread(() -> acceptLoop(listening), "accept");
        accept.setDaemon(true);
        accept.start();

        Log.i("opengardend " + VERSION + " started pid=" + android.os.Process.myPid() + " sdk=" + Build.VERSION.SDK_INT
                + " for " + config.pkg);
        managerLoop();
    }

    // ------------------------------------------------------------------ manager

    private void managerLoop() throws InterruptedException {
        // Only watch the app file if it can be seen from here in the first place.
        final File apk = APK != null && new File(APK).exists() ? new File(APK) : null;
        long lastApkCheck = SystemClock.uptimeMillis();
        while (true) {
            long now = SystemClock.uptimeMillis();

            // An app update replaces the file this code was loaded from. Stop with a non-zero code
            // so the wrapper loop starts the new version; but only an app signed as the one that
            // started the helper (security #25): one installed under its name by someone else, or
            // none, and the helper stops for good (code 0 ends the wrapper loop).
            if (apk != null && now - lastApkCheck > 5000) {
                lastApkCheck = now;
                if (!apk.exists()) {
                    String signer = Signers.of(config.pkg);
                    if (signer == null) {
                        Log.i("the app was removed; stopping");
                        System.exit(0);
                    }
                    if (config.signer != null && !config.signer.equals(signer)) {
                        Log.i("an app signed by someone else is installed under the app's name; stopping");
                        System.exit(0);
                    }
                    Log.i("the app was updated; restarting from the installed copy");
                    System.exit(3);
                }
            }

            boolean inter = power.interactive();
            if (inter != interactive) {
                interactive = inter;
                Log.i(inter ? "screen on" : "screen off");
                notifyAwake();
            }

            if (pendingVerify != null && inter && now - lastVerifyAt > 1000) {
                lastVerifyAt = now;
                verifyPending();
            }

            // A copy the app never came for is not kept.
            Clip stale = null;
            synchronized (lock) {
                if (outbox != null && session == null && SystemClock.elapsedRealtime() - outboxAt > KEEP_UNSENT_MS) {
                    stale = outbox;
                    outbox = null;
                }
            }
            if (stale != null) {
                final Clip gone = stale;
                Log.i("no app came for the last copy; dropped");
                sender.execute(() -> discard(gone));
            }

            // None of this runs while the phone is suspended; the slower tick only matters when
            // the screen is off but something else is keeping the CPU awake.
            Thread.sleep(inter ? 250 : 500);
        }
    }

    /**
     * The clipboard cannot be read while the phone is locked, so a clip applied on the lock screen
     * cannot be confirmed straight away. Once the phone is unlocked, make sure it really is there.
     */
    private void verifyPending() {
        ClipData want = pendingVerify;
        Clip clip = pendingVerifyClip;
        if (want == null) return;
        ClipData have = clipboard.get();
        if (have == null) return; // still locked
        pendingVerify = null;
        pendingVerifyClip = null;
        synchronized (lock) {
            if (current != clip) return; // something newer has been copied since
        }
        if (sameClip(have, want)) {
            Log.i("clip applied while locked is in place");
        } else {
            Log.i("clip applied while locked did not stick; applying again");
            clipboard.set(want);
        }
    }

    private static boolean sameClip(ClipData a, ClipData b) {
        if (a.getItemCount() == 0 || b.getItemCount() == 0) return false;
        ClipData.Item x = a.getItemAt(0), y = b.getItemAt(0);
        if (x.getUri() != null || y.getUri() != null) return x.getUri() != null && x.getUri().equals(y.getUri());
        return x.getText() != null && y.getText() != null && x.getText().toString().equals(y.getText().toString());
    }

    /** Tells the app whether the screen is on. Never blocks the caller. */
    private void notifyAwake() {
        if (!awakeQueued.compareAndSet(false, true)) return;
        notifier.execute(() -> {
            awakeQueued.set(false);
            Session s;
            synchronized (lock) {
                s = session;
            }
            if (s == null) return;
            try {
                s.send(new JSONObject().put("t", "awake").put("on", interactive));
            } catch (Exception e) {
                s.close();
            }
        });
    }

    // ------------------------------------------------------------------ the app's connection

    private void acceptLoop(ServerSocket server) {
        while (true) {
            final Socket socket;
            try {
                socket = server.accept();
            } catch (Throwable t) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                }
                continue;
            }
            // Anything on the phone can connect; only the app can get past the handshake. Another
            // app is turned away at once, by its uid, so it can't hold the few handshakes there
            // are (security #16); the shell's own tools may try. Each gets a thread and three
            // seconds, and only a few at a time.
            int from = PeerUid.of(socket);
            int app = token != null ? token.uid() : -1;
            if (from >= 0 && app >= 0 && from != app && from != android.os.Process.SHELL_UID) {
                Io.closeQuietly(socket);
                noteRefused();
                continue;
            }
            if (handshakes.incrementAndGet() > MAX_HANDSHAKES) {
                handshakes.decrementAndGet();
                Io.closeQuietly(socket);
                continue;
            }
            Thread t = new Thread(() -> serve(socket), "app-link");
            t.setDaemon(true);
            t.start();
        }
    }

    private void serve(Socket socket) {
        Session s;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(3000);
            GardenKey key = token.key();
            SecureChannel channel = SecureChannel.Companion.open(
                    new BufferedInputStream(socket.getInputStream(), 64 * 1024), socket.getOutputStream(),
                    key, SELF_ID, false);
            socket.setSoTimeout(0);
            s = new Session(socket, channel);
        } catch (Throwable t) {
            // Not the app, or an app with another token. Nothing is said to it.
            Io.closeQuietly(socket);
            noteRefused();
            return;
        } finally {
            handshakes.decrementAndGet();
        }
        try {
            startSession(s);
        } catch (Throwable t) {
            s.close();
            return;
        }
        readLoop(s);
    }

    private void noteRefused() {
        int n = refused.incrementAndGet();
        long now = SystemClock.uptimeMillis();
        if (now - lastRefusedLogAt < 60_000 && lastRefusedLogAt != 0) return;
        lastRefusedLogAt = now;
        refused.addAndGet(-n);
        Log.i("closed " + n + " connection(s) that did not prove they were the app");
    }

    private void startSession(Session s) throws Exception {
        boolean awake = interactive;
        JSONObject hello = new JSONObject();
        hello.put("t", "hello");
        hello.put("version", VERSION);
        hello.put("apk", APK != null ? APK : "");
        hello.put("pid", android.os.Process.myPid());
        hello.put("awake", awake);
        s.send(hello); // throws before we commit to this session
        Session old;
        synchronized (lock) {
            old = session;
            session = s;
        }
        if (old != null) old.close(); // a new connection replaces the old one
        headStop(); // and whatever head tracker the old one asked for goes with it
        micStop();
        live.attach(s); // and its live sessions
        Log.i("the app connected");
        if (interactive != awake) notifyAwake(); // the screen changed while we were saying hello
        sender.execute(() -> deliver(s)); // a copy made while no app was connected
    }

    private void onSessionClosed(Session s) {
        boolean wasCurrent;
        synchronized (lock) {
            wasCurrent = session == s;
            if (wasCurrent) session = null;
        }
        if (wasCurrent) {
            Log.i("the app disconnected");
            headStop(); // nobody is left to say where the head points
            micStop(); // nor to send the AirPods' sound
            live.detach(s); // nor to relay what is captured
        }
    }

    /** Live sessions: screen, sound and input, by slot. */
    private final LiveHub live = new LiveHub();

    /** The camera window, made in run() once the app's package is known. */
    private CameraWindows cameraWindows;

    /** Whether the person wants what they copy shared; the app says so each time it connects and when it changes. */
    private volatile boolean share = false;

    // ------------------------------------------------------------------ the head tracker

    private final Object headLock = new Object();
    private me.kavishdevar.librepods.spatial.system.UhidHeadTracker head;

    /** Makes the virtual head tracker for the AirPods at this address. False if the phone wouldn't have it. */
    private boolean headStart(final Session s, String mac) {
        headStop();
        if (!mac.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) return false;
        final me.kavishdevar.librepods.spatial.system.UhidHeadTracker tracker = new me.kavishdevar.librepods.spatial.system.UhidHeadTracker();
        boolean ok;
        try {
            ok = tracker.create(mac);
        } catch (Throwable t) {
            ok = false;
        }
        if (!ok) {
            Log.i("the head tracker could not be made");
            return false;
        }
        synchronized (headLock) {
            head = tracker;
        }
        // Android talks to the sensor (asks what it is, turns it on and off); this answers it,
        // and tells the app when Android starts or stops reading.
        Thread reader = new Thread(() -> {
            int told = -1;
            while (tracker.readEvent() != -1) {
                int host = tracker.getHostState();
                if (host == told) continue;
                told = host;
                try {
                    s.send(new JSONObject().put("t", "head.host").put("state", host));
                } catch (Exception e) {
                    break;
                }
            }
        }, "head-events");
        reader.setDaemon(true);
        reader.start();
        Log.i("the head tracker is up");
        return true;
    }

    private void headStop() {
        me.kavishdevar.librepods.spatial.system.UhidHeadTracker old;
        synchronized (headLock) {
            old = head;
            head = null;
        }
        if (old == null) return;
        try {
            old.destroy();
        } catch (Throwable ignored) {
        }
        Log.i("the head tracker is gone");
    }

    // ------------------------------------------------------------------ the microphone

    private final Object micLock = new Object();
    private MicInjector mic;

    /** Makes the AirPods' mic the microphone for other apps, fed by [s]. */
    private boolean micStart(final Session s, int rate) {
        micStop();
        if (rate < 8000 || rate > 96000) return false;
        MicInjector made = new MicInjector(on -> notifier.execute(() -> {
            try {
                s.send(new JSONObject().put("t", "mic.wanted").put("on", on));
            } catch (Exception ignored) {
            }
        }));
        if (!made.start(rate)) return false;
        synchronized (micLock) {
            mic = made;
        }
        return true;
    }

    private void micStop() {
        MicInjector old;
        synchronized (micLock) {
            old = mic;
            mic = null;
        }
        if (old != null) old.stop();
    }

    private void micSound(byte[] body) {
        MicInjector to;
        synchronized (micLock) {
            to = mic;
        }
        if (to != null) to.write(body);
    }

    private void headPose(byte[] body) {
        if (body.length != 28) return;
        me.kavishdevar.librepods.spatial.system.UhidHeadTracker to;
        synchronized (headLock) {
            to = head;
        }
        if (to == null) return;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(body);
        to.sendPose(b.getInt(), b.getInt(), b.getInt(), b.getInt(), b.getInt(), b.getInt(), b.getInt());
    }

    // ------------------------------------------------------------------ phone -> app

    /** Binder thread. Android often fires twice per copy, so debounce and coalesce. */
    private void onClipboardChanged() {
        // Not shared, not read: what the person copies stays where they copied it.
        if (!share) return;
        final int gen = captureGeneration.incrementAndGet();
        clipExec.schedule(() -> {
            if (captureGeneration.get() != gen) return;
            try {
                // Twice more at most: a write from the app can land while a large copy is being read.
                for (int i = 0; i < 3 && !captureLocal(); i++) {
                    // read again
                }
            } catch (Throwable t) {
                Log.e("capture failed", t);
            }
        }, 120, TimeUnit.MILLISECONDS);
    }

    /** False if the clipboard was written to by the app while this was reading it: read again. */
    private boolean captureLocal() {
        ClipData cd = clipboard.get();
        if (cd == null || cd.getItemCount() == 0) return true; // locked, or cleared
        ClipData.Item first = cd.getItemAt(0);
        if (first.getUri() != null && config.authority.equals(first.getUri().getAuthority())) return true; // we put it there
        String quick = quickSignature(cd);
        Clip prev;
        synchronized (lock) {
            prev = current;
        }
        if (quick != null && prev != null && quick.equals(prev.sig)) return true; // unchanged, or our own echo

        Clip clip = buildLocal(cd);
        if (clip == null) return true;
        if (prev != null && clip.sig.equals(prev.sig)) {
            discard(clip);
            return true;
        }
        final Clip dropped;
        final Session s;
        synchronized (lock) {
            if (current != prev) {
                // The app wrote something while this copy was being read, so this is no longer
                // what the clipboard holds. Nobody else has seen this clip: let go of it here.
                discard(clip);
                return false;
            }
            current = clip;
            dropped = outbox;
            outbox = clip;
            outboxAt = SystemClock.elapsedRealtime();
            s = session;
        }
        Log.i("local copy: " + clip.describe() + (clip.sensitive ? " [sensitive]" : ""));
        // An older copy that was still waiting, or still being sent, is abandoned: the sender
        // notices, and its files go on the sender's own thread once it has let go of them.
        if (dropped != null) sender.execute(() -> discard(dropped));
        if (s != null) sender.execute(() -> deliver(s));
        return true;
    }

    /** Cheap signature for text clips; null for URI clips (their content has to be read to compare). */
    private static String quickSignature(ClipData cd) {
        if (cd == null || cd.getItemCount() == 0) return "empty";
        ClipData.Item it = cd.getItemAt(0);
        if (it.getUri() != null) return null;
        if (it.getText() != null) return "t:" + Io.sha256(it.getText().toString().getBytes(StandardCharsets.UTF_8));
        return "other";
    }

    private Clip buildLocal(ClipData cd) {
        ClipDescription desc = cd.getDescription();
        Clip clip = new Clip();
        clip.id = randomId();
        PersistableBundle extras = desc.getExtras();
        clip.sensitive = extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false);

        ClipData.Item first = cd.getItemAt(0);
        if (first.getUri() != null && "content".equals(first.getUri().getScheme())) {
            MessageDigest md = Io.sha256();
            int count = Math.min(cd.getItemCount(), MAX_FILES);
            for (int i = 0; i < count; i++) {
                Uri uri = cd.getItemAt(i).getUri();
                if (uri == null || !"content".equals(uri.getScheme())) continue;
                File f = new File(tmp, "out-" + clip.id + "-" + i);
                // At most what may still go with this copy: never more is read.
                long size = ContentIo.readToFile(uri.toString(), f, MAX_BYTES - clip.total());
                if (size <= 0) {
                    f.delete();
                    Log.i("could not read copied item " + i + " (" + uri.getAuthority() + ")");
                    continue;
                }
                if (clip.total() + size > MAX_BYTES) {
                    f.delete();
                    Log.i("copied item too large to share (" + size + " bytes)");
                    continue;
                }
                Item item = new Item();
                item.kind = FILE;
                item.mime = pickMime(desc, count);
                item.name = ContentIo.displayName(uri.toString());
                if (item.name == null) item.name = fallbackName(uri, item.mime);
                if (item.mime == null) item.mime = mimeFromName(item.name);
                item.size = size;
                item.file = f;
                clip.items.add(item);
                try {
                    Io.update(md, f);
                } catch (IOException ignored) {
                }
            }
            if (!clip.items.isEmpty()) {
                clip.sig = "u:" + Io.hex(md.digest());
                return clip;
            }
        }
        CharSequence text = first.getText();
        // A link copied as a URI is its own text. A content:// address is not: it means nothing off
        // this phone, so a file that couldn't be read (or was too large) is simply not shared.
        if (text == null && first.getUri() != null && !"content".equals(first.getUri().getScheme())) {
            text = first.getUri().toString();
        }
        if (text == null || text.length() == 0) return null;
        byte[] utf8 = text.toString().getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_BYTES) return null;
        Item t = new Item();
        t.kind = TEXT;
        t.mime = "text/plain";
        t.name = "";
        t.data = utf8;
        t.size = utf8.length;
        clip.items.add(t);
        String html = first.getHtmlText();
        if (html != null && !html.isEmpty()) {
            Item h = new Item();
            h.kind = HTML;
            h.mime = "text/html";
            h.name = "";
            h.data = html.getBytes(StandardCharsets.UTF_8);
            h.size = h.data.length;
            if (clip.total() + h.size <= MAX_BYTES) clip.items.add(h);
        }
        clip.sig = "t:" + Io.sha256(utf8);
        return clip;
    }

    private static String pickMime(ClipDescription desc, int itemCount) {
        if (itemCount != 1) return null; // one description for several items: derive per file from its name
        for (int i = 0; i < desc.getMimeTypeCount(); i++) {
            String m = desc.getMimeType(i);
            if (m == null || m.contains("*") || m.equals("text/uri-list") || m.equals("text/plain")) continue;
            return m;
        }
        return null;
    }

    private static String fallbackName(Uri uri, String mime) {
        String last = uri.getLastPathSegment();
        if (last != null && last.contains(".") && last.length() < 120 && !last.contains("/")) return last;
        String ext = "bin";
        if (mime != null) {
            if (mime.equals("image/png")) ext = "png";
            else if (mime.equals("image/jpeg")) ext = "jpg";
            else if (mime.equals("image/gif")) ext = "gif";
            else if (mime.equals("image/webp")) ext = "webp";
            else if (mime.equals("application/pdf")) ext = "pdf";
            else if (mime.startsWith("text/")) ext = "txt";
        }
        return "clipboard." + ext;
    }

    static String mimeFromName(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".heic")) return "image/heic";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".txt")) return "text/plain";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    /** Lets go of a clip's contents. What it was (its signature) stays known. */
    private void discard(Clip c) {
        for (Item i : c.items) {
            if (i.file != null) i.file.delete();
            i.data = null;
        }
    }

    private boolean superseded(Clip clip) {
        synchronized (lock) {
            return outbox != clip;
        }
    }

    /** Sender thread: hands the waiting copy, if there is one, to the app. */
    private void deliver(Session s) {
        final Clip clip;
        boolean tooOld = false;
        synchronized (lock) {
            if (session != s || s.closed) return;
            clip = outbox;
            // The main loop drops a copy nobody came for, but it doesn't run while the phone sleeps.
            if (clip != null && SystemClock.elapsedRealtime() - outboxAt > KEEP_UNSENT_MS) {
                outbox = null;
                tooOld = true;
            }
        }
        if (clip == null) return;
        if (tooOld) {
            discard(clip);
            return;
        }
        try {
            JSONObject header = new JSONObject();
            header.put("t", "copied");
            header.put("id", clip.id);
            header.put("sensitive", clip.sensitive);
            JSONArray items = new JSONArray();
            for (Item i : clip.items) {
                items.put(new JSONObject().put("kind", i.kind).put("mime", i.mime).put("name", i.name).put("size", i.size));
            }
            header.put("items", items);
            s.send(header);
            byte[] buf = new byte[CHUNK];
            for (Item i : clip.items) {
                byte[] data = i.data;
                if (i.file == null) {
                    if (data == null) throw new IOException("the copy is gone");
                    for (int off = 0; off < data.length; off += CHUNK) {
                        if (abandon(s, clip)) return;
                        s.sendData(data, off, Math.min(CHUNK, data.length - off));
                    }
                } else {
                    try (InputStream in = new FileInputStream(i.file)) {
                        long left = i.size;
                        while (left > 0) {
                            if (abandon(s, clip)) return;
                            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                            if (n <= 0) throw new IOException("file shrank while sending");
                            s.sendData(buf, 0, n);
                            left -= n;
                        }
                    }
                }
            }
            if (abandon(s, clip)) return;
            s.send(new JSONObject().put("t", "end").put("id", clip.id));
            String what = clip.describe();
            synchronized (lock) {
                if (outbox == clip) outbox = null;
            }
            discard(clip);
            Log.i("handed to the app: " + what);
        } catch (Exception e) {
            // The copy stays in the outbox for the app's next connection, if that comes soon.
            Log.i("could not hand a copy to the app: " + e.getClass().getSimpleName());
            s.close();
        }
    }

    /** True, after telling the app, if a newer copy (or a write from the app) has replaced this one. */
    private boolean abandon(Session s, Clip clip) throws Exception {
        if (!superseded(clip)) return false;
        s.send(new JSONObject().put("t", "cancel").put("id", clip.id));
        return true;
    }

    // ------------------------------------------------------------------ app -> phone

    private final class Incoming {
        final Clip clip = new Clip();
        final List<OutputStream> sinks = new ArrayList<>();
        final List<Long> remaining = new ArrayList<>();
        /** The id as the app wrote it, for the answer. */
        final String id;
        int index;
        boolean rejected;

        Incoming(JSONObject header) {
            String given = header.optString("id", "");
            id = given.length() <= 32 ? given : "";
            try {
                if (!given.matches("[0-9a-fA-F]{1,32}")) throw new IOException("bad clip id");
                clip.id = given;
                clip.sensitive = header.optBoolean("sensitive", false);
                JSONArray items = header.getJSONArray("items");
                long total = 0;
                boolean text = false, file = false;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject o = items.getJSONObject(i);
                    Item it = new Item();
                    it.kind = o.getString("kind");
                    it.mime = o.optString("mime", "application/octet-stream");
                    it.name = o.optString("name", "");
                    it.size = o.getLong("size");
                    if (it.size < 0) throw new IOException("bad item size");
                    if (it.kind.equals(TEXT) || it.kind.equals(HTML)) text = true;
                    else if (it.kind.equals(FILE)) file = true;
                    else throw new IOException("unknown kind");
                    total += it.size;
                    clip.items.add(it);
                }
                if (total > MAX_BYTES || clip.items.isEmpty() || clip.items.size() > MAX_FILES + 2 || text == file) {
                    throw new IOException("does not fit");
                }
                for (int i = 0; i < clip.items.size(); i++) {
                    Item it = clip.items.get(i);
                    if (it.kind.equals(FILE)) {
                        it.file = new File(tmp, "in-" + clip.id + "-" + i);
                        sinks.add(new FileOutputStream(it.file));
                    } else {
                        sinks.add(new ByteArrayOutputStream((int) Math.min(it.size, 1 << 20)));
                    }
                    remaining.add(it.size);
                }
            } catch (Throwable t) {
                reject("clip from the app refused (" + clip.items.size() + " items, " + clip.total() + " bytes)");
            }
        }

        private void reject(String why) {
            if (rejected) return;
            rejected = true;
            Log.i(why);
            discard();
        }

        void append(byte[] body) {
            if (rejected) return;
            try {
                int off = 0;
                while (off < body.length) {
                    while (index < remaining.size() && remaining.get(index) == 0) index++;
                    if (index >= remaining.size()) throw new IOException("more data than announced");
                    int n = (int) Math.min(body.length - off, remaining.get(index));
                    sinks.get(index).write(body, off, n);
                    remaining.set(index, remaining.get(index) - n);
                    off += n;
                }
            } catch (IOException e) {
                reject("clip from the app refused (" + e.getClass().getSimpleName() + " while taking it in)");
            }
        }

        boolean finish() throws IOException {
            if (rejected) return false;
            for (long r : remaining) if (r != 0) return false;
            for (int i = 0; i < sinks.size(); i++) {
                OutputStream o = sinks.get(i);
                o.close();
                if (o instanceof ByteArrayOutputStream) clip.items.get(i).data = ((ByteArrayOutputStream) o).toByteArray();
            }
            return true;
        }

        void discard() {
            for (OutputStream o : sinks) Io.closeQuietly(o);
            sinks.clear();
            Main.this.discard(clip);
        }
    }

    private void readLoop(Session s) {
        Incoming incoming = null;
        try {
            while (true) {
                SecureChannel.Frame f = s.channel.receive();
                if (f.getChannel() == CH_DATA) {
                    if (incoming != null) incoming.append(f.getBody());
                    continue;
                }
                if (f.getChannel() == CH_HEAD) {
                    headPose(f.getBody());
                    continue;
                }
                if (f.getChannel() == CH_MIC) {
                    micSound(f.getBody());
                    continue;
                }
                if (f.getChannel() == CH_INPUT) {
                    live.input(s, f.getBody());
                    continue;
                }
                if (f.getChannel() != CH_JSON) continue;
                JSONObject m = new JSONObject(new String(f.getBody(), StandardCharsets.UTF_8));
                switch (m.optString("t")) {
                    case "share":
                        share = m.optBoolean("on", false);
                        Log.i(share ? "sharing what is copied" : "not sharing: copies are left unread");
                        break;
                    case "head.start":
                        s.send(new JSONObject().put("t", "head.started").put("ok", headStart(s, m.optString("mac"))));
                        break;
                    case "head.stop":
                        headStop();
                        break;
                    case "mic.on":
                        s.send(new JSONObject().put("t", "mic.ready").put("ok", micStart(s, m.optInt("rate", 64000))));
                        break;
                    case "mic.off":
                        micStop();
                        break;
                    case "camwin.open":
                        cameraWindows.open(m);
                        break;
                    case "camwin.close":
                        cameraWindows.close();
                        break;
                    case "write":
                        if (incoming != null) { // superseded before it finished
                            incoming.discard();
                            answer(s, incoming.id, false);
                        }
                        incoming = new Incoming(m);
                        break;
                    case "end":
                        if (incoming != null && incoming.id.equals(m.optString("id"))) {
                            Incoming done = incoming;
                            incoming = null;
                            boolean ok = false;
                            try {
                                ok = done.finish() && applyRemote(done.clip);
                            } catch (Throwable t) {
                                Log.i("could not put the app's clip on the clipboard: " + t.getClass().getSimpleName());
                            } finally {
                                done.discard();
                            }
                            answer(s, done.id, ok);
                        }
                        break;
                    default:
                        if (m.optString("t").startsWith("live.")) live.handle(s, m);
                        break;
                }
            }
        } catch (Throwable t) {
            // The class only: a parse error's message can quote what was being parsed.
            if (!s.closed) Log.i("the app's connection ended: " + t.getClass().getSimpleName());
        } finally {
            if (incoming != null) incoming.discard();
            s.close();
            onSessionClosed(s);
        }
    }

    private void answer(Session s, String id, boolean ok) throws Exception {
        s.send(new JSONObject().put("t", "wrote").put("id", id).put("ok", ok));
    }

    /** Puts a clip from the app on the clipboard. False if it couldn't. */
    private boolean applyRemote(Clip clip) {
        ClipData cd;
        Item text = null, html = null;
        boolean files = false;
        for (Item i : clip.items) {
            if (i.kind.equals(TEXT) && text == null) text = i;
            else if (i.kind.equals(HTML) && html == null) html = i;
            else if (i.kind.equals(FILE)) files = true;
        }
        if (text != null) {
            String plain = new String(text.data, StandardCharsets.UTF_8);
            cd = html != null
                    ? ClipData.newHtmlText(LABEL, plain, new String(html.data, StandardCharsets.UTF_8))
                    : ClipData.newPlainText(LABEL, plain);
            clip.sig = "t:" + Io.sha256(text.data);
        } else if (files) {
            List<Uri> uris = new ArrayList<>();
            Set<String> mimes = new LinkedHashSet<>();
            for (int i = 0; i < clip.items.size(); i++) {
                Item it = clip.items.get(i);
                if (!it.kind.equals(FILE) || it.file == null) continue;
                String safeName = it.name.replaceAll("[/\\\\\\u0000]", "_");
                if (safeName.isEmpty()) safeName = "clipboard";
                Uri uri = new Uri.Builder().scheme("content").authority(config.authority)
                        .appendPath(clip.id).appendPath(String.valueOf(i)).appendPath(safeName)
                        .appendQueryParameter("mime", it.mime).build();
                if (!ContentIo.writeFromFile(uri.toString(), it.file)) {
                    Log.i("could not hand a file to the OpenGarden app (is it installed?)");
                    return false;
                }
                uris.add(uri);
                mimes.add(it.mime);
            }
            if (uris.isEmpty()) return false;
            cd = new ClipData(new ClipDescription(LABEL, mimes.toArray(new String[0])), new ClipData.Item(uris.get(0)));
            for (int i = 1; i < uris.size(); i++) cd.addItem(new ClipData.Item(uris.get(i)));
            clip.sig = "u:remote:" + clip.id;
        } else {
            return false; // rich text with no plain text beside it: nothing Android can paste
        }
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(EXTRA_SUPPRESS_OVERLAY, true); // no "Copied" pop-up for copies made on another device
        if (clip.sensitive) extras.putBoolean(EXTRA_IS_SENSITIVE, true);
        cd.getDescription().setExtras(extras);

        Clip prev;
        synchronized (lock) {
            prev = current;
            current = clip; // before set(), so our own change callback is recognised as an echo
        }
        if (!clipboard.set(cd)) {
            synchronized (lock) {
                if (current == clip) current = prev;
            }
            return false;
        }
        // A copy made here that the app has not been given yet is no longer what the clipboard holds.
        Clip dropped;
        synchronized (lock) {
            dropped = outbox;
            outbox = null;
        }
        if (dropped != null) sender.execute(() -> discard(dropped));
        if (clipboard.get() == null) { // locked: confirm after unlock
            pendingVerifyClip = clip;
            pendingVerify = cd;
        } else {
            pendingVerify = null;
            pendingVerifyClip = null;
        }
        Log.i("applied from the app: " + clip.describe() + (clip.sensitive ? " [sensitive]" : ""));
        return true;
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] bytes(JSONObject o) {
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 16 hex digits. */
    private static String randomId() {
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        return Io.hex(b);
    }
}
