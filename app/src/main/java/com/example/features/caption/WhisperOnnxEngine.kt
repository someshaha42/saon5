package com.example.features.caption

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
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
 * Dynamically adapts to both non-KV-cache decoders (`input_ids`, `encoder_hidden_states`)
 * and merged/KV-cache decoders (`use_cache_branch`, `past_key_values.*` -> `present.*`).
 * Keeps at most one language session pair loaded at a time to stay well within Android RAM limits.
 */
class WhisperOnnxEngine(private val context: Context) {

    sealed interface EngineOutcome {
        data class Success(val result: CaptionJobResult) : EngineOutcome
        data class Cancelled(val message: String = "Captioning cancelled.") : EngineOutcome
        data class Error(val message: String) : EngineOutcome
    }

    private val mutex = Mutex()
    private val cancelFlag = AtomicBoolean(false)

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
                    onProgress(2 + (pct * 0.14f).toInt(), "Decoding audio ($pct%)…")
                }
            )
            if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

            onProgress(18, "Loading ${language.displayName} tokenizer…")
            val tokenizer = WhisperOnnxTokenizer.loadForLanguage(context, language)

            onProgress(22, "Loading ${language.displayName} ONNX model…")
            val env = OrtEnvironment.getEnvironment()
            val (encSession, decSession) = ensureSessionsLoaded(env, language, encoderFile, decoderFile)
            if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

            val totalSamples = decoded.samples.size
            val chunkSamples = WhisperLogMelExtractor.CHUNK_SAMPLES
            val totalChunks = ((totalSamples + chunkSamples - 1) / chunkSamples).coerceAtLeast(1)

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

            val rawSegments = mutableListOf<CaptionSegment>()
            var seekSample = 0
            var chunkIndex = 0

            while (seekSample < totalSamples) {
                if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()
                chunkIndex++
                val chunkStartMs = (seekSample.toLong() * 1000L) / WhisperLogMelExtractor.SAMPLE_RATE.toLong()
                val remainingSamples = (totalSamples - seekSample).coerceAtMost(chunkSamples)
                val chunkDurationMs = (remainingSamples.toLong() * 1000L) / WhisperLogMelExtractor.SAMPLE_RATE.toLong()
                val basePct = 26 + (((seekSample.toDouble() / totalSamples.toDouble()) * 66.0).toInt())

                onProgress(
                    basePct.coerceIn(26, 92),
                    "Transcribing ${language.displayName} (part $chunkIndex/~$totalChunks)…"
                )

                val melFeatures = WhisperLogMelExtractor.extractChunk(decoded.samples, seekSample)
                if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

                val melShape = longArrayOf(
                    1L,
                    WhisperLogMelExtractor.N_MELS.toLong(),
                    WhisperLogMelExtractor.MAX_FRAMES.toLong()
                )

                var encoderHiddenTensor: OnnxTensor? = null
                try {
                    val hiddenData = OnnxTensor.createTensor(env, FloatBuffer.wrap(melFeatures), melShape).use { melTensor ->
                        encSession.run(mapOf(encInputName to melTensor), setOf(encOutputName)).use { encResult ->
                            val outTensor = encResult.get(encOutputName).get() as OnnxTensor
                            val info = outTensor.info as TensorInfo
                            val fb = outTensor.floatBuffer
                            val copy = FloatArray(fb.remaining())
                            fb.get(copy)
                            info.shape.copyOf() to copy
                        }
                    }

                    encoderHiddenTensor = OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(hiddenData.second),
                        hiddenData.first
                    )

                    val emittedTokens = if (useKvCache) {
                        decodeWithKvCache(
                            env = env,
                            decSession = decSession,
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
                            inputIdsIsInt32 = inputIdsIsInt32
                        )
                    } else {
                        decodeWithoutKvCache(
                            env = env,
                            decSession = decSession,
                            tokenizer = tokenizer,
                            decIdsName = decIdsName,
                            decEncHiddenName = decEncHiddenName,
                            decEncAttnMaskName = decEncAttnMaskName,
                            logitsName = decLogitsName,
                            encoderHiddenTensor = encoderHiddenTensor,
                            encoderSeqLen = hiddenData.first.getOrNull(1)?.toInt() ?: 1500,
                            inputIdsIsInt32 = inputIdsIsInt32
                        )
                    }

                    if (cancelFlag.get()) return@withLock EngineOutcome.Cancelled()

                    val parsed = buildChunkSegments(
                        tokens = emittedTokens,
                        tokenizer = tokenizer,
                        chunkStartMs = chunkStartMs,
                        chunkDurationMs = chunkDurationMs,
                        totalDurationMs = decoded.durationMs
                    )
                    rawSegments.addAll(parsed.segments)

                    val advanceSamples = if (parsed.seekAdvanceSamples != null &&
                        seekSample + chunkSamples < totalSamples
                    ) {
                        parsed.seekAdvanceSamples.coerceIn(
                            WhisperLogMelExtractor.SAMPLE_RATE, // min 1s forward progress
                            chunkSamples
                        )
                    } else {
                        chunkSamples
                    }
                    seekSample += advanceSamples
                } finally {
                    runCatching { encoderHiddenTensor?.close() }
                }
            }

            onProgress(95, "Formatting captions & timestamps…")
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
        } catch (t: Throwable) {
            EngineOutcome.Error(
                t.message?.takeIf { it.isNotBlank() }
                    ?: "ONNX Whisper transcription failed."
            )
        }
    }

    private fun ensureSessionsLoaded(
        env: OrtEnvironment,
        language: CaptionLanguage,
        encoderFile: File,
        decoderFile: File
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

        val opts = createSessionOptions()
        try {
            val enc = env.createSession(encoderFile.absolutePath, opts)
            val dec = try {
                env.createSession(decoderFile.absolutePath, opts)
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
        } finally {
            runCatching { opts.close() }
        }
    }

    private fun createSessionOptions(): OrtSession.SessionOptions {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(threads)
            setMemoryPatternOptimization(false)
            setCPUArenaAllocator(false)
        }
    }

    private fun decodeWithoutKvCache(
        env: OrtEnvironment,
        decSession: OrtSession,
        tokenizer: WhisperOnnxTokenizer,
        decIdsName: String,
        decEncHiddenName: String?,
        decEncAttnMaskName: String?,
        logitsName: String,
        encoderHiddenTensor: OnnxTensor,
        encoderSeqLen: Int,
        inputIdsIsInt32: Boolean
    ): List<Int> {
        val prompt = tokenizer.buildPrompt(useTimestamps = true)
        val seq = mutableListOf<Long>()
        prompt.forEach { seq.add(it) }
        val generated = mutableListOf<Int>()
        var lastTimestampToken = -1

        val maskTensor = if (decEncAttnMaskName != null) {
            createOnesLongTensor(env, 1, encoderSeqLen)
        } else null

        try {
            for (step in 0 until MAX_NEW_TOKENS) {
                if (cancelFlag.get()) break
                if (seq.size >= MAX_TARGET_POSITIONS) break

                val idsTensor = createIdsTensor(env, seq.toLongArray(), inputIdsIsInt32)
                val nextToken = try {
                    val inputs = hashMapOf<String, OnnxTensor>(decIdsName to idsTensor)
                    if (decEncHiddenName != null) inputs[decEncHiddenName] = encoderHiddenTensor
                    if (decEncAttnMaskName != null && maskTensor != null) inputs[decEncAttnMaskName] = maskTensor

                    decSession.run(inputs, setOf(logitsName)).use { result ->
                        val logitsTensor = result.get(logitsName).get() as OnnxTensor
                        pickNextToken(logitsTensor, tokenizer, lastTimestampToken)
                    }
                } finally {
                    idsTensor.close()
                }

                if (nextToken == tokenizer.eosTokenId) break
                generated.add(nextToken)
                seq.add(nextToken.toLong())
                if (tokenizer.isTimestampToken(nextToken)) {
                    lastTimestampToken = nextToken
                }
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
        inputIdsIsInt32: Boolean
    ): List<Int> {
        val prompt = tokenizer.buildPrompt(useTimestamps = true)
        val generated = mutableListOf<Int>()
        var lastTimestampToken = -1

        // Map each past_key_values.* tensor name to its corresponding present.* output name
        val pastToPresent = pastNames.zip(presentNames).toMap()

        // Cache cloned FloatArrays of encoder cross-attention KV (constant across all steps)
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

        // Default Whisper Small KV shape dims if dynamic
        val headDimInfo = pastNames.associateWith { name ->
            val info = decSession.inputInfo[name]?.info as? TensorInfo
            val shape = info?.shape
            val heads = shape?.getOrNull(1)?.takeIf { it > 0L } ?: 12L
            val dim = shape?.getOrNull(3)?.takeIf { it > 0L } ?: 64L
            heads to dim
        }

        try {
            var nextFeedIds = prompt
            for (step in 0 until MAX_NEW_TOKENS) {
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
                    decSession.run(inputs).use { result ->
                        val logitsTensor = result.get(logitsName).get() as OnnxTensor
                        nextToken = pickNextToken(logitsTensor, tokenizer, lastTimestampToken)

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
                if (tokenizer.isTimestampToken(nextToken)) {
                    lastTimestampToken = nextToken
                }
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
        lastTimestampToken: Int
    ): Int {
        val info = logitsTensor.info as TensorInfo
        val shape = info.shape
        val vocabSize = (shape.lastOrNull() ?: return tokenizer.eosTokenId).toInt()
        val fb = logitsTensor.floatBuffer
        val totalFloats = fb.remaining()
        if (totalFloats < vocabSize || vocabSize <= 0) return tokenizer.eosTokenId

        // Read strictly the LAST sequence position slice `[seqLen - 1, 0..vocabSize)`
        val startOffset = totalFloats - vocabSize
        val textVocab = tokenizer.textVocabSize
        val tsBegin = tokenizer.timestampBeginTokenId
        val tsEnd = min(vocabSize - 1, tsBegin + 1500)
        val eos = tokenizer.eosTokenId

        var bestId = eos
        var bestVal = Float.NEGATIVE_INFINITY

        for (id in 0 until vocabSize) {
            val isAllowed = when {
                id < textVocab -> true
                id == eos -> true
                id in tsBegin..tsEnd -> id >= lastTimestampToken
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
        chunkStartMs: Long,
        chunkDurationMs: Long,
        totalDurationMs: Long
    ): ChunkParseResult {
        if (tokens.isEmpty()) return ChunkParseResult(emptyList(), null)

        val hasAnyTimestamp = tokens.any { tokenizer.isTimestampToken(it) }
        if (!hasAnyTimestamp) {
            val text = tokenizer.decodeTokenBytes(tokens)
            if (text.isBlank()) return ChunkParseResult(emptyList(), null)
            val endMs = (chunkStartMs + chunkDurationMs.coerceAtLeast(300L)).coerceAtMost(
                totalDurationMs.coerceAtLeast(chunkStartMs + 300L)
            )
            return ChunkParseResult(
                segments = listOf(
                    CaptionSegment(
                        startMs = chunkStartMs,
                        endMs = endMs,
                        text = text
                    )
                ),
                seekAdvanceSamples = null
            )
        }

        val out = mutableListOf<CaptionSegment>()
        var currentStartSec: Float? = null
        val textBuf = mutableListOf<Int>()
        var lastEndSec = 0f

        for (tok in tokens) {
            if (tokenizer.isTimestampToken(tok)) {
                val tsSec = tokenizer.timestampSeconds(tok)
                if (currentStartSec == null) {
                    if (textBuf.isNotEmpty()) {
                        val txt = tokenizer.decodeTokenBytes(textBuf)
                        textBuf.clear()
                        if (txt.isNotBlank()) {
                            val sMs = chunkStartMs + (lastEndSec * 1000f).toLong()
                            val eMs = (chunkStartMs + (tsSec * 1000f).toLong()).coerceAtLeast(sMs + 150L)
                            out.add(CaptionSegment(startMs = sMs, endMs = eMs, text = txt))
                            lastEndSec = tsSec
                        }
                    }
                    currentStartSec = tsSec
                } else {
                    val txt = tokenizer.decodeTokenBytes(textBuf)
                    textBuf.clear()
                    if (txt.isNotBlank()) {
                        val sMs = chunkStartMs + (currentStartSec * 1000f).toLong()
                        val eMs = (chunkStartMs + (tsSec * 1000f).toLong()).coerceAtLeast(sMs + 150L)
                        out.add(CaptionSegment(startMs = sMs, endMs = eMs, text = txt))
                    }
                    lastEndSec = tsSec
                    currentStartSec = null
                }
            } else {
                textBuf.add(tok)
            }
        }

        if (textBuf.isNotEmpty()) {
            val txt = tokenizer.decodeTokenBytes(textBuf)
            if (txt.isNotBlank()) {
                val sSec = currentStartSec ?: lastEndSec
                val sMs = chunkStartMs + (sSec * 1000f).toLong()
                val eMs = (chunkStartMs + chunkDurationMs.coerceAtLeast(300L)).coerceAtLeast(sMs + 150L)
                out.add(CaptionSegment(startMs = sMs, endMs = eMs, text = txt))
            }
        }

        // Only seek back to lastTimestamp if the chunk ended with a completed timestamp > 1s and < 28s
        val advanceSamples = if (lastEndSec in 1.0f..28.0f && out.isNotEmpty()) {
            (lastEndSec * WhisperLogMelExtractor.SAMPLE_RATE).toInt()
        } else {
            null
        }
        return ChunkParseResult(out, advanceSamples)
    }

    private fun isRepetitionLoop(tokens: List<Int>): Boolean {
        val n = tokens.size
        // Same single token repeated 8 times in a row
        if (n >= 8) {
            val last = tokens[n - 1]
            var same = true
            for (i in 2..8) {
                if (tokens[n - i] != last) {
                    same = false
                    break
                }
            }
            if (same) return true
        }
        // Identical 4-gram repeated 3 times consecutively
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
        private const val MAX_NEW_TOKENS = 224
        private const val MAX_TARGET_POSITIONS = 448
    }
}
