package com.example.core.export.recording

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.LayerType
import com.example.core.storage.SourceMediaResolver
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Memory-safe, streaming real-time audio mixer that feeds isolated edited-project
 * audio directly into FrameScope's [NativeAudioEncoder] synchronized to the exact
 * same wall-clock start barrier and pause offset as video frames.
 */
class ProjectAudioPcmMixer(
    private val context: Context,
    private val project: EditorProject,
    private val durationUs: Long,
    private val encoder: NativeAudioEncoder,
    private val sampleRate: Int = EncodingSpec.AUDIO_SAMPLE_RATE,
    private val channelCount: Int = 2,
    private val startBarrier: CountDownLatch,
    private val baseWallPtsUsProvider: () -> Long,
    private val isPausedProvider: () -> Boolean,
    private val pauseOffsetUsProvider: () -> Long,
    private val onError: (Throwable) -> Unit
) {
    private class ActiveLayerReader(
        private val context: Context,
        val layer: EditorLayer,
        val resolvedUri: Uri,
        val clipStartUs: Long,
        val clipEndUs: Long,
        val clipDurationSec: Float,
        val volume: Float,
        val fadeInSec: Float,
        val fadeOutSec: Float,
        val speed: Float
    ) {
        private var extractor: MediaExtractor? = null
        private var decoder: MediaCodec? = null
        private var inputDone = false
        private var outputDone = false
        private var srcSampleRate = 48_000
        private var srcChannels = 2
        private var initialized = false
        private var failed = false

        private var pendingSrc = FloatArray(0)
        private var pendingSrcRead = 0
        private var pendingSrcWrite = 0
        private var srcFramePos = 0.0

        fun warmUp() {
            ensureOpen()
        }

        private fun ensureOpen(): Boolean {
            if (initialized) return !failed
            initialized = true
            val ext = MediaExtractor()
            try {
                ext.setDataSource(context, resolvedUri, null)
                var audioIdx = -1
                var trackFmt: MediaFormat? = null
                for (i in 0 until ext.trackCount) {
                    val fmt = ext.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        audioIdx = i
                        trackFmt = fmt
                        break
                    }
                }
                if (audioIdx < 0 || trackFmt == null) {
                    ext.release()
                    failed = true
                    return false
                }
                val mime = trackFmt.getString(MediaFormat.KEY_MIME) ?: run {
                    ext.release()
                    failed = true
                    return false
                }
                srcSampleRate = trackFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                srcChannels = trackFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                ext.selectTrack(audioIdx)
                val dec = MediaCodec.createDecoderByType(mime)
                dec.configure(trackFmt, null, null, 0)
                dec.start()
                extractor = ext
                decoder = dec
                return true
            } catch (_: Throwable) {
                runCatching { ext.release() }
                failed = true
                return false
            }
        }

        private fun availableSrcFrames(): Int = (pendingSrcWrite - pendingSrcRead) / 2

        private fun compactIfNeeded() {
            if (pendingSrcRead > 0 && (pendingSrcRead >= pendingSrcWrite || pendingSrcRead >= 8192)) {
                val rem = pendingSrcWrite - pendingSrcRead
                if (rem > 0) {
                    System.arraycopy(pendingSrc, pendingSrcRead, pendingSrc, 0, rem)
                }
                pendingSrcRead = 0
                pendingSrcWrite = rem
            }
        }

        private fun ensureCapacity(extraFloats: Int) {
            val needed = pendingSrcWrite + extraFloats
            if (needed <= pendingSrc.size) return
            val nextSize = maxOf(needed, pendingSrc.size * 2, 16_384)
            pendingSrc = pendingSrc.copyOf(nextSize)
        }

        private fun pumpDecoder() {
            val ext = extractor ?: return
            val dec = decoder ?: return
            if (outputDone) return
            val info = MediaCodec.BufferInfo()
            var loops = 0
            while (loops < 8 && !outputDone) {
                loops++
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = ext.readSampleData(inBuf, 0)
                            if (size < 0) {
                                dec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, size, ext.sampleTime, 0)
                                ext.advance()
                            }
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, 2_000L)
                if (outIdx >= 0) {
                    val outBuf = dec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val totalShorts = shortBuf.remaining()
                        val frames = totalShorts / srcChannels
                        ensureCapacity(frames * 2)
                        for (f in 0 until frames) {
                            val base = f * srcChannels
                            val left = shortBuf.get(base) / 32768f
                            val right = if (srcChannels >= 2) shortBuf.get(base + 1) / 32768f else left
                            pendingSrc[pendingSrcWrite++] = left
                            pendingSrc[pendingSrcWrite++] = right
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                    break
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                }
            }
        }

        fun mixInto(
            chunkStartUs: Long,
            chunkFrames: Int,
            dstSampleRate: Int,
            mixBuffer: FloatArray
        ) {
            val chunkEndUs = chunkStartUs + (chunkFrames.toLong() * 1_000_000L) / dstSampleRate
            if (chunkEndUs <= clipStartUs || chunkStartUs >= clipEndUs) return
            if (!ensureOpen()) return

            val stepPerDstFrame = (srcSampleRate.toDouble() * speed.toDouble()) / dstSampleRate.toDouble()
            val neededFrames = (chunkFrames * stepPerDstFrame).toInt() + 16
            var attempts = 0
            while (availableSrcFrames() < neededFrames && !outputDone && attempts < 20) {
                pumpDecoder()
                attempts++
            }

            for (i in 0 until chunkFrames) {
                val tUs = chunkStartUs + (i.toLong() * 1_000_000L) / dstSampleRate
                if (tUs < clipStartUs || tUs >= clipEndUs) continue

                val avail = availableSrcFrames()
                val idx0 = srcFramePos.toInt()
                if (idx0 >= avail) {
                    if (outputDone) break
                    continue
                }
                val frac = (srcFramePos - idx0).toFloat()
                val idx1 = min(idx0 + 1, avail - 1)
                val base0 = pendingSrcRead + idx0 * 2
                val base1 = pendingSrcRead + idx1 * 2
                // Linear interpolation eliminates resampling jitter & crackle
                val l = pendingSrc[base0] + (pendingSrc[base1] - pendingSrc[base0]) * frac
                val r = pendingSrc[base0 + 1] + (pendingSrc[base1 + 1] - pendingSrc[base0 + 1]) * frac

                val localSec = ((tUs - clipStartUs) / 1_000_000f).coerceAtLeast(0f)
                val fadeInGain = if (fadeInSec > 0.01f) (localSec / fadeInSec).coerceIn(0f, 1f) else 1f
                val fadeOutGain = if (fadeOutSec > 0.01f) {
                    ((clipDurationSec - localSec) / fadeOutSec).coerceIn(0f, 1f)
                } else 1f
                val gain = volume * fadeInGain * fadeOutGain

                val outBase = i * 2
                mixBuffer[outBase] += l * gain
                mixBuffer[outBase + 1] += r * gain
                srcFramePos += stepPerDstFrame
            }

            val consume = min(srcFramePos.toInt(), availableSrcFrames())
            if (consume > 0) {
                pendingSrcRead += consume * 2
                srcFramePos -= consume.toDouble()
                compactIfNeeded()
            }
        }

        fun close() {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor?.release() }
            decoder = null
            extractor = null
        }
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runMixLoop()
        }, "ProjectAudioPcmMixer").apply { start() }
        workerThread = thread
    }

    fun stop() {
        running.set(false)
        workerThread?.let { t ->
            t.interrupt()
            runCatching { t.join(1_500L) }
        }
        workerThread = null
    }

    private fun runMixLoop() {
        val readers = project.layers
            .filter {
                (it.type == LayerType.AUDIO || it.type == LayerType.VIDEO) &&
                    !it.isHidden &&
                    !it.audio.isMuted &&
                    it.audio.volume > 0.001f &&
                    !it.mediaUri.isNullOrBlank()
            }
            .mapNotNull { layer ->
                val raw = layer.mediaUri ?: return@mapNotNull null
                val resolved = SourceMediaResolver.resolveSingle(context, raw)
                if (!resolved.exists || resolved.resolvedUri.isNullOrBlank()) return@mapNotNull null
                val clipStartUs = layer.startTimeUs.coerceAtLeast(0L)
                val clipEndUs = layer.endTimeUs.coerceAtMost(durationUs)
                if (clipEndUs <= clipStartUs) return@mapNotNull null
                ActiveLayerReader(
                    context = context,
                    layer = layer,
                    resolvedUri = Uri.parse(resolved.resolvedUri),
                    clipStartUs = clipStartUs,
                    clipEndUs = clipEndUs,
                    clipDurationSec = ((clipEndUs - clipStartUs) / 1_000_000f).coerceAtLeast(0.001f),
                    volume = layer.audio.volume.coerceIn(0f, 2f),
                    fadeInSec = layer.audio.fadeInSec.coerceAtLeast(0f),
                    fadeOutSec = layer.audio.fadeOutSec.coerceAtLeast(0f),
                    speed = layer.speedMultiplier.coerceIn(0.1f, 10f)
                )
            }

        // Pre-open audio decoders BEFORE awaiting the shared A/V start barrier
        readers.forEach { if (it.clipStartUs < 500_000L) it.warmUp() }

        try {
            startBarrier.await()
        } catch (_: InterruptedException) {
            readers.forEach { it.close() }
            return
        }

        val baseWallPtsUs = baseWallPtsUsProvider()
        val totalFrames = ((durationUs.toDouble() / 1_000_000.0) * sampleRate.toDouble())
            .toLong()
            .coerceAtLeast(CHUNK_FRAMES.toLong())
        val bytesPerFrame = channelCount * 2
        val maxChunkBytes = CHUNK_FRAMES * bytesPerFrame
        val mixFloat = FloatArray(CHUNK_FRAMES * 2)

        var emittedFrames = 0L
        try {
            while (running.get() && emittedFrames < totalFrames) {
                if (isPausedProvider()) {
                    try {
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        if (!running.get()) break
                    }
                    continue
                }

                // Real-time 1:1 wall-clock pacing anchored identically to video frame clock
                val targetActiveUs = (emittedFrames * 1_000_000L) / sampleRate
                val elapsedActiveUs = ((System.nanoTime() / 1_000L) - baseWallPtsUs - pauseOffsetUsProvider())
                    .coerceAtLeast(0L)
                val aheadUs = targetActiveUs - elapsedActiveUs
                if (aheadUs > 4_000L) {
                    val sleepMs = (aheadUs / 1_000L).coerceAtMost(20L)
                    SystemClock.sleep(sleepMs)
                    continue
                }

                val chunkFrames = min(CHUNK_FRAMES.toLong(), totalFrames - emittedFrames).toInt()
                val chunkBytes = chunkFrames * bytesPerFrame
                mixFloat.fill(0f, 0, chunkFrames * 2)

                if (readers.isNotEmpty()) {
                    for (reader in readers) {
                        if (!running.get()) break
                        reader.mixInto(targetActiveUs, chunkFrames, sampleRate, mixFloat)
                    }
                }

                val pcm = encoder.borrowPcmBuffer(maxChunkBytes)
                var writeIdx = 0
                for (i in 0 until chunkFrames) {
                    val left = (mixFloat[i * 2].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                    val right = (mixFloat[i * 2 + 1].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                    if (channelCount >= 2) {
                        pcm[writeIdx++] = (left.toInt() and 0xFF).toByte()
                        pcm[writeIdx++] = ((left.toInt() ushr 8) and 0xFF).toByte()
                        pcm[writeIdx++] = (right.toInt() and 0xFF).toByte()
                        pcm[writeIdx++] = ((right.toInt() ushr 8) and 0xFF).toByte()
                    } else {
                        val mono = (((left.toInt() + right.toInt()) / 2)).toShort()
                        pcm[writeIdx++] = (mono.toInt() and 0xFF).toByte()
                        pcm[writeIdx++] = ((mono.toInt() ushr 8) and 0xFF).toByte()
                    }
                }

                val ptsUs = baseWallPtsUs + pauseOffsetUsProvider() + targetActiveUs
                encoder.queuePcm(pcm, chunkBytes, ptsUs)
                emittedFrames += chunkFrames
            }
        } catch (t: Throwable) {
            if (running.get()) {
                onError(t)
            }
        } finally {
            readers.forEach { it.close() }
        }
    }

    private companion object {
        const val CHUNK_FRAMES = 1024
    }
}
