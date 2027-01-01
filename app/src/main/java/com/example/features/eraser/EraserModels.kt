package com.example.features.eraser

import kotlinx.serialization.Serializable

object EraserSpec {
    const val MODEL_DIR_NAME = "lama_eraser"
    const val MODEL_FILE_NAME = "lama_fp32.onnx"
    const val MODEL_META_FILE_NAME = "eraser_model_meta.json"
    const val RESULTS_DIR_NAME = "eraser_results"
    const val RESULTS_META_FILE_NAME = "eraser_results_meta.json"
    const val LAMA_INPUT_SIZE = 512
    const val GALLERY_RELATIVE_PATH = "Pictures/S5 Editor/Eraser"
}

/**
 * A brush stroke recorded in normalized image coordinates (0f..1f) so it maps
 * losslessly to any screen size AND directly to full-resolution image pixels.
 */
data class EraserStrokePoint(
    val nx: Float,
    val ny: Float
)

data class EraserStroke(
    val points: List<EraserStrokePoint>,
    /** Brush diameter expressed as a fraction of the image's shortest side (e.g. 0.08f). */
    val brushFraction: Float
)

@Serializable
data class EraserModelInfo(
    val isReady: Boolean = false,
    val originalFileName: String? = null,
    val storedFilePath: String? = null,
    val sizeBytes: Long = 0L,
    val tensorSignature: String? = null,
    val importedAtMillis: Long = 0L
)

@Serializable
data class EraserMemoryStats(
    val baselinePssMb: Float = 0f,
    val peakPssMb: Float = 0f,
    val peakNativeHeapMb: Float = 0f,
    val peakJavaHeapMb: Float = 0f,
    val deviceTotalRamMb: Long = 0L
)

@Serializable
data class EraserResultItem(
    val id: String,
    val outputPngPath: String,
    val sourceLabel: String,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long,
    val cropInfo: String,
    val elapsedMs: Long,
    val memoryStats: EraserMemoryStats,
    val createdAtMillis: Long,
    val savedToGallery: Boolean = false,
    val galleryUriString: String? = null
)

data class EraserSelectedImage(
    val uriString: String,
    val displayName: String,
    val width: Int,
    val height: Int,
    val isLocalFile: Boolean = false
)

sealed interface EraserJobState {
    data object Idle : EraserJobState
    data class Importing(
        val progressPercent: Int,
        val stage: String
    ) : EraserJobState

    data class Processing(
        val jobId: String,
        val progressPercent: Int,
        val stage: String,
        val sourceLabel: String,
        val currentPssMb: Float = 0f,
        val peakPssMb: Float = 0f
    ) : EraserJobState

    data class Error(
        val title: String,
        val message: String
    ) : EraserJobState
}

data class EraserSessionState(
    val modelInfo: EraserModelInfo = EraserModelInfo(),
    val selectedImage: EraserSelectedImage? = null,
    val strokes: List<EraserStroke> = emptyList(),
    val brushSizeFraction: Float = 0.08f,
    val jobState: EraserJobState = EraserJobState.Idle,
    val results: List<EraserResultItem> = emptyList(),
    val statusBanner: String? = null
) {
    val isBusy: Boolean
        get() = jobState is EraserJobState.Importing || jobState is EraserJobState.Processing

    val canStartErase: Boolean
        get() = modelInfo.isReady && selectedImage != null && strokes.isNotEmpty() && !isBusy
}
