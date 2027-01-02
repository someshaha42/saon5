package com.example.features.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Low-latency `AudioTrack` player for Kokoro's 24 kHz mono float32 waveform.
 * Supports Play, Pause, Stop, and Seek/Scrub with live position updates.
 */
class TtsAudioPlayer(
    private val onProgress: (isPlaying: Boolean, positionMs: Long) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var playJob: Job? = null
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var currentPcm: FloatArray = FloatArray(0)

    @Volatile
    private var currentSampleRate: Int = KokoroOnnxEngine.SAMPLE_RATE

    @Volatile
    private var currentSampleOffset: Int = 0

    @Volatile
    private var isPlayingFlag: Boolean = false

    fun load(pcm: FloatArray, sampleRate: Int) {
        stop()
        // Peak-normalize a copy gently for comfortable listening volume
        var maxAbs = 0f
        for (s in pcm) {
            val a = abs(s)
            if (a > maxAbs) maxAbs = a
        }
        val gain = when {
            maxAbs > 0.99f -> 0.97f / maxAbs
            maxAbs in 0.001f..0.35f -> (0.85f / maxAbs).coerceAtMost(3.0f)
            else -> 1.0f
        }
        currentPcm = if (gain != 1.0f) {
            FloatArray(pcm.size) { i -> (pcm[i] * gain).coerceIn(-1f, 1f) }
        } else {
            pcm
        }
        currentSampleRate = sampleRate.coerceAtLeast(8000)
        currentSampleOffset = 0
        onProgress(false, 0L)
    }

    fun togglePlayPause() {
        if (currentPcm.isEmpty()) return
        if (isPlayingFlag) {
            pause()
        } else {
            play()
        }
    }

    fun play() {
        val pcm = currentPcm
        if (pcm.isEmpty()) return
        if (currentSampleOffset >= pcm.size) {
            currentSampleOffset = 0
        }
        if (isPlayingFlag) return

        stopJobOnly()
        isPlayingFlag = true
        val startOffset = currentSampleOffset
        val sr = currentSampleRate
        onProgress(true, samplesToMs(startOffset, sr))

        playJob = scope.launch {
            val minBufBytes = AudioTrack.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT
            ).coerceAtLeast(sr / 2)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBufBytes * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull()

            if (track == null) {
                isPlayingFlag = false
                onProgress(false, samplesToMs(currentSampleOffset, sr))
                return@launch
            }

            audioTrack = track
            val chunkSamples = 2048
            try {
                track.play()
                var offset = startOffset
                while (isActive && isPlayingFlag && offset < pcm.size) {
                    val count = minOf(chunkSamples, pcm.size - offset)
                    val written = track.write(pcm, offset, count, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                    currentSampleOffset = offset
                    onProgress(true, samplesToMs(offset, sr))
                }
                if (offset >= pcm.size && isPlayingFlag) {
                    currentSampleOffset = 0
                    isPlayingFlag = false
                    onProgress(false, 0L)
                }
            } finally {
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.release() }
                if (audioTrack === track) {
                    audioTrack = null
                }
            }
        }
    }

    fun pause() {
        isPlayingFlag = false
        stopJobOnly()
        onProgress(false, samplesToMs(currentSampleOffset, currentSampleRate))
    }

    fun seekToMs(positionMs: Long) {
        val pcm = currentPcm
        if (pcm.isEmpty()) return
        val sr = currentSampleRate
        val targetSample = ((positionMs.coerceAtLeast(0L).toDouble() * sr.toDouble()) / 1000.0)
            .roundToInt()
            .coerceIn(0, pcm.size)
        val wasPlaying = isPlayingFlag
        if (wasPlaying) {
            isPlayingFlag = false
            stopJobOnly()
        }
        currentSampleOffset = targetSample
        if (wasPlaying) {
            play()
        } else {
            onProgress(false, samplesToMs(targetSample, sr))
        }
    }

    fun stop() {
        isPlayingFlag = false
        stopJobOnly()
        currentSampleOffset = 0
        onProgress(false, 0L)
    }

    private fun stopJobOnly() {
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        playJob?.cancel()
        playJob = null
    }

    fun release() {
        stop()
        currentPcm = FloatArray(0)
    }

    private fun samplesToMs(samples: Int, sampleRate: Int): Long {
        if (sampleRate <= 0) return 0L
        return (samples.toLong() * 1000L) / sampleRate.toLong()
    }
}
