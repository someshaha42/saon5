package com.example.features.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.min

/**
 * Extracts the audio track from any system Gallery Video or Device Music [Uri] using
 * [MediaExtractor] + [MediaCodec], decoding straight to float32 PCM (`[-1f, 1f]`) and
 * linearly resampling to the exact native sample rate & channel layout required by the
 * target ONNX model:
 * - HTDemucs: `44,100 Hz`, Stereo (`2` channels, planar `[ch0..., ch1...]`)
 * - DPDFNet: `48,000 Hz`, Mono (`1` channel)
 */
object AudioStreamDecoder {

    private const val TIMEOUT_US = 10_000L
    // Cap decoded length at ~30 minutes to protect device memory
    private const val MAX_DURATION_SECONDS = 30 * 60

    class DecodedPcm(
        /** Planar channels: size == targetChannels, each inner array has length == frameCount. */
        val channels: Array<FloatArray>,
        val frameCount: Int,
        val sampleRate: Int,
        val sourceSampleRate: Int,
        val sourceChannels: Int
    ) {
        val durationMs: Long
            get() = (frameCount * 1000L) / sampleRate.coerceAtLeast(1)
    }

    fun decode(
        context: Context,
        uri: Uri,
        targetSampleRate: Int,
        targetChannels: Int,
        onProgress: (Int) -> Unit
    ): DecodedPcm {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IOException("Unable to open selected media file.")
            pfd.use {
                extractor.setDataSource(it.fileDescriptor)
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) {
                throw IOException("Selected media does not contain an audio track.")
            }

            val mime = audioFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("Unsupported audio format.")
            var srcRate = audioFormat.getIntOr(MediaFormat.KEY_SAMPLE_RATE, targetSampleRate)
            var srcChannels = audioFormat.getIntOr(MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
            val durationUs = audioFormat.getLongOr(MediaFormat.KEY_DURATION, 0L)
            var pcmEncoding = audioFormat.getIntOr(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)

            extractor.selectTrack(audioTrackIndex)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val maxFrames = MAX_DURATION_SECONDS * targetSampleRate
            val initialCap = if (durationUs > 0L) {
                ((durationUs / 1_000_000.0) * targetSampleRate).toInt()
                    .coerceIn(targetSampleRate, maxFrames)
            } else {
                targetSampleRate * 20
            }

            val channelBuffers = Array(targetChannels) { GrowableFloatBuffer(initialCap) }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgress = -1

            // Streaming linear resampler state
            var resampleRatio = srcRate.toDouble() / targetSampleRate.toDouble()
            var pos = 0.0
            var hasPrev = false
            val prevSample = FloatArray(targetChannels)

            var scratch = Array(targetChannels) { FloatArray(8192) }

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime.coerceAtLeast(0L), 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        srcRate = newFmt.getIntOr(MediaFormat.KEY_SAMPLE_RATE, srcRate)
                        srcChannels = newFmt.getIntOr(MediaFormat.KEY_CHANNEL_COUNT, srcChannels).coerceAtLeast(1)
                        pcmEncoding = newFmt.getIntOr(MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
                        resampleRatio = srcRate.toDouble() / targetSampleRate.toDouble()
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)

                            val frames = decodeToPlanar(
                                buffer = outBuf,
                                srcChannels = srcChannels,
                                dstChannels = targetChannels,
                                pcmEncoding = pcmEncoding,
                                scratch = scratch
                            ) { needed ->
                                scratch = Array(targetChannels) { FloatArray(needed) }
                                scratch
                            }

                            if (frames > 0 && channelBuffers[0].size < maxFrames) {
                                if (srcRate == targetSampleRate) {
                                    val copyCount = min(frames, maxFrames - channelBuffers[0].size)
                                    for (c in 0 until targetChannels) {
                                        channelBuffers[c].append(scratch[c], copyCount)
                                    }
                                } else {
                                    var curPos = pos
                                    val maxAllowed = maxFrames - channelBuffers[0].size
                                    var emitted = 0
                                    while (emitted < maxAllowed) {
                                        val i0 = floor(curPos).toInt()
                                        if (i0 >= frames) break
                                        val frac = (curPos - i0).toFloat()
                                        for (c in 0 until targetChannels) {
                                            val s0 = when {
                                                i0 < 0 && hasPrev -> prevSample[c]
                                                i0 < 0 -> scratch[c][0]
                                                else -> scratch[c][i0]
                                            }
                                            val i1 = i0 + 1
                                            val s1 = if (i1 < frames) scratch[c][i1] else scratch[c][frames - 1]
                                            channelBuffers[c].appendOne(s0 + (s1 - s0) * frac)
                                        }
                                        curPos += resampleRatio
                                        emitted++
                                    }
                                    pos = curPos - frames.toDouble()
                                    for (c in 0 until targetChannels) {
                                        prevSample[c] = scratch[c][frames - 1]
                                    }
                                    hasPrev = true
                                }
                            }

                            if (durationUs > 0L) {
                                val pct = ((info.presentationTimeUs * 100L) / durationUs).toInt().coerceIn(0, 100)
                                if (pct != lastProgress) {
                                    lastProgress = pct
                                    onProgress(pct)
                                }
                            }
                        }

                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val totalFrames = channelBuffers[0].size
            if (totalFrames == 0) {
                throw IOException("Decoded audio is empty.")
            }

            onProgress(100)
            return DecodedPcm(
                channels = Array(targetChannels) { c -> channelBuffers[c].toExactArray() },
                frameCount = totalFrames,
                sampleRate = targetSampleRate,
                sourceSampleRate = srcRate,
                sourceChannels = srcChannels
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun decodeToPlanar(
        buffer: ByteBuffer,
        srcChannels: Int,
        dstChannels: Int,
        pcmEncoding: Int,
        scratch: Array<FloatArray>,
        resize: (Int) -> Array<FloatArray>
    ): Int {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val isFloat = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val totalSamples = buffer.remaining() / bytesPerSample
        val frameCount = totalSamples / srcChannels
        if (frameCount <= 0) return 0

        val out = if (scratch[0].size < frameCount) resize(frameCount) else scratch

        for (f in 0 until frameCount) {
            if (dstChannels == 1) {
                var sum = 0f
                for (sc in 0 until srcChannels) {
                    sum += readSample(buffer, isFloat)
                }
                out[0][f] = (sum / srcChannels).coerceIn(-1f, 1f)
            } else if (srcChannels == 1) {
                val s = readSample(buffer, isFloat).coerceIn(-1f, 1f)
                for (dc in 0 until dstChannels) out[dc][f] = s
            } else {
                var left = 0f
                var right = 0f
                for (sc in 0 until srcChannels) {
                    val s = readSample(buffer, isFloat)
                    when {
                        sc == 0 -> left = s
                        sc == 1 -> right = s
                    }
                }
                out[0][f] = left.coerceIn(-1f, 1f)
                out[1][f] = right.coerceIn(-1f, 1f)
            }
        }
        return frameCount
    }

    private fun readSample(buf: ByteBuffer, isFloat: Boolean): Float {
        return if (isFloat) {
            val v = buf.float
            if (v.isFinite()) v else 0f
        } else {
            buf.short.toFloat() / 32768f
        }
    }

    private fun MediaFormat.getIntOr(key: String, defaultValue: Int): Int =
        if (containsKey(key)) getInteger(key) else defaultValue

    private fun MediaFormat.getLongOr(key: String, defaultValue: Long): Long =
        if (containsKey(key)) getLong(key) else defaultValue

    private class GrowableFloatBuffer(initialCapacity: Int) {
        private var data = FloatArray(initialCapacity.coerceAtLeast(4096))
        var size: Int = 0
            private set

        fun appendOne(value: Float) {
            ensureCapacity(size + 1)
            data[size++] = value
        }

        fun append(src: FloatArray, count: Int) {
            if (count <= 0) return
            ensureCapacity(size + count)
            System.arraycopy(src, 0, data, size, count)
            size += count
        }

        private fun ensureCapacity(needed: Int) {
            if (needed <= data.size) return
            var newSize = data.size
            while (newSize < needed) {
                newSize = (newSize * 3) / 2 + 4096
            }
            data = data.copyOf(newSize)
        }

        fun toExactArray(): FloatArray = data.copyOf(size)
    }
}
