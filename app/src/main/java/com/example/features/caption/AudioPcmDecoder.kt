package com.example.features.caption

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/**
 * Decodes supported audio and video-with-audio files directly from a content [Uri]
 * into mono 16 kHz float PCM samples (`[-1.0f, 1.0f]`) derived from 16-bit PCM
 * without modifying or re-encoding the original file.
 */
object AudioPcmDecoder {
    private const val TARGET_SAMPLE_RATE = WhisperOnnxSpec.TARGET_SAMPLE_RATE // 16_000
    private const val TIMEOUT_US = 10_000L
    private const val MAX_EMPTY_EOS_POLLS = 500
    // Safety cap: ~90 minutes at 16 kHz mono float (~345 MB) prevents runaway OOM on huge corrupt streams
    private const val MAX_OUTPUT_SAMPLES = 90 * 60 * TARGET_SAMPLE_RATE

    class CancelledException : RuntimeException("Audio decoding cancelled.")

    class DecodedAudio(
        val samples: FloatArray,
        val durationMs: Long,
        val sourceSampleRate: Int,
        val sourceChannelCount: Int
    )

    fun decodeToMono16k(
        context: Context,
        uri: Uri,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ): DecodedAudio {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IOException("Unable to open the selected audio file.")
            pfd.use {
                extractor.setDataSource(it.fileDescriptor)
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }

            if (audioTrackIndex < 0 || audioFormat == null) {
                throw IOException("No audio track found in the selected file.")
            }

            val mime = audioFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("Unsupported audio format.")
            var sampleRate = audioFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, TARGET_SAMPLE_RATE)
            var channelCount = audioFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
            val durationUs = audioFormat.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)
            var pcmEncoding = audioFormat.getIntegerOrDefault(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)

            extractor.selectTrack(audioTrackIndex)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var isInputDone = false
            var isOutputDone = false

            val estimatedOutSamples = if (durationUs > 0L) {
                ((durationUs / 1_000_000.0) * TARGET_SAMPLE_RATE).toInt()
                    .coerceIn(TARGET_SAMPLE_RATE, MAX_OUTPUT_SAMPLES)
            } else {
                TARGET_SAMPLE_RATE * 30
            }
            val monoBuilder = FloatChunkBuffer(estimatedOutSamples)
            var lastProgress = -1

            // Streaming linear resampler state (tracks fractional position across decoder buffers)
            var resampleRatio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            var srcIndexPos = 0.0
            var prevFrameSample = 0f
            var hasPrevSample = false
            val monoScratch = FloatArray(16_384)
            var emptyEosPolls = 0

            while (!isOutputDone) {
                if (isCancelled()) {
                    throw CancelledException()
                }

                if (!isInputDone) {
                    val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inBuffer = codec.getInputBuffer(inIndex)
                        if (inBuffer != null) {
                            val sampleSize = extractor.readSampleData(inBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                isInputDone = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (isInputDone) {
                            emptyEosPolls++
                            if (emptyEosPolls >= MAX_EMPTY_EOS_POLLS) {
                                isOutputDone = true
                            }
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        emptyEosPolls = 0
                        val newFmt = codec.outputFormat
                        sampleRate = newFmt.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channelCount = newFmt.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channelCount).coerceAtLeast(1)
                        pcmEncoding = newFmt.getIntegerOrDefault(MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
                        resampleRatio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
                    }
                    outIndex >= 0 -> {
                        emptyEosPolls = 0
                        val outBuffer = codec.getOutputBuffer(outIndex)
                        if (outBuffer != null && bufferInfo.size > 0) {
                            outBuffer.position(bufferInfo.offset)
                            outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val chunkFrames = extractMonoFrames(
                                buffer = outBuffer,
                                channelCount = channelCount,
                                pcmEncoding = pcmEncoding,
                                scratch = monoScratch
                            )

                            val outFrames = if (sampleRate == TARGET_SAMPLE_RATE) {
                                monoBuilder.appendArray(chunkFrames.buffer, chunkFrames.count)
                                chunkFrames.count
                            } else {
                                appendResampled(
                                    input = chunkFrames.buffer,
                                    count = chunkFrames.count,
                                    ratio = resampleRatio,
                                    prevSample = prevFrameSample,
                                    hasPrev = hasPrevSample,
                                    startPos = srcIndexPos,
                                    dest = monoBuilder
                                ).let { next ->
                                    prevFrameSample = next.lastSample
                                    hasPrevSample = next.hasPrev
                                    srcIndexPos = next.nextPos
                                    next.written
                                }
                            }

                            if (monoBuilder.size >= MAX_OUTPUT_SAMPLES && outFrames > 0) {
                                codec.releaseOutputBuffer(outIndex, false)
                                break
                            }
                        }

                        if (durationUs > 0L && bufferInfo.presentationTimeUs >= 0L) {
                            val pct = ((bufferInfo.presentationTimeUs * 100L) / durationUs).toInt().coerceIn(0, 100)
                            if (pct != lastProgress) {
                                lastProgress = pct
                                onProgress(pct)
                            }
                        }

                        val endOfStream = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outIndex, false)
                        if (endOfStream) {
                            isOutputDone = true
                        }
                    }
                }
            }

            if (monoBuilder.size < 1600) {
                throw IOException("Audio contains less than 0.1 seconds of decodable sound.")
            }

            val finalSamples = monoBuilder.toFloatArray()
            val actualDurationMs = (finalSamples.size.toLong() * 1000L) / TARGET_SAMPLE_RATE.toLong()
            onProgress(100)
            return DecodedAudio(
                samples = finalSamples,
                durationMs = actualDurationMs,
                sourceSampleRate = sampleRate,
                sourceChannelCount = channelCount
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private data class MonoChunk(val buffer: FloatArray, val count: Int)

    private fun extractMonoFrames(
        buffer: ByteBuffer,
        channelCount: Int,
        pcmEncoding: Int,
        scratch: FloatArray
    ): MonoChunk {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val bytesPerSample = when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> 2 // ENCODING_PCM_16BIT
        }
        val frameSize = bytesPerSample * channelCount
        val frameCount = buffer.remaining() / frameSize
        val target = if (frameCount <= scratch.size) scratch else FloatArray(frameCount)
        val invChannels = 1.0f / channelCount.toFloat()

        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floatBuf = buffer.asFloatBuffer()
                for (f in 0 until frameCount) {
                    var sum = 0f
                    for (ch in 0 until channelCount) {
                        sum += floatBuf.get()
                    }
                    target[f] = (sum * invChannels).coerceIn(-1f, 1f)
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                for (f in 0 until frameCount) {
                    var sum = 0f
                    for (ch in 0 until channelCount) {
                        val u8 = buffer.get().toInt() and 0xFF
                        sum += (u8 - 128) / 128.0f
                    }
                    target[f] = (sum * invChannels).coerceIn(-1f, 1f)
                }
            }
            else -> {
                val shortBuf = buffer.asShortBuffer()
                for (f in 0 until frameCount) {
                    var sum = 0f
                    for (ch in 0 until channelCount) {
                        sum += shortBuf.get() / 32768.0f
                    }
                    target[f] = (sum * invChannels).coerceIn(-1f, 1f)
                }
            }
        }
        return MonoChunk(target, frameCount)
    }

    private data class ResampleResult(
        val nextPos: Double,
        val lastSample: Float,
        val hasPrev: Boolean,
        val written: Int
    )

    private fun appendResampled(
        input: FloatArray,
        count: Int,
        ratio: Double,
        prevSample: Float,
        hasPrev: Boolean,
        startPos: Double,
        dest: FloatChunkBuffer
    ): ResampleResult {
        if (count <= 0) return ResampleResult(startPos, prevSample, hasPrev, 0)
        var pos = startPos
        var written = 0
        val maxPos = (count - 1).toDouble()

        while (pos <= maxPos && dest.size < MAX_OUTPUT_SAMPLES) {
            val i0 = floor(pos).toInt()
            val frac = (pos - i0).toFloat()
            val s0 = if (i0 < 0) (if (hasPrev) prevSample else input[0]) else input[i0]
            val i1 = min(i0 + 1, count - 1)
            val s1 = if (i1 < 0) (if (hasPrev) prevSample else input[0]) else input[i1]
            dest.append(s0 + (s1 - s0) * frac)
            pos += ratio
            written++
        }

        return ResampleResult(
            nextPos = pos - count.toDouble(),
            lastSample = input[count - 1],
            hasPrev = true,
            written = written
        )
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private fun MediaFormat.getLongOrDefault(key: String, default: Long): Long =
        if (containsKey(key)) getLong(key) else default

    private class FloatChunkBuffer(initialCapacity: Int) {
        private var data = FloatArray(initialCapacity.coerceAtLeast(4096))
        var size: Int = 0
            private set

        fun append(value: Float) {
            if (size >= data.size) {
                grow(size + 1)
            }
            data[size++] = value
        }

        fun appendArray(values: FloatArray, count: Int) {
            if (count <= 0) return
            val available = (MAX_OUTPUT_SAMPLES - size).coerceAtLeast(0)
            val toCopy = min(count, available)
            if (toCopy <= 0) return
            if (size + toCopy > data.size) {
                grow(size + toCopy)
            }
            System.arraycopy(values, 0, data, size, toCopy)
            size += toCopy
        }

        private fun grow(minCapacity: Int) {
            val doubled = (data.size.toLong() * 3L / 2L).coerceAtLeast(minCapacity.toLong())
            val newSize = ceil(doubled.toDouble()).toInt().coerceAtMost(MAX_OUTPUT_SAMPLES)
            data = data.copyOf(newSize.coerceAtLeast(minCapacity.coerceAtMost(MAX_OUTPUT_SAMPLES)))
        }

        fun toFloatArray(): FloatArray = if (size == data.size) data else data.copyOf(size)
    }
}
