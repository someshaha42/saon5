package com.example.features.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin signal processing pipeline matching `libDF` / DeepFilterNet3:
 * - Vorbis analysis/synthesis window (`fft_size=960`, `hop=480`)
 * - Fast mixed-radix FFT (`960 = 64 × 15`) with exact `libDF` normalization (`wnorm = 1/960`)
 * - Exact `libDF` ERB filterbank (`32` bands covering `481` linear frequency bins)
 * - Exponential running mean normalization for ERB dB features (`feat_erb`)
 * - Exponential running unit-magnitude normalization for complex features (`feat_spec`)
 * - ERB mask interpolation & application across all frequency bins
 * - Complex multi-frame Deep Filtering (`df_order=5`, `df_lookahead=2`) for bins `0..95`
 * - Exact overlap-add ISTFT reconstruction preserving original timing and amplitude
 */
class DeepFilterNet3Dsp(val config: DeepFilterNet3Config = DeepFilterNet3Config()) {

    val fftSize: Int = config.fftSize
    val hopSize: Int = config.hopSize
    val freqBins: Int = config.freqBins
    val nbErb: Int = config.nbErb
    val nbDf: Int = config.nbDf

    /** `libDF` exact Vorbis window: `sin(pi/2 * sin^2(pi * (n + 0.5) / N))`. */
    val window: FloatArray = createVorbisWindow(fftSize)

    /** `libDF` STFT scaling factor: `1 / (fft_size^2 / (2 * hop_size))` (`1/960` for 960/480). */
    val wnorm: Float = 1.0f / ((fftSize.toFloat() * fftSize.toFloat()) / (2.0f * hopSize.toFloat()))

    /** Exact `libDF` ERB filterbank bin widths (sum == [freqBins]). */
    val erbWidths: IntArray = buildErbFilterbank(
        sampleRate = config.sampleRate,
        fftSize = config.fftSize,
        nbBands = config.nbErb,
        minNbFreqs = config.minNbErbFreqs
    )

    /** Exponential smoothing coefficient `alpha = exp(-hop / (sr * norm_tau))`. */
    val normAlpha: Float = exp(
        -hopSize.toDouble() / (config.sampleRate.toDouble() * config.normTau.toDouble().coerceAtLeast(1e-6))
    ).toFloat()

    private val fft = MixedRadixFft960(fftSize)

    class StftResult(
        val numFrames: Int,
        val freqBins: Int,
        /** Flattened `[numFrames * freqBins]` real parts in `libDF` scale. */
        val real: FloatArray,
        /** Flattened `[numFrames * freqBins]` imaginary parts in `libDF` scale. */
        val imag: FloatArray
    )

    class FeatureSet(
        val numFrames: Int,
        /** Flattened `[numFrames, nbErb]` ERB mean-normalized features. */
        val featErb: FloatArray,
        /** Flattened `[numFrames, nbDf]` real parts of unit-normalized complex features. */
        val featSpecRe: FloatArray,
        /** Flattened `[numFrames, nbDf]` imag parts of unit-normalized complex features. */
        val featSpecIm: FloatArray
    )

    /**
     * Computes `libDF`-aligned STFT frames using zero-initialized `analysis_mem` of length
     * `fftSize - hopSize` (1 hop = 480 samples) so synthesis aligns cleanly with sample `0`.
     */
    fun analyze(monoPcm: FloatArray): StftResult {
        val totalSamples = monoPcm.size
        val numFrames = ((totalSamples + hopSize - 1) / hopSize).coerceAtLeast(1)
        val outRe = FloatArray(numFrames * freqBins)
        val outIm = FloatArray(numFrames * freqBins)

        val memSize = fftSize - hopSize
        val frameBuf = FloatArray(fftSize)
        val specRe = FloatArray(fftSize)
        val specIm = FloatArray(fftSize)

        for (t in 0 until numFrames) {
            val baseSample = t * hopSize
            // analysis_mem holds previous `memSize` samples; new hop occupies `[memSize..fftSize)`
            for (i in 0 until fftSize) {
                val srcIdx = baseSample + i - memSize
                val s = if (srcIdx in 0 until totalSamples) monoPcm[srcIdx] else 0f
                frameBuf[i] = s * window[i]
            }
            fft.forwardReal(frameBuf, specRe, specIm)
            val frameOffset = t * freqBins
            for (f in 0 until freqBins) {
                outRe[frameOffset + f] = specRe[f] * wnorm
                outIm[frameOffset + f] = specIm[f] * wnorm
            }
        }
        return StftResult(numFrames, freqBins, outRe, outIm)
    }

    /**
     * Computes continuous `feat_erb` and `feat_spec` across the entire STFT so the
     * exponential running normalization states have zero chunk-boundary discontinuities.
     */
    fun extractFeatures(stft: StftResult): FeatureSet {
        val numFrames = stft.numFrames
        val featErb = FloatArray(numFrames * nbErb)
        val featSpecRe = FloatArray(numFrames * nbDf)
        val featSpecIm = FloatArray(numFrames * nbDf)

        val meanState = FloatArray(nbErb)
        val meanStep = (MEAN_NORM_INIT_END - MEAN_NORM_INIT_START) / (nbErb - 1).coerceAtLeast(1)
        for (b in 0 until nbErb) {
            meanState[b] = MEAN_NORM_INIT_START + b * meanStep
        }

        val unitState = FloatArray(nbDf)
        val unitStep = (UNIT_NORM_INIT_END - UNIT_NORM_INIT_START) / (nbDf - 1).coerceAtLeast(1)
        for (k in 0 until nbDf) {
            unitState[k] = UNIT_NORM_INIT_START + k * unitStep
        }

        val oneMinusAlpha = 1f - normAlpha
        val re = stft.real
        val im = stft.imag

        for (t in 0 until numFrames) {
            val specOff = t * freqBins
            val erbOff = t * nbErb
            val dfOff = t * nbDf

            // ERB band power -> dB -> exponential mean normalization
            var binCursor = 0
            for (b in 0 until nbErb) {
                val width = erbWidths[b]
                var sumPower = 0f
                for (j in 0 until width) {
                    val idx = specOff + binCursor + j
                    val r = re[idx]
                    val m = im[idx]
                    sumPower += r * r + m * m
                }
                val meanPower = sumPower / width.toFloat()
                val erbDb = (10.0 * log10((meanPower + 1e-10f).toDouble())).toFloat()
                val newState = erbDb * oneMinusAlpha + meanState[b] * normAlpha
                meanState[b] = newState
                featErb[erbOff + b] = (erbDb - newState) / 40.0f
                binCursor += width
            }

            // Complex DF bins (0..nbDf-1) -> exponential unit magnitude normalization
            for (k in 0 until nbDf) {
                val idx = specOff + k
                val r = re[idx]
                val m = im[idx]
                val mag = sqrt(r * r + m * m)
                val newState = mag * oneMinusAlpha + unitState[k] * normAlpha
                unitState[k] = newState
                val denom = sqrt(newState.coerceAtLeast(1e-12f))
                featSpecRe[dfOff + k] = r / denom
                featSpecIm[dfOff + k] = m / denom
            }
        }
        return FeatureSet(numFrames, featErb, featSpecRe, featSpecIm)
    }

    /**
     * Applies the ERB mask to frequency bins `[nbDf..freqBins)` and applies the complex
     * Deep Filter (`df_order` taps with `df_lookahead` centering) to bins `[0..nbDf)`.
     *
     * Matches `DeepFilterNet3.forward`:
     * - `spec_m = mask(spec, m)`
     * - `spec_e[..., :nb_df] = df(spec, coefs)`
     * - `spec_e[..., nb_df:] = spec_m[..., nb_df:]`
     */
    fun applyErbMaskAndDeepFilterForFrame(
        origStft: StftResult,
        frameIndex: Int,
        erbMask: FloatArray,
        erbMaskOffset: Int,
        dfCoefs: FloatArray,
        dfCoefsOffset: Int,
        outRe: FloatArray,
        outIm: FloatArray
    ) {
        val dfOrder = config.dfOrder
        val lookahead = config.dfLookahead
        val leftPad = dfOrder - 1 - lookahead
        val numFrames = origStft.numFrames
        val origRe = origStft.real
        val origIm = origStft.imag
        val dstOff = frameIndex * freqBins

        // 1. Expand ERB mask to bins [0..freqBins) and apply to high band [nbDf..freqBins)
        var binCursor = 0
        for (b in 0 until nbErb) {
            val width = erbWidths[b]
            val rawGain = erbMask[erbMaskOffset + b]
            val gain = if (rawGain.isFinite()) rawGain.coerceIn(0f, 1.5f) else 0f
            for (j in 0 until width) {
                val f = binCursor + j
                if (f >= nbDf && f < freqBins) {
                    val idx = dstOff + f
                    outRe[idx] = origRe[idx] * gain
                    outIm[idx] = origIm[idx] * gain
                }
            }
            binCursor += width
        }

        // 2. Apply complex multi-frame Deep Filtering to low band [0..nbDf)
        // df_dec outputs [1, S, nbDf, dfOrder*2] reshaped as [1, S, nbDf, dfOrder, 2]
        val tapStride = dfOrder * 2
        for (k in 0 until nbDf) {
            val coefBase = dfCoefsOffset + k * tapStride
            var accRe = 0f
            var accIm = 0f
            for (o in 0 until dfOrder) {
                val srcFrame = frameIndex - leftPad + o
                if (srcFrame in 0 until numFrames) {
                    val sIdx = srcFrame * freqBins + k
                    val sr = origRe[sIdx]
                    val si = origIm[sIdx]
                    val cr = dfCoefs[coefBase + o * 2]
                    val ci = dfCoefs[coefBase + o * 2 + 1]
                    if (cr.isFinite() && ci.isFinite()) {
                        accRe += sr * cr - si * ci
                        accIm += sr * ci + si * cr
                    }
                }
            }
            val dstIdx = dstOff + k
            outRe[dstIdx] = if (accRe.isFinite()) accRe else 0f
            outIm[dstIdx] = if (accIm.isFinite()) accIm else 0f
        }
    }

    /**
     * Inverse STFT with exact `libDF` Vorbis window overlap-add reconstruction.
     * Note: `analyze` applied `wnorm = 1/fftSize`, so here we run unnormalized IFFT
     * (`fft.inverseToReal * fftSize`) multiplied by the synthesis window.
     */
    fun synthesize(
        specRe: FloatArray,
        specIm: FloatArray,
        numFrames: Int,
        outputLength: Int
    ): FloatArray {
        val out = FloatArray(outputLength)
        val normAcc = FloatArray(outputLength)
        val memSize = fftSize - hopSize

        val fullRe = FloatArray(fftSize)
        val fullIm = FloatArray(fftSize)
        val timeFrame = FloatArray(fftSize)
        val invScale = fftSize.toFloat()

        for (t in 0 until numFrames) {
            val srcOff = t * freqBins
            for (f in 0 until freqBins) {
                fullRe[f] = specRe[srcOff + f]
                fullIm[f] = specIm[srcOff + f]
            }
            // Enforce real-valued DC and Nyquist
            fullIm[0] = 0f
            fullIm[freqBins - 1] = 0f
            // Mirror Hermitian symmetry
            for (f in 1 until freqBins - 1) {
                fullRe[fftSize - f] = fullRe[f]
                fullIm[fftSize - f] = -fullIm[f]
            }

            fft.inverseToReal(fullRe, fullIm, timeFrame)

            val baseSample = t * hopSize
            for (i in 0 until fftSize) {
                val dstIdx = baseSample + i - memSize
                if (dstIdx in 0 until outputLength) {
                    val w = window[i]
                    out[dstIdx] += timeFrame[i] * invScale * w
                    normAcc[dstIdx] += w * w
                }
            }
        }

        for (i in 0 until outputLength) {
            val w2 = normAcc[i]
            val v = if (w2 > 1e-6f) out[i] / w2 else 0f
            out[i] = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
        }
        return out
    }

    /**
     * Exact fast mixed-radix FFT for `n = 960` (`15 × 64`) with a general DFT fallback.
     * - `forwardReal`: unnormalized forward DFT `sum x[t] * exp(-j 2pi kt / N)`
     * - `inverseToReal`: normalized inverse DFT `(1/N) * sum X[k] * exp(+j 2pi kt / N)`
     */
    internal class MixedRadixFft960(private val n: Int) {
        private val is960 = (n == 960)
        private val sub = 64
        private val groups = 15

        private val tw64Re = FloatArray(32) { k -> cos(-2.0 * PI * k / 64.0).toFloat() }
        private val tw64Im = FloatArray(32) { k -> sin(-2.0 * PI * k / 64.0).toFloat() }
        private val twNRe = FloatArray(n) { k -> cos(-2.0 * PI * k / n.toDouble()).toFloat() }
        private val twNIm = FloatArray(n) { k -> sin(-2.0 * PI * k / n.toDouble()).toFloat() }

        private val grpRe = Array(groups) { FloatArray(sub) }
        private val grpIm = Array(groups) { FloatArray(sub) }
        private val workRe = FloatArray(sub)
        private val workIm = FloatArray(sub)
        private val bitRev64 = IntArray(64) { i ->
            var x = i
            var r = 0
            repeat(6) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            r
        }

        fun forwardReal(input: FloatArray, outRe: FloatArray, outIm: FloatArray) {
            val half = n / 2 + 1
            if (!is960) {
                for (k in 0 until half) {
                    var sumR = 0f
                    var sumI = 0f
                    var idx = 0
                    for (t in 0 until n) {
                        val v = input[t]
                        sumR += v * twNRe[idx]
                        sumI += v * twNIm[idx]
                        idx += k
                        if (idx >= n) idx -= n
                    }
                    outRe[k] = sumR
                    outIm[k] = sumI
                }
                return
            }

            for (g in 0 until groups) {
                for (j in 0 until sub) {
                    workRe[j] = input[j * groups + g]
                    workIm[j] = 0f
                }
                fft64(workRe, workIm, inverse = false)
                System.arraycopy(workRe, 0, grpRe[g], 0, sub)
                System.arraycopy(workIm, 0, grpIm[g], 0, sub)
            }

            for (k in 0 until half) {
                val k64 = k % sub
                var sumR = 0f
                var sumI = 0f
                var twIdx = 0
                for (g in 0 until groups) {
                    val ar = grpRe[g][k64]
                    val ai = grpIm[g][k64]
                    val wr = twNRe[twIdx]
                    val wi = twNIm[twIdx]
                    sumR += ar * wr - ai * wi
                    sumI += ar * wi + ai * wr
                    twIdx += k
                    if (twIdx >= n) twIdx %= n
                }
                outRe[k] = sumR
                outIm[k] = sumI
            }
        }

        fun inverseToReal(inRe: FloatArray, inIm: FloatArray, outReal: FloatArray) {
            val invN = 1f / n.toFloat()
            if (!is960) {
                for (t in 0 until n) {
                    var sum = 0f
                    var idx = 0
                    for (k in 0 until n) {
                        sum += inRe[k] * twNRe[idx] + inIm[k] * twNIm[idx]
                        idx += t
                        if (idx >= n) idx -= n
                    }
                    outReal[t] = sum * invN
                }
                return
            }

            for (g in 0 until groups) {
                for (j in 0 until sub) {
                    workRe[j] = inRe[j * groups + g]
                    workIm[j] = inIm[j * groups + g]
                }
                fft64(workRe, workIm, inverse = true)
                System.arraycopy(workRe, 0, grpRe[g], 0, sub)
                System.arraycopy(workIm, 0, grpIm[g], 0, sub)
            }

            for (t in 0 until n) {
                val t64 = t % sub
                var sum = 0f
                var twIdx = 0
                for (g in 0 until groups) {
                    val ar = grpRe[g][t64]
                    val ai = grpIm[g][t64]
                    val wr = twNRe[twIdx]
                    val wi = -twNIm[twIdx]
                    sum += ar * wr - ai * wi
                    twIdx += t
                    if (twIdx >= n) twIdx %= n
                }
                outReal[t] = sum * invN
            }
        }

        private fun fft64(re: FloatArray, im: FloatArray, inverse: Boolean) {
            for (i in 0 until 64) {
                val j = bitRev64[i]
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var size = 2
            while (size <= 64) {
                val half = size / 2
                val step = 64 / size
                var i = 0
                while (i < 64) {
                    for (j in 0 until half) {
                        val twIdx = j * step
                        val wr = tw64Re[twIdx]
                        val wi = if (inverse) -tw64Im[twIdx] else tw64Im[twIdx]
                        val a = i + j
                        val b = a + half
                        val br = re[b] * wr - im[b] * wi
                        val bi = re[b] * wi + im[b] * wr
                        re[b] = re[a] - br
                        im[b] = im[a] - bi
                        re[a] += br
                        im[a] += bi
                    }
                    i += size
                }
                size = size shl 1
            }
        }
    }

    companion object {
        private const val MEAN_NORM_INIT_START = -60.0f
        private const val MEAN_NORM_INIT_END = -90.0f
        private const val UNIT_NORM_INIT_START = 0.001f
        private const val UNIT_NORM_INIT_END = 0.0001f

        private fun freq2erb(freqHz: Double): Double =
            9.265 * ln(1.0 + freqHz / (24.7 * 9.265))

        private fun erb2freq(erb: Double): Double =
            24.7 * 9.265 * (exp(erb / 9.265) - 1.0)

        /**
         * Exact `libDF` Vorbis window (`df/src/lib.rs`):
         * `sin(0.5 * pi * sin^2(0.5 * pi * (i + 0.5) / (N/2)))`.
         */
        fun createVorbisWindow(fftSize: Int): FloatArray {
            val half = fftSize / 2.0
            return FloatArray(fftSize) { i ->
                val s = sin(0.5 * PI * (i + 0.5) / half)
                sin(0.5 * PI * s * s).toFloat()
            }
        }

        /**
         * Exact `libDF` `erb_fb` (`libDF/src/lib.rs`).
         */
        fun buildErbFilterbank(
            sampleRate: Int,
            fftSize: Int,
            nbBands: Int,
            minNbFreqs: Int
        ): IntArray {
            val nyqFreq = sampleRate / 2.0
            val freqWidth = sampleRate.toDouble() / fftSize.toDouble()
            val erbLow = freq2erb(0.0)
            val erbHigh = freq2erb(nyqFreq)
            val step = (erbHigh - erbLow) / nbBands.toDouble()
            val erb = IntArray(nbBands)
            var prevFreq = 0
            var freqOver = 0

            for (i in 1..nbBands) {
                val f = erb2freq(erbLow + i * step)
                val fb = (f / freqWidth).roundToInt()
                var nbFreqs = fb - prevFreq - freqOver
                if (nbFreqs < minNbFreqs) {
                    freqOver = minNbFreqs - nbFreqs
                    nbFreqs = minNbFreqs
                } else {
                    freqOver = 0
                }
                erb[i - 1] = nbFreqs
                prevFreq = fb
            }
            erb[nbBands - 1] += 1
            val targetBins = fftSize / 2 + 1
            val tooLarge = erb.sum() - targetBins
            if (tooLarge > 0) {
                erb[nbBands - 1] -= tooLarge
            } else if (tooLarge < 0) {
                erb[nbBands - 1] += -tooLarge
            }
            return erb
        }
    }
}
