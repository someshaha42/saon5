package com.example.features.caption

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Pure Kotlin + ONNX Runtime CPU Whisper Small inference engine supporting:
 * - English (`whisper-small.en`, `vocab=51864`)
 * - Hindi (`whisper-hindi-small-ONNX`, `vocab=51865`)
 * - Bengali (`BanglaASR`, `vocab=51865`)
 *
 * Tuned for responsive Android CPU execution:
 * - Uses `allow_spinning = 0` + `SEQUENTIAL` execution to prevent big.LITTLE OpenMP stalls.
 * - Uses `ALL_OPT` -> `BASIC_OPT` fallback and adaptive CPU Arena / memory pattern optimization.
 * - Defaults to `no_timestamps` mode matching the official `generation_config.json` of
 *   `BanglaASR` (`return_timestamps: false`) and `whisper-small.en` (`forced_decoder_ids: [[1, 50362]]`).
 * - Uses shorter audio windows (`12s` EN/HI, `10s` BN) for non-KV-cache decoders to cut O(T^2)
 *   decoder runtime dramatically and produce crisp subtitle timestamps automatically.
 * - Supports live per-token progress reporting and instant `RunOptions.setTerminate(true)` cancel.
 */
class WhisperOnnxEngine(private val context: Context) {

    sealed interface EngineOutcome {
        data class Success(val result: CaptionJobResult) : EngineOutcome
        data class Cancelled(val message: String = "Captioning cancelled.") : EngineOutcome
        data class Error(val message: String) : EngineOutcome
    }

    private val mutex = Mutex()
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    private var activeRunOptions: OrtSession.RunOptions? = null

    private var loadedLanguage: CaptionLanguage? = null
    private var loadedEncPath: String? = null
    private var loadedEncModified: Long = -1L
    private var loadedDecPath: String? = null
    private var loadedDecModified: Long = -1L
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null

    fun getEngineInfo(): String = "ONNX Runtime CPU (Whisper Small)"

    fun requestCancel() {
        cancelFlag.set(true)
        runCatching { activeRunOptions?.setTerminate(true) }
    }

    fun releaseModel() {
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        encoderSession = null
        decoderSession = null
        loadedLanguage = null
        loadedEncPath = null
        loadedDecPath = null
        loadedEncModified = -1L
        loadedDecModified = -1L
    }

    suspend fun processLayerAudio(
        layerId: String,
        mediaUri: Uri,
        sourceName: String,
        language: CaptionLanguage,
        encoderFile: File,
        decoderFile: File,
        onProgress: (Int, String) -> Unit
    ): EngineOutcome = mutex.withLock {
        cancelFlag.set(false)
        val runOptions = OrtSession.RunOptions()
        activeRunOptions = runOptions
        try {
            if (!encoderFile.isFile || !decoderFile.isFile) {
                return@withLock EngineOutcome.Error(
                    "${language.displayName} Encoder or Decoder model file is missing. Please re-import it."
                )
            }

            onProgress(2, "Extracting audio from selected layer…")
            val decoded = AudioPcmDecoder.decodeToMono16k(
                context = context,
                uri = mediaUri,
                isCancelled = { cancelFlag.get() },
                onProgress = { pct ->
                    onProgress(2 + (pct * 0.12f).toInt(), "Decoding audio ($pct%)…")
                }
            )
            if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

            onProgress(15, "Loading ${language.displayName} tokenizer…")
            val tokenizer = WhisperOnnxTokenizer.loadForLanguage(context, language)

            val env = OrtEnvironment.getEnvironment()
            val (encSession, decSession) = ensureSessionsLoaded(
                env = env,
                language = language,
                encoderFile = encoderFile,
                decoderFile = decoderFile,
                onProgress = onProgress
            )
            if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

            val encInputName = encSession.inputNames.firstOrNull { it.contains("input_features", true) }
                ?: encSession.inputNames.first()
            val encOutputName = encSession.outputNames.firstOrNull { it.contains("last_hidden", true) }
                ?: encSession.outputNames.first()

            val decInputNames = decSession.inputNames
            val decIdsName = decInputNames.firstOrNull { it == "input_ids" }
                ?: decInputNames.firstOrNull { it.contains("input_ids", true) }
                ?: decInputNames.first()
            val decEncHiddenName = decInputNames.firstOrNull { it.contains("encoder_hidden", true) }
            val decUseCacheName = decInputNames.firstOrNull { it == "use_cache_branch" }
            val decEncAttnMaskName = decInputNames.firstOrNull { it == "encoder_attention_mask" }
            val pastNames = decInputNames.filter { it.startsWith("past_key_values.") }.sorted()
            val decLogitsName = decSession.outputNames.firstOrNull { it.contains("logits", true) }
                ?: decSession.outputNames.first()
            val presentNames = decSession.outputNames.filter { it.startsWith("present.") }.sorted()
            val useKvCache = pastNames.isNotEmpty() && presentNames.size == pastNames.size

            val inputIdsIsInt32 = (decSession.inputInfo[decIdsName]?.info as? TensorInfo)?.type == OnnxJavaType.INT32

            // Shorter windows dramatically speed up non-KV-cache O(T^2) decoders and give natural cue timing.
            val chunkSamplesLimit = when {
                useKvCache -> WhisperLogMelExtractor.CHUNK_SAMPLES // 30s
                language == CaptionLanguage.BENGALI -> 10 * WhisperLogMelExtractor.SAMPLE_RATE // 10s
                else -> 12 * WhisperLogMelExtractor.SAMPLE_RATE // 12s
            }

            val totalSamples = decoded.samples.size
            val totalChunks = ((totalSamples + chunkSamplesLimit - 1) / chunkSamplesLimit).coerceAtLeast(1)

            val rawSegments = mutableListOf<CaptionSegment>()
            var seekSample = 0
            var chunkIndex = 0

            while (seekSample < totalSamples) {
                if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()
                chunkIndex++
                val chunkStartMs = (seekSample.toLong() * 1000L) / WhisperLogMelExtractor.SAMPLE_RATE.toLong()
                val remainingSamples = (totalSamples - seekSample).coerceAtMost(chunkSamplesLimit)
                val chunkDurationSec = remainingSamples.toFloat() / WhisperLogMelExtractor.SAMPLE_RATE.toFloat()
                val chunkDurationMs = (remainingSamples.toLong() * 1000L) / WhisperLogMelExtractor.SAMPLE_RATE.toLong()

                val chunkSpanStart = 26f + ((chunkIndex - 1).toFloat() / totalChunks.toFloat()) * 68f
                val chunkSpanWidth = 68f / totalChunks.toFloat()
                val chunkEndSample = (seekSample + remainingSamples).coerceAtMost(totalSamples)

                // Skip dead-silence chunks immediately so silence produces zero stale captions and runs faster.
                if (!SpeechActivityDetector.hasSpeech(decoded.samples, seekSample, chunkEndSample)) {
                    seekSample += chunkSamplesLimit
                    continue
                }

                val maxNewTokens = computeMaxNewTokens(language, chunkDurationSec, useKvCache)

                onProgress(
                    chunkSpanStart.toInt().coerceIn(26, 93),
                    "Preparing audio features ($chunkIndex/$totalChunks)…"
                )

                val melFeatures = WhisperLogMelExtractor.extractChunk(
                    samples = decoded.samples,
                    startSample = seekSample,
                    chunkSamplesLimit = chunkSamplesLimit,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { melFrac ->
                        val p = (chunkSpanStart + melFrac * chunkSpanWidth * 0.10f).toInt().coerceIn(26, 93)
                        onProgress(p, "Preparing audio features ($chunkIndex/$totalChunks) • ${(melFrac * 100).toInt()}%")
                    }
                )
                if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

                val melShape = longArrayOf(
                    1L,
                    WhisperLogMelExtractor.N_MELS.toLong(),
                    WhisperLogMelExtractor.MAX_FRAMES.toLong()
                )

                var encoderHiddenTensor: OnnxTensor? = null
                try {
                    val encPct = (chunkSpanStart + chunkSpanWidth * 0.14f).toInt().coerceIn(26, 93)
                    onProgress(encPct, "Analyzing ${language.displayName} speech ($chunkIndex/$totalChunks)…")

                    val hiddenData = OnnxTensor.createTensor(env, FloatBuffer.wrap(melFeatures), melShape).use { melTensor ->
                        encSession.run(mapOf(encInputName to melTensor), setOf(encOutputName), runOptions).use { encResult ->
                            val outTensor = encResult.get(encOutputName).get() as OnnxTensor
                            val info = outTensor.info as TensorInfo
                            if (info.type != OnnxJavaType.FLOAT) {
                                throw IllegalStateException("Unsupported encoder output tensor type: ${info.type}")
                            }
                            val fb = outTensor.floatBuffer
                            val copy = FloatArray(fb.remaining())
                            fb.get(copy)
                            info.shape.copyOf() to copy
                        }
                    }
                    if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

                    encoderHiddenTensor = OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(hiddenData.second),
                        hiddenData.first
                    )

                    val decodeStartPct = chunkSpanStart + chunkSpanWidth * 0.25f
                    val decodeSpanPct = chunkSpanWidth * 0.72f
                    val onTokenStep: (Int, Int) -> Unit = { step, maxSteps ->
                        val frac = (step.toFloat() / maxSteps.toFloat()).coerceIn(0f, 1f)
                        val p = (decodeStartPct + frac * decodeSpanPct).toInt().coerceIn(28, 94)
                        onProgress(
                            p,
                            "Transcribing ${language.displayName} • $step/$maxSteps tokens ($chunkIndex/$totalChunks)"
                        )
                    }

                    onProgress(
                        decodeStartPct.toInt().coerceIn(28, 94),
                        "Decoding ${language.displayName} text ($chunkIndex/$totalChunks)…"
                    )

                    val emittedTokens = if (useKvCache) {
                        decodeWithKvCache(
                            env = env,
                            decSession = decSession,
                            runOptions = runOptions,
                            tokenizer = tokenizer,
                            decIdsName = decIdsName,
                            decEncHiddenName = decEncHiddenName,
                            decUseCacheName = decUseCacheName,
                            decEncAttnMaskName = decEncAttnMaskName,
                            pastNames = pastNames,
                            presentNames = presentNames,
                            logitsName = decLogitsName,
                            encoderHiddenTensor = encoderHiddenTensor,
                            encoderSeqLen = hiddenData.first.getOrNull(1)?.toInt() ?: 1500,
                            inputIdsIsInt32 = inputIdsIsInt32,
                            maxNewTokens = maxNewTokens,
                            onTokenStep = onTokenStep
                        )
                    } else {
                        decodeWithoutKvCache(
                            env = env,
                            decSession = decSession,
                            runOptions = runOptions,
                            tokenizer = tokenizer,
                            decIdsName = decIdsName,
                            decEncHiddenName = decEncHiddenName,
                            decEncAttnMaskName = decEncAttnMaskName,
                            logitsName = decLogitsName,
                            encoderHiddenTensor = encoderHiddenTensor,
                            encoderSeqLen = hiddenData.first.getOrNull(1)?.toInt() ?: 1500,
                            inputIdsIsInt32 = inputIdsIsInt32,
                            maxNewTokens = maxNewTokens,
                            onTokenStep = onTokenStep
                        )
                    }

                    if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

                    val parsed = buildChunkSegments(
                        tokens = emittedTokens,
                        tokenizer = tokenizer,
                        samples = decoded.samples,
                        chunkStartSample = seekSample,
                        chunkEndSample = chunkEndSample,
                        chunkStartMs = chunkStartMs,
                        chunkDurationMs = chunkDurationMs,
                        totalDurationMs = decoded.durationMs
                    )
                    rawSegments.addAll(parsed.segments)

                    val advanceSamples = if (parsed.seekAdvanceSamples != null &&
                        seekSample + chunkSamplesLimit < totalSamples
                    ) {
                        parsed.seekAdvanceSamples.coerceIn(
                            WhisperLogMelExtractor.SAMPLE_RATE,
                            chunkSamplesLimit
                        )
                    } else {
                        chunkSamplesLimit
                    }
                    seekSample += advanceSamples
                } finally {
                    runCatching { encoderHiddenTensor?.close() }
                }
            }

            onProgress(96, "Formatting captions & timestamps…")
            val processed = CaptionTextProcessor.processRawSegments(rawSegments)
            val srt = SrtFormatter.formatSrt(processed)
            onProgress(100, "Done")

            EngineOutcome.Success(
                CaptionJobResult(
                    layerId = layerId,
                    detectedLanguageCode = language.code,
                    detectedLanguageName = language.displayName,
                    languageProbability = 1.0f,
                    segments = processed,
                    srtContent = srt,
                    sourceName = sourceName,
                    durationMs = decoded.durationMs,
                    isSample = false
                )
            )
        } catch (_: AudioPcmDecoder.CancelledException) {
            EngineOutcome.Cancelled()
        } catch (_: OutOfMemoryError) {
            releaseModel()
            System.gc()
            EngineOutcome.Error(
                "Not enough RAM to run ${language.displayName} model on this device. Try closing other apps or use a smaller quantized model."
            )
        } catch (t: Throwable) {
            if (cancelFlag.get()) {
                EngineOutcome.Cancelled()
            } else {
                EngineOutcome.Error(
                    t.message?.takeIf { it.isNotBlank() }
                        ?: "ONNX Whisper transcription failed."
                )
            }
        } finally {
            activeRunOptions = null
            runCatching { runOptions.close() }
        }
    }

    private fun computeMaxNewTokens(
        language: CaptionLanguage,
        chunkDurationSec: Float,
        useKvCache: Boolean
    ): Int {
        val sec = chunkDurationSec.coerceAtLeast(1.0f)
        // Account for UTF-8 byte-level BPE expansion on Devanagari (Hindi) and Bengali scripts.
        val tokensPerSec = when (language) {
            CaptionLanguage.ENGLISH -> 4.5f
            CaptionLanguage.HINDI -> 10.0f
            CaptionLanguage.BENGALI -> 15.0f
        }
        val cap = if (useKvCache) MAX_NEW_TOKENS_KV else MAX_NEW_TOKENS_NO_KV
        return (sec * tokensPerSec + 12f).toInt().coerceIn(24, cap)
    }

    private fun ensureSessionsLoaded(
        env: OrtEnvironment,
        language: CaptionLanguage,
        encoderFile: File,
        decoderFile: File,
        onProgress: (Int, String) -> Unit
    ): Pair<OrtSession, OrtSession> {
        val encMod = encoderFile.lastModified()
        val decMod = decoderFile.lastModified()
        val existingEnc = encoderSession
        val existingDec = decoderSession
        if (existingEnc != null && existingDec != null &&
            loadedLanguage == language &&
            loadedEncPath == encoderFile.absolutePath &&
            loadedDecPath == decoderFile.absolutePath &&
            loadedEncModified == encMod &&
            loadedDecModified == decMod
        ) {
            return existingEnc to existingDec
        }

        // Release previous language sessions first to keep peak RAM safe (esp. BanglaASR fp32).
        releaseModel()

        val totalModelBytes = encoderFile.length() + decoderFile.length()
        val useArena = shouldUseCpuArena(totalModelBytes)

        onProgress(17, "Loading ${language.displayName} Encoder…")
        val enc = createSessionWithFallback(env, encoderFile.absolutePath, useArena)
        if (cancelFlag.get()) {
            runCatching { enc.close() }
            throw AudioPcmDecoder.CancelledException()
        }

        onProgress(21, "Loading ${language.displayName} Decoder (${WhisperOnnxModelManager.formatSizeMb(decoderFile.length())})…")
        val dec = try {
            createSessionWithFallback(env, decoderFile.absolutePath, useArena)
        } catch (t: Throwable) {
            runCatching { enc.close() }
            throw t
        }

        encoderSession = enc
        decoderSession = dec
        loadedLanguage = language
        loadedEncPath = encoderFile.absolutePath
        loadedDecPath = decoderFile.absolutePath
        loadedEncModified = encMod
        loadedDecModified = decMod
        return enc to dec
    }

    private fun shouldUseCpuArena(totalModelBytes: Long): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val availMb = info.availMem / (1024L * 1024L)
        // Enable fast CPU Arena for quantized models or devices with generous free RAM.
        return totalModelBytes < 500L * 1024L * 1024L || availMb >= 2200L
    }

    private fun createSessionWithFallback(
        env: OrtEnvironment,
        modelPath: String,
        useArena: Boolean
    ): OrtSession {
        val levels = listOf(
            OrtSession.SessionOptions.OptLevel.ALL_OPT,
            OrtSession.SessionOptions.OptLevel.BASIC_OPT
        )
        var lastError: Throwable? = null
        for (level in levels) {
            val opts = createSessionOptions(useArena = useArena, optLevel = level)
            try {
                return env.createSession(modelPath, opts)
            } catch (t: Throwable) {
                lastError = t
            } finally {
                runCatching { opts.close() }
            }
        }
        throw lastError ?: IllegalStateException("Failed to create ONNX Runtime session.")
    }

    private fun createSessionOptions(
        useArena: Boolean,
        optLevel: OrtSession.SessionOptions.OptLevel
    ): OrtSession.SessionOptions {
        val cores = Runtime.getRuntime().availableProcessors()
        val threads = when {
            cores >= 8 -> 4
            cores >= 4 -> 3
            else -> 2
        }
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(optLevel)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setMemoryPatternOptimization(useArena)
            setCPUArenaAllocator(useArena)
            // Crucial on Android big.LITTLE CPUs: prevents OpenMP spin-wait stalls/freezes.
            runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
            runCatching { addConfigEntry("session.inter_op.allow_spinning", "0") }
        }
    }

    private fun decodeWithoutKvCache(
        env: OrtEnvironment,
        decSession: OrtSession,
        runOptions: OrtSession.RunOptions,
        tokenizer: WhisperOnnxTokenizer,
        decIdsName: String,
        decEncHiddenName: String?,
        decEncAttnMaskName: String?,
        logitsName: String,
        encoderHiddenTensor: OnnxTensor,
        encoderSeqLen: Int,
        inputIdsIsInt32: Boolean,
        maxNewTokens: Int,
        onTokenStep: (Int, Int) -> Unit
    ): List<Int> {
        // Default to no_timestamps matching BanglaASR & whisper-small.en official generation_config.json.
        val prompt = tokenizer.buildPrompt(useTimestamps = false)
        val seq = mutableListOf<Long>()
        prompt.forEach { seq.add(it) }
        val generated = mutableListOf<Int>()

        val maskTensor = if (decEncAttnMaskName != null) {
            createOnesLongTensor(env, 1, encoderSeqLen)
        } else null

        try {
            for (step in 0 until maxNewTokens) {
                if (cancelFlag.get()) break
                if (seq.size >= MAX_TARGET_POSITIONS) break

                val idsTensor = createIdsTensor(env, seq.toLongArray(), inputIdsIsInt32)
                val nextToken = try {
                    val inputs = hashMapOf<String, OnnxTensor>(decIdsName to idsTensor)
                    if (decEncHiddenName != null) inputs[decEncHiddenName] = encoderHiddenTensor
                    if (decEncAttnMaskName != null && maskTensor != null) inputs[decEncAttnMaskName] = maskTensor

                    decSession.run(inputs, setOf(logitsName), runOptions).use { result ->
                        val logitsTensor = result.get(logitsName).get() as OnnxTensor
                        pickNextToken(
                            logitsTensor = logitsTensor,
                            tokenizer = tokenizer,
                            allowTimestamps = false,
                            isFirstGenerated = generated.isEmpty()
                        )
                    }
                } finally {
                    idsTensor.close()
                }

                if (nextToken == tokenizer.eosTokenId) break
                generated.add(nextToken)
                seq.add(nextToken.toLong())
                onTokenStep(generated.size, maxNewTokens)
                if (isRepetitionLoop(generated)) break
            }
        } finally {
            runCatching { maskTensor?.close() }
        }
        return generated
    }

    private fun decodeWithKvCache(
        env: OrtEnvironment,
        decSession: OrtSession,
        runOptions: OrtSession.RunOptions,
        tokenizer: WhisperOnnxTokenizer,
        decIdsName: String,
        decEncHiddenName: String?,
        decUseCacheName: String?,
        decEncAttnMaskName: String?,
        pastNames: List<String>,
        presentNames: List<String>,
        logitsName: String,
        encoderHiddenTensor: OnnxTensor,
        encoderSeqLen: Int,
        inputIdsIsInt32: Boolean,
        maxNewTokens: Int,
        onTokenStep: (Int, Int) -> Unit
    ): List<Int> {
        val prompt = tokenizer.buildPrompt(useTimestamps = false)
        val generated = mutableListOf<Int>()

        val pastToPresent = pastNames.zip(presentNames).toMap()
        val cachedEncoderKv = hashMapOf<String, Pair<LongArray, FloatArray>>()
        var currentDecoderKv = hashMapOf<String, Pair<LongArray, FloatArray>>()

        val maskTensor = if (decEncAttnMaskName != null) {
            createOnesLongTensor(env, 1, encoderSeqLen)
        } else null

        val useCacheFalseTensor = if (decUseCacheName != null) {
            OnnxTensor.createTensor(env, booleanArrayOf(false))
        } else null
        val useCacheTrueTensor = if (decUseCacheName != null) {
            OnnxTensor.createTensor(env, booleanArrayOf(true))
        } else null

        val headDimInfo = pastNames.associateWith { name ->
            val info = decSession.inputInfo[name]?.info as? TensorInfo
            val shape = info?.shape
            val heads = shape?.getOrNull(1)?.takeIf { it > 0L } ?: 12L
            val dim = shape?.getOrNull(3)?.takeIf { it > 0L } ?: 64L
            heads to dim
        }

        try {
            var nextFeedIds = prompt
            for (step in 0 until maxNewTokens) {
                if (cancelFlag.get()) break
                val isFirstStep = step == 0

                val ownedStepTensors = mutableListOf<OnnxTensor>()
                val nextToken: Int
                try {
                    val idsTensor = createIdsTensor(env, nextFeedIds, inputIdsIsInt32)
                    ownedStepTensors.add(idsTensor)

                    val inputs = hashMapOf<String, OnnxTensor>(decIdsName to idsTensor)
                    if (decEncHiddenName != null) inputs[decEncHiddenName] = encoderHiddenTensor
                    if (decEncAttnMaskName != null && maskTensor != null) inputs[decEncAttnMaskName] = maskTensor
                    if (decUseCacheName != null) {
                        inputs[decUseCacheName] = if (isFirstStep) useCacheFalseTensor!! else useCacheTrueTensor!!
                    }

                    for (pastName in pastNames) {
                        val isEncoderKv = pastName.contains(".encoder.")
                        val kvTensor = when {
                            isFirstStep -> {
                                val (heads, dim) = headDimInfo[pastName] ?: (12L to 64L)
                                OnnxTensor.createTensor(
                                    env,
                                    FloatBuffer.wrap(FloatArray(0)),
                                    longArrayOf(1L, heads, 0L, dim)
                                )
                            }
                            isEncoderKv -> {
                                val saved = cachedEncoderKv[pastName]
                                if (saved != null) {
                                    OnnxTensor.createTensor(env, FloatBuffer.wrap(saved.second), saved.first)
                                } else {
                                    val (heads, dim) = headDimInfo[pastName] ?: (12L to 64L)
                                    OnnxTensor.createTensor(
                                        env,
                                        FloatBuffer.wrap(FloatArray(0)),
                                        longArrayOf(1L, heads, 0L, dim)
                                    )
                                }
                            }
                            else -> {
                                val saved = currentDecoderKv[pastName]
                                if (saved != null) {
                                    OnnxTensor.createTensor(env, FloatBuffer.wrap(saved.second), saved.first)
                                } else {
                                    val (heads, dim) = headDimInfo[pastName] ?: (12L to 64L)
                                    OnnxTensor.createTensor(
                                        env,
                                        FloatBuffer.wrap(FloatArray(0)),
                                        longArrayOf(1L, heads, 0L, dim)
                                    )
                                }
                            }
                        }
                        ownedStepTensors.add(kvTensor)
                        inputs[pastName] = kvTensor
                    }

                    val nextDecoderKv = hashMapOf<String, Pair<LongArray, FloatArray>>()
                    decSession.run(inputs, runOptions).use { result ->
                        val logitsTensor = result.get(logitsName).get() as OnnxTensor
                        nextToken = pickNextToken(
                            logitsTensor = logitsTensor,
                            tokenizer = tokenizer,
                            allowTimestamps = false,
                            isFirstGenerated = generated.isEmpty()
                        )

                        if (nextToken != tokenizer.eosTokenId) {
                            for (pastName in pastNames) {
                                val presentName = pastToPresent[pastName] ?: continue
                                val isEncoderKv = pastName.contains(".encoder.")
                                if (isEncoderKv && !isFirstStep && cachedEncoderKv.containsKey(pastName)) {
                                    continue
                                }
                                val optVal = result.get(presentName)
                                if (!optVal.isPresent) continue
                                val presentTensor = optVal.get() as OnnxTensor
                                val tInfo = presentTensor.info as TensorInfo
                                val fb = presentTensor.floatBuffer
                                val arr = FloatArray(fb.remaining())
                                fb.get(arr)
                                val shapeCopy = tInfo.shape.copyOf()
                                if (isEncoderKv) {
                                    cachedEncoderKv[pastName] = shapeCopy to arr
                                } else {
                                    nextDecoderKv[pastName] = shapeCopy to arr
                                }
                            }
                        }
                    }
                    currentDecoderKv = nextDecoderKv
                } finally {
                    for (t in ownedStepTensors) runCatching { t.close() }
                }

                if (nextToken == tokenizer.eosTokenId) break
                generated.add(nextToken)
                onTokenStep(generated.size, maxNewTokens)
                if (isRepetitionLoop(generated)) break
                nextFeedIds = longArrayOf(nextToken.toLong())
            }
        } finally {
            runCatching { maskTensor?.close() }
            runCatching { useCacheFalseTensor?.close() }
            runCatching { useCacheTrueTensor?.close() }
        }
        return generated
    }

    private fun pickNextToken(
        logitsTensor: OnnxTensor,
        tokenizer: WhisperOnnxTokenizer,
        allowTimestamps: Boolean,
        isFirstGenerated: Boolean
    ): Int {
        val info = logitsTensor.info as TensorInfo
        val shape = info.shape
        val vocabSize = (shape.lastOrNull() ?: return tokenizer.eosTokenId).toInt()
        val fb = logitsTensor.floatBuffer
        val totalFloats = fb.remaining()
        if (totalFloats < vocabSize || vocabSize <= 0) return tokenizer.eosTokenId

        val startOffset = totalFloats - vocabSize
        val textVocab = tokenizer.textVocabSize
        val tsBegin = tokenizer.timestampBeginTokenId
        val tsEnd = min(vocabSize - 1, tsBegin + 1500)
        val eos = tokenizer.eosTokenId

        var bestId = eos
        var bestVal = Float.NEGATIVE_INFINITY

        for (id in 0 until vocabSize) {
            // Suppress leading bare-space token (220) on first generated token per official generation_config.json.
            if (isFirstGenerated && id == SPACE_TOKEN_ID) continue

            val isAllowed = when {
                id < textVocab -> true
                id == eos -> true
                allowTimestamps && id in tsBegin..tsEnd -> true
                else -> false
            }
            if (!isAllowed) continue

            val v = fb.get(startOffset + id)
            if (v > bestVal && v.isFinite()) {
                bestVal = v
                bestId = id
            }
        }
        return bestId
    }

    private data class ChunkParseResult(
        val segments: List<CaptionSegment>,
        val seekAdvanceSamples: Int?
    )

    private fun buildChunkSegments(
        tokens: List<Int>,
        tokenizer: WhisperOnnxTokenizer,
        samples: FloatArray,
        chunkStartSample: Int,
        chunkEndSample: Int,
        chunkStartMs: Long,
        chunkDurationMs: Long,
        totalDurationMs: Long
    ): ChunkParseResult {
        if (tokens.isEmpty()) return ChunkParseResult(emptyList(), null)

        val text = tokenizer.decodeTokenBytes(tokens)
        if (text.isBlank()) return ChunkParseResult(emptyList(), null)

        val endMs = (chunkStartMs + chunkDurationMs.coerceAtLeast(180L)).coerceAtMost(
            totalDurationMs.coerceAtLeast(chunkStartMs + 180L)
        )
        val alignedSegments = SpeechActivityDetector.buildSpeechAlignedSegments(
            rawText = text,
            samples = samples,
            chunkStartSample = chunkStartSample,
            chunkEndSample = chunkEndSample,
            chunkStartMs = chunkStartMs,
            chunkEndMs = endMs
        )
        if (alignedSegments.isEmpty()) return ChunkParseResult(emptyList(), null)

        return ChunkParseResult(
            segments = alignedSegments,
            seekAdvanceSamples = null
        )
    }

    private fun isRepetitionLoop(tokens: List<Int>): Boolean {
        val n = tokens.size
        // 1-gram repeated 6 times
        if (n >= 6) {
            val last = tokens[n - 1]
            if ((2..6).all { tokens[n - it] == last }) return true
        }
        // 2-gram repeated 4 times
        if (n >= 8) {
            var match = true
            for (k in 0 until 2) {
                val a = tokens[n - 8 + k]
                val b = tokens[n - 6 + k]
                val c = tokens[n - 4 + k]
                val d = tokens[n - 2 + k]
                if (a != b || b != c || c != d) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        // 3-gram repeated 3 times
        if (n >= 9) {
            var match = true
            for (k in 0 until 3) {
                val a = tokens[n - 9 + k]
                val b = tokens[n - 6 + k]
                val c = tokens[n - 3 + k]
                if (a != b || b != c) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        // 4-gram repeated 3 times
        if (n >= 12) {
            var match = true
            for (k in 0 until 4) {
                val a = tokens[n - 12 + k]
                val b = tokens[n - 8 + k]
                val c = tokens[n - 4 + k]
                if (a != b || b != c) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }

    private fun createIdsTensor(env: OrtEnvironment, ids: LongArray, asInt32: Boolean): OnnxTensor {
        val shape = longArrayOf(1L, ids.size.toLong())
        return if (asInt32) {
            val buf = ByteBuffer.allocateDirect(ids.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
            for (id in ids) buf.put(id.toInt())
            buf.flip()
            OnnxTensor.createTensor(env, buf as IntBuffer, shape)
        } else {
            val buf = ByteBuffer.allocateDirect(ids.size * 8).order(ByteOrder.nativeOrder()).asLongBuffer()
            buf.put(ids)
            buf.flip()
            OnnxTensor.createTensor(env, buf as LongBuffer, shape)
        }
    }

    private fun createOnesLongTensor(env: OrtEnvironment, batch: Int, length: Int): OnnxTensor {
        val count = batch * length
        val buf = ByteBuffer.allocateDirect(count * 8).order(ByteOrder.nativeOrder()).asLongBuffer()
        for (i in 0 until count) buf.put(1L)
        buf.flip()
        return OnnxTensor.createTensor(env, buf, longArrayOf(batch.toLong(), length.toLong()))
    }

    companion object {
        private const val MAX_NEW_TOKENS_KV = 224
        private const val MAX_NEW_TOKENS_NO_KV = 160
        private const val MAX_TARGET_POSITIONS = 448
        private const val SPACE_TOKEN_ID = 220
    }
}
