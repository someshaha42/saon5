package com.example.features.caption

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure Kotlin 80-bin Slaney log-mel spectrogram extractor matching Hugging Face
 * `WhisperFeatureExtractor` / OpenAI Whisper Small exactly:
 *
 * - Sample rate: 16 kHz mono float32
 * - Chunk length: 30s (480,000 samples, right-padded with zeros)
 * - FFT size: 400 (exact 16×25 mixed-radix DFT — ~10× faster than naive DFT)
 * - Window: periodic Hann (length 400), hop: 160
 * - Center reflect padding (200 samples each side), drops final frame -> `[80, 3000]`
 * - Slaney mel filterbank (80 bins, 0..8000 Hz, area-normalized)
 * - `log10(max(mel, 1e-10))`, dynamic-range clamp `(max - 8.0)`, `(x + 4.0) / 4.0`
 */
object WhisperLogMelExtractor {
    const val SAMPLE_RATE = 16_000
    const val CHUNK_LENGTH_SEC = 30
    const val CHUNK_SAMPLES = SAMPLE_RATE * CHUNK_LENGTH_SEC // 480_000
    const val N_FFT = 400
    const val HOP_LENGTH = 160
    const val N_MELS = 80
    const val MAX_FRAMES = 3000 // CHUNK_SAMPLES / HOP_LENGTH
    const val NUM_BINS = N_FFT / 2 + 1 // 201

    private const val HALF_FFT = N_FFT / 2 // 200
    private const val MIN_POWER = 1e-10
    private const val MAX_LOG_DIFF = 8.0

    // Precomputed periodic Hann window of length 400
    private val hannWindow = DoubleArray(N_FFT) { n ->
        0.5 * (1.0 - cos(2.0 * PI * n.toDouble() / N_FFT.toDouble()))
    }

    // Mixed-radix 400 = 25 * 16 precomputed twiddle tables
    private const val N1 = 16
    private const val N2 = 25
    private val w16Cos = DoubleArray(N1 * N1)
    private val w16Sin = DoubleArray(N1 * N1)
    private val w25Cos = DoubleArray(N2 * N2)
    private val w25Sin = DoubleArray(N2 * N2)
    private val twCos = DoubleArray(N_FFT)
    private val twSin = DoubleArray(N_FFT)

    // Sparse Slaney mel filterbank (80 bins over 201 frequency bins)
    private val melFirstBin = IntArray(N_MELS)
    private val melWeights: Array<FloatArray>

    init {
        for (a in 0 until N1) {
            for (b in 0 until N1) {
                val ang = -2.0 * PI * a * b / N1
                w16Cos[a * N1 + b] = cos(ang)
                w16Sin[a * N1 + b] = sin(ang)
            }
        }
        for (a in 0 until N2) {
            for (b in 0 until N2) {
                val ang = -2.0 * PI * a * b / N2
                w25Cos[a * N2 + b] = cos(ang)
                w25Sin[a * N2 + b] = sin(ang)
            }
        }
        for (i in 0 until N_FFT) {
            val ang = -2.0 * PI * i / N_FFT
            twCos[i] = cos(ang)
            twSin[i] = sin(ang)
        }

        // Slaney mel scale matching OpenAI Whisper / librosa.filters.mel(norm="slaney", htk=False)
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp // 15.0
        val logStep = ln(6.4) / 27.0

        fun hzToMel(f: Double): Double =
            if (f >= minLogHz) minLogMel + ln(f / minLogHz) / logStep else f / fSp

        fun melToHz(m: Double): Double =
            if (m >= minLogMel) minLogHz * Math.exp(logStep * (m - minLogMel)) else fSp * m

        val nPoints = N_MELS + 2
        val melMin = hzToMel(0.0)
        val melMax = hzToMel(SAMPLE_RATE * 0.5)
        val hzPoints = DoubleArray(nPoints) { i ->
            melToHz(melMin + (melMax - melMin) * i.toDouble() / (nPoints - 1).toDouble())
        }
        val fftFreqs = DoubleArray(NUM_BINS) { k ->
            (SAMPLE_RATE * 0.5) * k.toDouble() / (NUM_BINS - 1).toDouble()
        }

        val rows = Array(N_MELS) { FloatArray(0) }
        val tmpRow = DoubleArray(NUM_BINS)
        for (m in 0 until N_MELS) {
            val lo = hzPoints[m]
            val ce = hzPoints[m + 1]
            val hi = hzPoints[m + 2]
            val enorm = 2.0 / (hi - lo)
            var first = NUM_BINS
            var last = -1
            for (k in 0 until NUM_BINS) {
                val f = fftFreqs[k]
                val up = (f - lo) / (ce - lo)
                val down = (hi - f) / (hi - ce)
                val w = max(0.0, min(up, down)) * enorm
                tmpRow[k] = w
                if (w > 0.0) {
                    if (k < first) first = k
                    last = k
                }
            }
            if (last < first) {
                melFirstBin[m] = 0
                rows[m] = FloatArray(0)
            } else {
                melFirstBin[m] = first
                val compact = FloatArray(last - first + 1)
                for (j in compact.indices) compact[j] = tmpRow[first + j].toFloat()
                rows[m] = compact
            }
        }
        melWeights = rows
    }

    /**
     * Computes `[80, 3000]` row-major normalized log-mel features for a slice of up to
     * [chunkSamplesLimit] samples (capped at 30s) starting at [startSample] in [samples].
     * Zero-pads on the right to 30s to match Whisper Small encoder input exactly.
     */
    fun extractChunk(
        samples: FloatArray,
        startSample: Int,
        chunkSamplesLimit: Int = CHUNK_SAMPLES,
        isCancelled: (() -> Boolean)? = null,
        onProgress: ((Float) -> Unit)? = null
    ): FloatArray {
        val effectiveLimit = chunkSamplesLimit.coerceIn(1, CHUNK_SAMPLES)
        val validLen = (samples.size - startSample).coerceIn(0, effectiveLimit)
        val out = FloatArray(N_MELS * MAX_FRAMES)

        // Precompute reflect-padded active audio buffer (only up to validLen + padding for speed!)
        val activeFrames = if (validLen <= 0) 0 else min(MAX_FRAMES, (validLen + HOP_LENGTH - 1) / HOP_LENGTH + 2)
        val silenceLog = log10(MIN_POWER).toFloat()

        // Scratch buffers reused per frame (zero heap churn)
        val frame = DoubleArray(N_FFT)
        val innerRe = DoubleArray(N_FFT)
        val innerIm = DoubleArray(N_FFT)
        val power = DoubleArray(NUM_BINS)

        var maxLog = Double.NEGATIVE_INFINITY
        var lastReport = 0f

        for (t in 0 until MAX_FRAMES) {
            if (t >= activeFrames) {
                for (m in 0 until N_MELS) {
                    out[m * MAX_FRAMES + t] = silenceLog
                }
                if (silenceLog > maxLog) maxLog = silenceLog.toDouble()
                continue
            }

            if ((t and 63) == 0) {
                if (isCancelled?.invoke() == true) {
                    throw AudioPcmDecoder.CancelledException()
                }
                if (activeFrames > 0 && onProgress != null) {
                    val frac = t.toFloat() / activeFrames.toFloat()
                    if (frac - lastReport >= 0.1f) {
                        lastReport = frac
                        onProgress(frac)
                    }
                }
            }

            val baseCenter = t * HOP_LENGTH - HALF_FFT
            for (n in 0 until N_FFT) {
                val p = baseCenter + n
                val s = when {
                    p < 0 -> -p
                    p >= CHUNK_SAMPLES -> 2 * CHUNK_SAMPLES - 2 - p
                    else -> p
                }.coerceIn(0, CHUNK_SAMPLES - 1)
                val v = if (s < validLen) samples[startSample + s].toDouble() else 0.0
                frame[n] = v * hannWindow[n]
            }

            // Mixed-radix 400 = 16 * 25 exact real DFT -> power spectrum [0..200]
            dft400Power(frame, innerRe, innerIm, power)

            for (m in 0 until N_MELS) {
                val first = melFirstBin[m]
                val w = melWeights[m]
                var sum = 0.0
                for (j in w.indices) {
                    sum += w[j].toDouble() * power[first + j]
                }
                val lv = log10(if (sum > MIN_POWER) sum else MIN_POWER)
                if (lv > maxLog) maxLog = lv
                out[m * MAX_FRAMES + t] = lv.toFloat()
            }
        }

        val clampFloor = (maxLog - MAX_LOG_DIFF).toFloat()
        for (i in out.indices) {
            val c = if (out[i] < clampFloor) clampFloor else out[i]
            out[i] = (c + 4.0f) * 0.25f
        }
        onProgress?.invoke(1f)
        return out
    }

    /**
     * Exact 400-point DFT via Cooley-Tukey `N = N1 (16) * N2 (25)` decomposition:
     * x[n] = x[N1 * n2 + n1], computing output bins k = 0..200 directly.
     */
    private fun dft400Power(
        x: DoubleArray,
        innerRe: DoubleArray,
        innerIm: DoubleArray,
        power: DoubleArray
    ) {
        // Step 1: 16 DFTs of length 25 (with twiddle W_400^(n1 * k2))
        for (n1 in 0 until N1) {
            val rowOff = n1 * N2
            for (k2 in 0 until N2) {
                var sRe = 0.0
                var sIm = 0.0
                val wkOff = k2 * N2
                for (n2 in 0 until N2) {
                    val sample = x[n2 * N1 + n1]
                    sRe += sample * w25Cos[wkOff + n2]
                    sIm += sample * w25Sin[wkOff + n2]
                }
                val twIdx = (n1 * k2) % N_FFT
                val tc = twCos[twIdx]
                val ts = twSin[twIdx]
                innerRe[rowOff + k2] = sRe * tc - sIm * ts
                innerIm[rowOff + k2] = sRe * ts + sIm * tc
            }
        }

        // Step 2: 25 DFTs of length 16, only for k = N2 * k1 + k2 <= 200
        for (k in 0 until NUM_BINS) {
            val k1 = k / N2
            val k2 = k % N2
            var sRe = 0.0
            var sIm = 0.0
            val w1Off = k1 * N1
            for (n1 in 0 until N1) {
                val idx = n1 * N2 + k2
                val ir = innerRe[idx]
                val ii = innerIm[idx]
                val wc = w16Cos[w1Off + n1]
                val ws = w16Sin[w1Off + n1]
                sRe += ir * wc - ii * ws
                sIm += ir * ws + ii * wc
            }
            power[k] = sRe * sRe + sIm * sIm
        }
    }
}
