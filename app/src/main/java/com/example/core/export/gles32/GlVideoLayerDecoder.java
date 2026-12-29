package com.example.core.export.gles32;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * Zero-copy Java {@link MediaCodec} video decoder bound directly to a {@link SurfaceTexture}
 * backed by a {@code GL_TEXTURE_EXTERNAL_OES} texture.
 *
 * Frames remain exclusively in GPU memory from decode through GLSL ES 3.20 compositing into
 * the hardware encoder EGL input surface.
 */
public final class GlVideoLayerDecoder {

    private final MediaExtractor extractor = new MediaExtractor();
    private MediaCodec decoder;
    private SurfaceTexture surfaceTexture;
    private Surface outputSurface;
    private HandlerThread frameThread;
    private final Object frameSync = new Object();
    private boolean frameAvailable = false;

    public final int oesTextureId;
    public int videoWidth;
    public int videoHeight;
    public int rotationDegrees;
    public final float[] texMatrix = new float[16];

    private boolean inputEos = false;
    private boolean outputEos = false;
    private long lastDecodedPtsUs = -1L;
    private long lastRenderedToken = -1L;
    private long frameToken = 0L;
    private boolean hasPendingFrame = false;
    private int pendingBufferIndex = -1;
    private long pendingPtsUs = -1L;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

    public GlVideoLayerDecoder(Context context, Uri uri, int oesTextureId) throws Exception {
        this.oesTextureId = oesTextureId;
        android.opengl.Matrix.setIdentityM(texMatrix, 0);

        extractor.setDataSource(context, uri, null);
        int videoTrack = -1;
        MediaFormat videoFormat = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat fmt = extractor.getTrackFormat(i);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                videoTrack = i;
                videoFormat = fmt;
                break;
            }
        }
        if (videoTrack < 0 || videoFormat == null) {
            release();
            throw new IllegalStateException("No video track found in " + uri);
        }
        extractor.selectTrack(videoTrack);

        applyFormatDimensions(videoFormat);

        frameThread = new HandlerThread("GlEs32DecodeTex_" + oesTextureId);
        frameThread.start();
        Handler frameHandler = new Handler(frameThread.getLooper());

        surfaceTexture = new SurfaceTexture(oesTextureId);
        surfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameSync) {
                frameAvailable = true;
                frameSync.notifyAll();
            }
        }, frameHandler);
        outputSurface = new Surface(surfaceTexture);

        String mime = videoFormat.getString(MediaFormat.KEY_MIME);
        decoder = MediaCodec.createDecoderByType(mime);
        // Prefer quality-neutral decode without starving offline encoder threads
        try {
            videoFormat.setInteger(MediaFormat.KEY_PRIORITY, 1);
        } catch (Throwable ignored) {
        }
        decoder.configure(videoFormat, outputSurface, null, 0);
        decoder.start();
    }

    private void applyFormatDimensions(MediaFormat fmt) {
        if (fmt == null) return;
        int rawW = fmt.containsKey(MediaFormat.KEY_WIDTH) ? fmt.getInteger(MediaFormat.KEY_WIDTH) : videoWidth;
        int rawH = fmt.containsKey(MediaFormat.KEY_HEIGHT) ? fmt.getInteger(MediaFormat.KEY_HEIGHT) : videoHeight;
        if (fmt.containsKey("crop-left") && fmt.containsKey("crop-right")
                && fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")) {
            int cw = fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1;
            int ch = fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1;
            if (cw > 0 && ch > 0) {
                rawW = cw;
                rawH = ch;
            }
        }
        if (rawW > 0) videoWidth = rawW;
        if (rawH > 0) videoHeight = rawH;
        if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
            rotationDegrees = fmt.getInteger(MediaFormat.KEY_ROTATION);
        }
    }

    public int getDisplayWidth() {
        int norm = ((rotationDegrees % 360) + 360) % 360;
        return (norm == 90 || norm == 270) ? videoHeight : videoWidth;
    }

    public int getDisplayHeight() {
        int norm = ((rotationDegrees % 360) + 360) % 360;
        return (norm == 90 || norm == 270) ? videoWidth : videoHeight;
    }

    public long getFrameToken() {
        return lastRenderedToken;
    }

    /**
     * Advances (or seeks if rewound) the hardware decoder so the {@code GL_TEXTURE_EXTERNAL_OES}
     * texture holds the frame closest to {@code targetLocalUs}.
     * Must be called on the GL/EGL thread.
     */
    public boolean prepareFrameAt(long targetLocalUs) {
        if (decoder == null || surfaceTexture == null) return false;
        long target = Math.max(0L, targetLocalUs);

        // If already displaying this frame or ahead by a tiny step, keep current GPU texture
        if (lastDecodedPtsUs >= 0L && Math.abs(target - lastDecodedPtsUs) <= 10_000L) {
            return true;
        }

        // Rewind if speed curve or jump moved backward significantly
        if (lastDecodedPtsUs >= 0L && target + 120_000L < lastDecodedPtsUs) {
            seekTo(target);
        }

        // Flush a pending decoded frame if it already satisfies target
        if (hasPendingFrame && pendingPtsUs >= target - 16_000L) {
            renderPendingAndUpdate();
            return true;
        }

        int maxIterations = 240;
        for (int iter = 0; iter < maxIterations; iter++) {
            if (hasPendingFrame) {
                if (pendingPtsUs >= target - 16_000L || outputEos) {
                    renderPendingAndUpdate();
                    return true;
                } else {
                    // Drop intermediate frame without GPU upload
                    decoder.releaseOutputBuffer(pendingBufferIndex, false);
                    hasPendingFrame = false;
                    pendingBufferIndex = -1;
                }
            }

            if (outputEos) {
                return lastDecodedPtsUs >= 0L;
            }

            feedInput();

            int outIdx = decoder.dequeueOutputBuffer(bufferInfo, 8_000L);
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try {
                    applyFormatDimensions(decoder.getOutputFormat());
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (outIdx >= 0) {
                boolean isEos = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (isEos) outputEos = true;
                if (bufferInfo.size > 0) {
                    pendingBufferIndex = outIdx;
                    pendingPtsUs = bufferInfo.presentationTimeUs;
                    hasPendingFrame = true;
                    if (pendingPtsUs >= target - 16_000L || isEos) {
                        renderPendingAndUpdate();
                        return true;
                    }
                    // Otherwise drop and keep stepping forward
                    decoder.releaseOutputBuffer(outIdx, false);
                    hasPendingFrame = false;
                    pendingBufferIndex = -1;
                } else {
                    decoder.releaseOutputBuffer(outIdx, false);
                }
            }
        }
        return lastDecodedPtsUs >= 0L;
    }

    private void feedInput() {
        if (inputEos || decoder == null) return;
        int inIdx = decoder.dequeueInputBuffer(4_000L);
        if (inIdx < 0) return;
        ByteBuffer buf = decoder.getInputBuffer(inIdx);
        if (buf == null) return;
        buf.clear();
        int size = extractor.readSampleData(buf, 0);
        if (size < 0) {
            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            inputEos = true;
        } else {
            long pts = extractor.getSampleTime();
            decoder.queueInputBuffer(inIdx, 0, size, Math.max(0L, pts), 0);
            extractor.advance();
        }
    }

    private void renderPendingAndUpdate() {
        if (!hasPendingFrame || pendingBufferIndex < 0 || decoder == null || surfaceTexture == null) return;
        synchronized (frameSync) {
            frameAvailable = false;
        }
        decoder.releaseOutputBuffer(pendingBufferIndex, true);
        long pts = pendingPtsUs;
        hasPendingFrame = false;
        pendingBufferIndex = -1;

        boolean gotFrame = false;
        long deadlineMs = System.currentTimeMillis() + 500L;
        synchronized (frameSync) {
            while (!frameAvailable) {
                long remaining = deadlineMs - System.currentTimeMillis();
                if (remaining <= 0L) break;
                try {
                    frameSync.wait(remaining);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            gotFrame = frameAvailable;
            frameAvailable = false;
        }
        if (gotFrame) {
            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(texMatrix);
            lastDecodedPtsUs = pts;
            frameToken++;
            lastRenderedToken = frameToken;
        }
    }

    private void seekTo(long targetUs) {
        if (decoder == null) return;
        if (hasPendingFrame && pendingBufferIndex >= 0) {
            try {
                decoder.releaseOutputBuffer(pendingBufferIndex, false);
            } catch (Throwable ignored) {
            }
        }
        hasPendingFrame = false;
        pendingBufferIndex = -1;
        inputEos = false;
        outputEos = false;
        lastDecodedPtsUs = -1L;
        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        decoder.flush();
    }

    public void release() {
        if (decoder != null) {
            try {
                decoder.stop();
            } catch (Throwable ignored) {
            }
            try {
                decoder.release();
            } catch (Throwable ignored) {
            }
            decoder = null;
        }
        if (outputSurface != null) {
            try {
                outputSurface.release();
            } catch (Throwable ignored) {
            }
            outputSurface = null;
        }
        if (surfaceTexture != null) {
            try {
                surfaceTexture.release();
            } catch (Throwable ignored) {
            }
            surfaceTexture = null;
        }
        if (frameThread != null) {
            frameThread.quitSafely();
            frameThread = null;
        }
        try {
            extractor.release();
        } catch (Throwable ignored) {
        }
    }
}
