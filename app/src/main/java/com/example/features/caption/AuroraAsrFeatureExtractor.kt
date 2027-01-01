package com.example.features.caption

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin 80-bin log-mel spectrogram extractor reproducing AuroraASR-1M's official
 * `feature_extraction_auroraasr.py` specification exactly:
 *
 * - Sample rate: 16 kHz mono float32
 * - FFT size: 512, window length: 400 (periodic Hann), hop length: 160
 * - Centered reflect padding (pad = 256 on both sides)
 * - HTK mel scale: 80 bins from 20 Hz to 8000 Hz (nearest-bin snap if filter sum == 0)
 * - Power spectrum (re^2 + im^2), natural log(x + 1e-10)
 * - Per-utterance mean/std normalization per mel bin with Bessel correction (ddof = 1) and eps = 1e-5
 *
 * Optimized with precomputed twiddle/filterbank tables and reusable per-call scratch buffers.
 */
object AuroraAsrFeatureExtractor {
    const val SAMPLE_RATE = 16_000
    const val N_MELS = 80
    const val N_FFT = 512
    const val WIN_LENGTH = 400
    const val HOP_LENGTH = 160
    const val F_MIN = 20.0
    const val F_MAX = 8000.0
    const val NUM_BINS = N_FFT / 2 + 1 // 257
    const val MIN_SAMPLES = NUM_BINS // 257 (matches official reference check)

    private const val HALF_FFT = N_FFT / 2 // 256
    private const val WIN_OFFSET = (N_FFT - WIN_LENGTH) / 2 // 56
    private const val LOG_EPS = 1e-10
    private const val STD_EPS = 1e-5

    class LogMelFeatures(
        val data: FloatArray,
        val numFrames: Int,
        val numMels: Int = N_MELS
    )

    // Precomputed periodic Hann window matching PyTorch `torch.hann_window(400)` (periodic=True)
    private val hannWindow: FloatArray = FloatArray(WIN_LENGTH) { n ->
        (0.5 * (1.0 - cos(2.0 * PI * n / WIN_LENGTH))).toFloat()
    }

    // Sparse HTK mel filterbank representation for fast inner loop without zero multiplications
    private val melFirstBin = IntArray(N_MELS)
    private val melLastBin = IntArray(N_MELS)
    private val melWeights: Array<FloatArray>

    // Precomputed radix-2 FFT bit-reversal table and twiddle factors for N = 512
    private val bitRev = IntArray(N_FFT)
    private val cosTable = DoubleArray(N_FFT / 2)
    private val sinTable = DoubleArray(N_FFT / 2)

    init {
        // 1. Build HTK mel filterbank matching `feature_extraction_auroraasr.py`
        fun hzToMel(f: Double): Double = 2595.0 * log10(1.0 + f / 700.0)
        fun melToHz(m: Double): Double = 700.0 * (10.0.pow(m / 2595.0) - 1.0)

        val melMin = hzToMel(F_MIN)
        val melMax = hzToMel(F_MAX)
        val nPoints = N_MELS + 2
        val hzPoints = DoubleArray(nPoints) { i ->
            val m = melMin + (melMax - melMin) * i.toDouble() / (nPoints - 1).toDouble()
            melToHz(m)
        }
        val freqs = DoubleArray(NUM_BINS) { k ->
            (SAMPLE_RATE.toDouble() * 0.5) * k.toDouble() / (NUM_BINS - 1).toDouble()
        }

        val weightsArray = Array(N_MELS) { FloatArray(0) }
        val row = FloatArray(NUM_BINS)
        for (m in 0 until N_MELS) {
            val lo = hzPoints[m]
            val ce = hzPoints[m + 1]
            val hi = hzPoints[m + 2]
            var sum = 0.0
            for (k in 0 until NUM_BINS) {
                val f = freqs[k]
                val up = (f - lo) / (ce - lo)
                val down = (hi - f) / (hi - ce)
                val w = max(0.0, min(up, down))
                row[k] = w.toFloat()
                sum += w
            }
            if (sum == 0.0) {
                var bestIdx = 0
                var bestDist = Double.MAX_VALUE
                for (k in 0 until NUM_BINS) {
                    val d = abs(freqs[k] - ce)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = k
                    }
                }
                row[bestIdx] = 1.0f
            }
            var first = 0
            while (first < NUM_BINS && row[first] == 0f) first++
            var last = NUM_BINS - 1
            while (last > first && row[last] == 0f) last--
            melFirstBin[m] = first
            melLastBin[m] = last
            val compact = FloatArray(last - first + 1)
            for (i in compact.indices) compact[i] = row[first + i]
            weightsArray[m] = compact
        }
        melWeights = weightsArray

        // 2. Build bit-reversal table for N_FFT = 512 (9 bits)
        var bits = 0
        var tmp = N_FFT
        while (tmp > 1) {
            bits++
            tmp = tmp ushr 1
        }
        for (i in 0 until N_FFT) {
            var x = i
            var rev = 0
            for (b in 0 until bits) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = rev
        }

        // 3. Build FFT twiddle factors: exp(-2*pi*i*k/N)
        for (k in 0 until N_FFT / 2) {
            val angle = -2.0 * PI * k.toDouble() / N_FFT.toDouble()
            cosTable[k] = cos(angle)
            sinTable[k] = sin(angle)
        }
    }

    /**
     * Extracts per-utterance normalized 80-bin log-mel spectrogram in `[numFrames, 80]` row-major order.
     */
    fun extract(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset): LogMelFeatures {
        require(offset >= 0 && length >= 0 && offset + length <= samples.size) {
            "Invalid sample slice: offset=$offset length=$length size=${samples.size}"
        }
        require(length >= MIN_SAMPLES) {
            "Audio too short ($length samples); need at least $MIN_SAMPLES samples."
        }

        // Centered reflect padding matches torch.stft(..., center=True, pad_mode="reflect")
        val paddedLen = length + N_FFT
        val numFrames = 1 + (paddedLen - N_FFT) / HOP_LENGTH // = 1 + length / HOP_LENGTH

        val out = FloatArray(numFrames * N_MELS)
        val re = DoubleArray(N_FFT)
        val im = DoubleArray(N_FFT)
        val power = DoubleArray(NUM_BINS)
        val win = hannWindow

        for (t in 0 until numFrames) {
            val frameStart = t * HOP_LENGTH // index into virtually reflect-padded buffer

            // Zero-initialize full 512 FFT buffer
            re.fill(0.0)
            im.fill(0.0)

            // Place 400 windowed samples centered at WIN_OFFSET..WIN_OFFSET+WIN_LENGTH-1
            for (n in 0 until WIN_LENGTH) {
                val pIdx = frameStart + WIN_OFFSET + n
                val sIdx = reflectIndex(pIdx - HALF_FFT, length)
                re[WIN_OFFSET + n] = samples[offset + sIdx].toDouble() * win[n].toDouble()
            }

            fft512InPlace(re, im)

            for (k in 0 until NUM_BINS) {
                val r = re[k]
                val ii = im[k]
                power[k] = r * r + ii * ii
            }

            val rowOffset = t * N_MELS
            for (m in 0 until N_MELS) {
                val first = melFirstBin[m]
                val w = melWeights[m]
                var sum = 0.0
                for (j in w.indices) {
                    sum += w[j].toDouble() * power[first + j]
                }
                out[rowOffset + m] = ln(sum + LOG_EPS).toFloat()
            }
        }

        // Per-utterance mean/std normalization per mel bin (PyTorch std uses ddof=1)
        if (numFrames > 1) {
            val invT = 1.0 / numFrames.toDouble()
            val invTm1 = 1.0 / (numFrames - 1).toDouble()
            for (m in 0 until N_MELS) {
                var sum = 0.0
                var idx = m
                for (t in 0 until numFrames) {
                    sum += out[idx].toDouble()
                    idx += N_MELS
                }
                val mean = sum * invT

                var varSum = 0.0
                idx = m
                for (t in 0 until numFrames) {
                    val d = out[idx].toDouble() - mean
                    varSum += d * d
                    idx += N_MELS
                }
                val invStd = 1.0 / (sqrt(varSum * invTm1) + STD_EPS)

                idx = m
                for (t in 0 until numFrames) {
                    out[idx] = ((out[idx].toDouble() - mean) * invStd).toFloat()
                    idx += N_MELS
                }
            }
        } else {
            out.fill(0f)
        }

        return LogMelFeatures(data = out, numFrames = numFrames, numMels = N_MELS)
    }

    /**
     * Exact reflect padding index mapping without duplicating the boundary sample:
     * matches PyTorch `pad_mode="reflect"` for `pad = 256` and `length >= 257`.
     */
    private fun reflectIndex(idx: Int, length: Int): Int {
        var i = idx
        if (i < 0) {
            i = -i
        } else if (i >= length) {
            i = 2 * length - 2 - i
        }
        return i.coerceIn(0, length - 1)
    }

    private fun fft512InPlace(re: DoubleArray, im: DoubleArray) {
        // Bit-reversal permutation
        for (i in 0 until N_FFT) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        // Iterative radix-2 butterflies
        var size = 2
        while (size <= N_FFT) {
            val half = size ushr 1
            val step = N_FFT / size
            var start = 0
            while (start < N_FFT) {
                var twIdx = 0
                for (k in 0 until half) {
                    val wr = cosTable[twIdx]
                    val wi = sinTable[twIdx]
                    val even = start + k
                    val odd = even + half
                    val tr = wr * re[odd] - wi * im[odd]
                    val ti = wr * im[odd] + wi * re[odd]
                    re[odd] = re[even] - tr
                    im[odd] = im[even] - ti
                    re[even] += tr
                    im[even] += ti
                    twIdx += step
                }
                start += size
            }
            size = size shl 1
        }
    }
}
