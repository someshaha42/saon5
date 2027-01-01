package com.example.features.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Debug
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Fully built-in, offline DeepFilterNet3 ONNX INT8 speech enhancement engine.
 *
 * Loads `enc.onnx`, `erb_dec.onnx`, `df_dec.onnx`, and `config.ini` directly from
 * APK assets (`assets/deepfilternet3/`) with zero downloads or user imports.
 *
 * Runs CPU-only ONNX Runtime inference (`ai.onnxruntime.android`) in overlapped
 * chunks so peak memory stays low even on long audio files while preserving seamless
 * GRU/convolution context across chunk boundaries.
 */
class DeepFilterNet3Engine(private val context: Context) {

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

    /**
     * Copies the 4 bundled DeepFilterNet3 asset files once to internal storage so
     * ONNX Runtime can load them natively without extra heap duplication.
     */
    private fun ensureModelFilesExtracted(): Triple<File, File, File> {
        val targetDir = File(context.filesDir, DeepFilterNet3Config.ASSET_DIR).apply { mkdirs() }
        val names = listOf(
            DeepFilterNet3Config.ENC_ASSET_NAME,
            DeepFilterNet3Config.ERB_DEC_ASSET_NAME,
            DeepFilterNet3Config.DF_DEC_ASSET_NAME,
            DeepFilterNet3Config.CONFIG_ASSET_NAME
        )
        names.forEach { name ->
            val assetPath = "${DeepFilterNet3Config.ASSET_DIR}/$name"
            val outFile = File(targetDir, name)
            val expectedSize = runCatching {
                context.assets.openFd(assetPath).use { it.length }
            }.getOrDefault(-1L)
            val needsCopy = !outFile.exists() || outFile.length() == 0L ||
                (expectedSize > 0L && outFile.length() != expectedSize)
            if (needsCopy) {
                val tmpFile = File(targetDir, "$name.tmp")
                context.assets.open(assetPath).use { ins ->
                    FileOutputStream(tmpFile).use { fos ->
                        ins.copyTo(fos, bufferSize = 64 * 1024)
                    }
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
            }
        }
        return Triple(
            File(targetDir, DeepFilterNet3Config.ENC_ASSET_NAME),
            File(targetDir, DeepFilterNet3Config.ERB_DEC_ASSET_NAME),
            File(targetDir, DeepFilterNet3Config.DF_DEC_ASSET_NAME)
        )
    }

    private fun createCpuSessionOptions(): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            setInterOpNumThreads(1)
        }
    }

    fun runEnhanceSpeech(
        decoded: AudioStreamDecoder.DecodedPcm,
        outputDir: File,
        jobId: String,
        onProgress: (percent: Int, stage: String, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): AudioInferenceEngine.EngineResult {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker()
        val config = DeepFilterNet3Config.loadFromAssets(context)
        val dsp = DeepFilterNet3Dsp(config)
        outputDir.mkdirs()

        onProgress(20, "Loading DeepFilterNet3 INT8 models…", mem.sample(), mem.peakPssMb)
        val (encFile, erbFile, dfFile) = ensureModelFilesExtracted()

        val monoIn = decoded.channels[0]
        val totalSamples = decoded.frameCount
        val nbErb = config.nbErb
        val nbDf = config.nbDf
        val freqBins = config.freqBins
        val dfTapFloats = config.dfOrder * 2
        val convLookahead = config.convLookahead

        onProgress(24, "Analyzing spectrum (STFT + ERB)…", mem.sample(), mem.peakPssMb)
        val stft = dsp.analyze(monoIn)
        val features = dsp.extractFeatures(stft)
        val numFrames = stft.numFrames

        val enhancedRe = FloatArray(numFrames * freqBins)
        val enhancedIm = FloatArray(numFrames * freqBins)

        val env = OrtEnvironment.getEnvironment()
        createCpuSessionOptions().use { opts ->
            env.createSession(encFile.absolutePath, opts).use { encSession ->
                env.createSession(erbFile.absolutePath, opts).use { erbSession ->
                    env.createSession(dfFile.absolutePath, opts).use { dfSession ->
                        onProgress(
                            28,
                            "DeepFilterNet3 ready • Enhancing speech…",
                            mem.sample(),
                            mem.peakPssMb
                        )

                        // Process in overlapping chunks: 4.0s core + 0.30s left GRU warmup + 0.10s right lookahead
                        val coreFrames = 400
                        val ctxLeft = 30
                        val ctxRight = 10
                        val numChunks = ((numFrames + coreFrames - 1) / coreFrames).coerceAtLeast(1)

                        for (chunkIdx in 0 until numChunks) {
                            val coreStart = chunkIdx * coreFrames
                            val coreEnd = min(numFrames, coreStart + coreFrames)
                            val padStart = max(0, coreStart - ctxLeft)
                            val padEnd = min(numFrames, coreEnd + ctxRight)
                            val seqLen = (padEnd - padStart).coerceAtLeast(1)

                            // Build feat_erb [1, 1, S, 32] and feat_spec [1, 2, S, 96]
                            // Applying `pad_feat` (drop first `convLookahead`, append zeros at end)
                            val erbInArr = FloatArray(seqLen * nbErb)
                            val specInArr = FloatArray(2 * seqLen * nbDf)
                            val imagPlaneOff = seqLen * nbDf

                            for (s in 0 until seqLen) {
                                val srcFrame = padStart + s + convLookahead
                                if (srcFrame in 0 until numFrames) {
                                    System.arraycopy(
                                        features.featErb,
                                        srcFrame * nbErb,
                                        erbInArr,
                                        s * nbErb,
                                        nbErb
                                    )
                                    val featOff = srcFrame * nbDf
                                    val dstOff = s * nbDf
                                    System.arraycopy(features.featSpecRe, featOff, specInArr, dstOff, nbDf)
                                    System.arraycopy(features.featSpecIm, featOff, specInArr, imagPlaneOff + dstOff, nbDf)
                                }
                            }

                            val erbShape = longArrayOf(1L, 1L, seqLen.toLong(), nbErb.toLong())
                            val specShape = longArrayOf(1L, 2L, seqLen.toLong(), nbDf.toLong())

                            var erbMaskOut: FloatArray? = null
                            var dfCoefsOut: FloatArray? = null

                            OnnxTensor.createTensor(env, FloatBuffer.wrap(erbInArr), erbShape).use { featErbTensor ->
                                OnnxTensor.createTensor(env, FloatBuffer.wrap(specInArr), specShape).use { featSpecTensor ->
                                    encSession.run(
                                        mapOf(
                                            "feat_erb" to featErbTensor,
                                            "feat_spec" to featSpecTensor
                                        )
                                    ).use { encRes ->
                                        val e0 = encRes.get("e0").orElseThrow() as OnnxTensor
                                        val e1 = encRes.get("e1").orElseThrow() as OnnxTensor
                                        val e2 = encRes.get("e2").orElseThrow() as OnnxTensor
                                        val e3 = encRes.get("e3").orElseThrow() as OnnxTensor
                                        val emb = encRes.get("emb").orElseThrow() as OnnxTensor
                                        val c0 = encRes.get("c0").orElseThrow() as OnnxTensor

                                        erbSession.run(
                                            mapOf(
                                                "emb" to emb,
                                                "e3" to e3,
                                                "e2" to e2,
                                                "e1" to e1,
                                                "e0" to e0
                                            )
                                        ).use { erbRes ->
                                            val mTensor = erbRes.get("m").orElse(null) as? OnnxTensor
                                                ?: erbRes.get(0) as OnnxTensor
                                            val fb = mTensor.floatBuffer
                                            fb.rewind()
                                            erbMaskOut = FloatArray(fb.remaining()).also { fb.get(it) }
                                        }

                                        dfSession.run(
                                            mapOf(
                                                "emb" to emb,
                                                "c0" to c0
                                            )
                                        ).use { dfRes ->
                                            val coefsTensor = dfRes.get("coefs").orElse(null) as? OnnxTensor
                                                ?: dfRes.get(0) as OnnxTensor
                                            val fb = coefsTensor.floatBuffer
                                            fb.rewind()
                                            dfCoefsOut = FloatArray(fb.remaining()).also { fb.get(it) }
                                        }
                                    }
                                }
                            }

                            val maskArr = erbMaskOut
                                ?: throw IllegalStateException("DeepFilterNet3 ERB decoder returned empty mask.")
                            val coefsArr = dfCoefsOut
                                ?: throw IllegalStateException("DeepFilterNet3 DF decoder returned empty coefficients.")

                            val frameStrideCoefs = nbDf * dfTapFloats
                            for (frameIdx in coreStart until coreEnd) {
                                val localIdx = frameIdx - padStart
                                val maskOff = localIdx * nbErb
                                val coefsOff = localIdx * frameStrideCoefs
                                if (maskOff + nbErb <= maskArr.size && coefsOff + frameStrideCoefs <= coefsArr.size) {
                                    dsp.applyErbMaskAndDeepFilterForFrame(
                                        origStft = stft,
                                        frameIndex = frameIdx,
                                        erbMask = maskArr,
                                        erbMaskOffset = maskOff,
                                        dfCoefs = coefsArr,
                                        dfCoefsOffset = coefsOff,
                                        outRe = enhancedRe,
                                        outIm = enhancedIm
                                    )
                                }
                            }

                            val pct = 28 + (((chunkIdx + 1) * 60) / numChunks)
                            onProgress(
                                pct,
                                "Enhancing speech ${chunkIdx + 1}/$numChunks…",
                                mem.sample(),
                                mem.peakPssMb
                            )
                        }
                    }
                }
            }
        }

        onProgress(91, "Reconstructing audio (ISTFT)…", mem.sample(), mem.peakPssMb)
        val enhancedMono = dsp.synthesize(enhancedRe, enhancedIm, numFrames, totalSamples)

        val wavFile = File(outputDir, "${jobId}_enhanced_speech.wav")
        onProgress(96, "Writing Enhanced Speech WAV (48 kHz mono)…", mem.sample(), mem.peakPssMb)
        WavExportUtils.writePlanarFloatAsWav16(
            channels = arrayOf(enhancedMono),
            frameCount = totalSamples,
            sampleRate = config.sampleRate,
            outputFile = wavFile
        )

        onProgress(100, "Speech enhancement complete", mem.sample(), mem.peakPssMb)
        return AudioInferenceEngine.EngineResult(
            outputs = listOf(
                AudioInferenceEngine.StemOutputFile(
                    stemLabel = "Enhanced Speech",
                    wavFile = wavFile,
                    sampleRate = config.sampleRate,
                    channelCount = 1,
                    durationMs = decoded.durationMs
                )
            ),
            elapsedMs = System.currentTimeMillis() - startMs,
            memoryStats = mem.toStats()
        )
    }
}
