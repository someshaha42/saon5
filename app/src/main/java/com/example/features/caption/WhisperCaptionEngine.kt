package com.example.features.caption

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe orchestrator for the local Whisper.cpp offline English caption pipeline.
 * Ensures:
 * - Single-flight inference (Mutex protects against simultaneous operations)
 * - Persistent positive handle caching with clean release on replace / destroy
 * - Safe cancellation across both audio decoding and native Whisper decoding
 * - Automatic spoken language detection -> direct English transcription or real English translation
 */
class WhisperCaptionEngine(
    private val context: Context,
    private val modelManager: WhisperModelManager
) {
    private val inferenceMutex = Mutex()
    private val cancelFlag = AtomicBoolean(false)
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var loadedHandle: Long = 0L

    @Volatile
    private var loadedModelPath: String? = null

    @Serializable
    private data class NativeResultPayload(
        val status: String = "error",
        val errorMessage: String = "",
        val detectedLanguage: String = "",
        val detectedLanguageName: String = "",
        val languageProbability: Float = 0f,
        val translated: Boolean = false,
        val segments: List<NativeSegmentPayload> = emptyList()
    )

    @Serializable
    private data class NativeSegmentPayload(
        val startMs: Long = 0L,
        val endMs: Long = 0L,
        val text: String = "",
        val noSpeechProb: Float = 0f
    )

    sealed class EngineOutcome {
        data class Success(val result: CaptionJobResult) : EngineOutcome()
        data class Cancelled(val message: String) : EngineOutcome()
        data class Error(val message: String) : EngineOutcome()
    }

    fun getEngineInfo(): String {
        if (!WhisperNativeBridge.isLibraryLoaded) {
            return "Native engine unavailable"
        }
        return runCatching { WhisperNativeBridge.nativeGetSystemInfo() }
            .getOrDefault("whisper.cpp 1.9.6 (CPU ARM64)")
    }

    fun requestCancel() {
        cancelFlag.set(true)
        if (WhisperNativeBridge.isLibraryLoaded) {
            runCatching { WhisperNativeBridge.nativeRequestCancel() }
        }
    }

    fun releaseModel() {
        val handle = loadedHandle
        loadedHandle = 0L
        loadedModelPath = null
        if (handle > 0L && WhisperNativeBridge.isLibraryLoaded) {
            runCatching { WhisperNativeBridge.nativeFreeContext(handle) }
        }
    }

    suspend fun processLayerAudio(
        layerId: String,
        mediaUri: Uri,
        sourceName: String,
        modelPath: String,
        onProgress: (Int, String) -> Unit
    ): EngineOutcome {
        if (!WhisperNativeBridge.isLibraryLoaded) {
            return EngineOutcome.Error(
                WhisperNativeBridge.loadError ?: "Native Whisper engine library failed to load."
            )
        }

        if (!inferenceMutex.tryLock()) {
            return EngineOutcome.Error("Another caption job is already running. Please wait or cancel it first.")
        }

        return try {
            cancelFlag.set(false)
            WhisperNativeBridge.nativeClearCancel()

            // Stage 1: Extract & decode audio directly from the selected layer's media URI
            onProgress(2, "Extracting audio from selected layer…")
            val decoded = AudioPcmDecoder.decodeToMono16k(
                context = context,
                uri = mediaUri,
                isCancelled = { cancelFlag.get() },
                onProgress = { decodePct ->
                    val overall = 2 + (decodePct * 18) / 100 // 2..20%
                    onProgress(overall, "Extracting audio… ($decodePct%)")
                }
            )

            if (cancelFlag.get()) {
                return EngineOutcome.Cancelled("Processing cancelled.")
            }

            // Stage 2: Load or reuse cached Whisper model handle
            val handleResult = ensureModelLoaded(modelPath, onProgress)
            if (handleResult is LoadResult.Failed) {
                return if (cancelFlag.get()) {
                    EngineOutcome.Cancelled("Processing cancelled.")
                } else {
                    EngineOutcome.Error(handleResult.reason)
                }
            }
            val handle = (handleResult as LoadResult.Ready).handle

            if (cancelFlag.get()) {
                return EngineOutcome.Cancelled("Processing cancelled.")
            }

            // Stage 3: Native Whisper auto-detect + direct English transcribe OR real English translate
            val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
            val optimalThreads = (cpuCores - 1).coerceIn(2, 6)

            var lastStage = "Detecting spoken language…"
            val rawJson = WhisperNativeBridge.nativeProcessAudio(
                ctxPtr = handle,
                samples = decoded.samples,
                numThreads = optimalThreads,
                callback = object : WhisperProgressListener {
                    override fun onProgress(progress: Int, stage: String) {
                        if (stage.isNotBlank()) {
                            lastStage = stage
                        }
                        val overall = 24 + (progress.coerceIn(0, 100) * 74) / 100
                        onProgress(overall, lastStage)
                    }
                }
            )

            val payload = json.decodeFromString<NativeResultPayload>(rawJson)
            when (payload.status) {
                "cancelled" -> EngineOutcome.Cancelled(
                    payload.errorMessage.ifBlank { "Processing cancelled." }
                )
                "busy" -> EngineOutcome.Error(
                    payload.errorMessage.ifBlank { "Another caption job is already running." }
                )
                "ok" -> {
                    val rawSegments = payload.segments.mapIndexed { idx, seg ->
                        CaptionSegment(
                            index = idx + 1,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            text = seg.text,
                            noSpeechProb = seg.noSpeechProb
                        )
                    }
                    val processed = CaptionTextProcessor.processRawSegments(rawSegments)
                    val normalized = SrtFormatter.normalizeSegments(processed)
                    val srt = SrtFormatter.formatSrt(normalized, includeEmojis = false)
                    onProgress(100, "Complete")
                    EngineOutcome.Success(
                        CaptionJobResult(
                            layerId = layerId,
                            detectedLanguageCode = payload.detectedLanguage.ifBlank { "en" },
                            detectedLanguageName = payload.detectedLanguageName.ifBlank { "english" }
                                .replaceFirstChar { it.uppercase() },
                            languageProbability = payload.languageProbability,
                            translatedToEnglish = payload.translated,
                            segments = normalized,
                            srtContent = srt,
                            sourceName = sourceName,
                            durationMs = decoded.durationMs
                        )
                    )
                }
                else -> EngineOutcome.Error(
                    payload.errorMessage.ifBlank { "Whisper transcription failed." }
                )
            }
        } catch (_: AudioPcmDecoder.CancelledException) {
            EngineOutcome.Cancelled("Processing cancelled.")
        } catch (e: IOException) {
            EngineOutcome.Error(e.message ?: "No playable audio track found in the selected layer.")
        } catch (_: OutOfMemoryError) {
            releaseModel()
            EngineOutcome.Error("Not enough RAM available for Whisper Small. Close other apps and try again.")
        } catch (t: Throwable) {
            EngineOutcome.Error(t.message ?: "Unexpected error during offline captioning.")
        } finally {
            cancelFlag.set(false)
            inferenceMutex.unlock()
        }
    }

    private sealed class LoadResult {
        data class Ready(val handle: Long) : LoadResult()
        data class Failed(val reason: String) : LoadResult()
    }

    private fun ensureModelLoaded(
        modelPath: String,
        onProgress: (Int, String) -> Unit
    ): LoadResult {
        if (loadedHandle > 0L && loadedModelPath == modelPath) {
            return LoadResult.Ready(loadedHandle)
        }
        releaseModel()

        val modelFile = modelManager.modelFile
        if (!modelFile.exists() || modelFile.length() <= 0L) {
            return LoadResult.Failed("Model file is missing. Please import ggml-small.bin first.")
        }

        onProgress(22, "Loading Whisper Small model…")
        val handle = WhisperNativeBridge.nativeInitContext(modelPath)
        if (handle <= 0L) {
            val detail = runCatching { WhisperNativeBridge.nativeGetLastError() }.getOrDefault("")
            val message = when {
                detail.isNotBlank() -> "Failed to load model: $detail"
                handle == -1L -> "This model is English-only. Import the multilingual ggml-small.bin model."
                else -> "Whisper engine could not load the selected model file."
            }
            return LoadResult.Failed(message)
        }
        loadedHandle = handle
        loadedModelPath = modelPath
        return LoadResult.Ready(handle)
    }
}
