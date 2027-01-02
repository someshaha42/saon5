package com.example.features.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * On-device ONNX Runtime synthesizer for `onnx-community/Kokoro-82M-ONNX` (`model.onnx` & `model_quantized.onnx`).
 *
 * Enforces strict speed locking via [TtsSpeedPreset] + WSOLA time-scaling, stabilizes chunk pacing
 * across short and long texts, applies [TtsSpeakingStyle] prosody shaping over the built-in
 * `af_sarah.bin` voice pack, and runs multi-pass audio mastering via [TtsAudioMastering].
 */
class KokoroOnnxEngine(private val context: Context) {

    @Volatile
    private var env: OrtEnvironment? = null

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var loadedModelMtime: Long = -1L

    @Volatile
    private var voicePack: FloatArray? = null

    private val lock = Any()

    data class SynthesisResult(
        val pcmFloat: FloatArray,
        val sampleRate: Int,
        val durationMs: Long
    )

    fun synthesize(
        modelFile: File,
        text: String,
        speedPreset: TtsSpeedPreset,
        speakingStyle: TtsSpeakingStyle,
        qualityMode: TtsQualityMode,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): SynthesisResult {
        onProgress(4, "Preparing text & phonemes…")
        val g2p = KokoroG2p.getInstance(context)
        val chunks = g2p.chunkAndTokenize(text, maxTokensPerChunk = 110)
        require(chunks.isNotEmpty()) { "Please enter English text to synthesize." }

        val activeEnv: OrtEnvironment
        val activeSession: OrtSession
        val voiceData: FloatArray

        synchronized(lock) {
            if (isCancelled()) throw InterruptedException("Synthesis cancelled.")
            onProgress(10, "Loading voice (af_sarah)…")
            voiceData = loadVoicePack()

            onProgress(16, "Loading Kokoro ONNX model…")
            val pairs = ensureSessionLocked(modelFile)
            activeEnv = pairs.first
            activeSession = pairs.second
        }

        val inputNames = activeSession.inputNames
        val idsInputName = inputNames.firstOrNull { it.equals("input_ids", true) }
            ?: inputNames.firstOrNull { it.equals("tokens", true) }
            ?: inputNames.firstOrNull()
            ?: error("Model has no token input tensor.")
        val styleInputName = inputNames.firstOrNull { it.equals("style", true) }
            ?: error("Model is missing required 'style' input tensor.")
        val speedInputName = inputNames.firstOrNull { it.equals("speed", true) }
            ?: error("Model is missing required 'speed' input tensor.")

        val outputName = activeSession.outputNames.firstOrNull { it.equals("audio", true) }
            ?: activeSession.outputNames.firstOrNull { it.equals("waveform", true) }
            ?: activeSession.outputNames.first()

        val inputInfo = activeSession.inputInfo
        val idsType = (inputInfo[idsInputName]?.info as? ai.onnxruntime.TensorInfo)?.type
        val speedShapeLen = (inputInfo[speedInputName]?.info as? ai.onnxruntime.TensorInfo)?.shape?.size ?: 1

        // Strictly cap effective speech rate at or below the user's selected TtsSpeedPreset
        val effectiveTargetSpeed = speedPreset.factor * speakingStyle.tempoFactor
        val onnxSpeed = when (speedPreset) {
            TtsSpeedPreset.HALF -> (0.62f * speakingStyle.tempoFactor).coerceIn(0.50f, 0.70f)
            TtsSpeedPreset.NORMAL -> effectiveTargetSpeed.coerceIn(0.75f, 1.00f)
            TtsSpeedPreset.FAST -> (1.55f * speakingStyle.tempoFactor).coerceIn(1.10f, 1.60f)
            TtsSpeedPreset.TURBO -> (1.65f * speakingStyle.tempoFactor).coerceIn(1.20f, 1.70f)
        }
        val wsolaRate = (effectiveTargetSpeed / onnxSpeed).coerceIn(0.65f, 3.60f)

        val pcmChunks = ArrayList<FloatArray>(chunks.size * 2)
        var totalSamples = 0
        val synthProgressEnd = when (qualityMode) {
            TtsQualityMode.FAST_1X -> 95
            TtsQualityMode.CLEAR_3X -> 92
            TtsQualityMode.STUDIO_5X -> 88
        }

        for ((idx, chunk) in chunks.withIndex()) {
            if (isCancelled()) throw InterruptedException("Synthesis cancelled.")

            val pctStart = 20 + ((idx.toFloat() / chunks.size.toFloat()) * (synthProgressEnd - 20).toFloat()).roundToInt()
            onProgress(
                pctStart.coerceIn(20, synthProgressEnd),
                if (chunks.size > 1) {
                    "${speakingStyle.label} • Chunk ${idx + 1}/${chunks.size} (${speedPreset.label})…"
                } else {
                    "Synthesizing ${speakingStyle.label} (${speedPreset.label})…"
                }
            )

            val tokenCount = chunk.tokenIds.size.coerceAtMost(MAX_TOKENS)
            // Pad with leading & trailing 0 token per Kokoro spec: [[0, *tokens, 0]]
            val padded = LongArray(tokenCount + 2)
            padded[0] = 0L
            System.arraycopy(chunk.tokenIds, 0, padded, 1, tokenCount)
            padded[tokenCount + 1] = 0L

            val styleVec = buildStabilizedStyleVector(
                voiceData = voiceData,
                tokenCount = tokenCount,
                speakingStyle = speakingStyle
            )
            val speedVec = floatArrayOf(onnxSpeed)

            val idsTensor = if (idsType == ai.onnxruntime.OnnxJavaType.INT32) {
                val intIds = IntArray(padded.size) { padded[it].toInt() }
                OnnxTensor.createTensor(
                    activeEnv,
                    java.nio.IntBuffer.wrap(intIds),
                    longArrayOf(1L, intIds.size.toLong())
                )
            } else {
                OnnxTensor.createTensor(
                    activeEnv,
                    LongBuffer.wrap(padded),
                    longArrayOf(1L, padded.size.toLong())
                )
            }
            val styleTensor = OnnxTensor.createTensor(
                activeEnv,
                FloatBuffer.wrap(styleVec),
                longArrayOf(1L, STYLE_DIM.toLong())
            )
            val speedTensor = if (speedShapeLen == 0) {
                OnnxTensor.createTensor(activeEnv, onnxSpeed)
            } else {
                OnnxTensor.createTensor(
                    activeEnv,
                    FloatBuffer.wrap(speedVec),
                    longArrayOf(1L)
                )
            }

            var audioChunk: FloatArray? = null
            try {
                val inputs = mapOf(
                    idsInputName to idsTensor,
                    styleInputName to styleTensor,
                    speedInputName to speedTensor
                )
                activeSession.run(inputs, setOf(outputName)).use { results ->
                    val outTensor = results.get(outputName).orElse(null) as? OnnxTensor
                        ?: (results[0] as? OnnxTensor)
                        ?: error("Kokoro model returned unexpected output format.")
                    audioChunk = extractFloatAudio(outTensor)
                }
            } finally {
                idsTensor.close()
                styleTensor.close()
                speedTensor.close()
            }

            val rawWave = audioChunk ?: continue
            val trimmed = TtsAudioMastering.trimBoundarySilence(rawWave, SAMPLE_RATE, padMs = 24)
            if (trimmed.isEmpty()) continue

            val pacedWave = if (abs(wsolaRate - 1.0f) >= 0.03f) {
                TtsAudioMastering.timeScaleWsola(trimmed, wsolaRate, SAMPLE_RATE)
            } else {
                trimmed
            }

            if (pacedWave.isNotEmpty()) {
                pcmChunks.add(pacedWave)
                totalSamples += pacedWave.size
                if (idx < chunks.lastIndex) {
                    val pauseMs = computePauseMs(chunk.pauseType, speakingStyle, speedPreset)
                    if (pauseMs > 0) {
                        val silenceSamples = ((SAMPLE_RATE * pauseMs) / 1000.0).roundToInt()
                        if (silenceSamples > 0) {
                            pcmChunks.add(FloatArray(silenceSamples))
                            totalSamples += silenceSamples
                        }
                    }
                }
            }
        }

        if (totalSamples == 0) {
            error("No audio samples were generated.")
        }

        if (isCancelled()) throw InterruptedException("Synthesis cancelled.")

        val merged = FloatArray(totalSamples)
        var cursor = 0
        for (part in pcmChunks) {
            System.arraycopy(part, 0, merged, cursor, part.size)
            cursor += part.size
        }

        val mastered = TtsAudioMastering.masterAudio(
            rawPcm = merged,
            inputSampleRate = SAMPLE_RATE,
            qualityMode = qualityMode,
            onProgress = onProgress
        )

        val durationMs = ((mastered.pcmFloat.size.toLong() * 1000L) / mastered.sampleRate.toLong()).coerceAtLeast(1L)
        onProgress(100, "Speech ready!")
        return SynthesisResult(
            pcmFloat = mastered.pcmFloat,
            sampleRate = mastered.sampleRate,
            durationMs = durationMs
        )
    }

    /**
     * Blends a steady length-anchored row (75%) with a tightly clamped chunk row (25%) so
     * StyleTTS2 maintains identical speaking cadence on 5-word phrases and multi-paragraph text.
     * Shapes ONLY prosody dimensions [128..255] while keeping timbre [0..127] locked to Sarah.
     */
    private fun buildStabilizedStyleVector(
        voiceData: FloatArray,
        tokenCount: Int,
        speakingStyle: TtsSpeakingStyle
    ): FloatArray {
        val rowCount = (voiceData.size / STYLE_DIM).coerceAtLeast(1)
        val anchorRow = speakingStyle.anchorRow.coerceIn(0, rowCount - 1)
        val dynamicRow = tokenCount.coerceIn(50, 125).coerceIn(0, rowCount - 1)

        val anchorOffset = anchorRow * STYLE_DIM
        val dynamicOffset = dynamicRow * STYLE_DIM
        val out = FloatArray(STYLE_DIM)

        for (i in 0 until STYLE_DIM) {
            out[i] = voiceData[anchorOffset + i] * 0.75f + voiceData[dynamicOffset + i] * 0.25f
        }

        if (abs(speakingStyle.prosodyScale - 1.0f) > 0.01f) {
            var sum = 0f
            for (i in PROSODY_START until STYLE_DIM) {
                sum += out[i]
            }
            val mean = sum / (STYLE_DIM - PROSODY_START).toFloat()
            for (i in PROSODY_START until STYLE_DIM) {
                out[i] = mean + (out[i] - mean) * speakingStyle.prosodyScale
            }
        }
        return out
    }

    private fun computePauseMs(
        pauseType: KokoroG2p.PauseType,
        style: TtsSpeakingStyle,
        speedPreset: TtsSpeedPreset
    ): Int {
        val baseMs = when (pauseType) {
            KokoroG2p.PauseType.NONE -> 0
            KokoroG2p.PauseType.COMMA -> style.commaPauseMs
            KokoroG2p.PauseType.CLAUSE -> (style.commaPauseMs * 1.35f).roundToInt()
            KokoroG2p.PauseType.SENTENCE -> style.sentencePauseMs
            KokoroG2p.PauseType.LINE -> style.linePauseMs
            KokoroG2p.PauseType.STANZA -> (style.linePauseMs * 1.35f).roundToInt()
        }
        if (baseMs <= 0) return 0
        return (baseMs / speedPreset.factor.coerceAtLeast(0.5f))
            .roundToInt()
            .coerceIn(25, 750)
    }

    private fun extractFloatAudio(tensor: OnnxTensor): FloatArray {
        val fb = tensor.floatBuffer
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out
    }

    private fun loadVoicePack(): FloatArray {
        voicePack?.let { return it }
        val bytes = context.assets.open(TtsModelManager.BUILT_IN_VOICE_ASSET).use { it.readBytes() }
        val floatCount = bytes.size / 4
        require(floatCount >= STYLE_DIM) { "Built-in voice file af_sarah.bin is invalid." }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val floats = FloatArray(floatCount)
        bb.asFloatBuffer().get(floats)
        voicePack = floats
        return floats
    }

    private fun ensureSessionLocked(modelFile: File): Pair<OrtEnvironment, OrtSession> {
        val activeEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
        val path = modelFile.absolutePath
        val mtime = modelFile.lastModified()
        val existing = session
        if (existing != null && loadedModelPath == path && loadedModelMtime == mtime) {
            return activeEnv to existing
        }

        releaseSessionLocked()

        val opts = OrtSession.SessionOptions().apply {
            val threads = max(2, minOf(4, Runtime.getRuntime().availableProcessors()))
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        }
        val created = try {
            activeEnv.createSession(path, opts)
        } finally {
            runCatching { opts.close() }
        }
        session = created
        loadedModelPath = path
        loadedModelMtime = mtime
        return activeEnv to created
    }

    fun release() {
        synchronized(lock) {
            releaseSessionLocked()
        }
    }

    private fun releaseSessionLocked() {
        runCatching { session?.close() }
        session = null
        loadedModelPath = null
        loadedModelMtime = -1L
    }

    companion object {
        const val SAMPLE_RATE = 24_000
        private const val STYLE_DIM = 256
        private const val PROSODY_START = 128
        private const val MAX_TOKENS = 510
    }
}
