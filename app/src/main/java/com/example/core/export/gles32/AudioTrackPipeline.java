package com.example.core.export.gles32;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure Java parallel audio pipeline using {@link MediaExtractor}, {@link MediaCodec},
 * and {@link MediaMuxer}.
 *
 * <ul>
 *     <li>Zero-copy compressed AAC pass-through when a single track starts at 0 with unity gain and no fades</li>
 *     <li>Full multi-track PCM decoder, resampler, timeline offset aligner, per-track volume/fade mixer,
 *     soft-limited stereo sum, and AAC-LC encoder when mixing video audio + background music or applying gain/fades</li>
 * </ul>
 */
public final class AudioTrackPipeline {

    private static final String AAC_MIME = ExportConfigJson.MIME_AAC;
    private static final String PREFERRED_AAC_ENCODER = ExportConfigJson.PREFERRED_AUDIO_ENCODER;
    private static final int MIX_CHUNK_FRAMES = 4096;

    private AudioTrackPipeline() {
    }

    public static boolean prepareAudioM4a(
            Context context,
            ProjectSnapshotJson.LayerSpec audioLayer,
            ExportConfigJson config,
            long maxDurationUs,
            File outputFile,
            AtomicBoolean cancelled
    ) {
        if (audioLayer == null) return false;
        return prepareMixedAudioM4a(
                context,
                Collections.singletonList(audioLayer),
                config,
                maxDurationUs,
                outputFile,
                cancelled
        );
    }

    /**
     * Decodes, aligns, applies volume/fade, mixes all active audio tracks onto a single
     * timeline clock, and encodes clean AAC-LC {@code .m4a}.
     */
    public static boolean prepareMixedAudioM4a(
            Context context,
            List<ProjectSnapshotJson.LayerSpec> audioLayers,
            ExportConfigJson config,
            long maxDurationUs,
            File outputFile,
            AtomicBoolean cancelled
    ) {
        if (audioLayers == null || audioLayers.isEmpty()) return false;

        List<ProjectSnapshotJson.LayerSpec> active = new ArrayList<>();
        for (ProjectSnapshotJson.LayerSpec layer : audioLayers) {
            if (layer == null || layer.mediaUri == null || layer.audioMuted || layer.audioVolume <= 0.001f) {
                continue;
            }
            if (layer.startTimeUs >= maxDurationUs) continue;
            active.add(layer);
        }
        if (active.isEmpty()) return false;

        // Fast path: single audio track at timeline start with no gain or fade adjustments
        if (active.size() == 1) {
            ProjectSnapshotJson.LayerSpec solo = active.get(0);
            boolean needsProcessing = Math.abs(solo.audioVolume - 1.0f) > 0.02f
                    || solo.audioFadeInSec > 0.01f
                    || solo.audioFadeOutSec > 0.01f
                    || solo.startTimeUs > 50_000L;
            if (!needsProcessing) {
                Uri uri = Uri.parse(solo.mediaUri);
                if (tryDirectAacPassthrough(context, uri, maxDurationUs, outputFile, cancelled)) {
                    return outputFile.exists() && outputFile.length() > 0L;
                }
            }
            if (cancelled.get()) return false;
        }

        // Always target exact spec: c2.android.aac.encoder, audio/mp4a-latm, 48 kHz, Stereo, 192 kbps
        int targetRate = ExportConfigJson.FIXED_AUDIO_SAMPLE_RATE_HZ;
        int targetChannels = ExportConfigJson.FIXED_AUDIO_CHANNELS;
        int targetBitrate = ExportConfigJson.FIXED_AUDIO_BITRATE_BPS;
        boolean mixed = mixAndEncodeAac(
                context,
                active,
                maxDurationUs,
                targetBitrate,
                targetRate,
                targetChannels,
                outputFile,
                cancelled
        );
        return mixed && outputFile.exists() && outputFile.length() > 0L;
    }

    private static boolean tryDirectAacPassthrough(
            Context context,
            Uri uri,
            long maxDurationUs,
            File outputFile,
            AtomicBoolean cancelled
    ) {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean started = false;
        int samples = 0;
        try {
            extractor.setDataSource(context, uri, null);
            int audioTrack = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (AAC_MIME.equalsIgnoreCase(mime) || (mime != null && mime.startsWith("audio/mp4"))) {
                    int rate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 0;
                    int ch = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 0;
                    if (rate == ExportConfigJson.FIXED_AUDIO_SAMPLE_RATE_HZ && ch == ExportConfigJson.FIXED_AUDIO_CHANNELS) {
                        audioTrack = i;
                        audioFormat = fmt;
                        break;
                    }
                }
            }
            if (audioTrack < 0 || audioFormat == null) return false;

            extractor.selectTrack(audioTrack);
            muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int dstTrack = muxer.addTrack(audioFormat);
            muxer.start();
            started = true;

            ByteBuffer buffer = ByteBuffer.allocateDirect(512 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastPts = -1L;

            while (!cancelled.get()) {
                buffer.clear();
                int size = extractor.readSampleData(buffer, 0);
                if (size < 0) break;
                long pts = Math.max(0L, extractor.getSampleTime());
                if (pts > maxDurationUs) break;
                if (lastPts >= 0L && pts <= lastPts) pts = lastPts + 1L;
                lastPts = pts;

                int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                info.set(0, size, pts, flags);
                muxer.writeSampleData(dstTrack, buffer, info);
                samples++;
                if (!extractor.advance()) break;
            }
            return !cancelled.get() && samples > 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            safeRelease(extractor);
            if (started && samples > 0) {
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

    /**
     * Streaming per-track decoder that yields normalized PCM frames resampled to
     * {@code targetSampleRate} and converted to {@code targetChannels} (1 or 2).
     */
    private static final class TrackPcmReader {
        final ProjectSnapshotJson.LayerSpec spec;
        final long startFrame;
        final long endFrame;
        final int targetRate;
        final int targetChannels;
        final long fadeInFrames;
        final long fadeOutFrames;

        private MediaExtractor extractor;
        private MediaCodec decoder;
        private int srcRate;
        private int srcChannels;
        private boolean inputEos = false;
        private boolean outputEos = false;
        private final MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();

        // Resampled float buffer for current decoded PCM chunk (interleaved stereo/mono)
        private float[] pendingSamples = new float[0];
        private int pendingReadPos = 0; // in frames
        private int pendingFrames = 0;
        private long trackCursorFrame = 0L; // relative to spec.startTimeUs

        TrackPcmReader(
                Context context,
                ProjectSnapshotJson.LayerSpec spec,
                long maxDurationUs,
                int targetRate,
                int targetChannels
        ) throws Exception {
            this.spec = spec;
            this.targetRate = targetRate;
            this.targetChannels = targetChannels;
            long clampedStartUs = Math.max(0L, spec.startTimeUs);
            long clampedEndUs = Math.min(maxDurationUs, Math.max(clampedStartUs + 1_000L, spec.endTimeUs));
            this.startFrame = Math.round((clampedStartUs / 1_000_000.0) * targetRate);
            this.endFrame = Math.round((clampedEndUs / 1_000_000.0) * targetRate);
            this.fadeInFrames = Math.round(spec.audioFadeInSec * targetRate);
            this.fadeOutFrames = Math.round(spec.audioFadeOutSec * targetRate);

            extractor = new MediaExtractor();
            extractor.setDataSource(context, Uri.parse(spec.mediaUri), null);
            int audioTrack = -1;
            MediaFormat inFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    inFormat = fmt;
                    break;
                }
            }
            if (audioTrack < 0 || inFormat == null) {
                release();
                throw new IllegalStateException("No audio track found");
            }
            extractor.selectTrack(audioTrack);
            srcRate = inFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : targetRate;
            srcChannels = inFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : targetChannels;
            String mime = inFormat.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(inFormat, null, null, 0);
            decoder.start();
        }

        boolean hasAudioAtOrAfter(long globalFrame) {
            return globalFrame < endFrame && !(outputEos && pendingReadPos >= pendingFrames);
        }

        /**
         * Adds this track's gain-adjusted samples into {@code mixAcc} for global frames
         * {@code [chunkStartFrame, chunkStartFrame + chunkFrames)}.
         */
        boolean mixInto(float[] mixAcc, long chunkStartFrame, int chunkFrames, AtomicBoolean cancelled) {
            long chunkEndFrame = chunkStartFrame + chunkFrames;
            if (chunkEndFrame <= startFrame || chunkStartFrame >= endFrame) {
                return false;
            }
            boolean wroteAny = false;
            int startOffset = (int) Math.max(0L, startFrame - chunkStartFrame);
            int endOffset = (int) Math.min(chunkFrames, endFrame - chunkStartFrame);

            for (int i = startOffset; i < endOffset; i++) {
                if (cancelled.get()) break;
                if (pendingReadPos >= pendingFrames) {
                    if (!fillNextChunk()) break;
                }
                if (pendingReadPos >= pendingFrames) break;

                float gain = spec.audioVolume;
                if (fadeInFrames > 0L && trackCursorFrame < fadeInFrames) {
                    gain *= Math.max(0f, Math.min(1f, trackCursorFrame / (float) fadeInFrames));
                }
                long trackDurationFrames = Math.max(1L, endFrame - startFrame);
                if (fadeOutFrames > 0L && trackCursorFrame > trackDurationFrames - fadeOutFrames) {
                    long rem = Math.max(0L, trackDurationFrames - trackCursorFrame);
                    gain *= Math.max(0f, Math.min(1f, rem / (float) fadeOutFrames));
                }

                int srcBase = pendingReadPos * targetChannels;
                int dstBase = i * targetChannels;
                for (int ch = 0; ch < targetChannels; ch++) {
                    mixAcc[dstBase + ch] += pendingSamples[srcBase + ch] * gain;
                }
                pendingReadPos++;
                trackCursorFrame++;
                wroteAny = true;
            }
            return wroteAny;
        }

        private boolean fillNextChunk() {
            if (decoder == null || outputEos) return false;
            for (int attempts = 0; attempts < 64; attempts++) {
                if (!inputEos) {
                    int inIdx = decoder.dequeueInputBuffer(2_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int size = extractor.readSampleData(inBuf, 0);
                            if (size < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputEos = true;
                            } else {
                                long pts = Math.max(0L, extractor.getSampleTime());
                                decoder.queueInputBuffer(inIdx, 0, size, pts, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = decoder.dequeueOutputBuffer(decInfo, 4_000L);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = decoder.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcRate = Math.max(8_000, outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE));
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = Math.max(1, outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                    }
                    continue;
                }
                if (outIdx >= 0) {
                    boolean isEos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (isEos) outputEos = true;
                    ByteBuffer pcm = decoder.getOutputBuffer(outIdx);
                    if (pcm != null && decInfo.size > 0) {
                        pcm.position(decInfo.offset);
                        pcm.limit(decInfo.offset + decInfo.size);
                        decodeAndResample(pcm, decInfo.size);
                        decoder.releaseOutputBuffer(outIdx, false);
                        if (pendingFrames > 0) return true;
                    } else {
                        decoder.releaseOutputBuffer(outIdx, false);
                    }
                    if (isEos) return false;
                }
            }
            return false;
        }

        private void decodeAndResample(ByteBuffer src, int byteSize) {
            byte[] raw = new byte[byteSize];
            src.get(raw);
            ShortBuffer sb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            int totalShorts = sb.limit();
            int srcFrames = totalShorts / Math.max(1, srcChannels);
            if (srcFrames <= 0) {
                pendingFrames = 0;
                pendingReadPos = 0;
                return;
            }

            if (srcRate == targetRate) {
                int needed = srcFrames * targetChannels;
                if (pendingSamples.length < needed) pendingSamples = new float[needed];
                for (int f = 0; f < srcFrames; f++) {
                    if (targetChannels == 1) {
                        float sum = 0f;
                        for (int ch = 0; ch < srcChannels; ch++) {
                            sum += sb.get(f * srcChannels + ch) / 32768f;
                        }
                        pendingSamples[f] = sum / srcChannels;
                    } else {
                        float left = sb.get(f * srcChannels) / 32768f;
                        float right = srcChannels > 1 ? (sb.get(f * srcChannels + 1) / 32768f) : left;
                        pendingSamples[f * 2] = left;
                        pendingSamples[f * 2 + 1] = right;
                    }
                }
                pendingFrames = srcFrames;
                pendingReadPos = 0;
            } else {
                // Linear resampling from srcRate to targetRate
                double ratio = targetRate / (double) srcRate;
                int outFrames = Math.max(1, (int) Math.round(srcFrames * ratio));
                int needed = outFrames * targetChannels;
                if (pendingSamples.length < needed) pendingSamples = new float[needed];
                for (int of = 0; of < outFrames; of++) {
                    double srcPos = of / ratio;
                    int i0 = Math.min(srcFrames - 1, (int) Math.floor(srcPos));
                    int i1 = Math.min(srcFrames - 1, i0 + 1);
                    float frac = (float) (srcPos - i0);
                    if (targetChannels == 1) {
                        float s0 = readMono(sb, i0, srcChannels);
                        float s1 = readMono(sb, i1, srcChannels);
                        pendingSamples[of] = s0 + (s1 - s0) * frac;
                    } else {
                        float l0 = sb.get(i0 * srcChannels) / 32768f;
                        float l1 = sb.get(i1 * srcChannels) / 32768f;
                        float r0 = srcChannels > 1 ? (sb.get(i0 * srcChannels + 1) / 32768f) : l0;
                        float r1 = srcChannels > 1 ? (sb.get(i1 * srcChannels + 1) / 32768f) : l1;
                        pendingSamples[of * 2] = l0 + (l1 - l0) * frac;
                        pendingSamples[of * 2 + 1] = r0 + (r1 - r0) * frac;
                    }
                }
                pendingFrames = outFrames;
                pendingReadPos = 0;
            }
        }

        private static float readMono(ShortBuffer sb, int frame, int channels) {
            float sum = 0f;
            for (int ch = 0; ch < channels; ch++) {
                sum += sb.get(frame * channels + ch) / 32768f;
            }
            return sum / channels;
        }

        void release() {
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
            if (extractor != null) {
                safeRelease(extractor);
                extractor = null;
            }
        }
    }

    private static boolean mixAndEncodeAac(
            Context context,
            List<ProjectSnapshotJson.LayerSpec> activeLayers,
            long maxDurationUs,
            int targetBitrateBps,
            int targetSampleRateHz,
            int targetChannels,
            File outputFile,
            AtomicBoolean cancelled
    ) {
        List<TrackPcmReader> readers = new ArrayList<>();
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        int samplesWritten = 0;

        try {
            for (ProjectSnapshotJson.LayerSpec layer : activeLayers) {
                if (cancelled.get()) return false;
                try {
                    readers.add(new TrackPcmReader(context, layer, maxDurationUs, targetSampleRateHz, targetChannels));
                } catch (Throwable ignored) {
                    // Skip unreadable/video-without-audio tracks cleanly
                }
            }
            if (readers.isEmpty()) return false;

            MediaFormat outFormat = MediaFormat.createAudioFormat(AAC_MIME, targetSampleRateHz, targetChannels);
            outFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            outFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateBps);
            outFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MIX_CHUNK_FRAMES * targetChannels * 2);

            encoder = createPreferredAacEncoder();
            encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int dstTrack = -1;
            MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
            long lastEncPts = -1L;

            long totalTimelineFrames = Math.max(1L, Math.round((maxDurationUs / 1_000_000.0) * targetSampleRateHz));
            long globalFrame = 0L;
            float[] mixAcc = new float[MIX_CHUNK_FRAMES * targetChannels];
            byte[] pcmOut = new byte[MIX_CHUNK_FRAMES * targetChannels * 2];
            boolean encInputDone = false;
            boolean encDone = false;

            while (!encDone && !cancelled.get()) {
                if (!encInputDone) {
                    int remainingFrames = (int) Math.min(MIX_CHUNK_FRAMES, totalTimelineFrames - globalFrame);
                    if (remainingFrames <= 0) {
                        queueEncoderPcm(encoder, new byte[0], maxDurationUs, true);
                        encInputDone = true;
                    } else {
                        int activeSamples = remainingFrames * targetChannels;
                        for (int i = 0; i < activeSamples; i++) mixAcc[i] = 0f;

                        boolean anyReaderAlive = false;
                        for (TrackPcmReader reader : readers) {
                            if (reader.hasAudioAtOrAfter(globalFrame)) {
                                anyReaderAlive = true;
                                reader.mixInto(mixAcc, globalFrame, remainingFrames, cancelled);
                            }
                        }

                        if (!anyReaderAlive && globalFrame > 0L) {
                            queueEncoderPcm(encoder, new byte[0], (globalFrame * 1_000_000L) / targetSampleRateHz, true);
                            encInputDone = true;
                        } else {
                            // Soft-limit & quantize float mix to 16-bit little-endian PCM
                            int byteCount = activeSamples * 2;
                            ShortBuffer sb = ByteBuffer.wrap(pcmOut, 0, byteCount)
                                    .order(ByteOrder.LITTLE_ENDIAN)
                                    .asShortBuffer();
                            for (int i = 0; i < activeSamples; i++) {
                                float v = mixAcc[i];
                                if (v > 0.95f || v < -0.95f) {
                                    // Smooth soft clipping to prevent harsh distortion when summing multiple tracks
                                    v = (float) Math.tanh(v);
                                }
                                int s = Math.round(v * 32767f);
                                if (s > Short.MAX_VALUE) s = Short.MAX_VALUE;
                                else if (s < Short.MIN_VALUE) s = Short.MIN_VALUE;
                                sb.put(i, (short) s);
                            }
                            long ptsUs = (globalFrame * 1_000_000L) / targetSampleRateHz;
                            byte[] chunkBytes = (byteCount == pcmOut.length)
                                    ? pcmOut
                                    : java.util.Arrays.copyOf(pcmOut, byteCount);
                            queueEncoderPcm(encoder, chunkBytes, ptsUs, false);
                            globalFrame += remainingFrames;
                        }
                    }
                }

                // Drain encoded AAC output buffers
                int drainLoops = encInputDone ? 16 : 4;
                for (int d = 0; d < drainLoops; d++) {
                    int encOut = encoder.dequeueOutputBuffer(encInfo, encInputDone ? 8_000L : 2_000L);
                    if (encOut == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            dstTrack = muxer.addTrack(encoder.getOutputFormat());
                            muxer.start();
                            muxerStarted = true;
                        }
                    } else if (encOut >= 0) {
                        boolean isConfig = (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean isEos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (!isConfig && encInfo.size > 0 && muxerStarted && dstTrack >= 0) {
                            ByteBuffer encoded = encoder.getOutputBuffer(encOut);
                            if (encoded != null) {
                                long pts = Math.max(0L, encInfo.presentationTimeUs);
                                if (lastEncPts >= 0L && pts <= lastEncPts) pts = lastEncPts + 1L;
                                lastEncPts = pts;
                                encInfo.presentationTimeUs = pts;
                                encoded.position(encInfo.offset);
                                encoded.limit(encInfo.offset + encInfo.size);
                                muxer.writeSampleData(dstTrack, encoded, encInfo);
                                samplesWritten++;
                            }
                        }
                        encoder.releaseOutputBuffer(encOut, false);
                        if (isEos) {
                            encDone = true;
                            break;
                        }
                    } else {
                        break;
                    }
                }
            }
            return !cancelled.get() && samplesWritten > 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            for (TrackPcmReader reader : readers) {
                reader.release();
            }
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
            if (muxerStarted && samplesWritten > 0) {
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

    private static void queueEncoderPcm(MediaCodec encoder, byte[] pcm, long ptsUs, boolean eos) {
        int offset = 0;
        int len = pcm.length;
        int spins = 0;
        do {
            int inIdx = encoder.dequeueInputBuffer(8_000L);
            if (inIdx < 0) {
                spins++;
                if (spins > 120) return;
                continue;
            }
            spins = 0;
            ByteBuffer buf = encoder.getInputBuffer(inIdx);
            if (buf == null) continue;
            buf.clear();
            int chunk = Math.min(len - offset, buf.remaining());
            if (chunk > 0) {
                buf.put(pcm, offset, chunk);
                offset += chunk;
            }
            boolean sendEos = eos && offset >= len;
            encoder.queueInputBuffer(inIdx, 0, chunk, Math.max(0L, ptsUs),
                    sendEos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
        } while (offset < len);
    }

    private static MediaCodec createPreferredAacEncoder() throws Exception {
        try {
            return MediaCodec.createByCodecName(PREFERRED_AAC_ENCODER);
        } catch (Throwable ignored) {
            return MediaCodec.createEncoderByType(AAC_MIME);
        }
    }

    private static void safeRelease(MediaExtractor extractor) {
        try {
            extractor.release();
        } catch (Throwable ignored) {
        }
    }
}
