package com.example.core.export.gles32;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.GLES11Ext;
import android.opengl.GLES32;
import android.opengl.Matrix;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java **OpenGL ES 3.2** GPU Video Export Engine.
 *
 * <ul>
 *     <li>Targets Android 16 (API 36), ARMv8 ({@code arm64-v8a}), tuned for Snapdragon &amp; MediaTek</li>
 *     <li>Strict OpenGL ES 3.2 context + GLSL ES 3.20 shader compositor</li>
 *     <li>Direct EGL recordable input surface connected to hardware {@link MediaCodec} (zero CPU readback)</li>
 *     <li>Zero-copy {@link android.graphics.SurfaceTexture} video decoding via {@code GL_TEXTURE_EXTERNAL_OES}</li>
 *     <li>Parallel Java {@link AudioTrackPipeline} + async encoder draining + {@link MediaMuxer}</li>
 *     <li>Versioned JSON export configuration ({@code schemaVersion: 1}) with H.264 default &amp; optional HEVC</li>
 * </ul>
 */
public final class GlEs32ExportEngine {

    private static final String GALLERY_ALBUM = "S5Editor";

    public interface LayerAssetProvider {
        /**
         * Supplies a static RGBA bitmap for a non-video layer (photo, demo art, pre-rasterized text,
         * or drawing). Uploaded to a GPU texture ONCE and never read back to CPU.
         */
        Bitmap loadStaticLayerBitmap(ProjectSnapshotJson.LayerSpec layer, int outWidth, int outHeight);

        /**
         * Supplies an alpha mask bitmap combining any active shape mask and brush eraser mask
         * for {@code layer}. Uploaded once to a GPU texture and multiplied inside the ES 3.2 shader.
         */
        Bitmap loadLayerMaskBitmap(ProjectSnapshotJson.LayerSpec layer, int outWidth, int outHeight);

        /**
         * Supplies a background image bitmap when background mode is {@code IMAGE}.
         */
        Bitmap loadBackgroundImageBitmap(String imageUri, int outWidth, int outHeight);

        /**
         * Supplies a static reference bitmap for blurred background generation when no video ref is ready.
         */
        Bitmap loadBlurReferenceBitmap(String layerId, int outWidth, int outHeight);
    }

    public interface ExportListener {
        void onProgress(float progress, String stageLabel, String detailLabel, int currentFrame, int totalFrames);
    }

    public static final class HardwareCapabilities {
        public final SocHardwareProfile soc;
        public final boolean es32Supported;
        public final String glVersion;
        public final String glRenderer;
        public final boolean h264SurfaceSupported;
        public final boolean hevcSurfaceSupported;
        public final String es32Error;

        public HardwareCapabilities(
                SocHardwareProfile soc,
                boolean es32Supported,
                String glVersion,
                String glRenderer,
                boolean h264SurfaceSupported,
                boolean hevcSurfaceSupported,
                String es32Error
        ) {
            this.soc = soc;
            this.es32Supported = es32Supported;
            this.glVersion = glVersion;
            this.glRenderer = glRenderer;
            this.h264SurfaceSupported = h264SurfaceSupported;
            this.hevcSurfaceSupported = hevcSurfaceSupported;
            this.es32Error = es32Error;
        }
    }

    public static final class ExportResult {
        public final Uri uri;
        public final String displayName;
        public final String galleryFolder;
        public final String specSummary;
        public final long sizeBytes;
        public final String mimeType;
        public final String codecName;
        public final int widthPx;
        public final int heightPx;
        public final int fps;
        public final long durationUs;
        public final String codecShortLabel;

        public ExportResult(
                Uri uri,
                String displayName,
                String galleryFolder,
                String specSummary,
                long sizeBytes,
                String mimeType,
                String codecName,
                int widthPx,
                int heightPx,
                int fps,
                long durationUs,
                String codecShortLabel
        ) {
            this.uri = uri;
            this.displayName = displayName;
            this.galleryFolder = galleryFolder;
            this.specSummary = specSummary;
            this.sizeBytes = sizeBytes;
            this.mimeType = mimeType;
            this.codecName = codecName;
            this.widthPx = widthPx;
            this.heightPx = heightPx;
            this.fps = fps;
            this.durationUs = durationUs;
            this.codecShortLabel = codecShortLabel;
        }
    }

    private static final float[] FULL_QUAD_VERTICES = new float[]{
            // x, y, u, v (standard bottom-up GL coordinates)
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
    };

    private static final float[] TOP_DOWN_QUAD_VERTICES = new float[]{
            // x, y, u, v (flipped V so Android Bitmap top-left aligns upright on GL)
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f
    };

    private GlEs32ExportEngine() {
    }

    public static HardwareCapabilities probeHardwareCapabilities() {
        boolean es32Ok = false;
        String glVer = "";
        String glRen = "";
        String err = null;
        GlEs32Context probe = null;
        try {
            probe = GlEs32Context.createProbeContext();
            es32Ok = true;
            glVer = probe.getGlVersion();
            glRen = probe.getGlRenderer();
        } catch (Throwable t) {
            err = t.getMessage() != null ? t.getMessage() : "OpenGL ES 3.2 unavailable";
        } finally {
            if (probe != null) probe.release();
        }
        SocHardwareProfile soc = SocHardwareProfile.detect(glRen);
        boolean h264 = SocHardwareProfile.supportsSurfaceEncoder(ExportConfigJson.MIME_AVC);
        boolean hevc = SocHardwareProfile.supportsSurfaceEncoder(ExportConfigJson.MIME_HEVC);
        return new HardwareCapabilities(soc, es32Ok, glVer, glRen, h264, hevc, err);
    }

    /**
     * Runs the full OpenGL ES 3.2 GPU export from versioned JSON configuration and project snapshot.
     * Blocks the calling background thread until completion, cancellation, or error.
     */
    public static ExportResult exportFromJson(
            Context context,
            String exportConfigJson,
            String projectSnapshotJson,
            LayerAssetProvider assetProvider,
            AtomicBoolean cancelled,
            ExportListener listener
    ) throws Exception {
        if (Build.VERSION.SDK_INT < 36) {
            throw new IllegalStateException("Android 16 (API 36) is required for this OpenGL ES 3.2 export engine.");
        }

        ExportConfigJson config = ExportConfigJson.fromJson(exportConfigJson);
        ProjectSnapshotJson project = ProjectSnapshotJson.fromJson(projectSnapshotJson);

        final int outW = config.widthPx;
        final int outH = config.heightPx;
        final int fps = config.frameRate;
        final long durationUs = Math.max(1_000_000L, project.durationUs);
        final int totalFrames = Math.max(1, (int) Math.round((durationUs / 1_000_000.0) * fps));

        SocHardwareProfile initialSoc = SocHardwareProfile.detect();

        File tempVideoFile = new File(context.getCacheDir(), "gles32_vid_" + System.currentTimeMillis() + ".mp4");
        File tempAudioFile = new File(context.getCacheDir(), "gles32_aud_" + System.currentTimeMillis() + ".m4a");
        String outputFileName = buildOutputFileName(project.projectName);

        // Fast path: Direct Remux / Pass-through when single unedited video has no effects/edits (PDF Page 16)
        if (project.isDirectRemuxEligible()) {
            ExportResult remuxed = tryDirectVideoRemux(context, project, config, outputFileName, durationUs, cancelled, listener);
            if (remuxed != null) {
                return remuxed;
            }
        }

        if (listener != null) {
            listener.onProgress(0.02f, "Initializing OpenGL ES 3.2…",
                    outW + " × " + outH + " · " + fps + " FPS · " + config.getCodecShortLabel(), 0, totalFrames);
        }

        // Start parallel multi-track audio decode + mix + AAC encode pipeline right away
        final boolean hasAudioTracks = !project.audioLayers.isEmpty();
        AtomicBoolean audioReady = new AtomicBoolean(false);
        CountDownLatch audioLatch = new CountDownLatch(hasAudioTracks ? 1 : 0);
        Thread audioThread = null;
        if (hasAudioTracks) {
            audioThread = new Thread(() -> {
                try {
                    boolean ok = AudioTrackPipeline.prepareMixedAudioM4a(
                            context, project.audioLayers, config, durationUs, tempAudioFile, cancelled
                    );
                    audioReady.set(ok);
                } catch (Throwable ignored) {
                    audioReady.set(false);
                } finally {
                    audioLatch.countDown();
                }
            }, "GlEs32AudioMixer");
            audioThread.start();
        }

        HandlerThread encCbThread = null;
        MediaCodec encoder = null;
        Surface encoderSurface = null;
        MediaMuxer videoMuxer = null;
        GlEs32Context gl = null;
        ShaderBundle shaders = null;
        Map<String, GlVideoLayerDecoder> videoDecoders = new HashMap<>();
        Map<String, TextureEntry> staticTextures = new HashMap<>();
        Map<String, TextureEntry> maskTextures = new HashMap<>();
        TextureEntry bgImageTex = null;
        TextureEntry blurredBgTex = null;

        int[] vaoIds = new int[2];
        int[] vboIds = new int[2];

        try {
            // 1. Select & configure hardware surface MediaCodec encoder (with software fallback)
            SourceColorMeta sourceColor = probePrimarySourceColor(context, project);
            SelectedEncoder selected = selectAndConfigureEncoder(config, initialSoc, sourceColor);
            encoder = selected.encoder;
            final String activeCodecName = selected.codecName;
            final boolean usedSoftwareFallback = selected.isSoftwareFallback;

            encCbThread = new HandlerThread("GlEs32EncCb", Process.THREAD_PRIORITY_DISPLAY);
            encCbThread.start();
            Handler encCbHandler = new Handler(encCbThread.getLooper());

            final MediaMuxer[] muxerRef = new MediaMuxer[1];
            final int[] videoTrackRef = new int[]{-1};
            final AtomicBoolean muxerStarted = new AtomicBoolean(false);
            final AtomicBoolean encoderDone = new AtomicBoolean(false);
            final AtomicReference<Throwable> encoderError = new AtomicReference<>(null);
            final AtomicLong lastPtsUs = new AtomicLong(-1L);
            final CountDownLatch eosLatch = new CountDownLatch(1);
            final int[] writtenSamples = new int[]{0};

            videoMuxer = new MediaMuxer(tempVideoFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            muxerRef[0] = videoMuxer;

            encoder.setCallback(new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(MediaCodec codec, int index) {
                    // Surface input — never used
                }

                @Override
                public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                    try {
                        if (cancelled.get()) {
                            codec.releaseOutputBuffer(index, false);
                            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encoderDone.set(true);
                                eosLatch.countDown();
                            }
                            return;
                        }
                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean isEos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (!isConfig && info.size > 0 && muxerStarted.get() && videoTrackRef[0] >= 0) {
                            ByteBuffer outBuf = codec.getOutputBuffer(index);
                            if (outBuf != null) {
                                long pts = Math.max(0L, info.presentationTimeUs);
                                long prev = lastPtsUs.get();
                                if (prev >= 0L && pts <= prev) pts = prev + 1L;
                                lastPtsUs.set(pts);
                                info.presentationTimeUs = pts;
                                outBuf.position(info.offset);
                                outBuf.limit(info.offset + info.size);
                                synchronized (muxerRef) {
                                    if (muxerStarted.get()) {
                                        muxerRef[0].writeSampleData(videoTrackRef[0], outBuf, info);
                                        writtenSamples[0]++;
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(index, false);
                        if (isEos) {
                            encoderDone.set(true);
                            eosLatch.countDown();
                        }
                    } catch (Throwable t) {
                        encoderError.compareAndSet(null, t);
                        eosLatch.countDown();
                    }
                }

                @Override
                public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                    encoderError.compareAndSet(null, e);
                    eosLatch.countDown();
                }

                @Override
                public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                    try {
                        synchronized (muxerRef) {
                            if (!muxerStarted.get()) {
                                videoTrackRef[0] = muxerRef[0].addTrack(format);
                                muxerRef[0].start();
                                muxerStarted.set(true);
                            }
                        }
                    } catch (Throwable t) {
                        encoderError.compareAndSet(null, t);
                        eosLatch.countDown();
                    }
                }
            }, encCbHandler);

            encoderSurface = encoder.createInputSurface();
            encoder.start();

            // 2. Create strict OpenGL ES 3.2 EGL context attached directly to encoder input surface
            gl = new GlEs32Context(encoderSurface, outW, outH);
            SocHardwareProfile activeSoc = SocHardwareProfile.detect(gl.getGlRenderer());

            shaders = new ShaderBundle();
            setupQuads(vaoIds, vboIds);

            GLES32.glViewport(0, 0, outW, outH);
            GLES32.glDisable(GLES32.GL_DEPTH_TEST);
            GLES32.glEnable(GLES32.GL_BLEND);
            GLES32.glBlendFuncSeparate(
                    GLES32.GL_SRC_ALPHA, GLES32.GL_ONE_MINUS_SRC_ALPHA,
                    GLES32.GL_ONE, GLES32.GL_ONE_MINUS_SRC_ALPHA
            );

            // 3. Pre-load static textures, alpha masks, and zero-copy OES video decoders ONCE
            float previewScaleX = outW / (float) Math.max(1, project.previewFrameWidthPx);
            float previewScaleY = outH / (float) Math.max(1, project.previewFrameHeightPx);
            float ratioDiff = Math.abs((project.previewFrameWidthPx / (float) Math.max(1, project.previewFrameHeightPx))
                    - (outW / (float) Math.max(1, outH)));
            float uniformScale = ratioDiff < 0.05f
                    ? (previewScaleX + previewScaleY) * 0.5f
                    : Math.min(previewScaleX, previewScaleY);
            float densityScale = Math.max(0.25f, Math.min(8f, uniformScale));
            float pxUnit = 0.45f * project.displayDensity * densityScale;

            for (ProjectSnapshotJson.LayerSpec layer : project.visualLayers) {
                checkCancelled(cancelled);
                if ("VIDEO".equalsIgnoreCase(layer.type) && layer.mediaUri != null) {
                    int oesTex = GlEs32Context.createExternalOesTexture();
                    try {
                        GlVideoLayerDecoder dec = new GlVideoLayerDecoder(context, Uri.parse(layer.mediaUri), oesTex);
                        videoDecoders.put(layer.id, dec);
                    } catch (Throwable t) {
                        GlEs32Context.deleteTexture(oesTex);
                    }
                } else {
                    Bitmap bmp = assetProvider.loadStaticLayerBitmap(layer, outW, outH);
                    if (bmp != null && !bmp.isRecycled()) {
                        int texId = GlEs32Context.uploadBitmapTexture(bmp);
                        staticTextures.put(layer.id, new TextureEntry(texId, bmp.getWidth(), bmp.getHeight()));
                        bmp.recycle();
                    }
                }

                if (layer.hasMaskTexture()) {
                    Bitmap maskBmp = assetProvider.loadLayerMaskBitmap(layer, outW, outH);
                    if (maskBmp != null && !maskBmp.isRecycled()) {
                        int maskTexId = GlEs32Context.uploadBitmapTexture(maskBmp);
                        maskTextures.put(layer.id, new TextureEntry(maskTexId, maskBmp.getWidth(), maskBmp.getHeight()));
                        maskBmp.recycle();
                    }
                }
            }

            if ("IMAGE".equalsIgnoreCase(project.background.mode) && project.background.imageUri != null) {
                Bitmap bgBmp = assetProvider.loadBackgroundImageBitmap(project.background.imageUri, outW, outH);
                if (bgBmp != null && !bgBmp.isRecycled()) {
                    bgImageTex = new TextureEntry(GlEs32Context.uploadBitmapTexture(bgBmp), bgBmp.getWidth(), bgBmp.getHeight());
                    bgBmp.recycle();
                }
            } else if ("BLUR".equalsIgnoreCase(project.background.mode)) {
                blurredBgTex = buildGpuBlurredBackground(
                        project, shaders, vaoIds[0], staticTextures, videoDecoders, assetProvider, outW, outH
                );
            }

            // 4. Zero-readback GPU frame render loop
            final String modeTag = usedSoftwareFallback ? "SW Fallback" : activeSoc.tier.displayName;
            final String codecTag = config.getCodecShortLabel() + " · " + modeTag;
            final String specSummary = outW + " × " + outH + " · " + fps + " FPS · "
                    + config.getBitrateMbpsLabel() + " · " + config.getCodecShortLabel()
                    + (usedSoftwareFallback ? " · SW" : " · GLES 3.2");
            final float videoProgressWeight = hasAudioTracks ? 0.88f : 0.94f;
            final long startMs = System.currentTimeMillis();
            long lastEmitMs = 0L;

            float[] projMatrix = new float[16];
            float[] viewMatrix = new float[16];
            float[] vpMatrix = new float[16];
            float[] modelMatrix = new float[16];
            float[] mvpMatrix = new float[16];
            float[] identityTexMatrix = new float[16];
            Matrix.setIdentityM(identityTexMatrix, 0);

            float aspect = outW / (float) outH;
            float fovDeg = 35f;
            float eyeZ = (float) (1.0 / Math.tan(Math.toRadians(fovDeg * 0.5)));
            Matrix.perspectiveM(projMatrix, 0, fovDeg, aspect, 0.1f, 50f);
            Matrix.setLookAtM(viewMatrix, 0, 0f, 0f, eyeZ, 0f, 0f, 0f, 0f, 1f, 0f);
            Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0);

            for (int frameIndex = 0; frameIndex < totalFrames; frameIndex++) {
                checkCancelled(cancelled);
                Throwable encErr = encoderError.get();
                if (encErr != null) {
                    throw new IllegalStateException("Hardware encoder error: " + encErr.getMessage(), encErr);
                }

                // Exact drift-free nanosecond timestamp scheduler (e.g., 16.6667 ms @ 60 FPS)
                long timeNs = (frameIndex * 1_000_000_000L) / fps;
                long timeUs = timeNs / 1_000L;

                // Clear viewport & draw Canvas Background
                GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0);
                GLES32.glViewport(0, 0, outW, outH);
                drawBackground(project.background, bgImageTex, blurredBgTex, shaders, vaoIds[1],
                        identityTexMatrix, outW, outH);

                // Draw every visible layer in ascending track order directly on GPU
                for (int li = 0; li < project.visualLayers.size(); li++) {
                    ProjectSnapshotJson.LayerSpec layer = project.visualLayers.get(li);
                    if (timeUs < layer.startTimeUs || timeUs > layer.endTimeUs) continue;

                    ProjectSnapshotJson.TransformSample t = layer.sampleAt(timeUs);
                    float animOpacity = t.opacity;
                    float animOffsetY = 0f;
                    float animScale = 1f;
                    if ("TEXT".equalsIgnoreCase(layer.type) && !"NONE".equalsIgnoreCase(layer.textAnimation)) {
                        long localUs = Math.max(0L, timeUs - layer.startTimeUs);
                        float p = Math.min(1f, localUs / 450_000f);
                        float eased = 1f - (1f - p) * (1f - p) * (1f - p); // cubic ease-out
                        if ("FADE_IN".equalsIgnoreCase(layer.textAnimation)) {
                            animOpacity *= eased;
                        } else if ("SLIDE".equalsIgnoreCase(layer.textAnimation)) {
                            animOpacity *= Math.min(1f, p * 1.4f);
                            animOffsetY = -(1f - eased) * 0.16f;
                        } else if ("POP".equalsIgnoreCase(layer.textAnimation)) {
                            animOpacity *= Math.min(1f, p * 1.8f);
                            animScale = 0.65f + 0.35f * (float) (1.0 + Math.sin(p * Math.PI) * 0.14) * eased;
                            if (p >= 1f) animScale = 1f;
                        }
                    }

                    float zScale = Math.max(0.15f, Math.min(4.0f, 1f + t.positionZ / 1000f));

                    // Build 3D MVP matching S5 Editor Compose graphicsLayer transforms
                    Matrix.setIdentityM(modelMatrix, 0);
                    float tx = (t.positionX * uniformScale / (outW * 0.5f)) * aspect;
                    float ty = -(t.positionY * uniformScale / (outH * 0.5f)) + animOffsetY;
                    Matrix.translateM(modelMatrix, 0, tx, ty, 0f);
                    if (Math.abs(t.rotationXDeg) > 0.05f) {
                        Matrix.rotateM(modelMatrix, 0, -t.rotationXDeg, 1f, 0f, 0f);
                    }
                    if (Math.abs(t.rotationYDeg) > 0.05f) {
                        Matrix.rotateM(modelMatrix, 0, t.rotationYDeg, 0f, 1f, 0f);
                    }
                    if (Math.abs(t.rotationDeg) > 0.05f) {
                        Matrix.rotateM(modelMatrix, 0, -t.rotationDeg, 0f, 0f, 1f);
                    }
                    float sx = t.scaleX * animScale * zScale * aspect * (t.flipX ? -1f : 1f);
                    float sy = t.scaleY * animScale * zScale * (t.flipY ? -1f : 1f);
                    Matrix.scaleM(modelMatrix, 0, sx, sy, 1f);
                    Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0);

                    // 1. Outside / Center Shadow
                    if (layer.shadow.enabled && layer.shadow.alpha > 0.005f
                            && !"INSIDE".equalsIgnoreCase(layer.shadow.placement)) {
                        drawEffectRect(shaders, vaoIds[0], mvpMatrix, layer.shadow, animOpacity, pxUnit,
                                outW, outH, false);
                    }

                    // 2. Main layer body (OES Video or Cached 2D Texture)
                    TextureEntry maskTex = maskTextures.get(layer.id);
                    int maskTexId = maskTex != null ? maskTex.textureId : 0;

                    if ("VIDEO".equalsIgnoreCase(layer.type)) {
                        GlVideoLayerDecoder dec = videoDecoders.get(layer.id);
                        if (dec != null && dec.prepareFrameAt(t.sourceLocalUs)) {
                            float[] crop = computeCenterCropUv(dec.getDisplayWidth(), dec.getDisplayHeight(), outW, outH);
                            drawOesQuad(shaders, vaoIds[0], dec.oesTextureId, maskTexId,
                                    mvpMatrix, dec.texMatrix, crop, animOpacity, layer.filter,
                                    Math.max(1, dec.getDisplayWidth()), Math.max(1, dec.getDisplayHeight()));
                        } else {
                            drawAccentFallback(shaders, vaoIds[0], mvpMatrix, layer.accentColorArgb, animOpacity);
                        }
                    } else {
                        TextureEntry entry = staticTextures.get(layer.id);
                        if (entry != null) {
                            boolean isFullCanvasOverlay = "TEXT".equalsIgnoreCase(layer.type)
                                    || "DRAWING".equalsIgnoreCase(layer.type);
                            float[] crop = isFullCanvasOverlay
                                    ? new float[]{1f, 1f, 0f, 0f}
                                    : computeCenterCropUv(entry.width, entry.height, outW, outH);
                            draw2dQuad(shaders, vaoIds[1], entry.textureId, maskTexId,
                                    mvpMatrix, identityTexMatrix, crop, animOpacity, layer.filter,
                                    Math.max(1, entry.width), Math.max(1, entry.height));
                        } else {
                            drawAccentFallback(shaders, vaoIds[0], mvpMatrix, layer.accentColorArgb, animOpacity);
                        }
                    }

                    // 3. Inside Shadow
                    if (layer.shadow.enabled && layer.shadow.alpha > 0.005f
                            && "INSIDE".equalsIgnoreCase(layer.shadow.placement)) {
                        drawEffectRect(shaders, vaoIds[0], mvpMatrix, layer.shadow, animOpacity, pxUnit,
                                outW, outH, true);
                    }

                    // 4. Border / Stroke
                    if (layer.border.enabled && layer.border.size > 0.05f) {
                        drawEffectRect(shaders, vaoIds[0], mvpMatrix, layer.border, animOpacity, pxUnit,
                                outW, outH, true);
                    }
                    if (layer.stroke.enabled && layer.stroke.size > 0.05f) {
                        drawEffectRect(shaders, vaoIds[0], mvpMatrix, layer.stroke, animOpacity, pxUnit,
                                outW, outH, true);
                    }
                }

                // Stamp exact nanosecond presentation timestamp & push straight into MediaCodec encoder
                gl.setPresentationTimeNs(timeNs);
                gl.swapBuffers();

                long nowMs = System.currentTimeMillis();
                if (listener != null && (nowMs - lastEmitMs >= 80L || frameIndex == totalFrames - 1)) {
                    float elapsedSec = Math.max(0.05f, (nowMs - startMs) / 1000f);
                    int throughputFps = Math.round((frameIndex + 1) / elapsedSec);
                    float progress = ((frameIndex + 1) / (float) totalFrames) * videoProgressWeight;
                    listener.onProgress(
                            Math.max(0.03f, Math.min(videoProgressWeight, progress)),
                            "Encoding with OpenGL ES 3.2…",
                            "~" + throughputFps + " fps · " + codecTag,
                            frameIndex + 1,
                            totalFrames
                    );
                    lastEmitMs = nowMs;
                }
            }

            // 5. Signal EOS & await async encoder drain
            encoder.signalEndOfInputStream();
            if (!eosLatch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for hardware encoder EOS.");
            }
            Throwable finalEncErr = encoderError.get();
            if (finalEncErr != null) {
                throw new IllegalStateException("Hardware encoder failed: " + finalEncErr.getMessage(), finalEncErr);
            }
            synchronized (muxerRef) {
                if (muxerStarted.get() && writtenSamples[0] > 0) {
                    muxerRef[0].stop();
                }
                muxerRef[0].release();
                videoMuxer = null;
            }
            if (writtenSamples[0] <= 0) {
                throw new IllegalStateException("OpenGL ES 3.2 hardware encoder produced zero video frames.");
            }

            // 6. Await parallel multi-track audio mixer pipeline & mux into scoped MediaStore
            if (hasAudioTracks) {
                if (listener != null) {
                    String audioDetail = project.audioLayers.size() > 1
                            ? "Mixing " + project.audioLayers.size() + " audio tracks…"
                            : "Finalizing AAC-LC audio…";
                    listener.onProgress(0.90f, "Audio Mixing & Muxing…", audioDetail, totalFrames, totalFrames);
                }
                audioLatch.await(45, TimeUnit.SECONDS);
            }
            checkCancelled(cancelled);

            if (listener != null) {
                listener.onProgress(0.95f, "Saving MP4 to Gallery…", "Movies/" + GALLERY_ALBUM, totalFrames, totalFrames);
            }

            Uri savedUri;
            long savedBytes;
            if (hasAudioTracks && audioReady.get() && tempAudioFile.exists() && tempAudioFile.length() > 0L) {
                SavedEntry saved = muxAndSaveToMediaStore(context, tempVideoFile, tempAudioFile, outputFileName, durationUs, outW, outH);
                savedUri = saved.uri;
                savedBytes = saved.sizeBytes;
            } else {
                SavedEntry saved = saveFileToMediaStore(context, tempVideoFile, outputFileName, durationUs, outW, outH);
                savedUri = saved.uri;
                savedBytes = saved.sizeBytes;
            }

            if (listener != null) {
                listener.onProgress(1.0f, "Saved to Gallery!", outputFileName, totalFrames, totalFrames);
            }

            return new ExportResult(
                    savedUri,
                    outputFileName,
                    Environment.DIRECTORY_MOVIES + "/" + GALLERY_ALBUM,
                    specSummary,
                    savedBytes,
                    "video/mp4",
                    activeCodecName,
                    outW,
                    outH,
                    fps,
                    durationUs,
                    config.getCodecShortLabel()
            );
        } finally {
            cancelled.set(true);
            for (GlVideoLayerDecoder dec : videoDecoders.values()) {
                dec.release();
            }
            videoDecoders.clear();
            for (TextureEntry te : staticTextures.values()) {
                GlEs32Context.deleteTexture(te.textureId);
            }
            staticTextures.clear();
            for (TextureEntry te : maskTextures.values()) {
                GlEs32Context.deleteTexture(te.textureId);
            }
            maskTextures.clear();
            if (bgImageTex != null) GlEs32Context.deleteTexture(bgImageTex.textureId);
            if (blurredBgTex != null) GlEs32Context.deleteTexture(blurredBgTex.textureId);
            if (shaders != null) shaders.release();
            GLES32.glDeleteVertexArrays(2, vaoIds, 0);
            GLES32.glDeleteBuffers(2, vboIds, 0);
            if (gl != null) gl.release();
            if (encoder != null) {
                try {
                    encoder.stop();
                } catch (Throwable ignored) {
                }
                try {
                    encoder.release();
                } catch (Throwable ignored) {
                }
            }
            if (encoderSurface != null) {
                try {
                    encoderSurface.release();
                } catch (Throwable ignored) {
                }
            }
            if (videoMuxer != null) {
                try {
                    videoMuxer.release();
                } catch (Throwable ignored) {
                }
            }
            if (encCbThread != null) {
                encCbThread.quitSafely();
            }
            if (audioThread != null) {
                try {
                    audioThread.join(1_500L);
                } catch (InterruptedException ignored) {
                }
            }
            if (tempVideoFile.exists()) tempVideoFile.delete();
            if (tempAudioFile.exists()) tempAudioFile.delete();
        }
    }

    // ---- Encoder Selection (Hardware preferred + automatic Software Fallback) ----

    private static final class SelectedEncoder {
        final MediaCodec encoder;
        final String codecName;
        final boolean isSoftwareFallback;

        SelectedEncoder(MediaCodec encoder, String codecName, boolean isSoftwareFallback) {
            this.encoder = encoder;
            this.codecName = codecName;
            this.isSoftwareFallback = isSoftwareFallback;
        }
    }

    private static final class SourceColorMeta {
        final int colorStandard;
        final int colorRange;
        final int colorTransfer;

        SourceColorMeta(int colorStandard, int colorRange, int colorTransfer) {
            this.colorStandard = colorStandard;
            this.colorRange = colorRange;
            this.colorTransfer = colorTransfer;
        }
    }

    private static SourceColorMeta probePrimarySourceColor(Context context, ProjectSnapshotJson project) {
        if (project == null || project.visualLayers == null) return null;
        for (ProjectSnapshotJson.LayerSpec layer : project.visualLayers) {
            if (!"VIDEO".equalsIgnoreCase(layer.type) || layer.mediaUri == null) continue;
            MediaExtractor ext = new MediaExtractor();
            try {
                ext.setDataSource(context, Uri.parse(layer.mediaUri), null);
                int vTrack = findTrack(ext, "video/");
                if (vTrack >= 0) {
                    MediaFormat vf = ext.getTrackFormat(vTrack);
                    int cs = vf.containsKey(MediaFormat.KEY_COLOR_STANDARD)
                            ? vf.getInteger(MediaFormat.KEY_COLOR_STANDARD) : -1;
                    int cr = vf.containsKey(MediaFormat.KEY_COLOR_RANGE)
                            ? vf.getInteger(MediaFormat.KEY_COLOR_RANGE) : -1;
                    int ct = vf.containsKey(MediaFormat.KEY_COLOR_TRANSFER)
                            ? vf.getInteger(MediaFormat.KEY_COLOR_TRANSFER) : -1;
                    // Only copy SDR-safe color tags onto an 8-bit RGBA EGL input surface
                    boolean validStd = cs == MediaFormat.COLOR_STANDARD_BT709
                            || cs == MediaFormat.COLOR_STANDARD_BT601_NTSC
                            || cs == MediaFormat.COLOR_STANDARD_BT601_PAL;
                    boolean validRange = cr == MediaFormat.COLOR_RANGE_LIMITED
                            || cr == MediaFormat.COLOR_RANGE_FULL;
                    boolean validTransfer = ct == MediaFormat.COLOR_TRANSFER_SDR_VIDEO;
                    if (validStd || validRange || validTransfer) {
                        return new SourceColorMeta(
                                validStd ? cs : -1,
                                validRange ? cr : -1,
                                validTransfer ? ct : -1
                        );
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                try {
                    ext.release();
                } catch (Throwable ignored) {
                }
            }
            break;
        }
        return null;
    }

    private static SelectedEncoder selectAndConfigureEncoder(
            ExportConfigJson config,
            SocHardwareProfile soc,
            SourceColorMeta sourceColor
    ) throws Exception {
        String mime = config.videoCodecMime;
        MediaCodecInfo[] allInfos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        List<MediaCodecInfo> hwCandidates = new ArrayList<>();
        List<MediaCodecInfo> swCandidates = new ArrayList<>();
        for (MediaCodecInfo info : allInfos) {
            if (!info.isEncoder()) continue;
            for (String supported : info.getSupportedTypes()) {
                if (mime.equalsIgnoreCase(supported)) {
                    if (supportsColorFormatSurface(info, mime)) {
                        if (info.isSoftwareOnly()) {
                            swCandidates.add(info);
                        } else {
                            hwCandidates.add(info);
                        }
                    }
                    break;
                }
            }
        }
        hwCandidates.sort(Comparator.comparingInt((MediaCodecInfo info) -> soc.scoreEncoder(info, mime)).reversed());
        swCandidates.sort(Comparator.comparingInt((MediaCodecInfo info) -> soc.scoreEncoder(info, mime)).reversed());

        List<MediaCodecInfo> allCandidates = new ArrayList<>(hwCandidates);
        allCandidates.addAll(swCandidates);

        if (allCandidates.isEmpty()) {
            String hint = config.isHevc() ? " Try switching codec to H.264 in Export Settings." : "";
            throw new IllegalStateException("No surface-capable encoder available for "
                    + config.getCodecShortLabel() + " (" + mime + ")." + hint);
        }

        int colorStd = (sourceColor != null && sourceColor.colorStandard > 0)
                ? sourceColor.colorStandard : config.colorStandard;
        int colorRange = (sourceColor != null && sourceColor.colorRange > 0)
                ? sourceColor.colorRange : config.colorRange;
        int colorTransfer = (sourceColor != null && sourceColor.colorTransfer > 0)
                ? sourceColor.colorTransfer : config.colorTransfer;

        Throwable lastError = null;
        for (MediaCodecInfo info : allCandidates) {
            boolean isSw = info.isSoftwareOnly();
            MediaCodecInfo.CodecCapabilities caps = null;
            try {
                caps = info.getCapabilitiesForType(mime);
            } catch (Throwable ignored) {
            }

            int clampedBitrate = config.videoBitrateBps;
            if (caps != null && caps.getVideoCapabilities() != null
                    && caps.getVideoCapabilities().getBitrateRange() != null) {
                clampedBitrate = caps.getVideoCapabilities().getBitrateRange().clamp(clampedBitrate);
            }

            int desiredBitrateMode = "CBR".equalsIgnoreCase(config.bitrateMode)
                    ? MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    : MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR;
            int resolvedBitrateMode = resolveSupportedBitrateMode(caps, desiredBitrateMode);

            // Stepped quality-preserving fallback so High/Main profile is kept even if a driver
            // rejects optional hints like KEY_COMPLEXITY, KEY_PRIORITY, or KEY_BITRATE_MODE.
            // 0: full quality (Profile+Level, BitrateMode, Priority=1 non-realtime, Max Complexity)
            // 1: drop Complexity
            // 2: drop Priority
            // 3: drop BitrateMode (keep Profile+Level!)
            // 4: minimal compatibility (no Profile/Level)
            for (int attempt = 0; attempt < 5; attempt++) {
                MediaCodec codec = null;
                try {
                    codec = MediaCodec.createByCodecName(info.getName());
                    MediaFormat format = MediaFormat.createVideoFormat(mime, config.widthPx, config.heightPx);
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    format.setInteger(MediaFormat.KEY_BIT_RATE, clampedBitrate);
                    format.setInteger(MediaFormat.KEY_FRAME_RATE, config.frameRate);
                    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, config.keyframeIntervalSec);
                    format.setInteger(MediaFormat.KEY_COLOR_STANDARD, colorStd);
                    format.setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange);
                    format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, colorTransfer);

                    if (attempt <= 2 && resolvedBitrateMode >= 0) {
                        format.setInteger(MediaFormat.KEY_BITRATE_MODE, resolvedBitrateMode);
                    }
                    if (attempt <= 1 && !isSw) {
                        // Offline export: 1 = non-realtime / best effort quality (never 0 realtime!)
                        format.setInteger(MediaFormat.KEY_PRIORITY, 1);
                    }
                    if (attempt == 0 && !isSw && caps != null && caps.getEncoderCapabilities() != null
                            && caps.getEncoderCapabilities().getComplexityRange() != null) {
                        int maxComplexity = caps.getEncoderCapabilities().getComplexityRange().getUpper();
                        if (maxComplexity > 0) {
                            format.setInteger(MediaFormat.KEY_COMPLEXITY, maxComplexity);
                        }
                    }
                    if (attempt <= 3) {
                        applyPreferredProfileAndLevel(caps, mime, config, format);
                    }

                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    return new SelectedEncoder(codec, info.getName(), isSw);
                } catch (Throwable t) {
                    lastError = t;
                    if (codec != null) {
                        try {
                            codec.release();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }
        throw new IllegalStateException("Failed to configure any " + config.getCodecShortLabel()
                + " encoder for " + config.widthPx + "×" + config.heightPx + ".", lastError);
    }

    private static int resolveSupportedBitrateMode(MediaCodecInfo.CodecCapabilities caps, int desiredMode) {
        if (caps == null || caps.getEncoderCapabilities() == null) return -1;
        MediaCodecInfo.EncoderCapabilities encCaps = caps.getEncoderCapabilities();
        if (encCaps.isBitrateModeSupported(desiredMode)) return desiredMode;
        if (encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
            return MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR;
        }
        if (encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
            return MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
        }
        return -1;
    }

    private static boolean supportsColorFormatSurface(MediaCodecInfo info, String mime) {
        try {
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
            if (caps == null || caps.colorFormats == null) return false;
            for (int fmt : caps.colorFormats) {
                if (fmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void applyPreferredProfileAndLevel(
            MediaCodecInfo.CodecCapabilities caps,
            String mime,
            ExportConfigJson config,
            MediaFormat format
    ) {
        try {
            if (caps == null || caps.profileLevels == null || caps.profileLevels.length == 0) return;
            long pixelsPerSec = (long) config.widthPx * config.heightPx * Math.max(1, config.frameRate);
            int maxDim = Math.max(config.widthPx, config.heightPx);

            if (ExportConfigJson.MIME_AVC.equalsIgnoreCase(mime)) {
                int targetProfile = "main".equalsIgnoreCase(config.codecProfile)
                        ? MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                        : MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
                int requiredLevel;
                if (maxDim > 2560 || pixelsPerSec > 3840L * 2160L * 30L) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel52;
                } else if (maxDim > 1920) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel51;
                } else if (pixelsPerSec > 1920L * 1080L * 32L) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel42;
                } else if (maxDim > 1280) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel41;
                } else {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel32;
                }
                int chosenLevel = pickCompatibleLevel(caps.profileLevels, targetProfile, requiredLevel);
                if (chosenLevel == -1 && targetProfile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) {
                    targetProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain;
                    chosenLevel = pickCompatibleLevel(caps.profileLevels, targetProfile, requiredLevel);
                }
                if (chosenLevel > 0) {
                    format.setInteger(MediaFormat.KEY_PROFILE, targetProfile);
                    format.setInteger(MediaFormat.KEY_LEVEL, chosenLevel);
                }
            } else if (ExportConfigJson.MIME_HEVC.equalsIgnoreCase(mime)) {
                int targetProfile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain;
                int requiredLevel;
                if (maxDim > 2560 && config.frameRate > 32) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
                } else if (maxDim > 1920) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5;
                } else if (pixelsPerSec > 1920L * 1080L * 32L) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41;
                } else if (maxDim > 1280) {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4;
                } else {
                    requiredLevel = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31;
                }
                int chosenLevel = pickCompatibleLevel(caps.profileLevels, targetProfile, requiredLevel);
                if (chosenLevel > 0) {
                    format.setInteger(MediaFormat.KEY_PROFILE, targetProfile);
                    format.setInteger(MediaFormat.KEY_LEVEL, chosenLevel);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static int pickCompatibleLevel(
            MediaCodecInfo.CodecProfileLevel[] profileLevels,
            int targetProfile,
            int requiredLevel
    ) {
        int bestMeeting = Integer.MAX_VALUE;
        int highestSupported = -1;
        for (MediaCodecInfo.CodecProfileLevel pl : profileLevels) {
            if (pl.profile != targetProfile) continue;
            if (pl.level > highestSupported) highestSupported = pl.level;
            if (pl.level >= requiredLevel && pl.level < bestMeeting) {
                bestMeeting = pl.level;
            }
        }
        if (bestMeeting != Integer.MAX_VALUE) return bestMeeting;
        return highestSupported;
    }

    // ---- GPU Drawing Helpers ----

    private static final class TextureEntry {
        final int textureId;
        final int width;
        final int height;

        TextureEntry(int textureId, int width, int height) {
            this.textureId = textureId;
            this.width = width;
            this.height = height;
        }
    }

    private static final class ShaderBundle {
        final int prog2d;
        final int progOes;
        final int progSolid;
        final int progBlur;

        ShaderBundle() {
            prog2d = GlEs32Shaders.compileProgram(GlEs32Shaders.VERT_QUAD_3D, GlEs32Shaders.FRAG_TEX_2D);
            progOes = GlEs32Shaders.compileProgram(GlEs32Shaders.VERT_QUAD_3D, GlEs32Shaders.FRAG_TEX_OES);
            progSolid = GlEs32Shaders.compileProgram(GlEs32Shaders.VERT_QUAD_3D, GlEs32Shaders.FRAG_SOLID_RECT);
            progBlur = GlEs32Shaders.compileProgram(GlEs32Shaders.VERT_QUAD_3D, GlEs32Shaders.FRAG_GAUSSIAN_BLUR);
        }

        void release() {
            GLES32.glDeleteProgram(prog2d);
            GLES32.glDeleteProgram(progOes);
            GLES32.glDeleteProgram(progSolid);
            GLES32.glDeleteProgram(progBlur);
        }
    }

    private static void setupQuads(int[] vaoIds, int[] vboIds) {
        GLES32.glGenVertexArrays(2, vaoIds, 0);
        GLES32.glGenBuffers(2, vboIds, 0);
        uploadQuad(vaoIds[0], vboIds[0], FULL_QUAD_VERTICES);
        uploadQuad(vaoIds[1], vboIds[1], TOP_DOWN_QUAD_VERTICES);
    }

    private static void uploadQuad(int vao, int vbo, float[] data) {
        FloatBuffer buf = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        buf.put(data).position(0);

        GLES32.glBindVertexArray(vao);
        GLES32.glBindBuffer(GLES32.GL_ARRAY_BUFFER, vbo);
        GLES32.glBufferData(GLES32.GL_ARRAY_BUFFER, data.length * 4, buf, GLES32.GL_STATIC_DRAW);
        GLES32.glEnableVertexAttribArray(0);
        GLES32.glVertexAttribPointer(0, 2, GLES32.GL_FLOAT, false, 16, 0);
        GLES32.glEnableVertexAttribArray(1);
        GLES32.glVertexAttribPointer(1, 2, GLES32.GL_FLOAT, false, 16, 8);
        GLES32.glBindVertexArray(0);
    }

    private static TextureEntry buildGpuBlurredBackground(
            ProjectSnapshotJson project,
            ShaderBundle shaders,
            int quadVao,
            Map<String, TextureEntry> staticTextures,
            Map<String, GlVideoLayerDecoder> videoDecoders,
            LayerAssetProvider assetProvider,
            int outW,
            int outH
    ) {
        int blurW = Math.max(64, outW / 4);
        int blurH = Math.max(64, outH / 4);
        int srcTexId = 0;
        boolean ownsSrc = false;

        Bitmap refBmp = assetProvider.loadBlurReferenceBitmap(project.background.blurRefLayerId, blurW, blurH);
        if (refBmp != null && !refBmp.isRecycled()) {
            srcTexId = GlEs32Context.uploadBitmapTexture(refBmp);
            ownsSrc = true;
            refBmp.recycle();
        } else if (!staticTextures.isEmpty()) {
            srcTexId = staticTextures.values().iterator().next().textureId;
        }
        if (srcTexId == 0) return null;

        int texA = GlEs32Context.createEmptyRgbaTexture(blurW, blurH);
        int texB = GlEs32Context.createEmptyRgbaTexture(blurW, blurH);
        int fboA = GlEs32Context.createFramebufferForTexture(texA);
        int fboB = GlEs32Context.createFramebufferForTexture(texB);

        float[] id = new float[16];
        Matrix.setIdentityM(id, 0);
        float radius = 1.0f + project.background.blurIntensity * 4.5f;

        GLES32.glDisable(GLES32.GL_BLEND);
        GLES32.glViewport(0, 0, blurW, blurH);
        GLES32.glUseProgram(shaders.progBlur);
        GLES32.glUniformMatrix4fv(GLES32.glGetUniformLocation(shaders.progBlur, "uMvpMatrix"), 1, false, id, 0);
        GLES32.glUniformMatrix4fv(GLES32.glGetUniformLocation(shaders.progBlur, "uTexMatrix"), 1, false, id, 0);
        GLES32.glUniform4f(GLES32.glGetUniformLocation(shaders.progBlur, "uUvCrop"), 1f, 1f, 0f, 0f);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(shaders.progBlur, "uRadius"), radius);
        GLES32.glUniform1i(GLES32.glGetUniformLocation(shaders.progBlur, "uTexture"), 0);
        GLES32.glBindVertexArray(quadVao);

        // Pass 1: Horizontal
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, fboA);
        GLES32.glActiveTexture(GLES32.GL_TEXTURE0);
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, srcTexId);
        GLES32.glUniform2f(GLES32.glGetUniformLocation(shaders.progBlur, "uDirection"), 1f / blurW, 0f);
        GLES32.glDrawArrays(GLES32.GL_TRIANGLE_STRIP, 0, 4);

        // Pass 2: Vertical
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, fboB);
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, texA);
        GLES32.glUniform2f(GLES32.glGetUniformLocation(shaders.progBlur, "uDirection"), 0f, 1f / blurH);
        GLES32.glDrawArrays(GLES32.GL_TRIANGLE_STRIP, 0, 4);

        GLES32.glBindVertexArray(0);
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0);
        GLES32.glEnable(GLES32.GL_BLEND);

        GlEs32Context.deleteFramebuffer(fboA);
        GlEs32Context.deleteFramebuffer(fboB);
        GlEs32Context.deleteTexture(texA);
        if (ownsSrc) GlEs32Context.deleteTexture(srcTexId);
        return new TextureEntry(texB, blurW, blurH);
    }

    private static void drawBackground(
            ProjectSnapshotJson.BackgroundSpec bg,
            TextureEntry bgImageTex,
            TextureEntry blurredBgTex,
            ShaderBundle shaders,
            int topDownVao,
            float[] identity,
            int outW,
            int outH
    ) {
        int c = ("SOLID_BLACK".equalsIgnoreCase(bg.mode) || "TRANSPARENT".equalsIgnoreCase(bg.mode))
                ? Color.BLACK : bg.colorArgb;
        GLES32.glClearColor(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f, 1f);
        GLES32.glClear(GLES32.GL_COLOR_BUFFER_BIT);

        ProjectSnapshotJson.FilterSpec neutral = new ProjectSnapshotJson.FilterSpec(0f, 1f, 1f, 0f, 0f, 0f, 0f, false);
        if ("IMAGE".equalsIgnoreCase(bg.mode) && bgImageTex != null) {
            float[] crop = computeCenterCropUv(bgImageTex.width, bgImageTex.height, outW, outH);
            draw2dQuad(shaders, topDownVao, bgImageTex.textureId, 0, identity, identity, crop, 1f, neutral,
                    Math.max(1, bgImageTex.width), Math.max(1, bgImageTex.height));
        } else if ("BLUR".equalsIgnoreCase(bg.mode) && blurredBgTex != null) {
            draw2dQuad(shaders, topDownVao, blurredBgTex.textureId, 0, identity, identity,
                    new float[]{1f, 1f, 0f, 0f}, 1f, neutral,
                    Math.max(1, blurredBgTex.width), Math.max(1, blurredBgTex.height));
        }
    }

    private static void draw2dQuad(
            ShaderBundle shaders,
            int vao,
            int textureId,
            int maskTexId,
            float[] mvp,
            float[] texMatrix,
            float[] uvCrop,
            float opacity,
            ProjectSnapshotJson.FilterSpec filter,
            int srcWidth,
            int srcHeight
    ) {
        int p = shaders.prog2d;
        GLES32.glUseProgram(p);
        bindCommonUniforms(p, mvp, texMatrix, uvCrop, opacity, filter, maskTexId, false, srcWidth, srcHeight);
        GLES32.glActiveTexture(GLES32.GL_TEXTURE0);
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, textureId);
        GLES32.glUniform1i(GLES32.glGetUniformLocation(p, "uTexture"), 0);
        GLES32.glBindVertexArray(vao);
        GLES32.glDrawArrays(GLES32.GL_TRIANGLE_STRIP, 0, 4);
        GLES32.glBindVertexArray(0);
    }

    private static void drawOesQuad(
            ShaderBundle shaders,
            int vao,
            int oesTextureId,
            int maskTexId,
            float[] mvp,
            float[] texMatrix,
            float[] uvCrop,
            float opacity,
            ProjectSnapshotJson.FilterSpec filter,
            int srcWidth,
            int srcHeight
    ) {
        int p = shaders.progOes;
        GLES32.glUseProgram(p);
        bindCommonUniforms(p, mvp, texMatrix, uvCrop, opacity, filter, maskTexId, true, srcWidth, srcHeight);
        GLES32.glActiveTexture(GLES32.GL_TEXTURE0);
        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId);
        GLES32.glUniform1i(GLES32.glGetUniformLocation(p, "uOesTexture"), 0);
        GLES32.glBindVertexArray(vao);
        GLES32.glDrawArrays(GLES32.GL_TRIANGLE_STRIP, 0, 4);
        GLES32.glBindVertexArray(0);
    }

    private static void drawEffectRect(
            ShaderBundle shaders,
            int vao,
            float[] baseMvp,
            ProjectSnapshotJson.EffectRectSpec spec,
            float layerOpacity,
            float pxUnit,
            int outW,
            int outH,
            boolean isBorderRing
    ) {
        int p = shaders.progSolid;
        float[] id = new float[16];
        Matrix.setIdentityM(id, 0);
        float[] mvp = baseMvp.clone();

        float pad = 0f;
        if (!isBorderRing) {
            float tx = (spec.offsetX * pxUnit) / (outW * 0.5f);
            float ty = -(spec.offsetY * pxUnit) / (outH * 0.5f);
            Matrix.translateM(mvp, 0, tx, ty, 0f);
            pad = Math.min(0.15f, (spec.size * 0.14f) / 100f);
            Matrix.scaleM(mvp, 0, 1f + pad, 1f + pad, 1f);
        }

        GLES32.glUseProgram(p);
        GLES32.glUniformMatrix4fv(GLES32.glGetUniformLocation(p, "uMvpMatrix"), 1, false, mvp, 0);
        GLES32.glUniformMatrix4fv(GLES32.glGetUniformLocation(p, "uTexMatrix"), 1, false, id, 0);
        GLES32.glUniform4f(GLES32.glGetUniformLocation(p, "uUvCrop"), 1f, 1f, 0f, 0f);
        int c = spec.colorArgb;
        GLES32.glUniform4f(GLES32.glGetUniformLocation(p, "uColor"),
                Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f, Color.alpha(c) / 255f);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(p, "uOpacity"), spec.alpha * layerOpacity);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(p, "uMode"), isBorderRing ? 1f : 0f);
        float thickness = Math.max(0.004f, Math.min(0.25f, (spec.size * pxUnit) / Math.min(outW, outH) * 2f));
        GLES32.glUniform1f(GLES32.glGetUniformLocation(p, "uBorderThickness"), thickness);
        float feather = isBorderRing ? 0.008f : Math.max(0.02f, Math.min(0.35f, spec.size / 120f));
        GLES32.glUniform1f(GLES32.glGetUniformLocation(p, "uFeather"), feather);

        GLES32.glBindVertexArray(vao);
        GLES32.glDrawArrays(GLES32.GL_TRIANGLE_STRIP, 0, 4);
        GLES32.glBindVertexArray(0);
    }

    private static void drawAccentFallback(
            ShaderBundle shaders,
            int vao,
            float[] mvp,
            int colorArgb,
            float opacity
    ) {
        ProjectSnapshotJson.EffectRectSpec fill = new ProjectSnapshotJson.EffectRectSpec(
                true, colorArgb, 1f, 0f, 0f, 0f, "CENTER"
        );
        drawEffectRect(shaders, vao, mvp, fill, opacity, 1f, 100, 100, false);
    }

    private static void bindCommonUniforms(
            int prog,
            float[] mvp,
            float[] texMatrix,
            float[] uvCrop,
            float opacity,
            ProjectSnapshotJson.FilterSpec filter,
            int maskTexId,
            boolean flipMaskY,
            int srcWidth,
            int srcHeight
    ) {
        GLES32.glUniformMatrix4fv(GLES32.glGetUniformLocation(prog, "uMvpMatrix"), 1, false, mvp, 0);
        GLES32.glUniformMatrix4fv(GLES32.glGetUniformLocation(prog, "uTexMatrix"), 1, false, texMatrix, 0);
        GLES32.glUniform4f(GLES32.glGetUniformLocation(prog, "uUvCrop"), uvCrop[0], uvCrop[1], uvCrop[2], uvCrop[3]);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uOpacity"), opacity);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uFlipMaskY"), flipMaskY ? 1f : 0f);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uBrightness"), filter.brightness * 0.47f);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uContrast"), Math.max(0.5f, Math.min(2.0f, filter.contrast)));
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uSaturation"), Math.max(0.0f, Math.min(2.0f, filter.saturation)));
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uWarmShift"), filter.warmth * 0.12f - filter.coolness * 0.10f);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uCoolShift"), filter.coolness * 0.12f - filter.warmth * 0.06f);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uBlackAndWhite"), filter.blackAndWhite ? 1f : 0f);
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uBlur"), Math.max(0f, Math.min(1f, filter.blur)));
        GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uSharpen"), Math.max(0f, Math.min(1f, filter.sharpen)));
        GLES32.glUniform2f(GLES32.glGetUniformLocation(prog, "uTexelSize"),
                1f / Math.max(1f, srcWidth), 1f / Math.max(1f, srcHeight));

        if (maskTexId > 0) {
            GLES32.glActiveTexture(GLES32.GL_TEXTURE1);
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, maskTexId);
            GLES32.glUniform1i(GLES32.glGetUniformLocation(prog, "uMaskTexture"), 1);
            GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uHasMask"), 1f);
        } else {
            GLES32.glUniform1f(GLES32.glGetUniformLocation(prog, "uHasMask"), 0f);
        }
    }

    private static float[] computeCenterCropUv(int srcW, int srcH, int dstW, int dstH) {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) {
            return new float[]{1f, 1f, 0f, 0f};
        }
        float srcAspect = srcW / (float) srcH;
        float dstAspect = dstW / (float) dstH;
        if (srcAspect > dstAspect) {
            float scaleX = dstAspect / srcAspect;
            return new float[]{scaleX, 1f, (1f - scaleX) * 0.5f, 0f};
        } else {
            float scaleY = srcAspect / dstAspect;
            return new float[]{1f, scaleY, 0f, (1f - scaleY) * 0.5f};
        }
    }

    // ---- MediaMuxer + Android 16 Scoped MediaStore Publishing ----

    private static final class SavedEntry {
        final Uri uri;
        final long sizeBytes;

        SavedEntry(Uri uri, long sizeBytes) {
            this.uri = uri;
            this.sizeBytes = sizeBytes;
        }
    }

    /**
     * Direct lossless remux / pass-through for a single unedited video clip (PDF Page 16).
     * Returns {@code null} if the source format/resolution differs from the requested export config.
     */
    private static ExportResult tryDirectVideoRemux(
            Context context,
            ProjectSnapshotJson project,
            ExportConfigJson config,
            String outputFileName,
            long durationUs,
            AtomicBoolean cancelled,
            ExportListener listener
    ) {
        ProjectSnapshotJson.LayerSpec clip = project.visualLayers.get(0);
        MediaExtractor extractor = new MediaExtractor();
        try {
            Uri srcUri = Uri.parse(clip.mediaUri);
            extractor.setDataSource(context, srcUri, null);
            int vTrack = findTrack(extractor, "video/");
            if (vTrack < 0) return null;
            MediaFormat vf = extractor.getTrackFormat(vTrack);
            String vMime = vf.getString(MediaFormat.KEY_MIME);
            if (vMime == null || !vMime.equalsIgnoreCase(config.videoCodecMime)) return null;
            int srcW = vf.containsKey(MediaFormat.KEY_WIDTH) ? vf.getInteger(MediaFormat.KEY_WIDTH) : 0;
            int srcH = vf.containsKey(MediaFormat.KEY_HEIGHT) ? vf.getInteger(MediaFormat.KEY_HEIGHT) : 0;
            if (vf.containsKey("crop-left") && vf.containsKey("crop-right")
                    && vf.containsKey("crop-top") && vf.containsKey("crop-bottom")) {
                int cw = vf.getInteger("crop-right") - vf.getInteger("crop-left") + 1;
                int ch = vf.getInteger("crop-bottom") - vf.getInteger("crop-top") + 1;
                if (cw > 0 && ch > 0) {
                    srcW = cw;
                    srcH = ch;
                }
            }
            int rotation = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : 0;
            int normRot = ((rotation % 360) + 360) % 360;
            int dispW = (normRot == 90 || normRot == 270) ? srcH : srcW;
            int dispH = (normRot == 90 || normRot == 270) ? srcW : srcH;

            int maxSrc = Math.max(dispW, dispH);
            int maxReq = Math.max(config.widthPx, config.heightPx);
            if (Math.abs(maxSrc - maxReq) > 64) return null;

            float srcFps = readTrackFps(vf);
            if (srcFps > 0f && Math.abs(srcFps - config.frameRate) > 2.5f) return null;

            if (listener != null) {
                listener.onProgress(0.15f, "Direct Remux (Pass-through)…",
                        "No effects detected · Lossless copy", 0, 1);
            }
            checkCancelled(cancelled);

            int aTrack = project.audioLayers.isEmpty() ? -1 : findTrack(extractor, "audio/");
            ContentResolver resolver = context.getContentResolver();
            Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            ContentValues values = createMediaStoreVideoValues(outputFileName, durationUs, dispW, dispH);
            Uri outUri = resolver.insert(collection, values);
            if (outUri == null) return null;

            boolean started = false;
            int vWritten = 0;
            long sizeBytes = 0L;
            MediaMuxer muxer = null;
            try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(outUri, "rw")) {
                if (pfd == null) {
                    resolver.delete(outUri, null, null);
                    return null;
                }
                muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                if (normRot != 0) {
                    muxer.setOrientationHint(normRot);
                }
                extractor.selectTrack(vTrack);
                int dstV = muxer.addTrack(vf);
                int dstA = -1;
                if (aTrack >= 0) {
                    extractor.selectTrack(aTrack);
                    dstA = muxer.addTrack(extractor.getTrackFormat(aTrack));
                }
                muxer.start();
                started = true;

                ByteBuffer buf = ByteBuffer.allocateDirect(1024 * 1024);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long lastVPts = -1L;
                long lastAPts = -1L;
                long firstVPts = -1L;
                boolean seenVKey = false;

                while (!cancelled.get()) {
                    int trackIdx = extractor.getSampleTrackIndex();
                    if (trackIdx < 0) break;
                    long sampleTime = Math.max(0L, extractor.getSampleTime());
                    if (sampleTime > clip.endTimeUs + 50_000L) break;

                    buf.clear();
                    int size = extractor.readSampleData(buf, 0);
                    if (size < 0) break;
                    int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;

                    if (trackIdx == vTrack) {
                        if (!seenVKey && flags == 0) {
                            extractor.advance();
                            continue;
                        }
                        if (!seenVKey) firstVPts = sampleTime;
                        seenVKey = true;
                        long pts = sampleTime;
                        if (lastVPts >= 0L && pts <= lastVPts) pts = lastVPts + 1L;
                        lastVPts = pts;
                        info.set(0, size, pts, flags);
                        muxer.writeSampleData(dstV, buf, info);
                        vWritten++;
                        if (listener != null && vWritten % 30 == 0) {
                            float frac = Math.min(0.95f, Math.max(0.15f, sampleTime / (float) Math.max(1L, durationUs)));
                            listener.onProgress(frac, "Direct Remux (Pass-through)…",
                                    "Lossless " + config.getCodecShortLabel() + " copy", vWritten, 0);
                        }
                    } else if (trackIdx == aTrack && dstA >= 0) {
                        if (!seenVKey || (firstVPts >= 0L && sampleTime + 10_000L < firstVPts)) {
                            extractor.advance();
                            continue;
                        }
                        long pts = sampleTime;
                        if (lastAPts >= 0L && pts <= lastAPts) pts = lastAPts + 1L;
                        lastAPts = pts;
                        info.set(0, size, pts, flags);
                        muxer.writeSampleData(dstA, buf, info);
                    }
                    if (!extractor.advance()) break;
                }
                if (started && vWritten > 0) muxer.stop();
                muxer.release();
                muxer = null;
                sizeBytes = Math.max(1L, pfd.getStatSize());
            } catch (Throwable t) {
                if (muxer != null) {
                    try {
                        muxer.release();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    resolver.delete(outUri, null, null);
                } catch (Throwable ignored) {
                }
                return null;
            }
            if (cancelled.get() || vWritten <= 0) {
                try {
                    resolver.delete(outUri, null, null);
                } catch (Throwable ignored) {
                }
                return null;
            }
            ContentValues publish = new ContentValues();
            publish.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(outUri, publish, null, null);

            String specSummary = dispW + " × " + dispH + " · " + config.frameRate + " FPS · "
                    + config.getCodecShortLabel() + " · Direct Remux";
            if (listener != null) {
                listener.onProgress(1.0f, "Saved to Gallery!", outputFileName, vWritten, vWritten);
            }
            return new ExportResult(
                    outUri,
                    outputFileName,
                    Environment.DIRECTORY_MOVIES + "/" + GALLERY_ALBUM,
                    specSummary,
                    sizeBytes,
                    "video/mp4",
                    "direct-remux",
                    dispW,
                    dispH,
                    config.frameRate,
                    durationUs,
                    config.getCodecShortLabel()
            );
        } catch (Throwable ignored) {
            return null;
        } finally {
            try {
                extractor.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static float readTrackFps(MediaFormat format) {
        if (format == null || !format.containsKey(MediaFormat.KEY_FRAME_RATE)) return -1f;
        try {
            int type = format.getValueTypeForKey(MediaFormat.KEY_FRAME_RATE);
            if (type == MediaFormat.TYPE_FLOAT) {
                return format.getFloat(MediaFormat.KEY_FRAME_RATE);
            } else if (type == MediaFormat.TYPE_INTEGER) {
                return (float) format.getInteger(MediaFormat.KEY_FRAME_RATE);
            }
        } catch (Throwable ignored) {
        }
        return -1f;
    }

    /**
     * Copies a MediaStore-exported MP4 into any user-selected Storage Access Framework (SAF) URI.
     */
    public static boolean copyExportToSafUri(Context context, Uri sourceUri, Uri targetSafUri) {
        if (sourceUri == null || targetSafUri == null) return false;
        ContentResolver resolver = context.getContentResolver();
        try (java.io.InputStream in = resolver.openInputStream(sourceUri);
             OutputStream out = resolver.openOutputStream(targetSafUri, "w")) {
            if (in == null || out == null) return false;
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static ContentValues createMediaStoreVideoValues(
            String displayName,
            long durationUs,
            int widthPx,
            int heightPx
    ) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + GALLERY_ALBUM);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        values.put(MediaStore.Video.Media.DURATION, Math.max(0L, durationUs / 1_000L));
        values.put(MediaStore.Video.Media.WIDTH, widthPx);
        values.put(MediaStore.Video.Media.HEIGHT, heightPx);
        values.put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis());
        return values;
    }

    private static SavedEntry muxAndSaveToMediaStore(
            Context context,
            File videoFile,
            File audioFile,
            String displayName,
            long durationUs,
            int widthPx,
            int heightPx
    ) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        ContentValues values = createMediaStoreVideoValues(displayName, durationUs, widthPx, heightPx);

        Uri uri = resolver.insert(collection, values);
        if (uri == null) {
            throw new IllegalStateException("Could not create MediaStore video entry.");
        }
        try {
            long sizeBytes;
            try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "rw")) {
                if (pfd == null) throw new IllegalStateException("Could not open MediaStore descriptor.");
                interleaveMux(videoFile, audioFile, pfd);
                sizeBytes = Math.max(1L, pfd.getStatSize());
            }
            ContentValues publish = new ContentValues();
            publish.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, publish, null, null);
            return new SavedEntry(uri, sizeBytes);
        } catch (Exception e) {
            try {
                resolver.delete(uri, null, null);
            } catch (Throwable ignored) {
            }
            throw e;
        }
    }

    private static SavedEntry saveFileToMediaStore(
            Context context,
            File sourceFile,
            String displayName,
            long durationUs,
            int widthPx,
            int heightPx
    ) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        ContentValues values = createMediaStoreVideoValues(displayName, durationUs, widthPx, heightPx);

        Uri uri = resolver.insert(collection, values);
        if (uri == null) {
            throw new IllegalStateException("Could not create MediaStore video entry.");
        }
        try {
            try (OutputStream out = resolver.openOutputStream(uri);
                 FileInputStream in = new FileInputStream(sourceFile)) {
                if (out == null) throw new IllegalStateException("Could not open MediaStore output stream.");
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            ContentValues publish = new ContentValues();
            publish.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, publish, null, null);
            return new SavedEntry(uri, Math.max(1L, sourceFile.length()));
        } catch (Exception e) {
            try {
                resolver.delete(uri, null, null);
            } catch (Throwable ignored) {
            }
            throw e;
        }
    }

    private static void interleaveMux(File videoFile, File audioFile, ParcelFileDescriptor outFd) throws Exception {
        MediaExtractor vExt = new MediaExtractor();
        MediaExtractor aExt = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean started = false;
        int vWritten = 0;
        try {
            vExt.setDataSource(videoFile.getAbsolutePath());
            aExt.setDataSource(audioFile.getAbsolutePath());

            int vSrc = findTrack(vExt, "video/");
            if (vSrc < 0) throw new IllegalStateException("Video track missing during mux.");
            int aSrc = findTrack(aExt, "audio/");

            muxer = new MediaMuxer(outFd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            vExt.selectTrack(vSrc);
            int vDst = muxer.addTrack(vExt.getTrackFormat(vSrc));
            int aDst = -1;
            if (aSrc >= 0) {
                aExt.selectTrack(aSrc);
                aDst = muxer.addTrack(aExt.getTrackFormat(aSrc));
            }
            muxer.start();
            started = true;

            ByteBuffer buffer = ByteBuffer.allocateDirect(1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean vDone = false;
            boolean aDone = aDst < 0;
            boolean seenVKey = false;
            long lastVPts = -1L;
            long lastAPts = -1L;

            while (!vDone || !aDone) {
                long vPts = !vDone ? vExt.getSampleTime() : Long.MAX_VALUE;
                long aPts = !aDone ? aExt.getSampleTime() : Long.MAX_VALUE;
                boolean pickVideo = vDone ? false : (aDone || vPts <= aPts);

                if (pickVideo) {
                    buffer.clear();
                    int size = vExt.readSampleData(buffer, 0);
                    if (size < 0) {
                        vDone = true;
                    } else {
                        int flags = (vExt.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        if (!seenVKey && flags == 0) {
                            if (!vExt.advance()) vDone = true;
                            continue;
                        }
                        seenVKey = true;
                        long pts = Math.max(0L, vExt.getSampleTime());
                        if (lastVPts >= 0L && pts <= lastVPts) pts = lastVPts + 1L;
                        lastVPts = pts;
                        info.set(0, size, pts, flags);
                        muxer.writeSampleData(vDst, buffer, info);
                        vWritten++;
                        if (!vExt.advance()) vDone = true;
                    }
                } else {
                    buffer.clear();
                    int size = aExt.readSampleData(buffer, 0);
                    if (size < 0) {
                        aDone = true;
                    } else {
                        int flags = (aExt.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        long pts = Math.max(0L, aExt.getSampleTime());
                        if (lastAPts >= 0L && pts <= lastAPts) pts = lastAPts + 1L;
                        lastAPts = pts;
                        info.set(0, size, pts, flags);
                        muxer.writeSampleData(aDst, buffer, info);
                        if (!aExt.advance()) aDone = true;
                    }
                }
            }
        } finally {
            try {
                vExt.release();
            } catch (Throwable ignored) {
            }
            try {
                aExt.release();
            } catch (Throwable ignored) {
            }
            if (started && vWritten > 0) {
                try {
                    muxer.stop();
                } catch (Throwable ignored) {
                }
            }
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static int findTrack(MediaExtractor extractor, String prefix) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    private static void checkCancelled(AtomicBoolean cancelled) {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("Export cancelled by user.");
        }
    }

    private static String buildOutputFileName(String projectName) {
        String clean = (projectName == null ? "S5Project" : projectName)
                .replaceAll("[^A-Za-z0-9_-]", "_")
                .replaceAll("^_+|_+$", "");
        if (clean.isEmpty()) clean = "S5Project";
        if (clean.length() > 24) clean = clean.substring(0, 24);
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return clean + "_" + stamp + ".mp4";
    }
}
