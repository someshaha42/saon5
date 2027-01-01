package com.example.features.upscale

import kotlinx.serialization.Serializable

object UpscaleSpec {
    const val MODEL_DIR_NAME = "upscale_realesrgan"
    const val MODEL_FILE_NAME = "realesrgan_x4plus.onnx"
    const val BUILTIN_ASSET_DIR = "upscale_realesrgan"
    const val BUILTIN_ONNX_NAME = "real_esrgan_general_x4v3.onnx"
    const val BUILTIN_DATA_NAME = "real_esrgan_general_x4v3.data"
    const val BUILTIN_META_NAME = "metadata.json"
    const val BUILTIN_DISPLAY_NAME = "real_esrgan_general_x4v3.onnx (Built-in)"
    const val BUILTIN_TENSOR_SIGNATURE = "image [1,3,128,128] → upscaled_image [1,3,512,512] • FP32"
    const val MODEL_META_FILE_NAME = "upscale_model_meta.json"
    const val RESULTS_DIR_NAME = "upscale_results"
    const val RESULTS_META_FILE_NAME = "upscale_results_meta.json"
    const val SCALE_FACTOR = 4
    const val DEFAULT_TILE_SIZE = 160
    const val DEFAULT_TILE_PAD = 12
    const val GALLERY_RELATIVE_PATH = "Pictures/S5 Editor/Upscale"
}

@Serializable
data class UpscaleModelInfo(
    val isReady: Boolean = false,
    val isBuiltIn: Boolean = false,
    val originalFileName: String? = null,
    val storedFilePath: String? = null,
    val sizeBytes: Long = 0L,
    val tensorSignature: String? = null,
    val importedAtMillis: Long = 0L
)

@Serializable
data class UpscaleMemoryStats(
    val baselinePssMb: Float = 0f,
    val peakPssMb: Float = 0f,
    val peakNativeHeapMb: Float = 0f,
    val peakJavaHeapMb: Float = 0f,
    val deviceTotalRamMb: Long = 0L
)

@Serializable
data class UpscaleResultItem(
    val id: String,
    val outputPngPath: String,
    val sourceLabel: String,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long,
    val tileSummary: String,
    val elapsedMs: Long,
    val memoryStats: UpscaleMemoryStats,
    val createdAtMillis: Long,
    val savedToGallery: Boolean = false,
    val galleryUriString: String? = null
)

data class UpscaleSelectedImage(
    val uriString: String,
    val displayName: String,
    val width: Int,
    val height: Int
)

sealed interface UpscaleJobState {
    data object Idle : UpscaleJobState

    data class Importing(
        val progressPercent: Int,
        val stage: String
    ) : UpscaleJobState

    data class Processing(
        val jobId: String,
        val progressPercent: Int,
        val stage: String,
        val sourceLabel: String,
        val currentPssMb: Float = 0f,
        val peakPssMb: Float = 0f
    ) : UpscaleJobState

    data class Error(
        val title: String,
        val message: String
    ) : UpscaleJobState
}

data class UpscaleSessionState(
    val modelInfo: UpscaleModelInfo = UpscaleModelInfo(),
    val selectedImage: UpscaleSelectedImage? = null,
    val jobState: UpscaleJobState = UpscaleJobState.Idle,
    val results: List<UpscaleResultItem> = emptyList(),
    val statusBanner: String? = null
) {
    val isBusy: Boolean
        get() = jobState is UpscaleJobState.Importing || jobState is UpscaleJobState.Processing

    val canStartUpscale: Boolean
        get() = modelInfo.isReady && selectedImage != null && !isBusy
}
