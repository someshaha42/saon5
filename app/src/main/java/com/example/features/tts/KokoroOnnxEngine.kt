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
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * On-device ONNX Runtime synthesizer for `onnx-community/Kokoro-82M-ONNX` (`model.onnx` & `model_quantized.onnx`).
 *
 * Uses the built-in `assets/kokoro_tts/af_sarah.bin` voice style pack (`510 × 256` float32, LITTLE_ENDIAN)
 * and outputs 24 kHz mono float32 PCM waveform ready for immediate playback or MP3 export.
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
        speed: Float,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): SynthesisResult {
        val safeSpeed = speed.coerceIn(0.5f, 2.0f)
        onProgress(4, "Preparing text & phonemes…")
        val g2p = KokoroG2p.getInstance(context)
        val chunks = g2p.chunkAndTokenize(text)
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

        val pcmChunks = ArrayList<FloatArray>(chunks.size * 2)
        var totalSamples = 0

        for ((idx, chunk) in chunks.withIndex()) {
            if (isCancelled()) throw InterruptedException("Synthesis cancelled.")

            val pctStart = 20 + ((idx.toFloat() / chunks.size.toFloat()) * 74f).roundToInt()
            onProgress(
                pctStart.coerceIn(20, 94),
                if (chunks.size > 1) "Generating speech (${idx + 1}/${chunks.size})…" else "Generating speech…"
            )

            val tokenCount = chunk.tokenIds.size.coerceAtMost(MAX_TOKENS)
            // Pad with leading & trailing 0 token per Kokoro spec: [[0, *tokens, 0]]
            val padded = LongArray(tokenCount + 2)
            padded[0] = 0L
            System.arraycopy(chunk.tokenIds, 0, padded, 1, tokenCount)
            padded[tokenCount + 1] = 0L

            // Official style indexing: ref_s = voices[len(tokens)]
            val styleRow = tokenCount.coerceIn(0, (voiceData.size / STYLE_DIM) - 1)
            val styleVec = FloatArray(STYLE_DIM)
            System.arraycopy(voiceData, styleRow * STYLE_DIM, styleVec, 0, STYLE_DIM)

            val speedVec = floatArrayOf(safeSpeed)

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
                OnnxTensor.createTensor(activeEnv, safeSpeed)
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

            val wave = audioChunk ?: continue
            if (wave.isNotEmpty()) {
                pcmChunks.add(wave)
                totalSamples += wave.size
                if (chunk.pauseAfterMs > 0 && idx < chunks.lastIndex) {
                    val silenceSamples = ((SAMPLE_RATE * chunk.pauseAfterMs) / 1000.0).roundToInt()
                    if (silenceSamples > 0) {
                        pcmChunks.add(FloatArray(silenceSamples))
                        totalSamples += silenceSamples
                    }
                }
            }
        }

        if (totalSamples == 0) {
            error("No audio samples were generated.")
        }

        onProgress(96, "Finishing audio waveform…")
        val merged = FloatArray(totalSamples)
        var cursor = 0
        for (part in pcmChunks) {
            System.arraycopy(part, 0, merged, cursor, part.size)
            cursor += part.size
        }

        val durationMs = ((merged.size.toLong() * 1000L) / SAMPLE_RATE.toLong()).coerceAtLeast(1L)
        onProgress(100, "Speech ready!")
        return SynthesisResult(
            pcmFloat = merged,
            sampleRate = SAMPLE_RATE,
            durationMs = durationMs
        )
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
        private const val MAX_TOKENS = 510
    }
}
