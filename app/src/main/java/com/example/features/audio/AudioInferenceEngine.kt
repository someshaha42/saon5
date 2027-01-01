package com.example.features.audio

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.os.Debug
import java.io.File
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Low-memory ONNX Runtime inference engine for both user-imported audio models:
 *
 * 1. **HTDemucs** (`htdemucs_fp16weights.onnx`):
 *    - `mix`: `[1, 2, 343980]` float32 (`44.1 kHz` stereo, 7.8s segments)
 *    - `stems`: `[1, 4, 2, 343980]` float32 (`0=Drums, 1=Bass, 2=Other, 3=Vocals`)
 *    - Overlap-add chunking with smooth triangular crossfade for arbitrary audio lengths.
 *
 * 2. **DPDFNet** (`dpdfnet8_48khz_hr.onnx`):
 *    - Fullband `48 kHz` mono streaming noise suppression (`n_fft=960`, `hop=480`, Vorbis window).
 *    - Dynamically inspects `session.inputInfo` / `session.outputInfo` to support both
 *      STFT-frame stateful graphs (`spec` + optional `feat`/`mag` + `state` -> `spec_e` + `state_out`)
 *      and time-domain waveform stateful/chunked graphs (`input` + `state` -> `output` + `state_out`).
 *    - Uses a fast mixed-radix FFT (`960 = 64 × 3 × 5`) so real-time enhancement stays fast on ARM CPUs.
 */
class AudioInferenceEngine {

    data class StemOutputFile(
        val stemLabel: String,
        val wavFile: File,
        val sampleRate: Int,
        val channelCount: Int,
        val durationMs: Long
    )

    data class EngineResult(
        val outputs: List<StemOutputFile>,
        val elapsedMs: Long,
        val memoryStats: AudioMemoryStats
    )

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

    private fun createLowMemSessionOptions(): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            setInterOpNumThreads(1)
        }
    }

    // -------------------------------------------------------------------------
    // 1. HTDemucs Audio Separation (44.1 kHz Stereo -> 4 Stems)
    // -------------------------------------------------------------------------

    fun runSeparation(
        modelFile: File,
        decoded: AudioStreamDecoder.DecodedPcm,
        outputDir: File,
        jobId: String,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): EngineResult {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker()
        val env = OrtEnvironment.getEnvironment()
        val options = createLowMemSessionOptions()
        outputDir.mkdirs()

        options.use { opts ->
            env.createSession(modelFile.absolutePath, opts).use { session ->
                val curPss0 = mem.sample()
                onProgress(22, "HTDemucs loaded • Preparing audio chunks…", curPss0, mem.peakPssMb)

                val inputName = session.inputNames.firstOrNull { it.equals("mix", ignoreCase = true) }
                    ?: session.inputNames.first()
                val inputShape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape
                val chunkSamples = inputShape?.lastOrNull()?.toInt()?.takeIf { it > 10_000 }
                    ?: AudioToolSpec.HTDEMUCS_CHUNK_SAMPLES

                val totalFrames = decoded.frameCount
                val inLeft = decoded.channels[0]
                val inRight = if (decoded.channels.size > 1) decoded.channels[1] else decoded.channels[0]

                val numStems = 4
                val stemLabels = AudioToolSpec.HTDEMUCS_STEM_LABELS
                val outAcc = Array(numStems) { Array(2) { FloatArray(totalFrames) } }
                val weightAcc = FloatArray(totalFrames)

                val overlap = if (totalFrames <= chunkSamples) 0 else chunkSamples / 4
                val stride = (chunkSamples - overlap).coerceAtLeast(1)

                // Smooth crossfade envelope for overlap-add
                val window = FloatArray(chunkSamples) { i ->
                    if (overlap <= 0) 1f
                    else when {
                        i < overlap -> (i + 1).toFloat() / (overlap + 1).toFloat()
                        i >= chunkSamples - overlap -> (chunkSamples - i).toFloat() / (overlap + 1).toFloat()
                        else -> 1f
                    }
                }

                val chunkStarts = mutableListOf<Int>()
                var s = 0
                while (s < totalFrames) {
                    chunkStarts.add(s)
                    if (s + chunkSamples >= totalFrames) break
                    s += stride
                }

                val inputArray = FloatArray(2 * chunkSamples)
                val shape = longArrayOf(1L, 2L, chunkSamples.toLong())

                chunkStarts.forEachIndexed { idx, start ->
                    val copyLen = min(chunkSamples, totalFrames - start)
                    // Zero fill padding tail if last chunk is shorter than chunkSamples
                    inputArray.fill(0f)
                    System.arraycopy(inLeft, start, inputArray, 0, copyLen)
                    System.arraycopy(inRight, start, inputArray, chunkSamples, copyLen)

                    val pct = 24 + ((idx * 64) / chunkStarts.size.coerceAtLeast(1))
                    onProgress(
                        pct,
                        "Separating chunk ${idx + 1}/${chunkStarts.size}…",
                        mem.sample(),
                        mem.peakPssMb
                    )

                    val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(inputArray), shape)
                    tensor.use { mixTensor ->
                        session.run(mapOf(inputName to mixTensor)).use { results ->
                            val outValue = results.get(0) as? OnnxTensor
                                ?: throw IllegalStateException("HTDemucs did not return a float tensor output.")
                            val fb = outValue.floatBuffer
                            val outShape = outValue.info.shape
                            val detectedStems = if (outShape.size == 4) outShape[1].toInt().coerceIn(1, numStems) else numStems
                            val detectedCh = if (outShape.size == 4) outShape[2].toInt().coerceAtLeast(1) else 2
                            val detectedLen = if (outShape.size == 4) outShape[3].toInt() else chunkSamples
                            val validLen = min(copyLen, detectedLen)
                            val chStride = detectedLen
                            val stemStride = detectedCh * detectedLen

                            for (k in 0 until validLen) {
                                val w = if (chunkStarts.size == 1) 1f else window[k]
                                weightAcc[start + k] += w
                                for (st in 0 until detectedStems) {
                                    val base = st * stemStride
                                    val lVal = fb.get(base + k)
                                    val rVal = if (detectedCh > 1) fb.get(base + chStride + k) else lVal
                                    outAcc[st][0][start + k] += lVal * w
                                    outAcc[st][1][start + k] += rVal * w
                                }
                            }
                        }
                    }
                    mem.sample()
                }

                // Normalize overlap-add weights & export 4 native 44.1 kHz stereo WAV files directly
                val outputs = mutableListOf<StemOutputFile>()
                for (st in 0 until numStems) {
                    val label = stemLabels[st]
                    val wavFile = File(outputDir, "${jobId}_${label.lowercase(Locale.US)}.wav")
                    val left = outAcc[st][0]
                    val right = outAcc[st][1]
                    for (i in 0 until totalFrames) {
                        val w = weightAcc[i]
                        if (w > 1e-6f) {
                            left[i] = (left[i] / w).coerceIn(-1f, 1f)
                            right[i] = (right[i] / w).coerceIn(-1f, 1f)
                        }
                    }
                    onProgress(
                        88 + st * 3,
                        "Writing $label WAV (44.1 kHz stereo)…",
                        mem.sample(),
                        mem.peakPssMb
                    )
                    WavExportUtils.writePlanarFloatAsWav16(
                        channels = arrayOf(left, right),
                        frameCount = totalFrames,
                        sampleRate = AudioToolSpec.HTDEMUCS_SAMPLE_RATE,
                        outputFile = wavFile
                    )
                    outputs.add(
                        StemOutputFile(
                            stemLabel = label,
                            wavFile = wavFile,
                            sampleRate = AudioToolSpec.HTDEMUCS_SAMPLE_RATE,
                            channelCount = 2,
                            durationMs = decoded.durationMs
                        )
                    )
                }

                onProgress(100, "Separation complete", mem.sample(), mem.peakPssMb)
                return EngineResult(
                    outputs = outputs,
                    elapsedMs = System.currentTimeMillis() - startMs,
                    memoryStats = mem.toStats()
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. DPDFNet Noise Remover (48 kHz Mono -> Clean WAV)
    // -------------------------------------------------------------------------

    fun runNoiseRemove(
        modelFile: File,
        decoded: AudioStreamDecoder.DecodedPcm,
        outputDir: File,
        jobId: String,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): EngineResult {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker()
        val env = OrtEnvironment.getEnvironment()
        val options = createLowMemSessionOptions()
        outputDir.mkdirs()

        options.use { opts ->
            env.createSession(modelFile.absolutePath, opts).use { session ->
                onProgress(22, "DPDFNet loaded • Inspecting streaming graph…", mem.sample(), mem.peakPssMb)

                val inputInfos = session.inputInfo
                val outputInfos = session.outputInfo
                val inputNames = session.inputNames.toList()
                val outputNames = session.outputNames.toList()

                val monoIn = decoded.channels[0]
                val totalFrames = decoded.frameCount

                // Classify primary audio/spec input vs state input(s)
                val stateInNames = inputNames.filter { name ->
                    name.lowercase(Locale.US).contains("state") ||
                        name.lowercase(Locale.US).contains("hidden") ||
                        name.lowercase(Locale.US).contains("cache") ||
                        name.lowercase(Locale.US).contains("h_")
                }
                val stateOutNames = outputNames.filter { name ->
                    name.lowercase(Locale.US).contains("state") ||
                        name.lowercase(Locale.US).contains("hidden") ||
                        name.lowercase(Locale.US).contains("cache") ||
                        name.lowercase(Locale.US).contains("h_")
                }

                val dataInNames = inputNames.filter { it !in stateInNames }
                val primaryInName = dataInNames.firstOrNull {
                    val l = it.lowercase(Locale.US)
                    l.contains("spec") || l.contains("audio") || l.contains("wav") || l.contains("input") || l.contains("x")
                } ?: dataInNames.firstOrNull() ?: inputNames.first()

                val primaryShape = (inputInfos[primaryInName]?.info as? TensorInfo)?.shape ?: longArrayOf()
                val isStftMode = primaryInName.lowercase(Locale.US).contains("spec") ||
                    primaryShape.any { it == 481L } ||
                    (primaryShape.size >= 3 && primaryShape.last() == 2L)

                val enhancedMono = if (isStftMode) {
                    runDpdfStftStreaming(
                        env = env,
                        session = session,
                        monoIn = monoIn,
                        totalFrames = totalFrames,
                        primaryInName = primaryInName,
                        primaryShape = primaryShape,
                        otherDataInNames = dataInNames.filter { it != primaryInName },
                        inputInfos = inputInfos,
                        stateInNames = stateInNames,
                        stateOutNames = stateOutNames,
                        outputNames = outputNames,
                        mem = mem,
                        onProgress = onProgress
                    )
                } else {
                    runDpdfWaveformStreaming(
                        env = env,
                        session = session,
                        monoIn = monoIn,
                        totalFrames = totalFrames,
                        primaryInName = primaryInName,
                        primaryShape = primaryShape,
                        inputInfos = inputInfos,
                        stateInNames = stateInNames,
                        stateOutNames = stateOutNames,
                        outputNames = outputNames,
                        mem = mem,
                        onProgress = onProgress
                    )
                }

                val wavFile = File(outputDir, "${jobId}_denoised.wav")
                onProgress(95, "Writing Denoised WAV (48 kHz mono)…", mem.sample(), mem.peakPssMb)
                WavExportUtils.writePlanarFloatAsWav16(
                    channels = arrayOf(enhancedMono),
                    frameCount = totalFrames,
                    sampleRate = AudioToolSpec.DPDFNET_SAMPLE_RATE,
                    outputFile = wavFile
                )

                onProgress(100, "Noise removal complete", mem.sample(), mem.peakPssMb)
                return EngineResult(
                    outputs = listOf(
                        StemOutputFile(
                            stemLabel = "Denoised",
                            wavFile = wavFile,
                            sampleRate = AudioToolSpec.DPDFNET_SAMPLE_RATE,
                            channelCount = 1,
                            durationMs = decoded.durationMs
                        )
                    ),
                    elapsedMs = System.currentTimeMillis() - startMs,
                    memoryStats = mem.toStats()
                )
            }
        }
    }

    private fun runDpdfStftStreaming(
        env: OrtEnvironment,
        session: OrtSession,
        monoIn: FloatArray,
        totalFrames: Int,
        primaryInName: String,
        primaryShape: LongArray,
        otherDataInNames: List<String>,
        inputInfos: Map<String, NodeInfo>,
        stateInNames: List<String>,
        stateOutNames: List<String>,
        outputNames: List<String>,
        mem: MemoryTracker,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): FloatArray {
        val bins = primaryShape.firstOrNull { it in 129L..2049L }?.toInt()
            ?: (AudioToolSpec.DPDFNET_DEFAULT_NFFT / 2 + 1)
        val nFft = (bins - 1) * 2
        val hop = nFft / 2
        val fft = MixedRadixFft960OrDft(nFft)
        val window = createVorbisWindow(nFft)

        val primaryOutName = outputNames.firstOrNull { it !in stateOutNames && it.lowercase(Locale.US).contains("spec") }
            ?: outputNames.firstOrNull { it !in stateOutNames }
            ?: outputNames.first()

        // Pair state inputs & outputs cleanly
        val stateBuffers = initializeStateBuffers(stateInNames, inputInfos)
        val stateShapeMap = resolveStateShapes(stateInNames, inputInfos)

        // Running normalization stats for optional magnitude/feature inputs (HR variant)
        val outPcm = FloatArray(totalFrames + nFft)
        val normAcc = FloatArray(totalFrames + nFft)
        val frameTime = FloatArray(nFft)
        val specRe = FloatArray(nFft)
        val specIm = FloatArray(nFft)
        val enhancedRe = FloatArray(nFft)
        val enhancedIm = FloatArray(nFft)
        val specFlat = FloatArray(bins * 2)

        // Match primary tensor layout: [1, 1, F, 2], [1, F, 2], or [1, 2, F]
        val isChannelFirstComplex = primaryShape.size >= 3 && primaryShape[primaryShape.size - 2] == 2L && primaryShape.last() == bins.toLong()
        val effectivePrimaryShape = sanitizeShape(primaryShape, fallback = longArrayOf(1L, 1L, bins.toLong(), 2L))

        val numSteps = ((totalFrames + hop - 1) / hop).coerceAtLeast(1)
        var lastReportedPct = -1
        var runningMean = 0f
        var runningVar = 1f
        val normAlpha = 0.99f

        for (step in 0 until numSteps) {
            val offset = step * hop
            for (i in 0 until nFft) {
                val idx = offset + i - hop
                val sample = if (idx in 0 until totalFrames) monoIn[idx] else 0f
                frameTime[i] = sample * window[i]
            }

            fft.forwardReal(frameTime, specRe, specIm)

            if (isChannelFirstComplex) {
                for (b in 0 until bins) {
                    specFlat[b] = specRe[b]
                    specFlat[bins + b] = specIm[b]
                }
            } else {
                for (b in 0 until bins) {
                    specFlat[b * 2] = specRe[b]
                    specFlat[b * 2 + 1] = specIm[b]
                }
            }

            val createdTensors = mutableListOf<OnnxTensor>()
            val feeds = linkedMapOf<String, OnnxTensor>()
            try {
                val specTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(specFlat), effectivePrimaryShape)
                createdTensors.add(specTensor)
                feeds[primaryInName] = specTensor

                // Handle any auxiliary feature/mag tensor if the model expects one
                otherDataInNames.forEach { auxName ->
                    val auxInfo = inputInfos[auxName]?.info as? TensorInfo
                    val auxShape = sanitizeShape(auxInfo?.shape ?: longArrayOf(1L, 1L, bins.toLong()), longArrayOf(1L, 1L, bins.toLong()))
                    val auxSize = shapeElementCount(auxShape).coerceAtLeast(1)
                    val auxArr = FloatArray(auxSize)
                    val lower = auxName.lowercase(Locale.US)
                    if (lower.contains("feat") || lower.contains("mag") || lower.contains("erb")) {
                        val count = min(auxSize, bins)
                        for (b in 0 until count) {
                            val mag = sqrt(specRe[b] * specRe[b] + specIm[b] * specIm[b])
                            val logMag = ln(mag + 1e-6f)
                            runningMean = normAlpha * runningMean + (1f - normAlpha) * logMag
                            val diff = logMag - runningMean
                            runningVar = normAlpha * runningVar + (1f - normAlpha) * (diff * diff)
                            auxArr[b] = diff / (sqrt(runningVar) + 1e-5f)
                        }
                    }
                    val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(auxArr), auxShape)
                    createdTensors.add(t)
                    feeds[auxName] = t
                }

                // Feed recurrent state tensors
                stateInNames.forEach { sName ->
                    val sArr = stateBuffers[sName] ?: FloatArray(1)
                    val sShape = stateShapeMap[sName] ?: longArrayOf(1L)
                    val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(sArr), sShape)
                    createdTensors.add(t)
                    feeds[sName] = t
                }

                session.run(feeds).use { res ->
                    val outTensor = res.get(primaryOutName).orElse(null) as? OnnxTensor
                        ?: res.get(0) as? OnnxTensor
                        ?: throw IllegalStateException("DPDFNet did not return a spectral output tensor.")
                    val outFb = outTensor.floatBuffer
                    outFb.rewind()
                    val outLen = outFb.remaining()

                    if (outLen >= bins * 2) {
                        if (isChannelFirstComplex) {
                            for (b in 0 until bins) {
                                enhancedRe[b] = outFb.get(b)
                                enhancedIm[b] = outFb.get(bins + b)
                            }
                        } else {
                            for (b in 0 until bins) {
                                enhancedRe[b] = outFb.get(b * 2)
                                enhancedIm[b] = outFb.get(b * 2 + 1)
                            }
                        }
                    } else if (outLen == bins) {
                        // Gain-mask style output
                        for (b in 0 until bins) {
                            val g = outFb.get(b).coerceIn(0f, 1.5f)
                            enhancedRe[b] = specRe[b] * g
                            enhancedIm[b] = specIm[b] * g
                        }
                    } else {
                        for (b in 0 until bins) {
                            enhancedRe[b] = specRe[b]
                            enhancedIm[b] = specIm[b]
                        }
                    }

                    // Update streaming state buffers for the next frame
                    stateInNames.forEachIndexed { i, inName ->
                        val outName = stateOutNames.getOrNull(i) ?: return@forEachIndexed
                        val sOut = res.get(outName).orElse(null) as? OnnxTensor ?: return@forEachIndexed
                        val buf = stateBuffers[inName] ?: return@forEachIndexed
                        val fb = sOut.floatBuffer
                        fb.rewind()
                        val copyLen = min(buf.size, fb.remaining())
                        fb.get(buf, 0, copyLen)
                    }
                }
            } finally {
                createdTensors.forEach { runCatching { it.close() } }
            }

            // Reconstruct Hermitian symmetry and inverse FFT
            for (b in 1 until bins - 1) {
                enhancedRe[nFft - b] = enhancedRe[b]
                enhancedIm[nFft - b] = -enhancedIm[b]
            }
            enhancedIm[0] = 0f
            enhancedIm[bins - 1] = 0f

            fft.inverseToReal(enhancedRe, enhancedIm, frameTime)
            for (i in 0 until nFft) {
                val idx = offset + i - hop
                if (idx in 0 until totalFrames) {
                    val w = window[i]
                    outPcm[idx] += frameTime[i] * w
                    normAcc[idx] += w * w
                }
            }

            val pct = 24 + ((step * 68) / numSteps)
            if (pct != lastReportedPct && (step % 25 == 0 || step == numSteps - 1)) {
                lastReportedPct = pct
                onProgress(pct, "Denoising frame ${step + 1}/$numSteps…", mem.sample(), mem.peakPssMb)
            }
        }

        val finalOut = FloatArray(totalFrames)
        for (i in 0 until totalFrames) {
            val w2 = normAcc[i]
            finalOut[i] = if (w2 > 1e-6f) (outPcm[i] / w2).coerceIn(-1f, 1f) else monoIn[i]
        }
        return finalOut
    }

    private fun runDpdfWaveformStreaming(
        env: OrtEnvironment,
        session: OrtSession,
        monoIn: FloatArray,
        totalFrames: Int,
        primaryInName: String,
        primaryShape: LongArray,
        inputInfos: Map<String, NodeInfo>,
        stateInNames: List<String>,
        stateOutNames: List<String>,
        outputNames: List<String>,
        mem: MemoryTracker,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): FloatArray {
        val chunkLen = primaryShape.lastOrNull()?.toInt()?.takeIf { it > 0 }
            ?: AudioToolSpec.DPDFNET_DEFAULT_HOP
        val effShape = sanitizeShape(primaryShape, longArrayOf(1L, chunkLen.toLong()))
        val outPrimaryName = outputNames.firstOrNull { it !in stateOutNames } ?: outputNames.first()

        val stateBuffers = initializeStateBuffers(stateInNames, inputInfos)
        val stateShapeMap = resolveStateShapes(stateInNames, inputInfos)

        val result = FloatArray(totalFrames)
        val chunkBuf = FloatArray(chunkLen)
        val numSteps = ((totalFrames + chunkLen - 1) / chunkLen).coerceAtLeast(1)
        var lastPct = -1

        for (step in 0 until numSteps) {
            val start = step * chunkLen
            val copyLen = min(chunkLen, totalFrames - start)
            chunkBuf.fill(0f)
            System.arraycopy(monoIn, start, chunkBuf, 0, copyLen)

            val created = mutableListOf<OnnxTensor>()
            val feeds = linkedMapOf<String, OnnxTensor>()
            try {
                val xTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(chunkBuf), effShape)
                created.add(xTensor)
                feeds[primaryInName] = xTensor

                stateInNames.forEach { sName ->
                    val arr = stateBuffers[sName] ?: FloatArray(1)
                    val shp = stateShapeMap[sName] ?: longArrayOf(1L)
                    val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(arr), shp)
                    created.add(t)
                    feeds[sName] = t
                }

                session.run(feeds).use { res ->
                    val outTensor = res.get(outPrimaryName).orElse(null) as? OnnxTensor
                        ?: res.get(0) as? OnnxTensor
                        ?: throw IllegalStateException("DPDFNet did not return an audio output tensor.")
                    val fb = outTensor.floatBuffer
                    fb.rewind()
                    val n = min(copyLen, fb.remaining())
                    for (i in 0 until n) {
                        result[start + i] = fb.get(i).coerceIn(-1f, 1f)
                    }

                    stateInNames.forEachIndexed { i, inName ->
                        val outName = stateOutNames.getOrNull(i) ?: return@forEachIndexed
                        val sOut = res.get(outName).orElse(null) as? OnnxTensor ?: return@forEachIndexed
                        val buf = stateBuffers[inName] ?: return@forEachIndexed
                        val sFb = sOut.floatBuffer
                        sFb.rewind()
                        val sCopy = min(buf.size, sFb.remaining())
                        sFb.get(buf, 0, sCopy)
                    }
                }
            } finally {
                created.forEach { runCatching { it.close() } }
            }

            val pct = 24 + ((step * 68) / numSteps)
            if (pct != lastPct && (step % 25 == 0 || step == numSteps - 1)) {
                lastPct = pct
                onProgress(pct, "Denoising chunk ${step + 1}/$numSteps…", mem.sample(), mem.peakPssMb)
            }
        }
        return result
    }

    private fun sanitizeShape(raw: LongArray, fallback: LongArray): LongArray {
        if (raw.isEmpty()) return fallback
        return LongArray(raw.size) { i -> if (raw[i] > 0L) raw[i] else 1L }
    }

    private fun shapeElementCount(shape: LongArray): Int {
        var total = 1L
        for (d in shape) {
            total *= d.coerceAtLeast(1L)
            if (total > 10_000_000L) return 10_000_000
        }
        return total.toInt()
    }

    private fun resolveStateShapes(
        stateInNames: List<String>,
        inputInfos: Map<String, NodeInfo>
    ): Map<String, LongArray> {
        val map = linkedMapOf<String, LongArray>()
        stateInNames.forEach { name ->
            val info = inputInfos[name]?.info as? TensorInfo
            val shape = sanitizeShape(info?.shape ?: longArrayOf(1L), longArrayOf(1L))
            map[name] = shape
        }
        return map
    }

    private fun initializeStateBuffers(
        stateInNames: List<String>,
        inputInfos: Map<String, NodeInfo>
    ): Map<String, FloatArray> {
        val map = linkedMapOf<String, FloatArray>()
        stateInNames.forEach { name ->
            val info = inputInfos[name]?.info as? TensorInfo
            val shape = sanitizeShape(info?.shape ?: longArrayOf(1L), longArrayOf(1L))
            map[name] = FloatArray(shapeElementCount(shape))
        }
        return map
    }

    private fun createVorbisWindow(size: Int): FloatArray {
        return FloatArray(size) { n ->
            val s = sin(PI * (n + 0.5) / size.toDouble())
            sin((PI / 2.0) * s * s).toFloat()
        }
    }

    /**
     * Fast mixed-radix FFT optimized specifically for `n_fft = 960` (`64 × 15`)
     * with a clean fallback DFT for any non-960 power-of-even window sizes.
     */
    private class MixedRadixFft960OrDft(private val n: Int) {
        private val is960 = (n == 960)
        private val sub = 64
        private val groups = 15

        // Precomputed twiddle tables for radix-2 64-point FFT and 15-point DFT
        private val tw64Re = FloatArray(32) { k -> cos(-2.0 * PI * k / 64.0).toFloat() }
        private val tw64Im = FloatArray(32) { k -> sin(-2.0 * PI * k / 64.0).toFloat() }
        private val tw960Re = FloatArray(n) { k -> cos(-2.0 * PI * k / n.toDouble()).toFloat() }
        private val tw960Im = FloatArray(n) { k -> sin(-2.0 * PI * k / n.toDouble()).toFloat() }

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

        // General fallback tables
        private val dftCos = if (!is960) FloatArray(n) { k -> cos(-2.0 * PI * k / n.toDouble()).toFloat() } else FloatArray(0)
        private val dftSin = if (!is960) FloatArray(n) { k -> sin(-2.0 * PI * k / n.toDouble()).toFloat() } else FloatArray(0)

        fun forwardReal(input: FloatArray, outRe: FloatArray, outIm: FloatArray) {
            if (!is960) {
                val half = n / 2 + 1
                for (k in 0 until half) {
                    var sumR = 0f
                    var sumI = 0f
                    var idx = 0
                    for (t in 0 until n) {
                        val v = input[t]
                        sumR += v * dftCos[idx]
                        sumI += v * dftSin[idx]
                        idx += k
                        if (idx >= n) idx -= n
                    }
                    outRe[k] = sumR
                    outIm[k] = sumI
                }
                return
            }

            // Cooley-Tukey decomposition: n = 15 × 64
            for (g in 0 until groups) {
                for (j in 0 until sub) {
                    workRe[j] = input[j * groups + g]
                    workIm[j] = 0f
                }
                fft64(workRe, workIm, inverse = false)
                System.arraycopy(workRe, 0, grpRe[g], 0, sub)
                System.arraycopy(workIm, 0, grpIm[g], 0, sub)
            }

            val half = n / 2 + 1
            for (k in 0 until half) {
                val k64 = k % sub
                var sumR = 0f
                var sumI = 0f
                var twIdx = 0
                for (g in 0 until groups) {
                    val ar = grpRe[g][k64]
                    val ai = grpIm[g][k64]
                    val wr = tw960Re[twIdx]
                    val wi = tw960Im[twIdx]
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
            if (!is960) {
                val invN = 1f / n.toFloat()
                for (t in 0 until n) {
                    var sum = 0f
                    var idx = 0
                    for (k in 0 until n) {
                        sum += inRe[k] * dftCos[idx] + inIm[k] * dftSin[idx]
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

            val invN = 1f / n.toFloat()
            for (t in 0 until n) {
                val t64 = t % sub
                var sum = 0f
                var twIdx = 0
                for (g in 0 until groups) {
                    val ar = grpRe[g][t64]
                    val ai = grpIm[g][t64]
                    // Conjugate twiddle for inverse FFT
                    val wr = tw960Re[twIdx]
                    val wi = -tw960Im[twIdx]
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
}
