package com.example.core.export.gles32;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES32;
import android.opengl.GLUtils;
import android.view.Surface;

/**
 * Strict EGL14 + OpenGL ES 3.2 context bound directly to a {@link android.media.MediaCodec}
 * encoder input {@link Surface} via {@code EGLExt.EGL_RECORDABLE_ANDROID}.
 *
 * Zero fallback to OpenGL ES 2.0 and zero CPU readback ({@code glReadPixels} is never used).
 */
public final class GlEs32Context {

    private static final int EGL_OPENGL_ES3_BIT_KHR = 0x0040;
    private static final int EGL_CONTEXT_MAJOR_VERSION_KHR = 0x3098;
    private static final int EGL_CONTEXT_MINOR_VERSION_KHR = 0x30FB;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private EGLConfig eglConfig;

    public final int surfaceWidth;
    public final int surfaceHeight;
    private String glVersion = "";
    private String glRenderer = "";
    private String glVendor = "";

    public GlEs32Context(Surface encoderInputSurface, int width, int height) {
        this.surfaceWidth = width;
        this.surfaceHeight = height;
        initEgl(encoderInputSurface);
    }

    /**
     * Creates a minimal offscreen ES 3.2 pbuffer context solely for probing hardware ES 3.2
     * capability and querying {@code GL_RENDERER}. Call {@link #release()} when done.
     */
    public static GlEs32Context createProbeContext() {
        return new GlEs32Context();
    }

    private GlEs32Context() {
        this.surfaceWidth = 1;
        this.surfaceHeight = 1;
        initEglPbuffer();
    }

    private void initEgl(Surface surface) {
        if (surface == null || !surface.isValid()) {
            throw new IllegalStateException("MediaCodec input Surface is null or invalid.");
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("Unable to acquire EGLDisplay.");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new IllegalStateException("Unable to initialize EGL14: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }

        int[] configAttribs = new int[]{
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] <= 0 || configs[0] == null) {
            release();
            throw new IllegalStateException("No recordable OpenGL ES 3.x EGLConfig available.");
        }
        eglConfig = configs[0];

        int[] contextAttribs = new int[]{
                EGL_CONTEXT_MAJOR_VERSION_KHR, 3,
                EGL_CONTEXT_MINOR_VERSION_KHR, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            int err = EGL14.eglGetError();
            release();
            throw new IllegalStateException("OpenGL ES 3.2 context creation failed (EGL 0x"
                    + Integer.toHexString(err) + "). This export engine strictly requires OpenGL ES 3.2.");
        }

        int[] surfaceAttribs = new int[]{EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, surfaceAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            int err = EGL14.eglGetError();
            release();
            throw new IllegalStateException("EGL window surface creation failed (EGL 0x"
                    + Integer.toHexString(err) + ").");
        }

        makeCurrent();
        verifyEs32();
    }

    private void initEglPbuffer() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("Unable to acquire EGLDisplay.");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new IllegalStateException("Unable to initialize EGL14.");
        }
        int[] configAttribs = new int[]{
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] <= 0 || configs[0] == null) {
            release();
            throw new IllegalStateException("No OpenGL ES 3.2 EGLConfig available.");
        }
        eglConfig = configs[0];
        int[] contextAttribs = new int[]{
                EGL_CONTEXT_MAJOR_VERSION_KHR, 3,
                EGL_CONTEXT_MINOR_VERSION_KHR, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            release();
            throw new IllegalStateException("OpenGL ES 3.2 is not supported on this device.");
        }
        int[] pbufferAttribs = new int[]{
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
        };
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            release();
            throw new IllegalStateException("Unable to create EGL pbuffer surface.");
        }
        makeCurrent();
        verifyEs32();
    }

    private void verifyEs32() {
        glVersion = nonNull(GLES32.glGetString(GLES32.GL_VERSION));
        glRenderer = nonNull(GLES32.glGetString(GLES32.GL_RENDERER));
        glVendor = nonNull(GLES32.glGetString(GLES32.GL_VENDOR));

        int[] major = new int[1];
        int[] minor = new int[1];
        GLES32.glGetIntegerv(GLES32.GL_MAJOR_VERSION, major, 0);
        GLES32.glGetIntegerv(GLES32.GL_MINOR_VERSION, minor, 0);
        if (major[0] < 3 || (major[0] == 3 && minor[0] < 2)) {
            release();
            throw new IllegalStateException("Strict OpenGL ES 3.2 required, but GPU reported ES "
                    + major[0] + "." + minor[0] + " (" + glVersion + ").");
        }
    }

    public String getGlVersion() {
        return glVersion;
    }

    public String getGlRenderer() {
        return glRenderer;
    }

    public String getGlVendor() {
        return glVendor;
    }

    public void makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new IllegalStateException("eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    public void setPresentationTimeNs(long ptsNs) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs);
    }

    public boolean swapBuffers() {
        return EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    public static int createExternalOesTexture() {
        int[] tex = new int[1];
        GLES32.glGenTextures(1, tex, 0);
        int id = tex[0];
        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id);
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR);
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR);
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE);
        GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE);
        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        return id;
    }

    public static int uploadBitmapTexture(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) return 0;
        int[] tex = new int[1];
        GLES32.glGenTextures(1, tex, 0);
        int id = tex[0];
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, id);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR_MIPMAP_LINEAR);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES32.GL_TEXTURE_2D, 0, bitmap, 0);
        GLES32.glGenerateMipmap(GLES32.GL_TEXTURE_2D);
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, 0);
        return id;
    }

    public static int createEmptyRgbaTexture(int width, int height) {
        int[] tex = new int[1];
        GLES32.glGenTextures(1, tex, 0);
        int id = tex[0];
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, id);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE);
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE);
        GLES32.glTexStorage2D(GLES32.GL_TEXTURE_2D, 1, GLES32.GL_RGBA8, width, height);
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, 0);
        return id;
    }

    public static int createFramebufferForTexture(int textureId) {
        int[] fbo = new int[1];
        GLES32.glGenFramebuffers(1, fbo, 0);
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, fbo[0]);
        GLES32.glFramebufferTexture2D(
                GLES32.GL_FRAMEBUFFER,
                GLES32.GL_COLOR_ATTACHMENT0,
                GLES32.GL_TEXTURE_2D,
                textureId,
                0
        );
        int status = GLES32.glCheckFramebufferStatus(GLES32.GL_FRAMEBUFFER);
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0);
        if (status != GLES32.GL_FRAMEBUFFER_COMPLETE) {
            GLES32.glDeleteFramebuffers(1, fbo, 0);
            throw new IllegalStateException("Framebuffer incomplete: 0x" + Integer.toHexString(status));
        }
        return fbo[0];
    }

    public static void deleteTexture(int textureId) {
        if (textureId > 0) {
            GLES32.glDeleteTextures(1, new int[]{textureId}, 0);
        }
    }

    public static void deleteFramebuffer(int fboId) {
        if (fboId > 0) {
            GLES32.glDeleteFramebuffers(1, new int[]{fboId}, 0);
        }
    }

    public void release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
            }
            EGL14.eglTerminate(eglDisplay);
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
