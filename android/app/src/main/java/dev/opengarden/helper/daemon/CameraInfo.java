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
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * One camera of this phone, as the Camera feature offers it: the fields of core/live's
 * {@code Camera} (id, name, facing, lens, formats, zoom, torch, focus), and the sensor's
 * orientation besides.
 *
 * Ids are Camera2's, except for a lens of a "logical" camera that the system only reaches by
 * zooming (the 6a's back camera is one camera, 0, made of a wide lens and an ultra wide one, 2 and
 * 3): that lens is listed as its own camera, {@code "0:3"}, opened as camera 0 at the zoom that
 * puts it in use (0.6 on the 6a). The zoom then still goes the whole range, as in Google's camera.
 */
public final class CameraInfo {
    /** A size and rate the camera can stream straight into an encoder. */
    public static final class Format {
        public final int width, height, fps;

        Format(int width, int height, int fps) {
            this.width = width;
            this.height = height;
            this.fps = fps;
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject().put("width", width).put("height", height).put("fps", fps);
        }

        @Override public String toString() {
            return width + "x" + height + "@" + fps;
        }
    }

    /** As listed: a Camera2 id, or "logical:physical" for a lens reached by zoom. */
    public final String id;
    /** "Back camera", "Front camera", "Back ultra wide", "Back telephoto". */
    public final String name;
    /** "front", "back" or "external", as core/live's Facing. */
    public final String facing;
    /** "wide", "ultrawide", "tele", or null when it can't be told. */
    public final String lens;
    /**
     * Sizes it streams straight into an encoder, as the camera gives them (wider than tall: the
     * sensor's own way round; turn them by {@link #orientation} to see them upright). An exact
     * picture (CameraFrames) can be any size.
     */
    public final List<Format> formats;
    /** The zoom ratios it goes between; equal (1, 1) when it can't zoom. */
    public final float zoomMin, zoomMax;
    /** It has a torch (a flash). */
    public final boolean torch;
    /** It can focus at a point (autofocus regions). Exposure at a point may work without it. */
    public final boolean focus;
    /** Degrees clockwise its pictures turn to be upright with the phone in its natural (portrait) orientation. */
    public final int orientation;

    /** The Camera2 id to open. */
    final String device;
    /** The zoom ratio that puts this lens in use: 1, or less for an ultra wide reached by zoom. */
    final float startZoom;

    private CameraInfo(String id, String name, String facing, String lens, List<Format> formats, float zoomMin,
                       float zoomMax, boolean torch, boolean focus, int orientation, String device, float startZoom) {
        this.id = id;
        this.name = name;
        this.facing = facing;
        this.lens = lens;
        this.formats = Collections.unmodifiableList(formats);
        this.zoomMin = zoomMin;
        this.zoomMax = zoomMax;
        this.torch = torch;
        this.focus = focus;
        this.orientation = orientation;
        this.device = device;
        this.startZoom = startZoom;
    }

    /** As core/live's Camera, plus "orientation" (unknown keys are ignored there). */
    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id).put("name", name).put("facing", facing);
        if (lens != null) o.put("lens", lens);
        JSONArray f = new JSONArray();
        for (Format format : formats) f.put(format.toJson());
        o.put("formats", f);
        if (zoomMax > zoomMin) o.put("zoom", new JSONArray().put(round(zoomMin)).put(round(zoomMax)));
        o.put("torch", torch).put("focus", focus).put("orientation", orientation);
        return o;
    }

    private static double round(float ratio) {
        return Math.round(ratio * 1000) / 1000.0;
    }

    public static JSONArray toJson(List<CameraInfo> cameras) throws JSONException {
        JSONArray a = new JSONArray();
        for (CameraInfo c : cameras) a.put(c.toJson());
        return a;
    }

    /**
     * The CameraManager to use. In the app, Android's own. In the helper, one that opens cameras
     * as the shell: the system's own would say it is "android", which doesn't go with uid 2000, so
     * the camera service would refuse it; scrcpy makes its CameraManager the same way
     * (server/.../wrappers/ServiceManager.java, Apache-2.0). That one takes a hidden constructor,
     * which the app (and the Play build) never reaches for.
     *
     * CameraStill (a photo) opens cameras through it too.
     *
     * @param context the app's context, or in the helper {@link ShellContext#get()}
     */
    public static CameraManager manager(Context context) throws CameraCapture.Failure {
        synchronized (CameraInfo.class) {
            if (manager != null) return manager;
            if (android.os.Process.myUid() != SHELL_UID) {
                CameraManager own = context.getSystemService(CameraManager.class);
                if (own == null) throw new CameraCapture.Failure(CameraCapture.Failure.Why.FAILED, "This phone has no cameras to reach.", null);
                manager = own;
                return manager;
            }
            try {
                java.lang.reflect.Constructor<CameraManager> make = CameraManager.class.getDeclaredConstructor(Context.class);
                make.setAccessible(true);
                manager = make.newInstance(context);
                return manager;
            } catch (ReflectiveOperationException e) {
                throw new CameraCapture.Failure(CameraCapture.Failure.Why.FAILED, "The phone's cameras can't be reached from the helper.", e);
            }
        }
    }

    private static CameraManager manager;
    /** The shell user's uid, which the helper runs as. */
    private static final int SHELL_UID = 2000;

    /** This phone's cameras, back ones first. Quick (no camera is opened). */
    public static List<CameraInfo> list(Context context) throws CameraCapture.Failure {
        CameraManager cm = manager(context);
        String[] ids;
        try {
            ids = cm.getCameraIdList();
        } catch (CameraAccessException e) {
            throw CameraCapture.Failure.from(e, null);
        }
        Set<String> listed = new TreeSet<>(java.util.Arrays.asList(ids));
        List<CameraInfo> out = new ArrayList<>();
        for (String id : ids) {
            CameraCharacteristics cc;
            try {
                cc = cm.getCameraCharacteristics(id);
            } catch (CameraAccessException | IllegalArgumentException e) {
                continue;
            }
            Integer facingValue = cc.get(CameraCharacteristics.LENS_FACING);
            String facing = facing(facingValue);
            float[] zoom = zoomRange(cc);
            float ownFocal = equivalentFocal(cc);
            out.add(make(id, id, facing, lensFor(ownFocal), cc, null, zoom, 1f));
            // The other lenses of a logical camera, reached by its zoom.
            if (!hasCapability(cc, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) || ownFocal <= 0) continue;
            for (String physical : cc.getPhysicalCameraIds()) {
                if (listed.contains(physical)) continue; // the system lists it itself
                CameraCharacteristics pc;
                try {
                    pc = cm.getCameraCharacteristics(physical);
                } catch (CameraAccessException | IllegalArgumentException e) {
                    continue;
                }
                float focal = equivalentFocal(pc);
                if (focal <= 0) continue;
                float ratio = focal / ownFocal;
                String lens = ratio < 0.8f ? "ultrawide" : ratio > 1.8f ? "tele" : null;
                if (lens == null) continue; // the logical camera's own lens
                if (ratio < zoom[0] * 0.95f || ratio > zoom[1] * 1.05f) continue; // its zoom doesn't get there
                float start = Math.max(zoom[0], Math.min(zoom[1], ratio));
                out.add(make(id + ":" + physical, id, facing, lens, cc, pc, zoom, start));
            }
        }
        // Back first, then front, then the rest; each camera's own lens first, then the lenses it
        // reaches by zoom, widest first. (List.sort is stable: the system's order otherwise.)
        out.sort((a, b) -> {
            int fa = order(a.facing), fb = order(b.facing);
            if (fa != fb) return fa - fb;
            int da = java.util.Arrays.asList(ids).indexOf(a.device), db = java.util.Arrays.asList(ids).indexOf(b.device);
            if (da != db) return da - db;
            boolean ownA = a.id.equals(a.device), ownB = b.id.equals(b.device);
            if (ownA != ownB) return ownA ? -1 : 1;
            return Float.compare(a.startZoom, b.startZoom);
        });
        return named(out);
    }

    /** The camera listed as [id], or a Failure saying there is none. */
    static CameraInfo find(Context context, String id) throws CameraCapture.Failure {
        for (CameraInfo c : list(context)) if (c.id.equals(id)) return c;
        throw new CameraCapture.Failure(CameraCapture.Failure.Why.NO_SUCH_CAMERA, "This phone has no camera \"" + id + "\".");
    }

    /** [lensOnly]: the lens of [cc] (a logical camera) this entry is, reached by zoom; null for the camera itself. */
    private static CameraInfo make(String id, String device, String facing, String lens, CameraCharacteristics cc,
                                   CameraCharacteristics lensOnly, float[] zoom, float startZoom) {
        Boolean flash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        Integer afRegions = cc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        boolean focus = afRegions != null && afRegions > 0;
        if (lensOnly != null) {
            // A fixed-focus lens (an ultra wide often is) says its nearest focus is 0: infinity.
            Float nearest = lensOnly.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (nearest != null && nearest == 0f) focus = false;
        }
        Integer orientation = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
        return new CameraInfo(id, null, facing, lens, formats(cc), zoom[0], zoom[1], flash != null && flash,
                focus, orientation != null ? orientation : 0, device, startZoom);
    }

    /** Names in words, numbered where two would read the same ("Back camera 2"). */
    private static List<CameraInfo> named(List<CameraInfo> cameras) {
        Map<String, Integer> seen = new HashMap<>();
        Map<String, Integer> total = new HashMap<>();
        for (CameraInfo c : cameras) total.merge(baseName(c), 1, Integer::sum);
        List<CameraInfo> out = new ArrayList<>();
        for (CameraInfo c : cameras) {
            String base = baseName(c);
            int n = seen.merge(base, 1, Integer::sum);
            String name = total.get(base) > 1 && n > 1 ? base + " " + n : base;
            out.add(new CameraInfo(c.id, name, c.facing, c.lens, c.formats, c.zoomMin, c.zoomMax, c.torch, c.focus,
                    c.orientation, c.device, c.startZoom));
        }
        return out;
    }

    private static String baseName(CameraInfo c) {
        String side = c.facing.equals("front") ? "Front" : c.facing.equals("back") ? "Back" : null;
        if (side == null) return "USB camera";
        if ("ultrawide".equals(c.lens)) return side + " ultra wide";
        if ("tele".equals(c.lens)) return side + " telephoto";
        return side + " camera";
    }

    private static int order(String facing) {
        return facing.equals("back") ? 0 : facing.equals("front") ? 1 : 2;
    }

    static String facing(Integer value) {
        if (value == null) return "external";
        if (value == CameraMetadata.LENS_FACING_FRONT) return "front";
        if (value == CameraMetadata.LENS_FACING_BACK) return "back";
        return "external";
    }

    static float[] zoomRange(CameraCharacteristics cc) {
        Range<Float> r = cc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (r == null) return new float[] {1f, 1f};
        return new float[] {r.getLower(), r.getUpper()};
    }

    private static boolean hasCapability(CameraCharacteristics cc, int capability) {
        int[] caps = cc.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return false;
        for (int c : caps) if (c == capability) return true;
        return false;
    }

    /** The 35 mm equivalent focal length of its widest lens, or 0 if it can't be told. */
    private static float equivalentFocal(CameraCharacteristics cc) {
        float[] focals = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensor = cc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focals == null || focals.length == 0 || sensor == null) return 0;
        float focal = focals[0];
        for (float f : focals) focal = Math.min(focal, f);
        double diagonal = Math.hypot(sensor.getWidth(), sensor.getHeight());
        return diagonal > 0 ? (float) (focal * 43.27 / diagonal) : 0;
    }

    /** A lone camera's lens from its 35 mm equivalent: under 20 mm ultra wide, over 50 mm tele. */
    private static String lensFor(float equivalent) {
        if (equivalent <= 0) return null;
        if (equivalent < 20) return "ultrawide";
        if (equivalent > 50) return "tele";
        return "wide";
    }

    /**
     * Video sizes it streams into an encoder, up to 1920 on the long side and 16:9 or 4:3, each at
     * the frame rates its auto exposure can hold (the tops of its target ranges, 15 and up).
     */
    static List<Format> formats(CameraCharacteristics cc) {
        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Range<Integer>[] ranges = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        List<Format> out = new ArrayList<>();
        if (map == null) return out;
        Size[] sizes = map.getOutputSizes(MediaCodec.class);
        if (sizes == null) return out;
        TreeSet<Integer> rates = new TreeSet<>();
        if (ranges != null) for (Range<Integer> r : ranges) if (r.getUpper() >= 15) rates.add(r.getUpper());
        if (rates.isEmpty()) rates.add(30);
        List<Size> sorted = new ArrayList<>(java.util.Arrays.asList(sizes));
        sorted.sort((a, b) -> Long.compare((long) b.getWidth() * b.getHeight(), (long) a.getWidth() * a.getHeight()));
        for (Size s : sorted) {
            int w = s.getWidth(), h = s.getHeight();
            int longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (longSide > 1920 || shortSide < 240 || (w & 1) != 0 || (h & 1) != 0) continue;
            double aspect = (double) longSide / shortSide;
            if (Math.abs(aspect - 16.0 / 9) > 0.02 && Math.abs(aspect - 4.0 / 3) > 0.02) continue;
            int sizeMax = maxFps(map, s);
            for (int fps : rates) if (fps <= sizeMax) out.add(new Format(w, h, fps));
        }
        return out;
    }

    /** The highest rate a size streams at into an encoder, from its shortest frame time. */
    static int maxFps(StreamConfigurationMap map, Size size) {
        try {
            long ns = map.getOutputMinFrameDuration(MediaCodec.class, size);
            return ns > 0 ? (int) Math.round(1e9 / ns) : Integer.MAX_VALUE;
        } catch (IllegalArgumentException e) {
            return Integer.MAX_VALUE;
        }
    }
}
