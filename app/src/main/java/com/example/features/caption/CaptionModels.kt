package com.example.features.caption

import android.net.Uri
import com.example.core.model.LayerType
import kotlinx.serialization.Serializable

object WhisperModelSpec {
    const val MODEL_FILE_NAME = "ggml-small.bin"
    const val MODEL_DIR_NAME = "whisper"
    const val MODEL_META_FILE_NAME = "model_meta.json"
    const val TEMP_IMPORT_FILE_NAME = "ggml-small.bin.importing"
    const val STYLE_SETTINGS_FILE_NAME = "caption_style.json"
    const val TARGET_SAMPLE_RATE = 16_000
}

@Serializable
enum class CaptionRowViewMode {
    SENTENCE,
    WORD
}

@Serializable
enum class CaptionHighlightMode {
    SENTENCE,
    WORD,
    LETTER
}

@Serializable
enum class CaptionAnimationMode {
    SIMPLE,
    SPAN
}

@Serializable
data class CaptionStyleSettings(
    val rowView: CaptionRowViewMode = CaptionRowViewMode.SENTENCE,
    val highlightMode: CaptionHighlightMode = CaptionHighlightMode.WORD,
    val highlightColorArgb: Long = 0xFFD6FF1AL,
    val animationMode: CaptionAnimationMode = CaptionAnimationMode.SIMPLE
)

@Serializable
data class ImportedModelMetadata(
    val fileName: String,
    val sizeBytes: Long,
    val importedAtMillis: Long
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
        val importedAtMillis: Long
    ) : CaptionModelState

    data class Error(
        val message: String,
        val details: String? = null
    ) : CaptionModelState
}

/**
 * Represents the currently selected editor timeline layer bound to the Caption tool.
 * Audio is extracted automatically from VIDEO/AUDIO layers — no separate audio import needed.
 */
sealed interface CaptionLayerTarget {
    data object NoProject : CaptionLayerTarget

    data object NoLayerSelected : CaptionLayerTarget

    data class NoAudioLayer(
        val layerName: String,
        val layerType: LayerType
    ) : CaptionLayerTarget

    data class MissingMediaSource(
        val layerName: String,
        val layerType: LayerType
    ) : CaptionLayerTarget

    data class Ready(
        val layerId: String,
        val layerName: String,
        val layerType: LayerType,
        val mediaUri: Uri,
        val durationMs: Long
    ) : CaptionLayerTarget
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
    val layerId: String,
    val detectedLanguageCode: String,
    val detectedLanguageName: String,
    val languageProbability: Float,
    val translatedToEnglish: Boolean,
    val segments: List<CaptionSegment>,
    val srtContent: String,
    val sourceName: String,
    val durationMs: Long
)

sealed interface CaptionProcessingState {
    data object Idle : CaptionProcessingState

    data class Running(
        val progress: Int,
        val stage: String,
        val sourceName: String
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
    val layerTarget: CaptionLayerTarget = CaptionLayerTarget.NoProject,
    val styleSettings: CaptionStyleSettings = CaptionStyleSettings(),
    val statusMessage: String? = null,
    val engineAvailable: Boolean = true,
    val engineInfo: String = "whisper.cpp 1.9.6 (CPU ARM64)",
    val engineLoadError: String? = null
) {
    val isModelReady: Boolean get() = modelState is CaptionModelState.Ready
    val isImportingModel: Boolean get() = modelState is CaptionModelState.Importing
    val isProcessing: Boolean get() = processingState is CaptionProcessingState.Running
    val canStartCaptioning: Boolean
        get() = engineAvailable && isModelReady && layerTarget is CaptionLayerTarget.Ready && !isProcessing && !isImportingModel
}
