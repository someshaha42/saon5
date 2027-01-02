package com.example.features.caption

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin NeMo `FilterbankFeatures` (`AudioToMelSpectrogramPreprocessor`) extractor
 * matching `sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8`:
 *
 * - Sample rate: 16 kHz mono float32
 * - Pre-emphasis: 0.97 (`y[0] = x[0]`, `y[t] = x[t] - 0.97 * x[t - 1]`)
 * - FFT size: 512 (radix-2 Cooley-Tukey FFT), window length: 400 (25 ms), hop length: 160 (10 ms)
 * - Periodic Hann window of length 400 centered inside 512 (56 zero-pad each side)
 * - Center constant (zero) padding (`256` each side)
 * - Power spectrum (`|X[k]|^2`, 257 bins) -> Slaney 128-bin mel filterbank (0..8000 Hz)
 * - Natural log compression: `ln(mel + 2^-24)`
 * - Per-feature normalization across valid frames using unbiased std (`sqrt(var) + 1e-5`)
 * - Time-axis right zero-padding to a multiple of `16` (`pad_to = 16`), returning `validFrames`
 */
object ParakeetLogMelExtractor {
    const val SAMPLE_RATE = 16_000
    const val N_FFT = 512
    const val WIN_LENGTH = 400
    const val HOP_LENGTH = 160
    const val DEFAULT_N_MELS = 128
    const val PAD_TO = 16
    const val NUM_BINS = N_FFT / 2 + 1 // 257

    private const val HALF_FFT = N_FFT / 2 // 256
    private const val WIN_OFFSET = (N_FFT - WIN_LENGTH) / 2 // 56
    private const val PREEMPH = 0.97
    private const val LOG_ZERO_GUARD = 1.0 / 16_777_216.0 // 2^-24
    private const val NORM_EPS = 1e-5

    data class ExtractionResult(
        val features: FloatArray,
        val nMels: Int,
        val validFrames: Int,
        val paddedFrames: Int
    )

    private class MelBank(
        val firstBin: IntArray,
        val weights: Array<FloatArray>
    )

    private val melBankCache = ConcurrentHashMap<Int, MelBank>()

    // Periodic Hann window of length 400
    private val hannWindow = DoubleArray(WIN_LENGTH) { k ->
        0.5 * (1.0 - cos(2.0 * PI * k.toDouble() / WIN_LENGTH.toDouble()))
    }

    // Precomputed bit-reversal and stage twiddles for 512-point radix-2 FFT
    private val bitRev = IntArray(N_FFT)
    private val stageCos: Array<DoubleArray>
    private val stageSin: Array<DoubleArray>

    init {
        val logN = 9 // 2^9 = 512
        for (i in 0 until N_FFT) {
            var r = 0
            var x = i
            for (b in 0 until logN) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = r
        }

        val cosList = Array(logN) { DoubleArray(0) }
        val sinList = Array(logN) { DoubleArray(0) }
        for (s in 0 until logN) {
            val half = 1 shl s
            val step = half shl 1
            val cArr = DoubleArray(half)
            val sArr = DoubleArray(half)
            for (j in 0 until half) {
                val angle = -2.0 * PI * j.toDouble() / step.toDouble()
                cArr[j] = cos(angle)
                sArr[j] = sin(angle)
            }
            cosList[s] = cArr
            sinList[s] = sArr
        }
        stageCos = cosList
        stageSin = sinList
    }

    /**
     * Extracts `[nMels, paddedFrames]` row-major normalized log-mel features for
     * `samples[startSample until endSample]`.
     */
    fun extract(
        samples: FloatArray,
        startSample: Int = 0,
        endSample: Int = samples.size,
        nMels: Int = DEFAULT_N_MELS,
        isCancelled: (() -> Boolean)? = null,
        onProgress: ((Float) -> Unit)? = null
    ): ExtractionResult {
        val safeStart = startSample.coerceIn(0, samples.size)
        val safeEnd = endSample.coerceIn(safeStart, samples.size)
        val sampleCount = safeEnd - safeStart
        val safeMels = nMels.coerceIn(40, 256)

        if (sampleCount <= 0) {
            val padded = PAD_TO
            return ExtractionResult(
                features = FloatArray(safeMels * padded),
                nMels = safeMels,
                validFrames = 0,
                paddedFrames = padded
            )
        }

        val validFrames = max(1, sampleCount / HOP_LENGTH + 1)
        val paddedFrames = ((validFrames + PAD_TO - 1) / PAD_TO) * PAD_TO
        val out = FloatArray(safeMels * paddedFrames)

        // Pre-emphasis: y[0] = x[0], y[t] = x[t] - 0.97 * x[t - 1]
        val preemph = FloatArray(sampleCount)
        preemph[0] = samples[safeStart]
        for (i in 1 until sampleCount) {
            preemph[i] = (samples[safeStart + i] - PREEMPH * samples[safeStart + i - 1]).toFloat()
        }

        val bank = melBankCache.getOrPut(safeMels) { buildSlaneyMelBank(safeMels) }

        val fftRe = DoubleArray(N_FFT)
        val fftIm = DoubleArray(N_FFT)
        val power = DoubleArray(NUM_BINS)
        val binSums = DoubleArray(safeMels)
        val binSqSums = DoubleArray(safeMels)
        var lastReport = 0f

        for (t in 0 until validFrames) {
            if ((t and 63) == 0) {
                if (isCancelled?.invoke() == true) {
                    throw AudioPcmDecoder.CancelledException()
                }
                if (onProgress != null && validFrames > 0) {
                    val frac = t.toFloat() / validFrames.toFloat()
                    if (frac - lastReport >= 0.12f) {
                        lastReport = frac
                        onProgress(frac)
                    }
                }
            }

            fftRe.fill(0.0)
            fftIm.fill(0.0)

            // Center padding: window spans indices [56 until 456] inside 512-point FFT buffer.
            val frameLeft = t * HOP_LENGTH - HALF_FFT + WIN_OFFSET
            for (k in 0 until WIN_LENGTH) {
                val p = frameLeft + k
                if (p in 0 until sampleCount) {
                    fftRe[WIN_OFFSET + k] = preemph[p].toDouble() * hannWindow[k]
                }
            }

            fft512Power(fftRe, fftIm, power)

            for (m in 0 until safeMels) {
                val first = bank.firstBin[m]
                val w = bank.weights[m]
                var melSum = 0.0
                for (j in w.indices) {
                    melSum += w[j].toDouble() * power[first + j]
                }
                val logVal = ln(melSum + LOG_ZERO_GUARD)
                out[m * paddedFrames + t] = logVal.toFloat()
                binSums[m] += logVal
                binSqSums[m] += logVal * logVal
            }
        }

        // Per-feature normalization across valid frames using unbiased std (N - 1)
        val invCount = 1.0 / validFrames.toDouble()
        val denomVar = max(1, validFrames - 1).toDouble()
        for (m in 0 until safeMels) {
            val mean = binSums[m] * invCount
            val sumSqDiff = max(0.0, binSqSums[m] - binSums[m] * mean)
            val std = sqrt(sumSqDiff / denomVar) + NORM_EPS
            val invStd = 1.0 / std
            val rowOffset = m * paddedFrames
            for (t in 0 until validFrames) {
                out[rowOffset + t] = ((out[rowOffset + t].toDouble() - mean) * invStd).toFloat()
            }
        }

        onProgress?.invoke(1f)
        return ExtractionResult(
            features = out,
            nMels = safeMels,
            validFrames = validFrames,
            paddedFrames = paddedFrames
        )
    }

    private fun fft512Power(re: DoubleArray, im: DoubleArray, power: DoubleArray) {
        for (i in 0 until N_FFT) {
            val j = bitRev[i]
            if (i < j) {
                val tmpRe = re[i]
                re[i] = re[j]
                re[j] = tmpRe
            }
        }

        for (s in stageCos.indices) {
            val half = 1 shl s
            val step = half shl 1
            val cArr = stageCos[s]
            val sArr = stageSin[s]
            var k = 0
            while (k < N_FFT) {
                for (j in 0 until half) {
                    val idx1 = k + j
                    val idx2 = idx1 + half
                    val c = cArr[j]
                    val si = sArr[j]
                    val tRe = re[idx2] * c - im[idx2] * si
                    val tIm = re[idx2] * si + im[idx2] * c
                    re[idx2] = re[idx1] - tRe
                    im[idx2] = im[idx1] - tIm
                    re[idx1] += tRe
                    im[idx1] += tIm
                }
                k += step
            }
        }

        for (k in 0 until NUM_BINS) {
            val r = re[k]
            val i = im[k]
            power[k] = r * r + i * i
        }
    }

    private fun buildSlaneyMelBank(nMels: Int): MelBank {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0

        fun hzToMel(f: Double): Double =
            if (f >= minLogHz) minLogMel + ln(f / minLogHz) / logStep else f / fSp

        fun melToHz(m: Double): Double =
            if (m >= minLogMel) minLogHz * Math.exp(logStep * (m - minLogMel)) else fSp * m

        val nPoints = nMels + 2
        val melMin = hzToMel(0.0)
        val melMax = hzToMel(SAMPLE_RATE * 0.5)
        val hzPoints = DoubleArray(nPoints) { i ->
            melToHz(melMin + (melMax - melMin) * i.toDouble() / (nPoints - 1).toDouble())
        }
        val fftFreqs = DoubleArray(NUM_BINS) { k ->
            (SAMPLE_RATE * 0.5) * k.toDouble() / (NUM_BINS - 1).toDouble()
        }

        val firstBin = IntArray(nMels)
        val rows = Array(nMels) { FloatArray(0) }
        val tmpRow = DoubleArray(NUM_BINS)

        for (m in 0 until nMels) {
            val lo = hzPoints[m]
            val ce = hzPoints[m + 1]
            val hi = hzPoints[m + 2]
            val span = hi - lo
            val enorm = if (span > 0.0) 2.0 / span else 0.0
            var first = NUM_BINS
            var last = -1
            for (k in 0 until NUM_BINS) {
                val f = fftFreqs[k]
                val up = if (ce > lo) (f - lo) / (ce - lo) else 0.0
                val down = if (hi > ce) (hi - f) / (hi - ce) else 0.0
                val w = max(0.0, min(up, down)) * enorm
                tmpRow[k] = w
                if (w > 0.0) {
                    if (k < first) first = k
                    last = k
                }
            }
            if (last < first) {
                firstBin[m] = 0
                rows[m] = FloatArray(0)
            } else {
                firstBin[m] = first
                val compact = FloatArray(last - first + 1)
                for (j in compact.indices) compact[j] = tmpRow[first + j].toFloat()
                rows[m] = compact
            }
        }
        return MelBank(firstBin = firstBin, weights = rows)
    }
}
