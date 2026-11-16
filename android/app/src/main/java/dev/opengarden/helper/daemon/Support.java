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

import android.os.IBinder;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Log file + logcat. Clipboard contents, file names and the token are never logged: sizes and types only. */
final class Log {
    private static final String TAG = "OpenGarden";
    private static final long MAX_BYTES = 512 * 1024;
    private static File file;
    private static final SimpleDateFormat FMT = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    static void init(File dir) {
        file = new File(dir, "daemon.log");
    }

    static void i(String msg) {
        android.util.Log.i(TAG, msg);
        write(msg);
    }

    static void e(String msg, Throwable t) {
        android.util.Log.e(TAG, msg, t);
        StringWriter sw = new StringWriter();
        if (t != null) t.printStackTrace(new PrintWriter(sw));
        write("ERROR " + msg + (t != null ? ": " + sw : ""));
    }

    private static synchronized void write(String msg) {
        if (file == null) return;
        try {
            if (file.length() > MAX_BYTES) {
                File old = new File(file.getPath() + ".1");
                old.delete();
                file.renameTo(old);
            }
            try (FileWriter w = new FileWriter(file, true)) {
                w.write(FMT.format(new Date()) + " " + msg + "\n");
            }
        } catch (IOException ignored) {
        }
    }
}

/** What the app's launch script left in config.json: who the app is, and the secret both hold. */
final class Config {
    /** 32 random bytes made by the app. Whoever holds them may use this helper. */
    byte[] token;
    /** The app's package (it differs between debug and release builds). */
    String pkg;
    /** The authority of the app's provider for received files. */
    String authority;

    static Config load(File f) throws Exception {
        JSONObject o = new JSONObject(new String(Io.readAll(f), StandardCharsets.UTF_8));
        Config c = new Config();
        c.token = Base64.decode(o.getString("token"), Base64.DEFAULT);
        if (c.token.length != 32) throw new IllegalArgumentException("the token must be 32 bytes");
        c.pkg = o.getString("package");
        c.authority = o.getString("authority");
        if (c.pkg.isEmpty() || c.authority.isEmpty()) throw new IllegalArgumentException("package or authority missing");
        return c;
    }
}

/**
 * The phone's own screen state, via the hidden IPowerManager. The main display is asked by its
 * id where Android can say (14 and later): a separate display of a live session has its own power
 * group, and the phone counts as "interactive" while any group is awake.
 */
final class Power {
    private Object service;
    private Method isInteractive;
    private Method isDisplayInteractive;

    Power() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "power");
            service = Class.forName("android.os.IPowerManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
            isInteractive = service.getClass().getMethod("isInteractive");
            try {
                isDisplayInteractive = service.getClass().getMethod("isDisplayInteractive", int.class);
            } catch (NoSuchMethodException ignored) {
                // before Android 14: one group
            }
        } catch (Throwable t) {
            Log.e("power service unavailable; assuming screen is always on", t);
        }
    }

    boolean interactive() {
        if (isDisplayInteractive != null) {
            try {
                return (Boolean) isDisplayInteractive.invoke(service, 0);
            } catch (Throwable t) {
                // fall back to the phone as a whole
            }
        }
        if (isInteractive == null) return true;
        try {
            return (Boolean) isInteractive.invoke(service);
        } catch (Throwable t) {
            return true;
        }
    }
}

final class Io {
    static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        return out.toByteArray();
    }

    static long copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
        }
        return total;
    }

    static void writeString(File f, String s) {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        f.delete();
    }

    static void closeQuietly(java.io.Closeable c) {
        try {
            if (c != null) c.close();
        } catch (IOException ignored) {
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static String sha256(byte[] data) {
        return hex(sha256().digest(data));
    }

    static void update(MessageDigest md, File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
    }
}

/**
 * Content-provider access for a process that has no Context: shell out to the platform `content`
 * tool, which runs with the same shell identity (and so the same clipboard URI grants) as we do.
 */
final class ContentIo {
    private static final File DEV_NULL = new File("/dev/null");

    /** Copies the bytes behind a content:// URI into dest. Returns the size, or -1 on failure. */
    static long readToFile(String uri, File dest) {
        Process p = null;
        try {
            p = new ProcessBuilder("content", "read", "--uri", uri).redirectError(DEV_NULL).start();
            long n;
            try (InputStream in = p.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
                n = Io.copy(in, out);
            }
            if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) return -1;
            return n;
        } catch (Throwable t) {
            Log.i("content read failed: " + t.getClass().getSimpleName());
            return -1;
        } finally {
            if (p != null) p.destroy();
        }
    }

    static String displayName(String uri) {
        Process p = null;
        try {
            p = new ProcessBuilder("content", "query", "--uri", uri, "--projection", "_display_name")
                    .redirectError(DEV_NULL).start();
            String out = new String(Io.readAll(p.getInputStream()), StandardCharsets.UTF_8);
            p.waitFor(10, TimeUnit.SECONDS);
            // "Row: 0 _display_name=IMG_1234.png"
            int i = out.indexOf("_display_name=");
            if (i < 0) return null;
            String name = out.substring(i + "_display_name=".length());
            int nl = name.indexOf('\n');
            if (nl >= 0) name = name.substring(0, nl);
            name = name.trim();
            return name.isEmpty() || name.equals("NULL") ? null : name;
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** Streams src into a content:// URI (the app's own provider). */
    static boolean writeFromFile(String uri, File src) {
        Process p = null;
        try {
            p = new ProcessBuilder("content", "write", "--uri", uri)
                    .redirectError(DEV_NULL)
                    .redirectOutput(DEV_NULL).start();
            try (InputStream in = new FileInputStream(src); OutputStream out = p.getOutputStream()) {
                Io.copy(in, out);
            }
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Throwable t) {
            Log.i("content write failed: " + t.getClass().getSimpleName());
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }
}

/**
 * The process's main looper, on a thread of its own. Android's audio and display classes look for
 * one (they make Handlers as they are built), and app_process never made one. The microphone mix
 * and the live sessions share it; nothing slow may run on it.
 */
final class MainLooper {
    private static android.os.Handler handler;

    private MainLooper() {
    }

    static synchronized android.os.Handler get() throws InterruptedException {
        if (handler != null) return handler;
        java.util.concurrent.CountDownLatch up = new java.util.concurrent.CountDownLatch(1);
        Thread t = new Thread(() -> {
            android.os.Looper.prepareMainLooper();
            handler = new android.os.Handler(android.os.Looper.myLooper());
            up.countDown();
            android.os.Looper.loop();
        }, "main-looper");
        t.setDaemon(true);
        t.start();
        up.await();
        return handler;
    }

    /** Runs [work] on the looper's thread and waits for it, at most [ms]. */
    static <T> T call(java.util.concurrent.Callable<T> work, long ms) throws Exception {
        android.os.Handler h = get();
        if (android.os.Looper.myLooper() == h.getLooper()) return work.call();
        java.util.concurrent.FutureTask<T> task = new java.util.concurrent.FutureTask<>(work);
        h.post(task);
        try {
            return task.get(ms, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw e;
        }
    }

    /** The shell's Context, made on the looper's thread as it must be. */
    static android.content.Context context() throws Exception {
        return call(ShellContext::get, 5000);
    }
}

/** Runs a platform shell tool (am, cmd) as this process's user, and waits a little for it. */
final class Shell {
    private Shell() {
    }

    /** The tool's exit code, or -1 if it couldn't run or took too long. Its output is dropped. */
    static int run(String... command) {
        Process p = null;
        try {
            p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(new File("/dev/null")).start();
            if (!p.waitFor(10, TimeUnit.SECONDS)) return -1;
            return p.exitValue();
        } catch (Throwable t) {
            return -1;
        } finally {
            if (p != null) p.destroy();
        }
    }
}
