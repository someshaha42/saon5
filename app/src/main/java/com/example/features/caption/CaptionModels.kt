package com.example.features.caption

import android.net.Uri
import com.example.core.export.ExportState
import com.example.core.model.LayerType
import kotlinx.serialization.Serializable

object WhisperOnnxSpec {
    const val MODEL_DIR_NAME = "whisper_onnx"
    const val FONTS_PARENT_DIR_NAME = "whisper"
    const val MANIFEST_FILE_NAME = "whisper_onnx_manifest.json"
    const val LANGUAGE_FILE_NAME = "caption_language.txt"
    const val STYLE_SETTINGS_FILE_NAME = "caption_style.json"
    const val TARGET_SAMPLE_RATE = 16_000
}

@Serializable
enum class CaptionLanguage(
    val code: String,
    val displayName: String,
    val nativeLabel: String
) {
    ENGLISH("en", "English", "English"),
    HINDI("hi", "Hindi", "Hinglish")
}

@Serializable
enum class WhisperOnnxPart(val label: String, val shortLabel: String) {
    ENCODER("Encoder", "Enc"),
    ENCODER_WEIGHTS("Encoder Weights", "Wts"),
    DECODER("Decoder", "Dec"),
    JOINER("Joiner", "Join"),
    TOKENS("Tokens", "Tok");

    companion object {
        fun requiredPartsFor(language: CaptionLanguage): List<WhisperOnnxPart> = when (language) {
            CaptionLanguage.ENGLISH -> listOf(ENCODER, ENCODER_WEIGHTS, DECODER, JOINER, TOKENS)
            CaptionLanguage.HINDI -> listOf(ENCODER, DECODER)
        }
    }
}

@Serializable
data class WhisperSlotInfo(
    val language: CaptionLanguage,
    val part: WhisperOnnxPart,
    val originalFileName: String,
    val storedFileName: String,
    val filePath: String,
    val sizeBytes: Long,
    val importedAtMillis: Long,
    val requiresExternalWeights: Boolean = true
)

@Serializable
data class WhisperOnnxManifest(
    val slots: Map<String, WhisperSlotInfo> = emptyMap()
) {
    fun getSlot(language: CaptionLanguage, part: WhisperOnnxPart): WhisperSlotInfo? {
        return slots[slotKey(language, part)]
    }

    fun requiredParts(language: CaptionLanguage): List<WhisperOnnxPart> {
        if (language == CaptionLanguage.HINDI) {
            return WhisperOnnxPart.requiredPartsFor(CaptionLanguage.HINDI)
        }
        val encSlot = getSlot(CaptionLanguage.ENGLISH, WhisperOnnxPart.ENCODER)
        val needsWeights = encSlot?.requiresExternalWeights ?: true
        return if (needsWeights) {
            WhisperOnnxPart.requiredPartsFor(CaptionLanguage.ENGLISH)
        } else {
            listOf(
                WhisperOnnxPart.ENCODER,
                WhisperOnnxPart.DECODER,
                WhisperOnnxPart.JOINER,
                WhisperOnnxPart.TOKENS
            )
        }
    }

    fun isLanguageReady(language: CaptionLanguage): Boolean {
        return requiredParts(language).all { getSlot(language, it) != null }
    }

    val readyLanguageCount: Int
        get() = CaptionLanguage.entries.count { isLanguageReady(it) }

    fun totalSizeBytes(language: CaptionLanguage): Long {
        return slots.values
            .filter { it.language == language }
            .sumOf { it.sizeBytes }
    }

    val totalSizeBytesAll: Long
        get() = slots.values.sumOf { it.sizeBytes }

    fun missingParts(language: CaptionLanguage): List<WhisperOnnxPart> {
        return requiredParts(language).filter { getSlot(language, it) == null }
    }

    companion object {
        fun slotKey(language: CaptionLanguage, part: WhisperOnnxPart): String {
            return "${language.code}_${part.name.lowercase()}"
        }
    }
}

sealed interface WhisperImportState {
    data object Idle : WhisperImportState

    data class Importing(
        val progress: Int,
        val stage: String
    ) : WhisperImportState

    data class Error(
        val message: String,
        val details: String? = null
    ) : WhisperImportState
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
    FONT,
    ANIMATION
}

@Serializable
enum class CaptionAnimationStyle(
    val id: String,
    val displayName: String,
    val shortHint: String,
    val forcesSingleWordInPreview: Boolean = false,
    val usesSlidingBox: Boolean = false,
    val usesActiveColorShift: Boolean = false
) {
    NONE(
        id = "none",
        displayName = "None",
        shortHint = "Classic static"
    ),
    TYPEWRITER(
        id = "typewriter",
        displayName = "Typewriter",
        shortHint = "Letter reveal"
    ),
    WORD_BUILD(
        id = "word_build",
        displayName = "Word Build",
        shortHint = "Soft word pop"
    ),
    SPOTLIGHT_DIM(
        id = "spotlight_dim",
        displayName = "Spotlight",
        shortHint = "Dim upcoming"
    ),
    WORD_POP(
        id = "word_pop",
        displayName = "Word Pop",
        shortHint = "Bounce single",
        forcesSingleWordInPreview = true
    ),
    SLIDING_BOX(
        id = "sliding_box",
        displayName = "Slide Box",
        shortHint = "Gliding pill",
        usesSlidingBox = true
    ),
    FADE(
        id = "fade",
        displayName = "Fade",
        shortHint = "Smooth in/out"
    ),
    KARAOKE_SWEEP(
        id = "karaoke_sweep",
        displayName = "Karaoke",
        shortHint = "Color sweep",
        usesActiveColorShift = true
    ),
    CLEAN_RISE(
        id = "clean_rise",
        displayName = "Smooth Rise",
        shortHint = "Rise & fade"
    ),
    COLOR_GLOW(
        id = "color_glow",
        displayName = "Active Glow",
        shortHint = "Highlight tint",
        usesActiveColorShift = true
    ),
    ZOOM_BOX(
        id = "zoom_box",
        displayName = "Zoom Box",
        shortHint = "Pop + word box"
    )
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
    val animationStyle: CaptionAnimationStyle = CaptionAnimationStyle.NONE,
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
    val strokeWidth: Int = 8,
    // Motion preset fine-tuning controls (shown dynamically only for animations that support them)
    val animDimOpacityPercent: Int = 30,
    val animGlowEnabled: Boolean = true,
    val animGlowIntensityPercent: Int = 65
)

@Serializable
data class ImportedCaptionFont(
    val id: String,
    val displayName: String,
    val fileName: String,
    val filePath: String,
    val addedAtMillis: Long = 0L
)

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
data class CaptionWordTiming(
    val text: String,
    val startMs: Long,
    val endMs: Long
)

@Serializable
data class CaptionSegment(
    val index: Int = 0,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val noSpeechProb: Float = 0f,
    val wordTimings: List<CaptionWordTiming> = emptyList()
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
    val selectedLanguage: CaptionLanguage = CaptionLanguage.ENGLISH,
    val manifest: WhisperOnnxManifest = WhisperOnnxManifest(),
    val isCheckingModels: Boolean = true,
    val importState: WhisperImportState = WhisperImportState.Idle,
    val processingState: CaptionProcessingState = CaptionProcessingState.Idle,
    val layerTarget: CaptionLayerTarget = CaptionLayerTarget.NoProject,
    val styleSettings: CaptionStyleSettings = CaptionStyleSettings(),
    val importedFonts: List<ImportedCaptionFont> = emptyList(),
    val previewStageMetrics: CaptionPreviewStageMetrics = CaptionPreviewStageMetrics(),
    val videoExportState: ExportState = ExportState.Idle,
    val statusMessage: String? = null,
    val engineInfo: String = "ONNX Runtime CPU (Parakeet TDT 0.6B v2 INT8 / Whisper Small)"
) {
    val activeEngineInfo: String
        get() = when (selectedLanguage) {
            CaptionLanguage.ENGLISH -> "ONNX Runtime CPU (Parakeet TDT 0.6B v2 INT8)"
            CaptionLanguage.HINDI -> "ONNX Runtime CPU (Whisper Small Hinglish)"
        }
    val isSelectedLanguageReady: Boolean
        get() = manifest.isLanguageReady(selectedLanguage)
    val isImportingModel: Boolean
        get() = importState is WhisperImportState.Importing
    val isProcessing: Boolean
        get() = processingState is CaptionProcessingState.Running
    val canStartCaptioning: Boolean
        get() = isSelectedLanguageReady &&
            layerTarget is CaptionLayerTarget.Ready &&
            !isProcessing &&
            !isImportingModel
}
