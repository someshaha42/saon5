package com.example.features.caption

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline ONNX Runtime CPU engine for the bundled AuroraASR-1M (Conformer-CTC, English-only) model.
 *
 * Reuses the app's existing [AudioPcmDecoder] and [SrtFormatter] infrastructure so transcription
 * output plugs directly into the existing Caption preview, cue editor, SRT export, and video export.
 *
 * Long audio streams are split into energy-aware chunks (≤25s) to bound self-attention RAM/compute
 * while maintaining seamless, strictly monotonic timestamps across the entire clip.
 */
class AuroraAsrEngine(private val context: Context) {

    private val inferenceMutex = Mutex()
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    private var cachedSession: OrtSession? = null

    @Volatile
    private var cachedDecoder: AuroraAsrCtcDecoder? = null

    private val modelDir: File
        get() = File(context.filesDir, AuroraAsrSpec.MODEL_DIR_NAME).apply { mkdirs() }

    private val modelFile: File
        get() = File(modelDir, AuroraAsrSpec.MODEL_FILE_NAME)

    private val vocabFile: File
        get() = File(modelDir, AuroraAsrSpec.VOCAB_FILE_NAME)

    private val bpeFile: File
        get() = File(modelDir, AuroraAsrSpec.BPE_FILE_NAME)

    data class AssetStatus(
        val isReady: Boolean,
        val totalSizeBytes: Long = 0L,
        val errorMessage: String? = null
    )

    fun hasBundledAssets(): Boolean {
        return runCatching {
            val entries = context.assets.list(AuroraAsrSpec.ASSET_DIR) ?: emptyArray()
            AuroraAsrSpec.MODEL_FILE_NAME in entries &&
                AuroraAsrSpec.VOCAB_FILE_NAME in entries &&
                AuroraAsrSpec.BPE_FILE_NAME in entries
        }.getOrDefault(false)
    }

    /**
     * Atomically extracts all bundled AuroraASR-1M assets (`model.onnx`, `vocab.json`,
     * `bpe256.model`) from APK assets into private app storage if missing or mismatched.
     */
    fun ensureAssetsExtracted(): AssetStatus {
        return try {
            if (!hasBundledAssets()) {
                return AssetStatus(
                    isReady = false,
                    errorMessage = "Built-in AuroraASR-1M assets are missing from the app bundle."
                )
            }
            val files = listOf(
                AuroraAsrSpec.MODEL_FILE_NAME to modelFile,
                AuroraAsrSpec.VOCAB_FILE_NAME to vocabFile,
                AuroraAsrSpec.BPE_FILE_NAME to bpeFile
            )
            var totalBytes = 0L
            for ((fileName, target) in files) {
                val assetPath = "${AuroraAsrSpec.ASSET_DIR}/$fileName"
                extractAssetAtomically(assetPath, target)
                totalBytes += target.length()
            }
            AssetStatus(isReady = true, totalSizeBytes = totalBytes)
        } catch (t: Throwable) {
            AssetStatus(
                isReady = false,
                errorMessage = t.message ?: "Could not prepare built-in AuroraASR-1M model."
            )
        }
    }

    private fun extractAssetAtomically(assetPath: String, target: File) {
        val expectedSize = runCatching {
            context.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)

        val valid = target.exists() && target.length() > 0L &&
            (expectedSize <= 0L || target.length() == expectedSize)
        if (valid) return

        val tmp = File(modelDir, "${target.name}.tmp")
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, bufferSize = 256 * 1024)
                }
            }
            if (tmp.length() <= 0L) {
                throw IOException("Extracted asset '$assetPath' is empty.")
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    fun requestCancel() {
        cancelFlag.set(true)
    }

    fun release() {
        val session = cachedSession
        cachedSession = null
        cachedDecoder = null
        if (session != null) {
            runCatching { session.close() }
        }
    }

    private fun ensureLoaded(onProgress: (Int, String) -> Unit): Pair<OrtSession, AuroraAsrCtcDecoder> {
        val existingSession = cachedSession
        val existingDecoder = cachedDecoder
        if (existingSession != null && existingDecoder != null) {
            return existingSession to existingDecoder
        }

        val status = ensureAssetsExtracted()
        if (!status.isReady) {
            throw IOException(status.errorMessage ?: "AuroraASR-1M model assets unavailable.")
        }

        onProgress(22, "Loading AuroraASR-1M model…")
        val decoder = AuroraAsrCtcDecoder.fromVocabFile(vocabFile)
        val env = OrtEnvironment.getEnvironment()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val opts = OrtSession.SessionOptions().apply {
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
        val session = try {
            env.createSession(modelFile.absolutePath, opts)
        } finally {
            runCatching { opts.close() }
        }
        cachedSession = session
        cachedDecoder = decoder
        return session to decoder
    }

    suspend fun processLayerAudio(
        layerId: String,
        mediaUri: Uri,
        sourceName: String,
        onProgress: (Int, String) -> Unit
    ): WhisperCaptionEngine.EngineOutcome {
        if (!inferenceMutex.tryLock()) {
            return WhisperCaptionEngine.EngineOutcome.Error(
                "Another caption job is already running. Please wait or cancel it first."
            )
        }

        return try {
            cancelFlag.set(false)

            // Stage 1: Decode audio from the selected timeline layer to 16 kHz mono float32
            onProgress(2, "Extracting audio from selected layer…")
            val decoded = AudioPcmDecoder.decodeToMono16k(
                context = context,
                uri = mediaUri,
                isCancelled = { cancelFlag.get() },
                onProgress = { decodePct ->
                    val overall = 2 + (decodePct * 18) / 100
                    onProgress(overall, "Extracting audio… ($decodePct%)")
                }
            )
            if (cancelFlag.get()) {
                return WhisperCaptionEngine.EngineOutcome.Cancelled("Processing cancelled.")
            }

            val samples = decoded.samples
            if (samples.size < AuroraAsrFeatureExtractor.MIN_SAMPLES) {
                return WhisperCaptionEngine.EngineOutcome.Error(
                    "Audio is too short for AuroraASR-1M (minimum ~20 ms required)."
                )
            }

            // Stage 2: Load cached ONNX session & SentencePiece vocab
            val (session, decoder) = ensureLoaded(onProgress)
            if (cancelFlag.get()) {
                return WhisperCaptionEngine.EngineOutcome.Cancelled("Processing cancelled.")
            }

            val inputName = session.inputNames.firstOrNull() ?: "input_features"
            val env = OrtEnvironment.getEnvironment()

            // Stage 3: Split long audio into energy-aware chunks to avoid O(T^2) attention spikes
            val chunks = planChunks(samples)
            val allWords = mutableListOf<AuroraAsrCtcDecoder.TimedTokenWord>()

            chunks.forEachIndexed { idx, chunk ->
                if (cancelFlag.get()) {
                    return WhisperCaptionEngine.EngineOutcome.Cancelled("Processing cancelled.")
                }
                val basePct = 26 + (idx * 68) / chunks.size.coerceAtLeast(1)
                val label = if (chunks.size > 1) {
                    "Transcribing English (${idx + 1}/${chunks.size})…"
                } else {
                    "Transcribing English…"
                }
                onProgress(basePct, label)

                val chunkLen = chunk.endSample - chunk.startSample
                if (chunkLen < AuroraAsrFeatureExtractor.MIN_SAMPLES) return@forEachIndexed

                val chunkOffsetMs = (chunk.startSample.toLong() * 1000L) / AuroraAsrFeatureExtractor.SAMPLE_RATE
                val chunkDurationMs = (chunkLen.toLong() * 1000L) / AuroraAsrFeatureExtractor.SAMPLE_RATE

                val mel = AuroraAsrFeatureExtractor.extract(
                    samples = samples,
                    offset = chunk.startSample,
                    length = chunkLen
                )
                val shape = longArrayOf(1L, mel.numFrames.toLong(), mel.numMels.toLong())

                OnnxTensor.createTensor(env, FloatBuffer.wrap(mel.data), shape).use { inputTensor ->
                    session.run(mapOf(inputName to inputTensor)).use { outputs ->
                        val logitsTensor = (outputs.get("logits").orElse(null)
                            ?: outputs.first().value) as? OnnxTensor
                            ?: throw IllegalStateException("AuroraASR-1M did not emit a logits tensor.")

                        val outShape = logitsTensor.info.shape
                        val outFrames = when {
                            outShape.size == 3 -> outShape[1].toInt()
                            outShape.size == 2 -> outShape[0].toInt()
                            else -> throw IllegalStateException("Unexpected AuroraASR-1M output shape: ${outShape.contentToString()}")
                        }
                        val numClasses = outShape.last().toInt()
                        val fb = logitsTensor.floatBuffer.duplicate()
                        fb.rewind()
                        val logits = FloatArray(fb.remaining())
                        fb.get(logits)

                        val decodedChunk = decoder.decodeLogits(
                            logits = logits,
                            outFrames = outFrames,
                            classes = numClasses,
                            chunkOffsetMs = chunkOffsetMs,
                            chunkDurationMs = chunkDurationMs
                        )
                        allWords.addAll(decodedChunk.words)
                    }
                }
            }

            if (cancelFlag.get()) {
                return WhisperCaptionEngine.EngineOutcome.Cancelled("Processing cancelled.")
            }

            onProgress(96, "Building SRT timestamps…")
            val segments = AuroraAsrCtcDecoder.groupWordsIntoSegments(
                words = allWords,
                totalDurationMs = decoded.durationMs
            )
            val srt = SrtFormatter.formatSrt(segments)
            onProgress(100, "Complete")

            WhisperCaptionEngine.EngineOutcome.Success(
                CaptionJobResult(
                    layerId = layerId,
                    detectedLanguageCode = "en",
                    detectedLanguageName = "English (AuroraASR-1M)",
                    languageProbability = 1f,
                    segments = segments,
                    srtContent = srt,
                    sourceName = sourceName,
                    durationMs = decoded.durationMs
                )
            )
        } catch (_: AudioPcmDecoder.CancelledException) {
            WhisperCaptionEngine.EngineOutcome.Cancelled("Processing cancelled.")
        } catch (e: IOException) {
            WhisperCaptionEngine.EngineOutcome.Error(e.message ?: "No playable audio track found in the selected layer.")
        } catch (_: OutOfMemoryError) {
            release()
            WhisperCaptionEngine.EngineOutcome.Error("Not enough RAM available for AuroraASR-1M. Close other apps and try again.")
        } catch (t: Throwable) {
            WhisperCaptionEngine.EngineOutcome.Error(t.message ?: "Unexpected error during AuroraASR-1M transcription.")
        } finally {
            cancelFlag.set(false)
            inferenceMutex.unlock()
        }
    }

    private data class AudioChunk(val startSample: Int, val endSample: Int)

    /**
     * Keeps clips ≤28s as a single chunk; splits longer audio at the quietest 100 ms valley
     * between 15s and 24s so Conformer self-attention stays fast and low-memory on mobile.
     */
    private fun planChunks(samples: FloatArray): List<AudioChunk> {
        val sr = AuroraAsrFeatureExtractor.SAMPLE_RATE
        val singlePassLimit = 28 * sr
        if (samples.size <= singlePassLimit) {
            return listOf(AudioChunk(0, samples.size))
        }

        val minChunk = 15 * sr
        val targetChunk = 20 * sr
        val maxChunk = 24 * sr
        val winSize = (sr / 10).coerceAtLeast(160) // 100 ms RMS window

        val chunks = mutableListOf<AudioChunk>()
        var start = 0
        while (start < samples.size) {
            val remaining = samples.size - start
            if (remaining <= singlePassLimit) {
                chunks.add(AudioChunk(start, samples.size))
                break
            }
            val searchStart = start + minChunk
            val searchEnd = (start + maxChunk).coerceAtMost(samples.size - winSize)
            var bestCut = (start + targetChunk).coerceIn(searchStart, searchEnd)
            var bestEnergy = Double.MAX_VALUE

            var pos = searchStart
            while (pos < searchEnd) {
                var energy = 0.0
                for (i in 0 until winSize step 4) {
                    val v = samples[pos + i].toDouble()
                    energy += v * v
                }
                if (energy < bestEnergy) {
                    bestEnergy = energy
                    bestCut = pos + winSize / 2
                }
                pos += winSize
            }
            chunks.add(AudioChunk(start, bestCut))
            start = bestCut
        }
        return chunks
    }
}
