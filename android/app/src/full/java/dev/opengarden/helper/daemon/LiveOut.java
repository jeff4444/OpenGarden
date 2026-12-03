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

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import dev.opengarden.core.SecureChannel;

/**
 * Everything the live sessions send the app, through one queue and one thread, in the order it
 * was made: a picture's `live.format` always comes before its frames. The encoders never wait on
 * the app: when the app falls behind (its Wi-Fi to the watcher is slow), a slot's pictures are
 * skipped up to its next key frame, and one is asked for at once. The decoder at the far end then
 * sees a jump, never a broken picture. Codec setup and messages are never dropped; sound is,
 * oldest first, past a second's worth.
 */
final class LiveOut {
    /** Pictures waiting for one slot, at most, before it starts skipping. */
    private static final int MAX_VIDEO = 4;
    /** Sound packets waiting for one slot, at most (20 ms each). */
    private static final int MAX_SOUND = 50;
    /** The channel's own limit on one frame. */
    private static final int MAX_FRAME = SecureChannel.MAX_BODY;

    interface KeyNeed {
        /** [slot] skipped pictures: send a key frame. */
        void keyFrame(int slot);
    }

    private static final int JSON = 0, VIDEO = 1, SOUND = 2, PHOTO = 3;
    /** A photo's bytes go in pieces of at most this, each with the slot's 10-byte header. */
    private static final int PHOTO_PIECE = 512 * 1024;

    private static final class Item {
        final int type;
        final int slot;
        final int channel;
        final int flags;
        final byte[] body;

        Item(int type, int slot, int channel, int flags, byte[] body) {
            this.type = type;
            this.slot = slot;
            this.channel = channel;
            this.flags = flags;
            this.body = body;
        }
    }

    private static final class SlotState {
        int video;
        int sound;
        boolean skipping;
        long skipped;
        long lastAskedAt;
    }

    private final Main.Session session;
    private final KeyNeed keyNeed;
    private final ArrayDeque<Item> queue = new ArrayDeque<>();
    private final Map<Integer, SlotState> slots = new HashMap<>();
    private final Thread writer;
    private boolean closed;

    LiveOut(Main.Session session, KeyNeed keyNeed) {
        this.session = session;
        this.keyNeed = keyNeed;
        writer = new Thread(this::write, "live-out");
        writer.setDaemon(true);
        writer.setPriority(Thread.MAX_PRIORITY - 1);
        writer.start();
    }

    void json(JSONObject message) {
        byte[] body = message.toString().getBytes(StandardCharsets.UTF_8);
        synchronized (this) {
            if (closed) return;
            queue.add(new Item(JSON, -1, Main.CH_JSON, 0, body));
            notifyAll();
        }
    }

    /** One picture (or the codec setup) for [slot]: channel 5. */
    void video(int slot, int flags, long pts, ByteBuffer data) {
        boolean config = (flags & VideoEncoder.FLAG_CONFIG) != 0;
        boolean key = (flags & VideoEncoder.FLAG_KEY) != 0;
        boolean ask = false;
        synchronized (this) {
            if (closed) return;
            SlotState s = state(slot);
            if (!config) {
                if (key) {
                    if (s.skipping) Log.i("slot " + slot + ": caught up after skipping " + s.skipped + " pictures");
                    s.skipping = false;
                    s.skipped = 0;
                    // Pictures still waiting before a key frame are of no use to anyone now.
                    if (s.video >= MAX_VIDEO) dropVideo(slot, s);
                } else if (s.skipping || s.video >= MAX_VIDEO) {
                    if (!s.skipping) Log.i("slot " + slot + ": the app is behind; skipping pictures to the next key frame");
                    s.skipping = true;
                    s.skipped++;
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - s.lastAskedAt > 500) {
                        s.lastAskedAt = now;
                        ask = true;
                    }
                }
            }
            if (!ask && (config || key || !s.skipping)) {
                int size = data.remaining();
                if (size + 10 > MAX_FRAME) {
                    // Larger than the channel carries (a key frame at a silly bitrate): skip it.
                    Log.i("slot " + slot + ": a picture of " + size + " bytes is too large to send");
                    s.skipping = !config;
                    ask = !config;
                } else {
                    byte[] body = new byte[10 + size];
                    ByteBuffer b = ByteBuffer.wrap(body);
                    b.put((byte) slot).put((byte) flags).putLong(pts);
                    data.duplicate().get(body, 10, size);
                    queue.add(new Item(VIDEO, slot, Main.CH_VIDEO, flags, body));
                    if (!config) s.video++;
                    notifyAll();
                }
            }
        }
        if (ask) keyNeed.keyFrame(slot);
    }

    /** One sound packet (or the codec setup) for [slot]: channel 6. */
    void sound(int slot, int flags, long pts, byte[] data, int offset, int length) {
        if (length + 10 > MAX_FRAME) return;
        byte[] body = new byte[10 + length];
        ByteBuffer.wrap(body).put((byte) slot).put((byte) flags).putLong(pts).put(data, offset, length);
        synchronized (this) {
            if (closed) return;
            SlotState s = state(slot);
            if (flags == 0 && s.sound >= MAX_SOUND) dropOldestSound(slot, s);
            queue.add(new Item(SOUND, slot, Main.CH_SOUND, flags, body));
            if (flags == 0) s.sound++;
            notifyAll();
        }
    }

    /**
     * A photo for [slot]'s live.camera.photo [id]: live.photo {slot, id, size} and then the JPEG
     * on channel 8 in pieces (`slot | 0 | offset (int64) | bytes`), or live.photo {slot, id, error}.
     * Never dropped, as messages aren't.
     */
    void photo(int slot, Object id, byte[] jpeg, String error) {
        JSONObject head = new JSONObject();
        try {
            head.put("t", "live.photo").put("slot", slot).put("id", id == null ? JSONObject.NULL : id);
            if (jpeg != null) head.put("size", jpeg.length);
            else head.put("error", error == null ? "The phone couldn't take the photo." : error);
        } catch (Exception e) {
            return;
        }
        byte[] body = head.toString().getBytes(StandardCharsets.UTF_8);
        synchronized (this) {
            if (closed) return;
            queue.add(new Item(JSON, -1, Main.CH_JSON, 0, body));
            if (jpeg != null) {
                for (int at = 0; at < jpeg.length; at += PHOTO_PIECE) {
                    int n = Math.min(PHOTO_PIECE, jpeg.length - at);
                    byte[] piece = new byte[10 + n];
                    ByteBuffer.wrap(piece).put((byte) slot).put((byte) 0).putLong(at);
                    System.arraycopy(jpeg, at, piece, 10, n);
                    queue.add(new Item(PHOTO, slot, Main.CH_PHOTO, 0, piece));
                }
            }
            notifyAll();
        }
    }

    /** Forgets a slot's waiting pictures and sound (it ended). Its messages still go. */
    synchronized void forget(int slot) {
        for (Iterator<Item> it = queue.iterator(); it.hasNext(); ) {
            Item i = it.next();
            if (i.slot == slot && i.type != JSON) it.remove();
        }
        slots.remove(slot);
    }

    synchronized void close() {
        closed = true;
        queue.clear();
        notifyAll();
    }

    private SlotState state(int slot) {
        SlotState s = slots.get(slot);
        if (s == null) {
            s = new SlotState();
            slots.put(slot, s);
        }
        return s;
    }

    private void dropVideo(int slot, SlotState s) {
        for (Iterator<Item> it = queue.iterator(); it.hasNext(); ) {
            Item i = it.next();
            if (i.type == VIDEO && i.slot == slot && (i.flags & VideoEncoder.FLAG_CONFIG) == 0) {
                it.remove();
                s.video--;
            }
        }
    }

    private void dropOldestSound(int slot, SlotState s) {
        for (Iterator<Item> it = queue.iterator(); it.hasNext(); ) {
            Item i = it.next();
            if (i.type == SOUND && i.slot == slot && i.flags == 0) {
                it.remove();
                s.sound--;
                return;
            }
        }
    }

    private void write() {
        while (true) {
            Item next;
            synchronized (this) {
                while (queue.isEmpty() && !closed) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (closed) return;
                next = queue.poll();
                SlotState s = next.slot >= 0 ? slots.get(next.slot) : null;
                if (s != null) {
                    if (next.type == VIDEO && (next.flags & VideoEncoder.FLAG_CONFIG) == 0) s.video--;
                    if (next.type == SOUND && next.flags == 0) s.sound--;
                }
            }
            try {
                session.channel.send(next.channel, next.body);
            } catch (Throwable t) {
                // The app's connection is going; Main sees it end and stops every session.
                Log.i("live: could not send to the app: " + t.getClass().getSimpleName());
                session.close();
                close();
                return;
            }
        }
    }
}
