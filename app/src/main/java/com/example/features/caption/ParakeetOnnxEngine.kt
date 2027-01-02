package com.example.features.caption

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import com.example.features.remover.OnnxGraphInspector
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin + ONNX Runtime CPU inference engine for NeMo Parakeet TDT 0.6B v2 INT8
 * (`encoder.int8.onnx` + `encoder.int8.weights`, `decoder.int8.onnx`, `joiner.int8.onnx`,
 * `tokens.txt`, and optional `ort.config`).
 *
 * Produces native English punctuation, capitalization, word-level timestamps,
 * and pause-aware SRT segments completely offline from user-imported model files.
 */
class ParakeetOnnxEngine(private val context: Context) {

    private val mutex = Mutex()
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    private var activeRunOptions: OrtSession.RunOptions? = null

    private var loadedSignature: String? = null
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var joinerSession: OrtSession? = null

    fun getEngineInfo(): String = "ONNX Runtime CPU (Parakeet TDT 0.6B v2 INT8)"

    fun requestCancel() {
        cancelFlag.set(true)
        runCatching { activeRunOptions?.setTerminate(true) }
    }

    fun releaseModel() {
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        runCatching { joinerSession?.close() }
        encoderSession = null
        decoderSession = null
        joinerSession = null
        loadedSignature = null
    }

    suspend fun processLayerAudio(
        layerId: String,
        mediaUri: Uri,
        sourceName: String,
        encoderFile: File,
        encoderWeightsFile: File?,
        decoderFile: File,
        joinerFile: File,
        tokensFile: File,
        ortConfigFile: File? = null,
        onProgress: (Int, String) -> Unit
    ): WhisperOnnxEngine.EngineOutcome = mutex.withLock {
        cancelFlag.set(false)
        val runOptions = OrtSession.RunOptions()
        activeRunOptions = runOptions

        try {
            if (!encoderFile.isFile || !decoderFile.isFile || !joinerFile.isFile || !tokensFile.isFile) {
                return@withLock WhisperOnnxEngine.EngineOutcome.Error(
                    "English Parakeet TDT model files are incomplete. Import Encoder, Weights, Decoder, Joiner, and tokens.txt."
                )
            }

            // Ensure any required external tensor data (e.g. encoder.int8.weights) is present in encoder's directory
            val expectedWeights = OnnxGraphInspector.inspect(encoderFile)?.externalDataLocations.orEmpty()
            if (expectedWeights.isNotEmpty()) {
                val encDir = encoderFile.parentFile
                val missingExternal = expectedWeights.filter { loc ->
                    val f = if (encDir != null) File(encDir, loc) else File(loc)
                    !f.isFile || f.length() <= 0L
                }
                if (missingExternal.isNotEmpty()) {
                    return@withLock WhisperOnnxEngine.EngineOutcome.Error(
                        "Missing external encoder weights (${missingExternal.joinToString(", ")}) in the model directory. Please import the Wts file."
                    )
                }
            } else if (encoderWeightsFile != null && !encoderWeightsFile.isFile) {
                return@withLock WhisperOnnxEngine.EngineOutcome.Error(
                    "English Encoder Weights file is missing. Please re-import it."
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
            if (cancelFlag.get()) return@withLock WhisperOnnxEngine.EngineOutcome.Cancelled()

            onProgress(15, "Loading Parakeet tokens…")
            val tokens = ParakeetTokens.loadFromFile(tokensFile)

            val env = OrtEnvironment.getEnvironment()
            val (encSession, decSession, joinSession) = ensureSessionsLoaded(
                env = env,
                encoderFile = encoderFile,
                encoderWeightsFile = encoderWeightsFile,
                decoderFile = decoderFile,
                joinerFile = joinerFile,
                ortConfigFile = ortConfigFile,
                onProgress = onProgress
            )
            if (cancelFlag.get()) return@withLock WhisperOnnxEngine.EngineOutcome.Cancelled()

            val modelSpec = inspectModelSpec(encSession, decSession, joinSession, tokens)
            val speechChunks = buildSpeechChunks(decoded.samples)

            if (speechChunks.isEmpty()) {
                onProgress(100, "Done")
                return@withLock WhisperOnnxEngine.EngineOutcome.Success(
                    CaptionJobResult(
                        layerId = layerId,
                        detectedLanguageCode = CaptionLanguage.ENGLISH.code,
                        detectedLanguageName = CaptionLanguage.ENGLISH.displayName,
                        languageProbability = 1.0f,
                        segments = emptyList(),
                        srtContent = "",
                        sourceName = sourceName,
                        durationMs = decoded.durationMs,
                        isSample = false
                    )
                )
            }

            val rawSegments = mutableListOf<CaptionSegment>()
            val totalChunks = speechChunks.size

            for ((chunkIdx, chunk) in speechChunks.withIndex()) {
                if (cancelFlag.get()) return@withLock WhisperOnnxEngine.EngineOutcome.Cancelled()

                val chunkSpanStart = 24f + (chunkIdx.toFloat() / totalChunks.toFloat()) * 70f
                val chunkSpanWidth = 70f / totalChunks.toFloat()
                val humanChunkNum = chunkIdx + 1

                onProgress(
                    chunkSpanStart.toInt().coerceIn(24, 94),
                    "Extracting mel features ($humanChunkNum/$totalChunks)…"
                )

                val mel = ParakeetLogMelExtractor.extract(
                    samples = decoded.samples,
                    startSample = chunk.startSample,
                    endSample = chunk.endSample,
                    nMels = modelSpec.nMels,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { frac ->
                        val p = (chunkSpanStart + frac * chunkSpanWidth * 0.15f).toInt().coerceIn(24, 94)
                        onProgress(p, "Extracting mel features ($humanChunkNum/$totalChunks)…")
                    }
                )
                if (cancelFlag.get()) return@withLock WhisperOnnxEngine.EngineOutcome.Cancelled()

                onProgress(
                    (chunkSpanStart + chunkSpanWidth * 0.20f).toInt().coerceIn(24, 94),
                    "Running Parakeet Encoder ($humanChunkNum/$totalChunks)…"
                )

                val encOut = runEncoderChunk(
                    env = env,
                    encSession = encSession,
                    runOptions = runOptions,
                    spec = modelSpec,
                    mel = mel
                )
                if (cancelFlag.get()) return@withLock WhisperOnnxEngine.EngineOutcome.Cancelled()

                onProgress(
                    (chunkSpanStart + chunkSpanWidth * 0.45f).toInt().coerceIn(25, 94),
                    "Decoding English TDT tokens ($humanChunkNum/$totalChunks)…"
                )

                val emitted = runTdtGreedyDecode(
                    env = env,
                    decSession = decSession,
                    joinSession = joinSession,
                    runOptions = runOptions,
                    spec = modelSpec,
                    tokens = tokens,
                    encOut = encOut,
                    onFrameProgress = { frac ->
                        val p = (chunkSpanStart + chunkSpanWidth * (0.45f + frac * 0.52f)).toInt().coerceIn(25, 94)
                        onProgress(p, "Transcribing English ($humanChunkNum/$totalChunks) • ${(frac * 100).toInt()}%")
                    }
                )
                if (cancelFlag.get()) return@withLock WhisperOnnxEngine.EngineOutcome.Cancelled()

                val chunkStartMs = (chunk.startSample.toLong() * 1000L) / ParakeetLogMelExtractor.SAMPLE_RATE.toLong()
                val chunkEndMs = ((chunk.endSample.toLong() * 1000L) / ParakeetLogMelExtractor.SAMPLE_RATE.toLong())
                    .coerceAtMost(decoded.durationMs.coerceAtLeast(chunkStartMs + 120L))

                val chunkSegments = tokens.decodeToSegments(
                    emitted = emitted,
                    chunkStartMs = chunkStartMs,
                    chunkEndMs = chunkEndMs,
                    frameStrideMs = modelSpec.subsamplingFactor.toLong() * 10L
                )
                rawSegments.addAll(chunkSegments)
            }

            onProgress(96, "Formatting punctuated captions & SRT…")
            val processed = CaptionTextProcessor.processRawSegments(
                rawSegments = rawSegments,
                preservePunctuation = true
            )
            val srt = SrtFormatter.formatSrt(processed)
            onProgress(100, "Done")

            WhisperOnnxEngine.EngineOutcome.Success(
                CaptionJobResult(
                    layerId = layerId,
                    detectedLanguageCode = CaptionLanguage.ENGLISH.code,
                    detectedLanguageName = CaptionLanguage.ENGLISH.displayName,
                    languageProbability = 1.0f,
                    segments = processed,
                    srtContent = srt,
                    sourceName = sourceName,
                    durationMs = decoded.durationMs,
                    isSample = false
                )
            )
        } catch (_: AudioPcmDecoder.CancelledException) {
            WhisperOnnxEngine.EngineOutcome.Cancelled()
        } catch (_: OutOfMemoryError) {
            releaseModel()
            System.gc()
            WhisperOnnxEngine.EngineOutcome.Error(
                "Not enough RAM to run Parakeet TDT 0.6B v2 INT8 on this device. Try closing other apps."
            )
        } catch (t: Throwable) {
            if (cancelFlag.get()) {
                WhisperOnnxEngine.EngineOutcome.Cancelled()
            } else {
                WhisperOnnxEngine.EngineOutcome.Error(
                    t.message?.takeIf { it.isNotBlank() }
                        ?: "Parakeet TDT ONNX transcription failed."
                )
            }
        } finally {
            activeRunOptions = null
            runCatching { runOptions.close() }
        }
    }

    private data class AudioChunk(
        val startSample: Int,
        val endSample: Int
    )

    private fun buildSpeechChunks(samples: FloatArray): List<AudioChunk> {
        val totalSamples = samples.size
        if (totalSamples < ParakeetLogMelExtractor.SAMPLE_RATE / 20) return emptyList()

        val islands = SpeechActivityDetector.detectSpeechIslands(samples, 0, totalSamples)
        if (islands.isEmpty()) return emptyList()

        val padSamples = (CHUNK_PAD_MS * ParakeetLogMelExtractor.SAMPLE_RATE / 1000L).toInt()
        val maxChunkSamples = (MAX_CHUNK_MS * ParakeetLogMelExtractor.SAMPLE_RATE / 1000L).toInt()
        val chunks = mutableListOf<AudioChunk>()

        fun msToSample(ms: Long): Int {
            return ((ms * ParakeetLogMelExtractor.SAMPLE_RATE.toLong()) / 1000L).toInt()
                .coerceIn(0, totalSamples)
        }

        var groupStartSample = (msToSample(islands[0].startMs) - padSamples).coerceAtLeast(0)
        var groupEndSample = (msToSample(islands[0].endMs) + padSamples).coerceAtMost(totalSamples)

        for (i in 1 until islands.size) {
            val nextStart = (msToSample(islands[i].startMs) - padSamples).coerceAtLeast(0)
            val nextEnd = (msToSample(islands[i].endMs) + padSamples).coerceAtMost(totalSamples)

            if (nextEnd - groupStartSample <= maxChunkSamples) {
                groupEndSample = max(groupEndSample, nextEnd)
            } else {
                chunks.add(AudioChunk(groupStartSample, groupEndSample))
                groupStartSample = max(groupEndSample, nextStart)
                groupEndSample = max(groupStartSample + 1600, nextEnd).coerceAtMost(totalSamples)
            }
        }
        chunks.add(AudioChunk(groupStartSample, groupEndSample))

        // If any single speech island was longer than maxChunkSamples, slice it safely
        val bounded = mutableListOf<AudioChunk>()
        for (c in chunks) {
            if (c.endSample - c.startSample <= maxChunkSamples) {
                bounded.add(c)
            } else {
                var pos = c.startSample
                while (pos < c.endSample) {
                    val end = min(c.endSample, pos + maxChunkSamples)
                    bounded.add(AudioChunk(pos, end))
                    pos = end
                }
            }
        }
        return bounded
    }

    private data class ParakeetModelSpec(
        val nMels: Int,
        val subsamplingFactor: Int,
        val durations: IntArray,
        val encAudioName: String,
        val encLengthName: String?,
        val encLengthIsInt32: Boolean,
        val encOutputName: String,
        val encOutLenName: String?,
        val decTargetsName: String,
        val decTargetsIsInt32: Boolean,
        val decTargetLenName: String?,
        val decTargetLenIsInt32: Boolean,
        val decStateInputNames: List<String>,
        val decStateShapes: List<LongArray>,
        val decStateIsFloat16: List<Boolean>,
        val decOutName: String,
        val decStateOutputNames: List<String>,
        val joinEncInputName: String,
        val joinDecInputName: String,
        val joinEncInputTimeLast: Boolean,
        val joinDecInputTimeLast: Boolean,
        val joinEncDim: Int,
        val joinDecDim: Int,
        val joinOutName: String
    )

    private fun inspectModelSpec(
        encSession: OrtSession,
        decSession: OrtSession,
        joinSession: OrtSession,
        tokens: ParakeetTokens
    ): ParakeetModelSpec {
        val meta = runCatching { encSession.metadata.customMetadata }.getOrDefault(emptyMap())

        val encInputs = encSession.inputNames.toList()
        val encAudioName = encInputs.firstOrNull {
            val l = it.lowercase(Locale.US)
            l.contains("audio") || l.contains("signal") || l.contains("feat") || l == "x"
        } ?: encInputs.firstOrNull {
            (encSession.inputInfo[it]?.info as? TensorInfo)?.shape?.size == 3
        } ?: encInputs.first()

        val encLengthName = encInputs.firstOrNull {
            it != encAudioName && (it.lowercase(Locale.US).contains("len") ||
                (encSession.inputInfo[it]?.info as? TensorInfo)?.shape?.size == 1)
        }
        val encLengthIsInt32 = (encSession.inputInfo[encLengthName]?.info as? TensorInfo)?.type == OnnxJavaType.INT32

        val encOutputs = encSession.outputNames.toList()
        val encOutputName = encOutputs.firstOrNull {
            val l = it.lowercase(Locale.US)
            l.contains("output") || l.contains("enc") && !l.contains("len")
        } ?: encOutputs.firstOrNull {
            (encSession.outputInfo[it]?.info as? TensorInfo)?.shape?.size == 3
        } ?: encOutputs.first()

        val encOutLenName = encOutputs.firstOrNull {
            it != encOutputName && it.lowercase(Locale.US).contains("len")
        }

        val encAudioShape = (encSession.inputInfo[encAudioName]?.info as? TensorInfo)?.shape
        val nMels = encAudioShape?.getOrNull(1)?.toInt()?.takeIf { it in 40..256 }
            ?: meta["features_size"]?.toIntOrNull()?.takeIf { it in 40..256 }
            ?: ParakeetLogMelExtractor.DEFAULT_N_MELS

        val subsamplingFactor = meta["subsampling_factor"]?.toIntOrNull()?.coerceIn(1, 16) ?: 8

        // Joiner specs
        val joinInputs = joinSession.inputNames.toList()
        val joinEncInputName = joinInputs.firstOrNull { it.lowercase(Locale.US).contains("enc") } ?: joinInputs[0]
        val joinDecInputName = joinInputs.firstOrNull { it != joinEncInputName && it.lowercase(Locale.US).contains("dec") }
            ?: joinInputs.firstOrNull { it != joinEncInputName }
            ?: joinInputs[0]
        val joinOutName = joinSession.outputNames.first()

        val joinEncShape = (joinSession.inputInfo[joinEncInputName]?.info as? TensorInfo)?.shape
        val joinDecShape = (joinSession.inputInfo[joinDecInputName]?.info as? TensorInfo)?.shape
        val joinOutShape = (joinSession.outputInfo[joinOutName]?.info as? TensorInfo)?.shape

        val joinEncDim = joinEncShape?.filter { it > 1L }?.maxOrNull()?.toInt() ?: 1024
        val joinDecDim = joinDecShape?.filter { it > 1L }?.maxOrNull()?.toInt() ?: 640
        val joinEncInputTimeLast = (joinEncShape?.size ?: 3) >= 3 && (joinEncShape?.getOrNull(1) == joinEncDim.toLong())
        val joinDecInputTimeLast = (joinDecShape?.size ?: 3) >= 3 && (joinDecShape?.getOrNull(1) == joinDecDim.toLong())

        // TDT durations
        val metaDurations = (meta["durations"] ?: meta["tdt_durations"])
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.isNotEmpty() }
            ?.toIntArray()
        val joinOutLastDim = joinOutShape?.lastOrNull()?.toInt() ?: 0
        val inferredDurCount = if (joinOutLastDim > tokens.vocabSize) {
            joinOutLastDim - tokens.vocabSize
        } else {
            5
        }
        val durations = when {
            metaDurations != null && metaDurations.size == inferredDurCount -> metaDurations
            inferredDurCount == 5 -> intArrayOf(0, 1, 2, 3, 4)
            else -> IntArray(inferredDurCount) { it }
        }

        // Decoder specs
        val decInputs = decSession.inputNames.toList()
        val decTargetsName = decInputs.firstOrNull {
            val l = it.lowercase(Locale.US)
            l == "targets" || l == "y" || l.contains("target") && !l.contains("len")
        } ?: decInputs.first()
        val decTargetsIsInt32 = (decSession.inputInfo[decTargetsName]?.info as? TensorInfo)?.type != OnnxJavaType.INT64

        val decTargetLenName = decInputs.firstOrNull {
            it != decTargetsName && it.lowercase(Locale.US).contains("len")
        }
        val decTargetLenIsInt32 = (decSession.inputInfo[decTargetLenName]?.info as? TensorInfo)?.type != OnnxJavaType.INT64

        val decStateInputNames = decInputs.filter { it != decTargetsName && it != decTargetLenName }
        val decStateShapes = decStateInputNames.map { name ->
            val raw = (decSession.inputInfo[name]?.info as? TensorInfo)?.shape ?: longArrayOf(2L, 1L, joinDecDim.toLong())
            LongArray(raw.size) { idx ->
                val d = raw[idx]
                when {
                    d > 0L -> d
                    idx == 1 -> 1L // batch
                    else -> joinDecDim.toLong()
                }
            }
        }
        val decStateIsFloat16 = decStateInputNames.map { name ->
            (decSession.inputInfo[name]?.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16
        }

        val decOutputs = decSession.outputNames.toList()
        val decOutName = decOutputs.firstOrNull {
            val l = it.lowercase(Locale.US)
            l == "outputs" || l.contains("decoder_output") || l.contains("output")
        } ?: decOutputs.first()
        val decPredLenName = decOutputs.firstOrNull {
            it != decOutName && it.lowercase(Locale.US).contains("len")
        }
        val decStateOutputNames = decOutputs.filter { it != decOutName && it != decPredLenName }
            .take(decStateInputNames.size)

        return ParakeetModelSpec(
            nMels = nMels,
            subsamplingFactor = subsamplingFactor,
            durations = durations,
            encAudioName = encAudioName,
            encLengthName = encLengthName,
            encLengthIsInt32 = encLengthIsInt32,
            encOutputName = encOutputName,
            encOutLenName = encOutLenName,
            decTargetsName = decTargetsName,
            decTargetsIsInt32 = decTargetsIsInt32,
            decTargetLenName = decTargetLenName,
            decTargetLenIsInt32 = decTargetLenIsInt32,
            decStateInputNames = decStateInputNames,
            decStateShapes = decStateShapes,
            decStateIsFloat16 = decStateIsFloat16,
            decOutName = decOutName,
            decStateOutputNames = decStateOutputNames,
            joinEncInputName = joinEncInputName,
            joinDecInputName = joinDecInputName,
            joinEncInputTimeLast = joinEncInputTimeLast,
            joinDecInputTimeLast = joinDecInputTimeLast,
            joinEncDim = joinEncDim,
            joinDecDim = joinDecDim,
            joinOutName = joinOutName
        )
    }

    private data class EncoderChunkOutput(
        val data: FloatArray,
        val encFrames: Int,
        val encDim: Int,
        val channelFirst: Boolean // true => [1, encDim, encFrames]; false => [1, encFrames, encDim]
    )

    private fun runEncoderChunk(
        env: OrtEnvironment,
        encSession: OrtSession,
        runOptions: OrtSession.RunOptions,
        spec: ParakeetModelSpec,
        mel: ParakeetLogMelExtractor.ExtractionResult
    ): EncoderChunkOutput {
        val audioShape = longArrayOf(1L, mel.nMels.toLong(), mel.paddedFrames.toLong())
        val audioTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(mel.features), audioShape)
        val lenTensor = spec.encLengthName?.let {
            createSingleIntTensor(env, mel.validFrames.toLong(), spec.encLengthIsInt32)
        }

        try {
            val inputs = hashMapOf<String, OnnxTensor>(spec.encAudioName to audioTensor)
            if (spec.encLengthName != null && lenTensor != null) {
                inputs[spec.encLengthName] = lenTensor
            }

            encSession.run(inputs, runOptions).use { res ->
                val outTensor = res.get(spec.encOutputName).get() as OnnxTensor
                val info = outTensor.info as TensorInfo
                val shape = info.shape
                val fb = outTensor.floatBuffer
                val arr = FloatArray(fb.remaining())
                fb.get(arr)

                val encodedLenVal = spec.encOutLenName?.let { lenName ->
                    val opt = res.get(lenName)
                    if (opt.isPresent) readScalarInt(opt.get() as OnnxTensor) else null
                }

                val d1 = shape.getOrNull(1)?.toInt() ?: spec.joinEncDim
                val d2 = shape.getOrNull(2)?.toInt() ?: ((mel.validFrames + spec.subsamplingFactor - 1) / spec.subsamplingFactor)

                // Detect [1, encDim, T_enc] vs [1, T_enc, encDim] reliably
                val channelFirst = when {
                    d1 == spec.joinEncDim && d2 != spec.joinEncDim -> true
                    d2 == spec.joinEncDim && d1 != spec.joinEncDim -> false
                    else -> d1 >= d2
                }
                val totalT = if (channelFirst) d2 else d1
                val encDim = if (channelFirst) d1 else d2
                val validT = (encodedLenVal ?: totalT).coerceIn(1, totalT)

                return EncoderChunkOutput(
                    data = arr,
                    encFrames = validT,
                    encDim = encDim,
                    channelFirst = channelFirst
                )
            }
        } finally {
            runCatching { audioTensor.close() }
            runCatching { lenTensor?.close() }
        }
    }

    private fun runTdtGreedyDecode(
        env: OrtEnvironment,
        decSession: OrtSession,
        joinSession: OrtSession,
        runOptions: OrtSession.RunOptions,
        spec: ParakeetModelSpec,
        tokens: ParakeetTokens,
        encOut: EncoderChunkOutput,
        onFrameProgress: (Float) -> Unit
    ): List<ParakeetTokens.EmittedToken> {
        val totalFrames = encOut.encFrames
        val totalDim = encOut.encDim
        val emitted = mutableListOf<ParakeetTokens.EmittedToken>()

        // Initialize recurrent LSTM states with zeros
        var states = spec.decStateShapes.map { shape ->
            val elemCount = shape.fold(1L) { acc, v -> acc * v }.toInt()
            shape to FloatArray(elemCount)
        }

        // Initial decoder step using blankId as SOS token
        var decStep = runDecoderStep(
            env = env,
            decSession = decSession,
            runOptions = runOptions,
            spec = spec,
            tokenId = tokens.blankId,
            states = states
        )
        states = decStep.nextStates

        val encStepBuf = FloatArray(totalDim)
        val encTensorShape = if (spec.joinEncInputTimeLast) {
            longArrayOf(1L, totalDim.toLong(), 1L)
        } else {
            longArrayOf(1L, 1L, totalDim.toLong())
        }
        val decTensorShape = if (spec.joinDecInputTimeLast) {
            longArrayOf(1L, spec.joinDecDim.toLong(), 1L)
        } else {
            longArrayOf(1L, 1L, spec.joinDecDim.toLong())
        }

        var decTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(decStep.decoderOut), decTensorShape)
        val vocabSize = tokens.vocabSize
        val numDurations = spec.durations.size

        try {
            var t = 0
            var symsOnFrame = 0
            var lastReportedPct = -1

            while (t < totalFrames && !cancelFlag.get()) {
                val pct = ((t.toFloat() / totalFrames.toFloat()) * 100f).toInt()
                if (pct - lastReportedPct >= 8) {
                    lastReportedPct = pct
                    onFrameProgress(t.toFloat() / totalFrames.toFloat())
                }

                // Slice encoder frame `t`
                if (encOut.channelFirst) {
                    val stride = encOut.data.size / totalDim
                    for (d in 0 until totalDim) {
                        encStepBuf[d] = encOut.data[d * stride + t]
                    }
                } else {
                    val base = t * totalDim
                    System.arraycopy(encOut.data, base, encStepBuf, 0, totalDim)
                }

                var bestTokenId = tokens.blankId
                var bestDurIdx = 0

                OnnxTensor.createTensor(env, FloatBuffer.wrap(encStepBuf), encTensorShape).use { encTensor ->
                    val joinInputs = mapOf(
                        spec.joinEncInputName to encTensor,
                        spec.joinDecInputName to decTensor
                    )
                    joinSession.run(joinInputs, setOf(spec.joinOutName), runOptions).use { joinRes ->
                        val outTensor = joinRes.get(spec.joinOutName).get() as OnnxTensor
                        val fb = outTensor.floatBuffer
                        val remaining = fb.remaining()
                        val expectedMin = vocabSize + numDurations
                        val baseOffset = if (remaining >= expectedMin) remaining - expectedMin else 0
                        val safeVocab = min(vocabSize, remaining)

                        var maxTokVal = Float.NEGATIVE_INFINITY
                        for (v in 0 until safeVocab) {
                            val score = fb.get(baseOffset + v)
                            if (score > maxTokVal && score.isFinite()) {
                                maxTokVal = score
                                bestTokenId = v
                            }
                        }

                        if (remaining >= vocabSize + numDurations) {
                            var maxDurVal = Float.NEGATIVE_INFINITY
                            for (d in 0 until numDurations) {
                                val score = fb.get(baseOffset + vocabSize + d)
                                if (score > maxDurVal && score.isFinite()) {
                                    maxDurVal = score
                                    bestDurIdx = d
                                }
                            }
                        }
                    }
                }

                val skip = spec.durations.getOrElse(bestDurIdx) { 1 }.coerceAtLeast(0)

                if (bestTokenId == tokens.blankId) {
                    t += max(1, skip)
                    symsOnFrame = 0
                } else {
                    emitted.add(
                        ParakeetTokens.EmittedToken(
                            tokenId = bestTokenId,
                            frameIdx = t,
                            durationFrames = max(1, skip)
                        )
                    )

                    // Only update LSTM decoder when a non-blank token is emitted
                    decStep = runDecoderStep(
                        env = env,
                        decSession = decSession,
                        runOptions = runOptions,
                        spec = spec,
                        tokenId = bestTokenId,
                        states = states
                    )
                    states = decStep.nextStates
                    runCatching { decTensor.close() }
                    decTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(decStep.decoderOut), decTensorShape)

                    if (skip > 0) {
                        t += skip
                        symsOnFrame = 0
                    } else {
                        symsOnFrame++
                        if (symsOnFrame >= MAX_SYMBOLS_PER_FRAME) {
                            t += 1
                            symsOnFrame = 0
                        }
                    }
                }
            }
        } finally {
            runCatching { decTensor.close() }
        }

        onFrameProgress(1f)
        return emitted
    }

    private data class DecoderStepResult(
        val decoderOut: FloatArray,
        val nextStates: List<Pair<LongArray, FloatArray>>
    )

    private fun runDecoderStep(
        env: OrtEnvironment,
        decSession: OrtSession,
        runOptions: OrtSession.RunOptions,
        spec: ParakeetModelSpec,
        tokenId: Int,
        states: List<Pair<LongArray, FloatArray>>
    ): DecoderStepResult {
        val owned = mutableListOf<OnnxTensor>()
        try {
            val targetsTensor = createMatrixIntTensor(env, tokenId.toLong(), spec.decTargetsIsInt32)
            owned.add(targetsTensor)

            val inputs = hashMapOf<String, OnnxTensor>(spec.decTargetsName to targetsTensor)
            if (spec.decTargetLenName != null) {
                val lenT = createSingleIntTensor(env, 1L, spec.decTargetLenIsInt32)
                owned.add(lenT)
                inputs[spec.decTargetLenName] = lenT
            }

            spec.decStateInputNames.forEachIndexed { idx, stateName ->
                val (shape, arr) = states[idx]
                val stTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(arr), shape)
                owned.add(stTensor)
                inputs[stateName] = stTensor
            }

            decSession.run(inputs, runOptions).use { res ->
                val outTensor = res.get(spec.decOutName).get() as OnnxTensor
                val outFb = outTensor.floatBuffer
                val decArr = FloatArray(outFb.remaining())
                outFb.get(decArr)

                val nextStates = spec.decStateOutputNames.mapIndexed { idx, outStateName ->
                    val opt = res.get(outStateName)
                    if (opt.isPresent) {
                        val sTensor = opt.get() as OnnxTensor
                        val sInfo = sTensor.info as TensorInfo
                        val sFb = sTensor.floatBuffer
                        val sArr = FloatArray(sFb.remaining())
                        sFb.get(sArr)
                        sInfo.shape.copyOf() to sArr
                    } else {
                        states[idx]
                    }
                }
                return DecoderStepResult(decoderOut = decArr, nextStates = nextStates)
            }
        } finally {
            for (t in owned) runCatching { t.close() }
        }
    }

    private fun ensureSessionsLoaded(
        env: OrtEnvironment,
        encoderFile: File,
        encoderWeightsFile: File?,
        decoderFile: File,
        joinerFile: File,
        ortConfigFile: File?,
        onProgress: (Int, String) -> Unit
    ): Triple<OrtSession, OrtSession, OrtSession> {
        val signature = buildString {
            append(encoderFile.absolutePath).append(':').append(encoderFile.lastModified())
            append('|').append(encoderWeightsFile?.absolutePath).append(':').append(encoderWeightsFile?.lastModified())
            append('|').append(decoderFile.absolutePath).append(':').append(decoderFile.lastModified())
            append('|').append(joinerFile.absolutePath).append(':').append(joinerFile.lastModified())
        }

        val enc = encoderSession
        val dec = decoderSession
        val join = joinerSession
        if (enc != null && dec != null && join != null && loadedSignature == signature) {
            return Triple(enc, dec, join)
        }

        releaseModel()

        val totalBytes = encoderFile.length() +
            (encoderWeightsFile?.length() ?: 0L) +
            decoderFile.length() +
            joinerFile.length()
        val useArena = shouldUseCpuArena(totalBytes)
        val extraConfig = parseOrtConfig(ortConfigFile)

        onProgress(17, "Loading Parakeet Encoder (${WhisperOnnxModelManager.formatSizeMb(encoderFile.length() + (encoderWeightsFile?.length() ?: 0L))})…")
        val newEnc = createSessionWithFallback(env, encoderFile.absolutePath, useArena, extraConfig)
        if (cancelFlag.get()) {
            runCatching { newEnc.close() }
            throw AudioPcmDecoder.CancelledException()
        }

        onProgress(20, "Loading Parakeet Decoder…")
        val newDec = try {
            createSessionWithFallback(env, decoderFile.absolutePath, useArena, extraConfig)
        } catch (t: Throwable) {
            runCatching { newEnc.close() }
            throw t
        }
        if (cancelFlag.get()) {
            runCatching { newEnc.close() }
            runCatching { newDec.close() }
            throw AudioPcmDecoder.CancelledException()
        }

        onProgress(22, "Loading Parakeet Joiner…")
        val newJoin = try {
            createSessionWithFallback(env, joinerFile.absolutePath, useArena, extraConfig)
        } catch (t: Throwable) {
            runCatching { newEnc.close() }
            runCatching { newDec.close() }
            throw t
        }

        encoderSession = newEnc
        decoderSession = newDec
        joinerSession = newJoin
        loadedSignature = signature
        return Triple(newEnc, newDec, newJoin)
    }

    private fun parseOrtConfig(file: File?): Map<String, String> {
        if (file == null || !file.isFile) return emptyMap()
        return runCatching {
            val map = linkedMapOf<String, String>()
            file.readLines(Charsets.UTF_8).forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return@forEach
                val sepIdx = line.indexOf('=').let { if (it >= 0) it else line.indexOf(':') }
                if (sepIdx > 0) {
                    val k = line.substring(0, sepIdx).trim()
                    val v = line.substring(sepIdx + 1).trim()
                    if (k.startsWith("session.") && v.isNotEmpty()) {
                        map[k] = v
                    }
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun shouldUseCpuArena(totalModelBytes: Long): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val availMb = info.availMem / (1024L * 1024L)
        return totalModelBytes < 700L * 1024L * 1024L || availMb >= 2500L
    }

    private fun createSessionWithFallback(
        env: OrtEnvironment,
        modelPath: String,
        useArena: Boolean,
        extraConfig: Map<String, String>
    ): OrtSession {
        val levels = listOf(
            OrtSession.SessionOptions.OptLevel.ALL_OPT,
            OrtSession.SessionOptions.OptLevel.BASIC_OPT
        )
        var lastError: Throwable? = null
        for (level in levels) {
            val opts = createSessionOptions(useArena = useArena, optLevel = level, extraConfig = extraConfig)
            try {
                return env.createSession(modelPath, opts)
            } catch (t: Throwable) {
                lastError = t
            } finally {
                runCatching { opts.close() }
            }
        }
        throw lastError ?: IllegalStateException("Failed to create ONNX Runtime session for $modelPath")
    }

    private fun createSessionOptions(
        useArena: Boolean,
        optLevel: OrtSession.SessionOptions.OptLevel,
        extraConfig: Map<String, String>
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
            runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
            runCatching { addConfigEntry("session.inter_op.allow_spinning", "0") }
            for ((k, v) in extraConfig) {
                if (k != "session.intra_op.allow_spinning" && k != "session.inter_op.allow_spinning") {
                    runCatching { addConfigEntry(k, v) }
                }
            }
        }
    }

    private fun createSingleIntTensor(env: OrtEnvironment, value: Long, asInt32: Boolean): OnnxTensor {
        val shape = longArrayOf(1L)
        return if (asInt32) {
            val buf = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asIntBuffer()
            buf.put(value.toInt())
            buf.flip()
            OnnxTensor.createTensor(env, buf as IntBuffer, shape)
        } else {
            val buf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer()
            buf.put(value)
            buf.flip()
            OnnxTensor.createTensor(env, buf as LongBuffer, shape)
        }
    }

    private fun createMatrixIntTensor(env: OrtEnvironment, value: Long, asInt32: Boolean): OnnxTensor {
        val shape = longArrayOf(1L, 1L)
        return if (asInt32) {
            val buf = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asIntBuffer()
            buf.put(value.toInt())
            buf.flip()
            OnnxTensor.createTensor(env, buf as IntBuffer, shape)
        } else {
            val buf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer()
            buf.put(value)
            buf.flip()
            OnnxTensor.createTensor(env, buf as LongBuffer, shape)
        }
    }

    private fun readScalarInt(tensor: OnnxTensor): Int? {
        val info = tensor.info as? TensorInfo ?: return null
        return when (info.type) {
            OnnxJavaType.INT64 -> {
                val lb = tensor.longBuffer
                if (lb.remaining() > 0) lb.get().toInt() else null
            }
            OnnxJavaType.INT32 -> {
                val ib = tensor.intBuffer
                if (ib.remaining() > 0) ib.get() else null
            }
            else -> null
        }
    }

    companion object {
        private const val MAX_CHUNK_MS = 22_000L
        private const val CHUNK_PAD_MS = 120L
        private const val MAX_SYMBOLS_PER_FRAME = 10
    }
}
