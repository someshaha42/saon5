package com.example.features.caption

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe orchestrator for the local Whisper.cpp offline English caption pipeline.
 * Ensures:
 * - Single-flight inference (Mutex protects against simultaneous operations)
 * - Persistent model caching with clean release on replace / destroy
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
    private var loadedCtxPtr: Long = 0L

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
        val ptr = loadedCtxPtr
        loadedCtxPtr = 0L
        loadedModelPath = null
        if (ptr > 0L && WhisperNativeBridge.isLibraryLoaded) {
            runCatching { WhisperNativeBridge.nativeFreeContext(ptr) }
        }
    }

    suspend fun processAudio(
        audioUri: Uri,
        audioFileName: String,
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

            // Stage 1: Decode audio into mono 16 kHz PCM
            onProgress(2, "Decoding audio stream…")
            val decoded = AudioPcmDecoder.decodeToMono16k(
                context = context,
                uri = audioUri,
                isCancelled = { cancelFlag.get() },
                onProgress = { decodePct ->
                    val overall = 2 + (decodePct * 18) / 100 // 2..20%
                    onProgress(overall, "Decoding audio… ($decodePct%)")
                }
            )

            if (cancelFlag.get()) {
                return EngineOutcome.Cancelled("Processing cancelled.")
            }

            // Stage 2: Load or reuse cached multilingual Whisper Small model
            val ctxPtr = ensureModelLoaded(modelPath, onProgress)
                ?: return if (cancelFlag.get()) {
                    EngineOutcome.Cancelled("Processing cancelled.")
                } else {
                    EngineOutcome.Error("Unable to load ggml-small.bin. The model file may be corrupted or incompatible.")
                }

            if (cancelFlag.get()) {
                return EngineOutcome.Cancelled("Processing cancelled.")
            }

            // Stage 3: Native Whisper auto-detect + direct English transcribe OR real English translate
            val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
            val optimalThreads = (cpuCores - 1).coerceIn(2, 6)

            var lastStage = "Detecting spoken language…"
            val rawJson = WhisperNativeBridge.nativeProcessAudio(
                ctxPtr = ctxPtr,
                samples = decoded.samples,
                numThreads = optimalThreads,
                callback = object : WhisperProgressListener {
                    override fun onProgress(progress: Int, stage: String) {
                        if (stage.isNotBlank()) {
                            lastStage = stage
                        }
                        // Map native 0..100 into overall 24..98%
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
                    val normalized = SrtFormatter.normalizeSegments(rawSegments)
                    val srt = SrtFormatter.formatSrt(normalized)
                    onProgress(100, "Complete")
                    EngineOutcome.Success(
                        CaptionJobResult(
                            detectedLanguageCode = payload.detectedLanguage.ifBlank { "en" },
                            detectedLanguageName = payload.detectedLanguageName.ifBlank { "english" }
                                .replaceFirstChar { it.uppercase() },
                            languageProbability = payload.languageProbability,
                            translatedToEnglish = payload.translated,
                            segments = normalized,
                            srtContent = srt,
                            audioFileName = audioFileName,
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
            EngineOutcome.Error(e.message ?: "Unable to decode the selected audio file.")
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

    private fun ensureModelLoaded(
        modelPath: String,
        onProgress: (Int, String) -> Unit
    ): Long? {
        if (loadedCtxPtr > 0L && loadedModelPath == modelPath) {
            return loadedCtxPtr
        }
        releaseModel()

        val modelFile = modelManager.modelFile
        if (!modelFile.exists() || !modelManager.hasValidGgmlMagic(modelFile)) {
            return null
        }

        onProgress(22, "Loading Whisper Small model…")
        val ptr = WhisperNativeBridge.nativeInitContext(modelPath)
        if (ptr <= 0L) {
            return null
        }
        loadedCtxPtr = ptr
        loadedModelPath = modelPath
        return ptr
    }
}
