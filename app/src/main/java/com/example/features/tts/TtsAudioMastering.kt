package com.example.features.tts

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * On-device speech waveform conditioning, pitch-preserving WSOLA time-scaling,
 * and multi-pass mastering pipeline (`1x Fast`, `3x Clear`, `5x Studio`).
 */
object TtsAudioMastering {

    data class MasteredAudio(
        val pcmFloat: FloatArray,
        val sampleRate: Int
    )

    /**
     * Removes excessive leading/trailing near-silence produced unpredictably by TTS decoders
     * and applies a smooth 6 ms cosine fade-in / fade-out so joined chunks never click.
     */
    fun trimBoundarySilence(
        pcm: FloatArray,
        sampleRate: Int,
        padMs: Int = 24
    ): FloatArray {
        if (pcm.isEmpty()) return pcm
        val threshold = 0.0045f
        var firstVoice = -1
        var lastVoice = -1
        for (i in pcm.indices) {
            if (abs(pcm[i]) > threshold) {
                firstVoice = i
                break
            }
        }
        if (firstVoice < 0) return FloatArray(0)
        for (i in pcm.lastIndex downTo firstVoice) {
            if (abs(pcm[i]) > threshold) {
                lastVoice = i
                break
            }
        }

        val padSamples = ((sampleRate * padMs) / 1000.0).roundToInt().coerceAtLeast(0)
        val start = (firstVoice - padSamples).coerceAtLeast(0)
        val end = (lastVoice + padSamples + 1).coerceAtMost(pcm.size)
        val out = pcm.copyOfRange(start, end)

        val fadeSamples = minOf(((sampleRate * 6) / 1000.0).roundToInt(), out.size / 4)
        for (i in 0 until fadeSamples) {
            val g = 0.5f * (1f - cos(PI.toFloat() * (i + 1) / fadeSamples.toFloat()))
            out[i] *= g
            out[out.lastIndex - i] *= g
        }
        return out
    }

    /**
     * Pitch-preserving Waveform Similarity Overlap-Add (WSOLA) time-scaler.
     * Supports rates > 1.0 (faster speech without chipmunk pitch) and < 1.0 (crisp slow-down).
     */
    fun timeScaleWsola(
        input: FloatArray,
        rate: Float,
        sampleRate: Int
    ): FloatArray {
        if (input.isEmpty() || abs(rate - 1.0f) < 0.025f) return input
        val winSize = if (sampleRate >= 40_000) 2048 else 1024
        if (input.size <= winSize + 64) return input

        val hopOut = winSize / 2
        val hopInNominal = (hopOut * rate).coerceAtLeast(1f)
        val searchRadius = winSize / 4
        val overlapLen = hopOut

        // Exact COLA Hann window: w[i] + w[i + winSize/2] == 1.0f
        val hann = FloatArray(winSize) { i ->
            0.5f * (1f - cos(2f * PI.toFloat() * i / winSize.toFloat()))
        }

        val estimatedOut = ((input.size / rate) + winSize).roundToInt().coerceAtLeast(winSize)
        val out = FloatArray(estimatedOut)

        // Copy first half-frame directly with windowing
        var outPos = 0
        var lastAnalysisEnd = hopOut
        for (i in 0 until winSize) {
            if (i < input.size && i < out.size) {
                out[i] += input[i] * hann[i]
            }
        }
        outPos += hopOut

        var frameIdx = 1
        while (true) {
            val nominalPos = (frameIdx * hopInNominal).roundToInt()
            if (nominalPos + winSize > input.size) break
            if (outPos + winSize > out.size) break

            // Find best matching segment near nominalPos to match tail after previous analysis frame
            val searchStart = max(0, nominalPos - searchRadius)
            val searchEnd = min(input.size - winSize, nominalPos + searchRadius)
            var bestPos = nominalPos.coerceIn(0, input.size - winSize)

            if (lastAnalysisEnd + overlapLen <= input.size && searchStart <= searchEnd) {
                var bestCorr = Float.NEGATIVE_INFINITY
                var candidate = searchStart
                while (candidate <= searchEnd) {
                    var num = 0f
                    var normA = 1e-6f
                    var normB = 1e-6f
                    var k = 0
                    while (k < overlapLen) {
                        val a = input[lastAnalysisEnd + k]
                        val b = input[candidate + k]
                        num += a * b
                        normA += a * a
                        normB += b * b
                        k += 2
                    }
                    val corr = num / sqrt(normA * normB)
                    if (corr > bestCorr) {
                        bestCorr = corr
                        bestPos = candidate
                    }
                    candidate += 2
                }
            }

            for (i in 0 until winSize) {
                out[outPos + i] += input[bestPos + i] * hann[i]
            }

            lastAnalysisEnd = (bestPos + hopOut).coerceAtMost(input.size - overlapLen)
            outPos += hopOut
            frameIdx++
        }

        val finalLen = (outPos + hopOut).coerceIn(1, out.size)
        val result = out.copyOf(finalLen)

        // Smooth short tail fade to zero
        val tailFade = minOf(128, result.size / 6)
        for (i in 0 until tailFade) {
            val g = i.toFloat() / tailFade.toFloat()
            result[result.lastIndex - i] *= g
        }
        return result
    }

    /**
     * Multi-pass audio mastering matching the selected [TtsQualityMode].
     */
    fun masterAudio(
        rawPcm: FloatArray,
        inputSampleRate: Int,
        qualityMode: TtsQualityMode,
        onProgress: (Int, String) -> Unit
    ): MasteredAudio {
        if (rawPcm.isEmpty()) return MasteredAudio(rawPcm, inputSampleRate)
        val buf = rawPcm.copyOf()

        return when (qualityMode) {
            TtsQualityMode.FAST_1X -> {
                onProgress(97, "Mastering Pass 1/1 (Fast)…")
                removeDcOffset(buf)
                softPeakLimit(buf, targetPeak = 0.92f)
                MasteredAudio(buf, inputSampleRate)
            }

            TtsQualityMode.CLEAR_3X -> {
                onProgress(94, "Mastering Pass 1/3 (Rumble filter)…")
                applyHighPass70Hz(buf, inputSampleRate)

                onProgress(96, "Mastering Pass 2/3 (Clarity EQ)…")
                applyVocalClarityEq(buf, inputSampleRate, warmLowDb = 0.4f, presenceDb = 1.7f, highTameDb = -1.8f)

                onProgress(98, "Mastering Pass 3/3 (RMS leveling)…")
                applyGentleVoiceCompressor(buf, inputSampleRate, targetRms = 0.16f)
                softPeakLimit(buf, targetPeak = 0.93f)
                MasteredAudio(buf, inputSampleRate)
            }

            TtsQualityMode.STUDIO_5X -> {
                onProgress(91, "Mastering Pass 1/5 (Clean low-end)…")
                applyHighPass70Hz(buf, inputSampleRate)

                onProgress(93, "Mastering Pass 2/5 (Silence gate)…")
                applySoftNoiseGate(buf, inputSampleRate)

                onProgress(95, "Mastering Pass 3/5 (Studio EQ)…")
                applyVocalClarityEq(buf, inputSampleRate, warmLowDb = 1.0f, presenceDb = 2.0f, highTameDb = -2.2f)

                onProgress(97, "Mastering Pass 4/5 (Dynamic leveling)…")
                applyGentleVoiceCompressor(buf, inputSampleRate, targetRms = 0.175f)

                onProgress(99, "Mastering Pass 5/5 (48 kHz Sinc HD)…")
                val upsampled = upsample2xLanczos3(buf)
                softPeakLimit(upsampled, targetPeak = 0.94f)
                MasteredAudio(upsampled, inputSampleRate * 2)
            }
        }
    }

    private fun removeDcOffset(buf: FloatArray) {
        var mean = 0.0
        for (s in buf) mean += s
        val offset = (mean / buf.size).toFloat()
        if (abs(offset) > 1e-5f) {
            for (i in buf.indices) buf[i] -= offset
        }
    }

    private fun applyHighPass70Hz(buf: FloatArray, sampleRate: Int) {
        val omega = 2.0 * PI * 70.0 / sampleRate.toDouble()
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * 0.7071)
        val b0 = (1.0 + cosW) / 2.0
        val b1 = -(1.0 + cosW)
        val b2 = (1.0 + cosW) / 2.0
        val a0 = 1.0 + alpha
        val a1 = -2.0 * cosW
        val a2 = 1.0 - alpha
        applyBiquadInPlace(buf, b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    private fun applyVocalClarityEq(
        buf: FloatArray,
        sampleRate: Int,
        warmLowDb: Float,
        presenceDb: Float,
        highTameDb: Float
    ) {
        if (abs(warmLowDb) > 0.05f) {
            applyPeakingEq(buf, sampleRate, freqHz = 210.0, q = 0.9, gainDb = warmLowDb.toDouble())
        }
        if (abs(presenceDb) > 0.05f) {
            applyPeakingEq(buf, sampleRate, freqHz = 3100.0, q = 1.15, gainDb = presenceDb.toDouble())
        }
        if (abs(highTameDb) > 0.05f) {
            applyHighShelfEq(buf, sampleRate, freqHz = 7800.0, gainDb = highTameDb.toDouble())
        }
    }

    private fun applyPeakingEq(
        buf: FloatArray,
        sampleRate: Int,
        freqHz: Double,
        q: Double,
        gainDb: Double
    ) {
        val a = Math.pow(10.0, gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRate.toDouble()
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)

        val b0 = 1.0 + alpha * a
        val b1 = -2.0 * cosW
        val b2 = 1.0 - alpha * a
        val a0 = 1.0 + alpha / a
        val a1 = -2.0 * cosW
        val a2 = 1.0 - alpha / a
        applyBiquadInPlace(buf, b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    private fun applyHighShelfEq(
        buf: FloatArray,
        sampleRate: Int,
        freqHz: Double,
        gainDb: Double
    ) {
        val a = Math.pow(10.0, gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRate.toDouble()
        val sinW = sin(omega)
        val cosW = cos(omega)
        val sqrtA = sqrt(a)
        val alpha = sinW / 2.0 * sqrt((a + 1.0 / a) * (1.0 / 0.7071 - 1.0) + 2.0)

        val b0 = a * ((a + 1.0) + (a - 1.0) * cosW + 2.0 * sqrtA * alpha)
        val b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW)
        val b2 = a * ((a + 1.0) + (a - 1.0) * cosW - 2.0 * sqrtA * alpha)
        val a0 = (a + 1.0) - (a - 1.0) * cosW + 2.0 * sqrtA * alpha
        val a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW)
        val a2 = (a + 1.0) - (a - 1.0) * cosW - 2.0 * sqrtA * alpha
        applyBiquadInPlace(buf, b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    private fun applyBiquadInPlace(
        buf: FloatArray,
        b0: Double,
        b1: Double,
        b2: Double,
        a1: Double,
        a2: Double
    ) {
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        for (i in buf.indices) {
            val x0 = buf[i].toDouble()
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
            buf[i] = y0.toFloat()
        }
    }

    private fun applySoftNoiseGate(buf: FloatArray, sampleRate: Int) {
        val threshold = 0.0055f // ~ -45 dB floor
        var env = 0f
        val attackCoeff = (1.0 - Math.exp(-1.0 / (0.004 * sampleRate))).toFloat()
        val releaseCoeff = (1.0 - Math.exp(-1.0 / (0.045 * sampleRate))).toFloat()
        for (i in buf.indices) {
            val mag = abs(buf[i])
            env += if (mag > env) attackCoeff * (mag - env) else releaseCoeff * (mag - env)
            val gain = if (env >= threshold) {
                1.0f
            } else {
                val ratio = (env / threshold).coerceIn(0f, 1f)
                0.15f + 0.85f * ratio * ratio
            }
            buf[i] *= gain
        }
    }

    private fun applyGentleVoiceCompressor(
        buf: FloatArray,
        sampleRate: Int,
        targetRms: Float
    ) {
        // Measure speech RMS (ignoring silence)
        var sumSq = 0.0
        var voicedCount = 0
        for (s in buf) {
            if (abs(s) > 0.01f) {
                sumSq += s * s
                voicedCount++
            }
        }
        if (voicedCount > 64) {
            val currentRms = sqrt(sumSq / voicedCount).toFloat().coerceAtLeast(1e-4f)
            val makeup = (targetRms / currentRms).coerceIn(0.65f, 2.4f)
            for (i in buf.indices) {
                buf[i] *= makeup
            }
        }

        // Smooth envelope compressor above 0.52 threshold (2.2:1 soft knee)
        val thresh = 0.52f
        var env = 0f
        val attack = (1.0 - Math.exp(-1.0 / (0.006 * sampleRate))).toFloat()
        val release = (1.0 - Math.exp(-1.0 / (0.080 * sampleRate))).toFloat()
        for (i in buf.indices) {
            val mag = abs(buf[i])
            env += if (mag > env) attack * (mag - env) else release * (mag - env)
            if (env > thresh) {
                val over = env - thresh
                val compressed = thresh + over / 2.2f
                val g = compressed / env
                buf[i] *= g
            }
        }
    }

    private fun softPeakLimit(buf: FloatArray, targetPeak: Float) {
        var maxAbs = 0f
        for (s in buf) {
            val a = abs(s)
            if (a > maxAbs) maxAbs = a
        }
        if (maxAbs <= 1e-6f) return

        if (maxAbs > targetPeak) {
            val scale = targetPeak / maxAbs
            if (scale < 0.78f) {
                // Soft saturation on transient spikes preserves average loudness
                for (i in buf.indices) {
                    val v = buf[i]
                    buf[i] = if (abs(v) > targetPeak * 0.85f) {
                        (tanh(v.toDouble() / targetPeak) * targetPeak).toFloat()
                    } else {
                        v
                    }
                }
            } else {
                for (i in buf.indices) {
                    buf[i] *= scale
                }
            }
        } else if (maxAbs < 0.55f) {
            val boost = (0.86f / maxAbs).coerceAtMost(2.0f)
            for (i in buf.indices) {
                buf[i] *= boost
            }
        }
    }

    /**
     * Exact Lanczos-3 windowed-sinc 2x upsampler (24 kHz -> 48 kHz).
     * Even samples pass directly (zero phase distortion); odd samples interpolate across 6 taps.
     */
    private fun upsample2xLanczos3(input: FloatArray): FloatArray {
        val n = input.size
        val out = FloatArray(n * 2)
        val taps = intArrayOf(-2, -1, 0, 1, 2, 3)
        val weights = FloatArray(taps.size)
        var wSum = 0.0
        for (idx in taps.indices) {
            val x = 0.5 - taps[idx]
            val w = lanczos3(x)
            weights[idx] = w.toFloat()
            wSum += w
        }
        val norm = (1.0 / wSum).toFloat()
        for (idx in weights.indices) {
            weights[idx] *= norm
        }

        val last = n - 1
        for (i in 0 until n) {
            out[2 * i] = input[i]
            var acc = 0f
            for (t in taps.indices) {
                val srcIdx = (i + taps[t]).coerceIn(0, last)
                acc += input[srcIdx] * weights[t]
            }
            out[2 * i + 1] = acc
        }
        return out
    }

    private fun lanczos3(x: Double): Double {
        if (abs(x) < 1e-9) return 1.0
        if (abs(x) >= 3.0) return 0.0
        val px = PI * x
        val px3 = px / 3.0
        return (sin(px) / px) * (sin(px3) / px3)
    }
}
