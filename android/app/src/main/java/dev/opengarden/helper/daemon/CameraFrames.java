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

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The camera's pictures made upright, unmirrored and exactly the Surface's size, cropped to fill:
 * what a webcam needs. The camera streams into a texture ({@link #input}); each picture is drawn
 * into the given Surface (an encoder's) with OpenGL on a thread of its own.
 *
 * Upright comes from the camera itself: it marks each picture with the turn (and, for a front
 * camera, the mirroring) that shows it upright on the phone held in its natural orientation, and
 * SurfaceTexture's transform matrix carries that. Here the picture is turned further for the way
 * the phone is actually held ({@link #turn}, from CameraCapture: a webcam on a stand is usually
 * on its side), the mirroring is undone (a webcam's picture is the true view; apps mirror their
 * own preview), and the picture cropped about its middle to the Surface's own size and shape,
 * which never change (Upright has the sums). A new turn takes effect from the next picture.
 *
 * When the camera's stream changes size (CameraCapture.restream), pictures of the old one still
 * on their way are let go undrawn, so none is cropped as if it were the new one: the encoder
 * shows the last one drawn meanwhile.
 *
 * Each picture is drawn as soon as it arrives, nothing held back, and keeps the camera's own
 * timestamp (on CLOCK_MONOTONIC: CameraCapture asks for it). CameraTest's latency mode measures it.
 * When the camera runs faster than the pictures go out (60 fps for 30, in good light: see
 * CameraPace), every other picture is let go undrawn, by its timestamp, so the encoder gets them
 * evenly spaced; the encoder's own limit to 30 a second goes by an average and would let an
 * extra one through, or leave a gap, every second or two.
 *
 * Follows scrcpy's OpenGL filter path (server/src/main/java/com/genymobile/scrcpy/opengl/
 * OpenGLRunner.java and AffineOpenGLFilter.java, Apache-2.0, Genymobile): EGL on the output
 * Surface, an external texture from a SurfaceTexture, one textured quad per frame, the frame's
 * own timestamp passed on with eglPresentationTimeANDROID.
 */
final class CameraFrames {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERTEX = ""
            + "attribute vec4 aPos;\n"
            + "attribute vec4 aTex;\n"
            + "uniform mat4 uTex;\n"
            + "uniform mat4 uCrop;\n"
            + "varying vec2 vTex;\n"
            + "void main() {\n"
            + "  gl_Position = aPos;\n"
            + "  vTex = (uTex * uCrop * aTex).xy;\n"
            + "}\n";

    private static final String FRAGMENT = ""
            + "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "uniform samplerExternalOES sTex;\n"
            + "varying vec2 vTex;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(sTex, vTex);\n"
            + "}\n";

    /** The whole viewport, bottom left, bottom right, top left, top right; texture 0..1 the same way. */
    private static final float[] QUAD = {-1, -1, 1, -1, -1, 1, 1, 1};
    private static final float[] QUAD_TEX = {0, 0, 1, 0, 0, 1, 1, 1};

    /** The Surface drawn into (the encoder's). */
    final Surface output;

    private final HandlerThread thread = new HandlerThread("camera-gl");
    private final Handler handler;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int program, aPos, aTex, uTex, uCrop, sTex;
    private int texture;
    private SurfaceTexture surfaceTexture;
    private Surface input;
    private FloatBuffer quad, quadTex;
    private int outWidth, outHeight;
    private int inWidth = 1, inHeight = 1;
    /**
     * A picture this soon after the last one drawn is let go: three quarters of a frame at the
     * rate going out (25 ms at 30), so a camera at that rate or slower has all of its pictures
     * drawn and one at twice the rate every other one, whatever its exact frame time.
     */
    private long minGapNs;
    private long lastDrawnNs = Long.MIN_VALUE;
    /** Pictures taken before this (nanoTime, the camera's clock: see CameraCapture.timestampBase) are the old stream's. */
    private long newStreamFrom = Long.MIN_VALUE;
    /** How the phone is held, degrees clockwise from its natural portrait (PhoneTurn). */
    private volatile int turn;
    private final float[] st = new float[16];
    private final float[] crop = new float[16];
    private volatile boolean released;

    // For the debug harness.
    volatile int drawn, skipped, stale;
    volatile float[] firstMatrix;
    final float[] lastMatrix = new float[16];

    /**
     * For the debug harness: each frame drawn, its timestamp, when (nanoTime) its draw began, its
     * swap began and returned, and the turn it was drawn for.
     */
    interface Probe {
        void drawn(long timestampNs, long beganNs, long swapNs, long swappedNs, int turn);
    }

    volatile Probe probe;

    /** Sets up OpenGL on [output]; throws if it can't. */
    CameraFrames(Surface output) throws CameraCapture.Failure {
        this.output = output;
        thread.start();
        handler = new Handler(thread.getLooper());
        Throwable[] error = new Throwable[1];
        run(() -> {
            try {
                setUp();
            } catch (Throwable t) {
                error[0] = t;
                tearDown();
            }
        });
        if (error[0] != null) {
            thread.quitSafely();
            throw new CameraCapture.Failure(CameraCapture.Failure.Why.FAILED,
                    "The phone couldn't make the camera's picture upright: " + error[0].getMessage(), error[0]);
        }
    }

    /**
     * The Surface the camera streams into, set to [width] x [height] (a size the camera streams
     * at), for pictures going out at [fps] a second.
     */
    Surface input(int width, int height, int fps) {
        run(() -> {
            inWidth = width;
            inHeight = height;
            surfaceTexture.setDefaultBufferSize(width, height);
            minGapNs = fps > 0 ? 750_000_000L / fps : 0;
            lastDrawnNs = Long.MIN_VALUE;
            newStreamFrom = System.nanoTime();
        });
        return input;
    }

    /** The phone is held at [degrees] clockwise from its natural portrait (0, 90, 180, 270): from the next picture on. */
    void turn(int degrees) {
        turn = ((degrees % 360) + 360) % 360;
    }

    int turn() {
        return turn;
    }

    /** Stops drawing and lets go of the output Surface. Safe to call twice. */
    void release() {
        if (released) return;
        released = true;
        run(this::tearDown);
        thread.quitSafely();
    }

    private void run(Runnable r) {
        CountDownLatch done = new CountDownLatch(1);
        if (!handler.post(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        })) return;
        try {
            done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no EGL display");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw new IllegalStateException("eglInitialize " + egl());
        EGLConfig config = chooseConfig(true);
        if (config == null) config = chooseConfig(false);
        if (config == null) throw new IllegalStateException("no EGL config");
        eglContext = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("eglCreateContext " + egl());
        eglSurface = EGL14.eglCreateWindowSurface(display, config, output, new int[] {EGL14.EGL_NONE}, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("eglCreateWindowSurface " + egl());
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext)) throw new IllegalStateException("eglMakeCurrent " + egl());
        int[] size = new int[1];
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, size, 0);
        outWidth = size[0];
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, size, 0);
        outHeight = size[0];

        program = link(compile(GLES20.GL_VERTEX_SHADER, VERTEX), compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTex = GLES20.glGetUniformLocation(program, "uTex");
        uCrop = GLES20.glGetUniformLocation(program, "uCrop");
        sTex = GLES20.glGetUniformLocation(program, "sTex");
        quad = floats(QUAD);
        quadTex = floats(QUAD_TEX);

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        texture = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(texture);
        // Frames are drawn on this thread, as they come: OpenGL calls stay on the one thread.
        surfaceTexture.setOnFrameAvailableListener(t -> draw(), handler);
        input = new Surface(surfaceTexture);
    }

    private EGLConfig chooseConfig(boolean recordable) {
        int[] attributes = recordable
                ? new int[] {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}
                : new int[] {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] < 1) return null;
        return configs[0];
    }

    private void draw() {
        if (released || surfaceTexture == null) return;
        long began = System.nanoTime();
        surfaceTexture.updateTexImage();
        long timestamp = surfaceTexture.getTimestamp();
        // Taken before the stream was set up anew: the old size, which the crop no longer fits.
        if (timestamp < newStreamFrom && timestamp > newStreamFrom - 10_000_000_000L) {
            stale++;
            return;
        }
        if (lastDrawnNs != Long.MIN_VALUE && timestamp - lastDrawnNs < minGapNs && timestamp > lastDrawnNs) {
            skipped++;
            return;
        }
        lastDrawnNs = timestamp;
        surfaceTexture.getTransformMatrix(st);
        if (firstMatrix == null) firstMatrix = st.clone();
        System.arraycopy(st, 0, lastMatrix, 0, 16);

        // The camera's turn is in the matrix: a quarter turn swaps which of the texture's sides
        // runs across the picture. Its mirroring shows as a 2x2 determinant positive instead of
        // negative (see mirrored).
        boolean quarter = Math.abs(st[0]) < Math.abs(st[1]);
        int held = turn;
        Upright.glCrop(crop, quarter, mirrored(st), held, inWidth, inHeight, outWidth, outHeight);

        GLES20.glViewport(0, 0, outWidth, outHeight);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadTex);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
        GLES20.glUniform1i(sTex, 0);
        GLES20.glUniformMatrix4fv(uTex, 1, false, st, 0);
        GLES20.glUniformMatrix4fv(uCrop, 1, false, crop, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, timestamp);
        long swap = System.nanoTime();
        if (EGL14.eglSwapBuffers(display, eglSurface)) drawn++;
        Probe p = probe;
        if (p != null) p.drawn(timestamp, began, swap, System.nanoTime(), held);
    }

    /** The camera mirrored the picture: a flip on top of the y flip every SurfaceTexture matrix has. */
    static boolean mirrored(float[] m) {
        return m[0] * m[5] - m[4] * m[1] > 0;
    }

    private void tearDown() {
        if (surfaceTexture != null) surfaceTexture.setOnFrameAvailableListener(null, handler);
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, eglSurface, eglSurface, eglContext);
                if (program != 0) GLES20.glDeleteProgram(program);
                if (texture != 0) GLES20.glDeleteTextures(1, new int[] {texture}, 0);
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface);
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext);
            EGL14.eglReleaseThread();
            // Android counts eglInitialize/eglTerminate per display, so other users of it stay up.
            EGL14.eglTerminate(display);
        }
        display = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
        program = 0;
        texture = 0;
        if (surfaceTexture != null) surfaceTexture.release();
        surfaceTexture = null;
        if (input != null) input.release();
        input = null;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("shader: " + log);
        }
        return shader;
    }

    private static int link(int vertex, int fragment) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vertex);
        GLES20.glAttachShader(p, fragment);
        GLES20.glLinkProgram(p);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(p);
            GLES20.glDeleteProgram(p);
            throw new IllegalStateException("program: " + log);
        }
        return p;
    }

    private static FloatBuffer floats(float[] values) {
        FloatBuffer b = ByteBuffer.allocateDirect(values.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(values).position(0);
        return b;
    }

    private static String egl() {
        return "0x" + Integer.toHexString(EGL14.eglGetError());
    }
}
