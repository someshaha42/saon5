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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure Java parallel audio pipeline using {@link MediaExtractor}, {@link MediaCodec},
 * and {@link MediaMuxer}.
 *
 * Uses zero-copy compressed AAC pass-through when the source audio is already MP4-compatible
 * AAC at full volume without fades, and otherwise decodes PCM, applies volume/fade gain,
 * and encodes clean AAC-LC audio.
 */
public final class AudioTrackPipeline {

    private static final String AAC_MIME = MediaFormat.MIMETYPE_AUDIO_AAC;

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
        if (audioLayer == null || audioLayer.mediaUri == null || audioLayer.audioMuted || audioLayer.audioVolume <= 0.001f) {
            return false;
        }
        Uri uri = Uri.parse(audioLayer.mediaUri);
        boolean needsProcessing = Math.abs(audioLayer.audioVolume - 1.0f) > 0.02f
                || audioLayer.audioFadeInSec > 0.01f
                || audioLayer.audioFadeOutSec > 0.01f;

        if (!needsProcessing) {
            if (tryDirectAacPassthrough(context, uri, maxDurationUs, outputFile, cancelled)) {
                return outputFile.exists() && outputFile.length() > 0L;
            }
        }
        if (cancelled.get()) return false;

        boolean reencoded = transcodeToAac(
                context,
                uri,
                maxDurationUs,
                audioLayer.audioVolume,
                audioLayer.audioFadeInSec,
                audioLayer.audioFadeOutSec,
                config.audioBitrateBps,
                config.audioSampleRateHz,
                config.audioChannels,
                outputFile,
                cancelled
        );
        return reencoded && outputFile.exists() && outputFile.length() > 0L;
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
                    audioTrack = i;
                    audioFormat = fmt;
                    break;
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

    private static boolean transcodeToAac(
            Context context,
            Uri uri,
            long maxDurationUs,
            float volume,
            float fadeInSec,
            float fadeOutSec,
            int targetBitrateBps,
            int targetSampleRateHz,
            int targetChannels,
            File outputFile,
            AtomicBoolean cancelled
    ) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        int samplesWritten = 0;
        try {
            extractor.setDataSource(context, uri, null);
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
            if (audioTrack < 0 || inFormat == null) return false;
            extractor.selectTrack(audioTrack);

            int srcSampleRate = inFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : targetSampleRateHz;
            int srcChannels = inFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : targetChannels;
            int encChannels = Math.max(1, Math.min(2, srcChannels));

            String inMime = inFormat.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(inMime);
            decoder.configure(inFormat, null, null, 0);
            decoder.start();

            MediaFormat outFormat = MediaFormat.createAudioFormat(AAC_MIME, srcSampleRate, encChannels);
            outFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            outFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateBps);
            outFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024);

            encoder = MediaCodec.createEncoderByType(AAC_MIME);
            encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int dstTrack = -1;

            MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
            boolean extractDone = false;
            boolean decDone = false;
            boolean encInputDone = false;
            boolean encDone = false;
            long fadeInUs = Math.round(fadeInSec * 1_000_000.0);
            long fadeOutUs = Math.round(fadeOutSec * 1_000_000.0);
            long lastEncPts = -1L;

            while (!encDone && !cancelled.get()) {
                if (!extractDone) {
                    int inIdx = decoder.dequeueInputBuffer(4_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int size = extractor.readSampleData(inBuf, 0);
                            long pts = Math.max(0L, extractor.getSampleTime());
                            if (size < 0 || pts > maxDurationUs) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                extractDone = true;
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, size, pts, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                if (!decDone) {
                    int outIdx = decoder.dequeueOutputBuffer(decInfo, 4_000L);
                    if (outIdx >= 0) {
                        boolean isEos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        ByteBuffer pcm = decoder.getOutputBuffer(outIdx);
                        if (pcm != null && decInfo.size > 0 && !encInputDone) {
                            pcm.position(decInfo.offset);
                            pcm.limit(decInfo.offset + decInfo.size);
                            byte[] scaled = applyPcmGain(pcm, decInfo.size, decInfo.presentationTimeUs,
                                    maxDurationUs, volume, fadeInUs, fadeOutUs);
                            queueEncoderPcm(encoder, scaled, decInfo.presentationTimeUs, false);
                        }
                        decoder.releaseOutputBuffer(outIdx, false);
                        if (isEos) {
                            decDone = true;
                            if (!encInputDone) {
                                queueEncoderPcm(encoder, new byte[0], maxDurationUs, true);
                                encInputDone = true;
                            }
                        }
                    }
                }

                int encOut = encoder.dequeueOutputBuffer(encInfo, 4_000L);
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
                    if (isEos) encDone = true;
                }
            }
            return !cancelled.get() && samplesWritten > 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            safeRelease(extractor);
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Throwable ignored) {
                }
                try {
                    decoder.release();
                } catch (Throwable ignored) {
                }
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

    private static byte[] applyPcmGain(
            ByteBuffer src,
            int byteSize,
            long ptsUs,
            long maxDurationUs,
            float volume,
            long fadeInUs,
            long fadeOutUs
    ) {
        byte[] data = new byte[byteSize];
        src.get(data);
        float gain = volume;
        if (fadeInUs > 0L && ptsUs < fadeInUs) {
            gain *= Math.max(0f, Math.min(1f, ptsUs / (float) fadeInUs));
        }
        if (fadeOutUs > 0L && ptsUs > maxDurationUs - fadeOutUs) {
            long rem = Math.max(0L, maxDurationUs - ptsUs);
            gain *= Math.max(0f, Math.min(1f, rem / (float) fadeOutUs));
        }
        if (Math.abs(gain - 1.0f) < 0.005f) {
            return data;
        }
        ShortBuffer sb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        for (int i = 0; i < sb.limit(); i++) {
            int scaled = Math.round(sb.get(i) * gain);
            if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
            else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
            sb.put(i, (short) scaled);
        }
        return data;
    }

    private static void queueEncoderPcm(MediaCodec encoder, byte[] pcm, long ptsUs, boolean eos) {
        int offset = 0;
        int len = pcm.length;
        do {
            int inIdx = encoder.dequeueInputBuffer(8_000L);
            if (inIdx < 0) continue;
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

    private static void safeRelease(MediaExtractor extractor) {
        try {
            extractor.release();
        } catch (Throwable ignored) {
        }
    }
}
