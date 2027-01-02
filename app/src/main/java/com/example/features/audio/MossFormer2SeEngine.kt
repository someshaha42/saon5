package com.example.features.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.os.Debug
import java.io.File
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Low-memory ONNX Runtime inference engine for user-imported **MossFormer2-SE-48K-ONNX**
 * (`ipsilondev/MossFormer2-SE-48K-ONNX/blob/main/model.onnx`, Apache-2.0):
 *
 * - Native `48,000 Hz` monaural speech enhancement.
 * - STFT / ISTFT with `fft_len = 1920` (40 ms), `hop = 384` (8 ms), Hamming window,
 *   and `961` one-sided frequency bins using a fast mixed-radix FFT (`1920 = 15 × 128`).
 * - Kaldi-compatible 60-bin log-Mel filterbanks (`48 kHz`, `preemphasis=0.97`, DC removal,
 *   `32768` PCM scaling) + 60 `delta` + 60 `delta-delta` = `180` feature channels.
 * - Dynamically inspects `session.inputInfo` / `session.outputInfo` to support both
 *   `[1, frames, 180]` and `[1, 180, frames]` inputs, dynamic or fixed frame counts,
 *   and `[1, frames, 961]` / `[1, 961, frames]` spectral masks (or `[1, T]` waveform fallback).
 * - Uses chunked overlap-add processing so long audio/video files run safely within mobile RAM.
 */
class MossFormer2SeEngine {

    private class MemoryTracker {
        val baselinePssMb: Float = readPssMb()
        var peakPssMb: Float = baselinePssMb
        var peakNativeMb: Float = readNativeMb()
        var peakJavaMb: Float = readJavaMb()

        fun sample(): Float {
            val pss = readPssMb()
            val nat = readNativeMb()
            val java = readJavaMb()
            if (pss > peakPssMb) peakPssMb = pss
            if (nat > peakNativeMb) peakNativeMb = nat
            if (java > peakJavaMb) peakJavaMb = java
            return pss
        }

        fun toStats(): AudioMemoryStats = AudioMemoryStats(
            baselinePssMb = baselinePssMb,
            peakPssMb = peakPssMb,
            peakNativeHeapMb = peakNativeMb,
            peakJavaHeapMb = peakJavaMb
        )

        private fun readPssMb(): Float {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            return memInfo.totalPss / 1024f
        }

        private fun readNativeMb(): Float = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)

        private fun readJavaMb(): Float {
            val rt = Runtime.getRuntime()
            return (rt.totalMemory() - rt.freeMemory()) / (1024f * 1024f)
        }
    }

    fun runEnhance48k(
        modelFile: File,
        decoded: AudioStreamDecoder.DecodedPcm,
        outputDir: File,
        jobId: String,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): AudioInferenceEngine.EngineResult {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker()
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply {
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            setInterOpNumThreads(1)
        }
        outputDir.mkdirs()

        options.use { opts ->
            env.createSession(modelFile.absolutePath, opts).use { session ->
                onProgress(22, "MossFormer2 48K loaded • Preparing features…", mem.sample(), mem.peakPssMb)

                val inputName = session.inputNames.firstOrNull {
                    val l = it.lowercase(Locale.US)
                    l.contains("fbank") || l.contains("feat") || l.contains("input") || l.contains("x")
                } ?: session.inputNames.first()
                val outputName = session.outputNames.firstOrNull {
                    val l = it.lowercase(Locale.US)
                    l.contains("mask") || l.contains("out") || l.contains("y")
                } ?: session.outputNames.first()

                val inputShape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape ?: longArrayOf()
                val outputShape = (session.outputInfo[outputName]?.info as? TensorInfo)?.shape ?: longArrayOf()

                val monoIn = decoded.channels[0]
                val totalSamples = decoded.frameCount

                val isWaveformOnly = inputShape.size == 2 &&
                    !inputName.lowercase(Locale.US).contains("fbank") &&
                    !outputName.lowercase(Locale.US).contains("mask") &&
                    inputShape.none { it == AudioToolSpec.MOSSFORMER_FEATURE_DIM.toLong() }

                val enhancedMono = if (isWaveformOnly) {
                    runWaveformChunked(
                        env = env,
                        session = session,
                        inputName = inputName,
                        outputName = outputName,
                        inputShape = inputShape,
                        monoIn = monoIn,
                        totalSamples = totalSamples,
                        mem = mem,
                        onProgress = onProgress
                    )
                } else {
                    runSpectralFbankMaskChunked(
                        env = env,
                        session = session,
                        inputName = inputName,
                        outputName = outputName,
                        inputShape = inputShape,
                        outputShape = outputShape,
                        monoIn = monoIn,
                        totalSamples = totalSamples,
                        mem = mem,
                        onProgress = onProgress
                    )
                }

                val wavFile = File(outputDir, "${jobId}_mossformer2_48k.wav")
                onProgress(95, "Writing MossFormer2 48 kHz WAV…", mem.sample(), mem.peakPssMb)
                WavExportUtils.writePlanarFloatAsWav16(
                    channels = arrayOf(enhancedMono),
                    frameCount = totalSamples,
                    sampleRate = AudioToolSpec.MOSSFORMER_SAMPLE_RATE,
                    outputFile = wavFile
                )

                onProgress(100, "MossFormer2 enhancement complete", mem.sample(), mem.peakPssMb)
                return AudioInferenceEngine.EngineResult(
                    outputs = listOf(
                        AudioInferenceEngine.StemOutputFile(
                            stemLabel = "MossFormer2 SE 48K",
                            wavFile = wavFile,
                            sampleRate = AudioToolSpec.MOSSFORMER_SAMPLE_RATE,
                            channelCount = AudioToolSpec.MOSSFORMER_CHANNELS,
                            durationMs = decoded.durationMs
                        )
                    ),
                    elapsedMs = System.currentTimeMillis() - startMs,
                    memoryStats = mem.toStats()
                )
            }
        }
    }

    private fun runSpectralFbankMaskChunked(
        env: OrtEnvironment,
        session: OrtSession,
        inputName: String,
        outputName: String,
        inputShape: LongArray,
        outputShape: LongArray,
        monoIn: FloatArray,
        totalSamples: Int,
        mem: MemoryTracker,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): FloatArray {
        val nFft = AudioToolSpec.MOSSFORMER_FFT_LEN
        val hop = AudioToolSpec.MOSSFORMER_HOP_LEN
        val bins = AudioToolSpec.MOSSFORMER_FREQ_BINS
        val melBins = AudioToolSpec.MOSSFORMER_MEL_BINS
        val featDim = AudioToolSpec.MOSSFORMER_FEATURE_DIM

        val fft = MixedRadixFft1920()
        val hamming = FloatArray(nFft) { n ->
            (0.54 - 0.46 * cos(2.0 * PI * n / (nFft - 1).toDouble())).toFloat()
        }
        val melFilters = buildKaldiMelFilterbank(
            sampleRate = AudioToolSpec.MOSSFORMER_SAMPLE_RATE,
            nFft = nFft,
            numMelBins = melBins,
            lowFreq = 20.0,
            highFreq = AudioToolSpec.MOSSFORMER_SAMPLE_RATE / 2.0
        )

        val channelFirstIn = inputShape.size >= 3 && inputShape[1] == featDim.toLong()
        val fixedFrames = when {
            inputShape.size >= 3 && channelFirstIn && inputShape[2] > 0L -> inputShape[2].toInt()
            inputShape.size >= 3 && !channelFirstIn && inputShape[1] > 0L -> inputShape[1].toInt()
            else -> null
        }

        val chunkSamples = if (fixedFrames != null) {
            ((fixedFrames - 1).coerceAtLeast(1) * hop + nFft).coerceAtLeast(nFft)
        } else {
            AudioToolSpec.MOSSFORMER_CHUNK_SAMPLES
        }
        val overlap = if (totalSamples <= chunkSamples) 0 else min(chunkSamples / 4, 48_000)
        val stride = (chunkSamples - overlap).coerceAtLeast(1)

        val chunkStarts = mutableListOf<Int>()
        var s = 0
        while (s < totalSamples) {
            chunkStarts.add(s)
            if (s + chunkSamples >= totalSamples) break
            s += stride
        }

        val outAcc = FloatArray(totalSamples)
        val weightAcc = FloatArray(totalSamples)
        val olaWindow = FloatArray(chunkSamples) { i ->
            if (overlap <= 0) 1f
            else when {
                i < overlap -> (i + 1).toFloat() / (overlap + 1).toFloat()
                i >= chunkSamples - overlap -> (chunkSamples - i).toFloat() / (overlap + 1).toFloat()
                else -> 1f
            }
        }

        val chunkBuf = FloatArray(chunkSamples)
        val frameBuf = FloatArray(nFft)
        val fbankFrameBuf = FloatArray(nFft)
        val specRe = FloatArray(nFft)
        val specIm = FloatArray(nFft)
        val fbRe = FloatArray(nFft)
        val fbIm = FloatArray(nFft)

        chunkStarts.forEachIndexed { chunkIdx, start ->
            val copyLen = min(chunkSamples, totalSamples - start)
            chunkBuf.fill(0f)
            // Scale float32 [-1, 1] into 16-bit PCM range expected by ClearerVoice / Kaldi fbank
            for (i in 0 until copyLen) {
                chunkBuf[i] = monoIn[start + i] * PCM_SCALE
            }

            // Frame count matching STFT (snip_edges=true -> (L - nFft)/hop + 1, padded when short)
            val numFrames = fixedFrames
                ?: (((copyLen - nFft).coerceAtLeast(0) / hop) + 1).coerceAtLeast(1)

            val stftRe = FloatArray(numFrames * bins)
            val stftIm = FloatArray(numFrames * bins)
            val logMel = FloatArray(numFrames * melBins)

            for (t in 0 until numFrames) {
                val frameStart = t * hop

                // 1. STFT with Hamming window
                for (i in 0 until nFft) {
                    val idx = frameStart + i
                    val sample = if (idx < chunkSamples) chunkBuf[idx] else 0f
                    frameBuf[i] = sample * hamming[i]
                }
                fft.forwardReal(frameBuf, specRe, specIm)
                val stftOff = t * bins
                System.arraycopy(specRe, 0, stftRe, stftOff, bins)
                System.arraycopy(specIm, 0, stftIm, stftOff, bins)

                // 2. Kaldi fbank frame: DC removal -> preemphasis (0.97) -> Hamming -> power -> Mel
                var mean = 0.0
                for (i in 0 until nFft) {
                    val idx = frameStart + i
                    val sample = if (idx < chunkSamples) chunkBuf[idx].toDouble() else 0.0
                    mean += sample
                }
                mean /= nFft.toDouble()

                var prev = if (frameStart < chunkSamples) chunkBuf[frameStart].toDouble() - mean else 0.0
                for (i in 0 until nFft) {
                    val idx = frameStart + i
                    val cur = (if (idx < chunkSamples) chunkBuf[idx].toDouble() else 0.0) - mean
                    val preemph = if (i == 0) cur - 0.97 * cur else cur - 0.97 * prev
                    prev = cur
                    fbankFrameBuf[i] = (preemph * hamming[i]).toFloat()
                }
                fft.forwardReal(fbankFrameBuf, fbRe, fbIm)

                val melOff = t * melBins
                for (m in 0 until melBins) {
                    val filter = melFilters[m]
                    var energy = 0.0
                    for (k in filter.startBin..filter.endBin) {
                        val re = fbRe[k].toDouble()
                        val im = fbIm[k].toDouble()
                        energy += (re * re + im * im) * filter.weights[k - filter.startBin]
                    }
                    logMel[melOff + m] = ln(max(energy, 1.1920929e-7)).toFloat()
                }
            }

            // Compute Delta and Delta-Delta (window=2)
            val delta1 = computeKaldiDeltas(logMel, numFrames, melBins)
            val delta2 = computeKaldiDeltas(delta1, numFrames, melBins)

            // Assemble [1, numFrames, 180] or [1, 180, numFrames]
            val featArray = FloatArray(numFrames * featDim)
            if (channelFirstIn) {
                for (t in 0 until numFrames) {
                    val srcOff = t * melBins
                    for (m in 0 until melBins) {
                        featArray[m * numFrames + t] = logMel[srcOff + m]
                        featArray[(melBins + m) * numFrames + t] = delta1[srcOff + m]
                        featArray[(2 * melBins + m) * numFrames + t] = delta2[srcOff + m]
                    }
                }
            } else {
                for (t in 0 until numFrames) {
                    val srcOff = t * melBins
                    val dstOff = t * featDim
                    System.arraycopy(logMel, srcOff, featArray, dstOff, melBins)
                    System.arraycopy(delta1, srcOff, featArray, dstOff + melBins, melBins)
                    System.arraycopy(delta2, srcOff, featArray, dstOff + 2 * melBins, melBins)
                }
            }

            val pct = 24 + ((chunkIdx * 66) / chunkStarts.size.coerceAtLeast(1))
            onProgress(
                pct,
                "Enhancing speech chunk ${chunkIdx + 1}/${chunkStarts.size}…",
                mem.sample(),
                mem.peakPssMb
            )

            val tensorShape = if (channelFirstIn) {
                longArrayOf(1L, featDim.toLong(), numFrames.toLong())
            } else {
                longArrayOf(1L, numFrames.toLong(), featDim.toLong())
            }

            OnnxTensor.createTensor(env, FloatBuffer.wrap(featArray), tensorShape).use { inTensor ->
                session.run(mapOf(inputName to inTensor)).use { res ->
                    val outTensor = res.get(outputName).orElse(null) as? OnnxTensor
                        ?: res.get(0) as? OnnxTensor
                        ?: throw IllegalStateException("MossFormer2 did not return a valid mask tensor.")

                    val outFb = outTensor.floatBuffer
                    outFb.rewind()
                    val actualOutShape = outTensor.info.shape
                    val outChannelFirst = actualOutShape.size >= 3 && actualOutShape[1] == bins.toLong()
                    val isComplexMask = actualOutShape.size == 4 && actualOutShape.last() == 2L
                    val outFrames = when {
                        actualOutShape.size >= 3 && outChannelFirst -> actualOutShape[2].toInt()
                        actualOutShape.size >= 3 -> actualOutShape[1].toInt()
                        outputShape.size >= 3 && outputShape[1] == bins.toLong() -> numFrames
                        else -> numFrames
                    }.coerceAtMost(numFrames)

                    for (t in 0 until outFrames) {
                        val stftOff = t * bins
                        for (b in 0 until bins) {
                            val idx = stftOff + b
                            if (isComplexMask) {
                                val base = (t * bins + b) * 2
                                val mr = outFb.get(base)
                                val mi = outFb.get(base + 1)
                                val r = stftRe[idx]
                                val im = stftIm[idx]
                                stftRe[idx] = r * mr - im * mi
                                stftIm[idx] = r * mi + im * mr
                            } else {
                                val mIdx = if (outChannelFirst) b * outFrames + t else t * bins + b
                                val gain = if (mIdx < outFb.limit()) outFb.get(mIdx).coerceIn(0f, 2.0f) else 1f
                                stftRe[idx] *= gain
                                stftIm[idx] *= gain
                            }
                        }
                    }
                }
            }

            // ISTFT overlap-add back into chunk time domain
            val chunkOut = FloatArray(chunkSamples)
            val chunkWinSum = FloatArray(chunkSamples)
            val fullRe = FloatArray(nFft)
            val fullIm = FloatArray(nFft)

            for (t in 0 until numFrames) {
                val stftOff = t * bins
                for (b in 0 until bins) {
                    fullRe[b] = stftRe[stftOff + b]
                    fullIm[b] = stftIm[stftOff + b]
                }
                fullIm[0] = 0f
                fullIm[bins - 1] = 0f
                for (b in 1 until bins - 1) {
                    fullRe[nFft - b] = fullRe[b]
                    fullIm[nFft - b] = -fullIm[b]
                }
                fft.inverseToReal(fullRe, fullIm, frameBuf)
                val frameStart = t * hop
                for (i in 0 until nFft) {
                    val dst = frameStart + i
                    if (dst < chunkSamples) {
                        val w = hamming[i]
                        chunkOut[dst] += frameBuf[i] * w
                        chunkWinSum[dst] += w * w
                    }
                }
            }

            for (i in 0 until copyLen) {
                val w2 = chunkWinSum[i]
                val sample = if (w2 > 1e-6f) (chunkOut[i] / w2) / PCM_SCALE else monoIn[start + i]
                val w = if (chunkStarts.size == 1) 1f else olaWindow[i]
                outAcc[start + i] += sample.coerceIn(-1f, 1f) * w
                weightAcc[start + i] += w
            }
            mem.sample()
        }

        val finalOut = FloatArray(totalSamples)
        for (i in 0 until totalSamples) {
            val w = weightAcc[i]
            finalOut[i] = if (w > 1e-6f) (outAcc[i] / w).coerceIn(-1f, 1f) else monoIn[i]
        }
        return finalOut
    }

    private fun runWaveformChunked(
        env: OrtEnvironment,
        session: OrtSession,
        inputName: String,
        outputName: String,
        inputShape: LongArray,
        monoIn: FloatArray,
        totalSamples: Int,
        mem: MemoryTracker,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): FloatArray {
        val chunkLen = inputShape.lastOrNull()?.toInt()?.takeIf { it > 1000 }
            ?: AudioToolSpec.MOSSFORMER_CHUNK_SAMPLES
        val overlap = if (totalSamples <= chunkLen) 0 else min(chunkLen / 4, 48_000)
        val stride = (chunkLen - overlap).coerceAtLeast(1)

        val starts = mutableListOf<Int>()
        var s = 0
        while (s < totalSamples) {
            starts.add(s)
            if (s + chunkLen >= totalSamples) break
            s += stride
        }

        val outAcc = FloatArray(totalSamples)
        val weightAcc = FloatArray(totalSamples)
        val window = FloatArray(chunkLen) { i ->
            if (overlap <= 0) 1f
            else when {
                i < overlap -> (i + 1).toFloat() / (overlap + 1).toFloat()
                i >= chunkLen - overlap -> (chunkLen - i).toFloat() / (overlap + 1).toFloat()
                else -> 1f
            }
        }
        val buf = FloatArray(chunkLen)
        val shape = longArrayOf(1L, chunkLen.toLong())

        starts.forEachIndexed { idx, start ->
            val copyLen = min(chunkLen, totalSamples - start)
            buf.fill(0f)
            System.arraycopy(monoIn, start, buf, 0, copyLen)
            onProgress(
                24 + ((idx * 66) / starts.size.coerceAtLeast(1)),
                "Enhancing speech chunk ${idx + 1}/${starts.size}…",
                mem.sample(),
                mem.peakPssMb
            )
            OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), shape).use { t ->
                session.run(mapOf(inputName to t)).use { res ->
                    val out = res.get(outputName).orElse(null) as? OnnxTensor ?: res.get(0) as OnnxTensor
                    val fb = out.floatBuffer
                    fb.rewind()
                    val n = min(copyLen, fb.remaining())
                    for (i in 0 until n) {
                        val w = if (starts.size == 1) 1f else window[i]
                        outAcc[start + i] += fb.get(i).coerceIn(-1f, 1f) * w
                        weightAcc[start + i] += w
                    }
                }
            }
            mem.sample()
        }
        return FloatArray(totalSamples) { i ->
            val w = weightAcc[i]
            if (w > 1e-6f) (outAcc[i] / w).coerceIn(-1f, 1f) else monoIn[i]
        }
    }

    private fun computeKaldiDeltas(src: FloatArray, numFrames: Int, dim: Int, window: Int = 2): FloatArray {
        val out = FloatArray(numFrames * dim)
        val denom = 2.0 * (1..window).sumOf { it * it }
        for (t in 0 until numFrames) {
            val outOff = t * dim
            for (d in 0 until dim) {
                var num = 0.0
                for (n in 1..window) {
                    val prevIdx = (t - n).coerceIn(0, numFrames - 1) * dim + d
                    val nextIdx = (t + n).coerceIn(0, numFrames - 1) * dim + d
                    num += n * (src[nextIdx] - src[prevIdx])
                }
                out[outOff + d] = (num / denom).toFloat()
            }
        }
        return out
    }

    private class MelFilter(val startBin: Int, val endBin: Int, val weights: FloatArray)

    private fun buildKaldiMelFilterbank(
        sampleRate: Int,
        nFft: Int,
        numMelBins: Int,
        lowFreq: Double,
        highFreq: Double
    ): Array<MelFilter> {
        fun hzToMel(hz: Double): Double = 1127.0 * ln(1.0 + hz / 700.0)
        val melLow = hzToMel(lowFreq)
        val melHigh = hzToMel(highFreq)
        val melDelta = (melHigh - melLow) / (numMelBins + 1)
        val fftBinWidth = sampleRate.toDouble() / nFft.toDouble()
        val maxBin = nFft / 2

        return Array(numMelBins) { m ->
            val leftMel = melLow + m * melDelta
            val centerMel = melLow + (m + 1) * melDelta
            val rightMel = melLow + (m + 2) * melDelta

            var firstNonZero = maxBin
            var lastNonZero = 0
            val tmp = FloatArray(maxBin + 1)
            for (k in 0..maxBin) {
                val mel = hzToMel(k * fftBinWidth)
                val up = (mel - leftMel) / (centerMel - leftMel)
                val down = (rightMel - mel) / (rightMel - centerMel)
                val w = max(0.0, min(up, down)).toFloat()
                if (w > 0f) {
                    tmp[k] = w
                    if (k < firstNonZero) firstNonZero = k
                    if (k > lastNonZero) lastNonZero = k
                }
            }
            if (lastNonZero < firstNonZero) {
                val centerBin = ((centerMel / melHigh) * maxBin).toInt().coerceIn(0, maxBin)
                MelFilter(centerBin, centerBin, floatArrayOf(1f))
            } else {
                MelFilter(
                    startBin = firstNonZero,
                    endBin = lastNonZero,
                    weights = tmp.copyOfRange(firstNonZero, lastNonZero + 1)
                )
            }
        }
    }

    /**
     * Fast mixed-radix FFT for `n = 1920` (`15 × 128`).
     */
    private class MixedRadixFft1920 {
        private val n = 1920
        private val sub = 128
        private val groups = 15

        private val tw128Re = FloatArray(64) { k -> cos(-2.0 * PI * k / 128.0).toFloat() }
        private val tw128Im = FloatArray(64) { k -> sin(-2.0 * PI * k / 128.0).toFloat() }
        private val tw1920Re = FloatArray(n) { k -> cos(-2.0 * PI * k / n.toDouble()).toFloat() }
        private val tw1920Im = FloatArray(n) { k -> sin(-2.0 * PI * k / n.toDouble()).toFloat() }

        private val grpRe = Array(groups) { FloatArray(sub) }
        private val grpIm = Array(groups) { FloatArray(sub) }
        private val workRe = FloatArray(sub)
        private val workIm = FloatArray(sub)
        private val bitRev128 = IntArray(128) { i ->
            var x = i
            var r = 0
            repeat(7) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            r
        }

        fun forwardReal(input: FloatArray, outRe: FloatArray, outIm: FloatArray) {
            for (g in 0 until groups) {
                for (j in 0 until sub) {
                    workRe[j] = input[j * groups + g]
                    workIm[j] = 0f
                }
                fft128(workRe, workIm, inverse = false)
                System.arraycopy(workRe, 0, grpRe[g], 0, sub)
                System.arraycopy(workIm, 0, grpIm[g], 0, sub)
            }
            val half = n / 2 + 1
            for (k in 0 until half) {
                val k128 = k % sub
                var sumR = 0f
                var sumI = 0f
                var twIdx = 0
                for (g in 0 until groups) {
                    val ar = grpRe[g][k128]
                    val ai = grpIm[g][k128]
                    val wr = tw1920Re[twIdx]
                    val wi = tw1920Im[twIdx]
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
            for (g in 0 until groups) {
                for (j in 0 until sub) {
                    workRe[j] = inRe[j * groups + g]
                    workIm[j] = inIm[j * groups + g]
                }
                fft128(workRe, workIm, inverse = true)
                System.arraycopy(workRe, 0, grpRe[g], 0, sub)
                System.arraycopy(workIm, 0, grpIm[g], 0, sub)
            }
            val invN = 1f / n.toFloat()
            for (t in 0 until n) {
                val t128 = t % sub
                var sum = 0f
                var twIdx = 0
                for (g in 0 until groups) {
                    val ar = grpRe[g][t128]
                    val ai = grpIm[g][t128]
                    val wr = tw1920Re[twIdx]
                    val wi = -tw1920Im[twIdx]
                    sum += ar * wr - ai * wi
                    twIdx += t
                    if (twIdx >= n) twIdx %= n
                }
                outReal[t] = sum * invN
            }
        }

        private fun fft128(re: FloatArray, im: FloatArray, inverse: Boolean) {
            for (i in 0 until 128) {
                val j = bitRev128[i]
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var size = 2
            while (size <= 128) {
                val half = size / 2
                val step = 128 / size
                var i = 0
                while (i < 128) {
                    for (j in 0 until half) {
                        val twIdx = j * step
                        val wr = tw128Re[twIdx]
                        val wi = if (inverse) -tw128Im[twIdx] else tw128Im[twIdx]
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
        private const val PCM_SCALE = 32768f
    }
}
