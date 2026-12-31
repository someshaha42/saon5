package com.example.core.export

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.LayerType
import com.example.core.storage.SourceMediaResolver
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Software AAC audio encoder (`c2.android.aac.encoder`) targeting MP4 separate audio track:
 * - MIME: `audio/mp4a-latm`
 * - Sample Rate: 48 kHz (48000 Hz)
 * - Channels: Stereo (2)
 * - Bitrate: 192 kbps (192000 bps)
 */
object Mp4AudioTrackEncoder {

    private const val SAMPLE_RATE = ExportSpec.AUDIO_SAMPLE_RATE_HZ
    private const val CHANNELS = ExportSpec.AUDIO_CHANNEL_COUNT
    private const val BYTES_PER_SAMPLE = 2
    private const val FRAME_SAMPLES = 1024
    private const val TIMEOUT_US = 10_000L

    data class CreatedEncoder(
        val codec: MediaCodec,
        val encoderName: String
    )

    fun createAndConfigure(): CreatedEncoder {
        val preferredName = CodecCapabilityProbe.selectAudioEncoderName()
        val format = MediaFormat.createAudioFormat(
            ExportSpec.AUDIO_MIME_TYPE,
            SAMPLE_RATE,
            CHANNELS
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, ExportSpec.AUDIO_AAC_PROFILE)
            setInteger(MediaFormat.KEY_BIT_RATE, ExportSpec.AUDIO_BITRATE_BPS)
            setInteger(MediaFormat.KEY_CHANNEL_MASK, AudioFormat.CHANNEL_IN_STEREO)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SAMPLES * CHANNELS * BYTES_PER_SAMPLE * 4)
        }

        val codec = if (preferredName != null) {
            runCatching {
                MediaCodec.createByCodecName(preferredName).also {
                    it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }.getOrElse {
                MediaCodec.createEncoderByType(ExportSpec.AUDIO_MIME_TYPE).also {
                    it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }
        } else {
            MediaCodec.createEncoderByType(ExportSpec.AUDIO_MIME_TYPE).also {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }
        return CreatedEncoder(codec = codec, encoderName = codec.name)
    }

    /**
     * Mixes project audio/video layers into 48 kHz Stereo PCM16 chunks and encodes them
     * into AAC packets muxed as a dedicated audio track inside the MP4 container.
     */
    fun encodeProjectAudio(
        context: Context,
        project: EditorProject,
        durationUs: Long,
        encoder: MediaCodec,
        isCancelled: () -> Boolean,
        onOutputFormat: (MediaFormat) -> Int,
        onWriteSample: (trackIndex: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) -> Unit
    ) {
        val totalFrames = ((durationUs.toDouble() / 1_000_000.0) * SAMPLE_RATE.toDouble())
            .toLong()
            .coerceAtLeast(FRAME_SAMPLES.toLong())

        val activeAudioLayers = project.layers.filter {
            (it.type == LayerType.AUDIO || it.type == LayerType.VIDEO) &&
                !it.isHidden &&
                !it.audio.isMuted &&
                it.audio.volume > 0.001f &&
                !it.mediaUri.isNullOrBlank()
        }

        val mixPcm = ShortArray((totalFrames * CHANNELS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        if (activeAudioLayers.isNotEmpty() && !isCancelled()) {
            val mixedFloat = FloatArray(mixPcm.size)
            for (layer in activeAudioLayers) {
                if (isCancelled()) break
                decodeLayerIntoMix(context, layer, durationUs, mixedFloat, isCancelled)
            }
            for (i in mixPcm.indices) {
                val clamped = mixedFloat[i].coerceIn(-1f, 1f)
                mixPcm[i] = (clamped * 32767f).roundToInt().toShort()
            }
        }

        encoder.start()
        val bufferInfo = MediaCodec.BufferInfo()
        var trackIndex = -1
        var inputDone = false
        var outputDone = false
        var frameOffset = 0L

        while (!outputDone) {
            if (isCancelled()) {
                outputDone = true
                break
            }

            if (!inputDone) {
                val inIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = encoder.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val remainingFrames = (totalFrames - frameOffset).coerceAtLeast(0L)
                        if (remainingFrames <= 0L) {
                            val ptsUs = (frameOffset * 1_000_000L) / SAMPLE_RATE
                            encoder.queueInputBuffer(
                                inIdx,
                                0,
                                0,
                                ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val maxFramesInBuf = inBuf.remaining() / (CHANNELS * BYTES_PER_SAMPLE)
                            val chunkFrames = min(
                                min(remainingFrames, FRAME_SAMPLES.toLong()),
                                maxFramesInBuf.toLong()
                            ).toInt()
                            val sampleStart = (frameOffset * CHANNELS).toInt()
                            val sampleCount = chunkFrames * CHANNELS
                            val shortView = inBuf.order(ByteOrder.nativeOrder()).asShortBuffer()
                            for (i in 0 until sampleCount) {
                                val idx = sampleStart + i
                                val s = if (idx in mixPcm.indices) mixPcm[idx] else 0
                                shortView.put(s)
                            }
                            val byteCount = sampleCount * BYTES_PER_SAMPLE
                            val ptsUs = (frameOffset * 1_000_000L) / SAMPLE_RATE
                            encoder.queueInputBuffer(inIdx, 0, byteCount, ptsUs, 0)
                            frameOffset += chunkFrames
                        }
                    }
                }
            }

            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    // Continue waiting
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIndex = onOutputFormat(encoder.outputFormat)
                }
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && bufferInfo.size > 0 && !isConfig && trackIndex >= 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        onWriteSample(trackIndex, outBuf, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
        }
    }

    private fun decodeLayerIntoMix(
        context: Context,
        layer: EditorLayer,
        projectDurationUs: Long,
        targetMix: FloatArray,
        isCancelled: () -> Boolean
    ) {
        val rawUri = layer.mediaUri ?: return
        val resolved = SourceMediaResolver.resolveSingle(context, rawUri)
        if (!resolved.exists || resolved.resolvedUri.isNullOrBlank()) return

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, Uri.parse(resolved.resolvedUri), null)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) return
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return
            val srcSampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            extractor.selectTrack(audioTrackIndex)
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            val clipStartUs = layer.startTimeUs.coerceAtLeast(0L)
            val clipEndUs = layer.endTimeUs.coerceAtMost(projectDurationUs)
            val clipDurationSec = ((clipEndUs - clipStartUs) / 1_000_000f).coerceAtLeast(0.001f)
            val volume = layer.audio.volume.coerceIn(0f, 2f)
            val fadeInSec = layer.audio.fadeInSec.coerceAtLeast(0f)
            val fadeOutSec = layer.audio.fadeOutSec.coerceAtLeast(0f)
            val speed = layer.speedMultiplier.coerceIn(0.25f, 4f)

            val maxDstFrames = targetMix.size / CHANNELS
            var srcFramesRead = 0L

            while (!outputDone && !isCancelled()) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx >= 0) {
                    val outBuf = decoder.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val totalShorts = shortBuf.remaining()
                        val srcFrames = totalShorts / srcChannels

                        for (f in 0 until srcFrames) {
                            val srcTimeSec = (srcFramesRead + f).toDouble() / srcSampleRate.toDouble()
                            val timelineSec = (clipStartUs / 1_000_000.0) + (srcTimeSec / speed.toDouble())
                            if (timelineSec >= clipEndUs / 1_000_000.0) {
                                outputDone = true
                                break
                            }
                            val dstFrame = (timelineSec * SAMPLE_RATE.toDouble()).toInt()
                            if (dstFrame < 0 || dstFrame >= maxDstFrames) continue

                            val localSec = (timelineSec - clipStartUs / 1_000_000.0).toFloat()
                            val fadeInGain = if (fadeInSec > 0.01f) {
                                (localSec / fadeInSec).coerceIn(0f, 1f)
                            } else 1f
                            val fadeOutGain = if (fadeOutSec > 0.01f) {
                                ((clipDurationSec - localSec) / fadeOutSec).coerceIn(0f, 1f)
                            } else 1f
                            val gain = volume * fadeInGain * fadeOutGain

                            val base = f * srcChannels
                            val left = shortBuf.get(base) / 32768f
                            val right = if (srcChannels >= 2) shortBuf.get(base + 1) / 32768f else left
                            val dstIdx = dstFrame * CHANNELS
                            targetMix[dstIdx] += left * gain
                            targetMix[dstIdx + 1] += right * gain
                        }
                        srcFramesRead += srcFrames
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
        } catch (_: Throwable) {
            // Skip unreadable audio layer gracefully; keep remaining mix intact
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }
}
