package com.example.features.caption

import android.net.Uri
import com.example.core.export.ExportState
import com.example.core.model.LayerType
import kotlinx.serialization.Serializable

object WhisperModelSpec {
    const val MODEL_FILE_NAME = "ggml-small.bin"
    const val MODEL_DIR_NAME = "whisper"
    const val MODEL_META_FILE_NAME = "model_meta.json"
    const val TEMP_IMPORT_FILE_NAME = "ggml-small.bin.importing"
    const val STYLE_SETTINGS_FILE_NAME = "caption_style.json"
    const val MODEL_CHOICE_FILE_NAME = "caption_model_choice.txt"
    const val TARGET_SAMPLE_RATE = 16_000
}

object AuroraAsrSpec {
    const val ASSET_DIR = "aurora_asr"
    const val MODEL_DIR_NAME = "aurora_asr"
    const val MODEL_FILE_NAME = "model.onnx"
    const val VOCAB_FILE_NAME = "vocab.json"
    const val BPE_FILE_NAME = "bpe256.model"
    const val TARGET_SAMPLE_RATE = 16_000
}

@Serializable
enum class CaptionModelChoice {
    AURORA_ASR_1M,
    WHISPER_SMALL
}

@Serializable
enum class CaptionRowViewMode {
    SENTENCE,
    WORD
}

@Serializable
enum class CaptionStyleTab {
    STYLE,
    COLOR,
    FONT
}

@Serializable
enum class CaptionPaintMode {
    COLOR,
    GRADIENT
}

@Serializable
data class CaptionGradientStop(
    val colorArgb: Long,
    val position: Float
)

@Serializable
data class CaptionGradientConfig(
    val stops: List<CaptionGradientStop> = listOf(
        CaptionGradientStop(colorArgb = 0xFFFFD60AL, position = 0f),
        CaptionGradientStop(colorArgb = 0xFFFF375FL, position = 1f)
    ),
    val angleDegrees: Float = 0f
)

@Serializable
data class CaptionStyleSettings(
    val rowView: CaptionRowViewMode = CaptionRowViewMode.SENTENCE,
    val highlightEnabled: Boolean = true,
    val highlightColorArgb: Long = 0xFFD6FF1AL,
    val highlightRadiusPercent: Int = 28,
    val highlightSizePercent: Int = 24,
    // Preview stage background color (defaults to Green)
    val previewBackgroundColorArgb: Long = 0xFF00C853L,
    // Font tab: null = System Font, otherwise matches an ImportedCaptionFont.id
    val selectedFontId: String? = null,
    // Color tab: 1. Text Color
    val textColorEnabled: Boolean = true,
    val textColorPaintMode: CaptionPaintMode = CaptionPaintMode.COLOR,
    val textColorArgb: Long = 0xFFFFFFFFL,
    val textGradient: CaptionGradientConfig = CaptionGradientConfig(
        stops = listOf(
            CaptionGradientStop(0xFFFFD60AL, 0f),
            CaptionGradientStop(0xFFFF375FL, 1f)
        ),
        angleDegrees = 0f
    ),
    // Color tab: 2. Shadow & Outer Glow
    val shadowEnabled: Boolean = false,
    val shadowColorArgb: Long = 0xFF000000L,
    val shadowOpacityPercent: Int = 100,
    val shadowBlurRadius: Int = 10,
    val shadowOuterGlowEnabled: Boolean = false,
    val shadowOffsetX: Int = 0,
    val shadowOffsetY: Int = 4,
    // Color tab: 3. Stroke
    val strokeEnabled: Boolean = false,
    val strokePaintMode: CaptionPaintMode = CaptionPaintMode.COLOR,
    val strokeColorArgb: Long = 0xFF000000L,
    val strokeGradient: CaptionGradientConfig = CaptionGradientConfig(
        stops = listOf(
            CaptionGradientStop(0xFF00E5FFL, 0f),
            CaptionGradientStop(0xFFFF00E5L, 1f)
        ),
        angleDegrees = 45f
    ),
    val strokeWidth: Int = 8
)

@Serializable
data class ImportedCaptionFont(
    val id: String,
    val displayName: String,
    val fileName: String,
    val filePath: String,
    val addedAtMillis: Long = 0L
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
    val segments: List<CaptionSegment>,
    val srtContent: String,
    val sourceName: String,
    val durationMs: Long,
    val isSample: Boolean = false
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

data class CaptionPreviewStageMetrics(
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val density: Float = 1f,
    val fontScale: Float = 1f
)

data class CaptionUiState(
    val modelState: CaptionModelState = CaptionModelState.Checking,
    val processingState: CaptionProcessingState = CaptionProcessingState.Idle,
    val layerTarget: CaptionLayerTarget = CaptionLayerTarget.NoProject,
    val styleSettings: CaptionStyleSettings = CaptionStyleSettings(),
    val importedFonts: List<ImportedCaptionFont> = emptyList(),
    val previewStageMetrics: CaptionPreviewStageMetrics = CaptionPreviewStageMetrics(),
    val videoExportState: ExportState = ExportState.Idle,
    val statusMessage: String? = null,
    val engineAvailable: Boolean = true,
    val engineInfo: String = "whisper.cpp 1.9.6 (CPU ARM64)",
    val engineLoadError: String? = null,
    val selectedModel: CaptionModelChoice = CaptionModelChoice.WHISPER_SMALL,
    val auroraReady: Boolean = false,
    val auroraSizeBytes: Long = 0L,
    val auroraError: String? = null
) {
    val isModelReady: Boolean get() = modelState is CaptionModelState.Ready
    val isImportingModel: Boolean get() = modelState is CaptionModelState.Importing
    val isProcessing: Boolean get() = processingState is CaptionProcessingState.Running
    val isSelectedModelReady: Boolean
        get() = when (selectedModel) {
            CaptionModelChoice.AURORA_ASR_1M -> auroraReady
            CaptionModelChoice.WHISPER_SMALL -> engineAvailable && isModelReady
        }
    val canStartCaptioning: Boolean
        get() = isSelectedModelReady && layerTarget is CaptionLayerTarget.Ready && !isProcessing && !isImportingModel
}
