package com.example.features.caption

import android.net.Uri
import kotlinx.serialization.Serializable

object WhisperModelSpec {
    const val MODEL_FILE_NAME = "ggml-small.bin"
    const val EXPECTED_MODEL_BYTES = 487_601_967L
    const val MIN_VALID_MODEL_BYTES = 400_000_000L
    const val MAX_VALID_MODEL_BYTES = 560_000_000L
    const val EXPECTED_MODEL_SHA256 =
        "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b"
    const val GGML_MAGIC_LE = 0x67676d6c // ASCII "lmgg" in little-endian
    const val MODEL_DIR_NAME = "whisper"
    const val MODEL_META_FILE_NAME = "model_meta.json"
    const val TEMP_IMPORT_FILE_NAME = "ggml-small.bin.importing"
    const val TARGET_SAMPLE_RATE = 16_000
}

@Serializable
data class ImportedModelMetadata(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val importedAtMillis: Long,
    val isMultilingualVerified: Boolean = true
)

sealed interface CaptionModelState {
    data object Checking : CaptionModelState

    data object Missing : CaptionModelState

    data class Importing(
        val progress: Int,
        val stage: String
    ) : CaptionModelState

    data class Ready(
        val fileName: String,
        val filePath: String,
        val sizeBytes: Long,
        val sha256: String,
        val importedAtMillis: Long
    ) : CaptionModelState

    data class Error(
        val message: String,
        val details: String? = null
    ) : CaptionModelState
}

@Serializable
data class CaptionSegment(
    val index: Int = 0,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val noSpeechProb: Float = 0f
)

data class CaptionJobResult(
    val detectedLanguageCode: String,
    val detectedLanguageName: String,
    val languageProbability: Float,
    val translatedToEnglish: Boolean,
    val segments: List<CaptionSegment>,
    val srtContent: String,
    val audioFileName: String,
    val durationMs: Long
)

sealed interface CaptionProcessingState {
    data object Idle : CaptionProcessingState

    data class Running(
        val progress: Int,
        val stage: String,
        val audioFileName: String
    ) : CaptionProcessingState

    data class Success(
        val result: CaptionJobResult
    ) : CaptionProcessingState

    data class Cancelled(
        val message: String = "Processing cancelled."
    ) : CaptionProcessingState

    data class Error(
        val message: String
    ) : CaptionProcessingState
}

data class CaptionUiState(
    val modelState: CaptionModelState = CaptionModelState.Checking,
    val processingState: CaptionProcessingState = CaptionProcessingState.Idle,
    val selectedAudioUri: Uri? = null,
    val selectedAudioName: String? = null,
    val selectedAudioSizeBytes: Long = 0L,
    val statusMessage: String? = null,
    val engineAvailable: Boolean = true,
    val engineInfo: String = "whisper.cpp 1.9.6 (CPU ARM64)",
    val engineLoadError: String? = null
) {
    val isModelReady: Boolean get() = modelState is CaptionModelState.Ready
    val isImportingModel: Boolean get() = modelState is CaptionModelState.Importing
    val isProcessing: Boolean get() = processingState is CaptionProcessingState.Running
    val canStartCaptioning: Boolean
        get() = engineAvailable && isModelReady && selectedAudioUri != null && !isProcessing && !isImportingModel
}
