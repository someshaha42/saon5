package com.example.features.remover

import kotlinx.serialization.Serializable

object RemoverSpec {
    const val MODEL_DIR_NAME = "withoutbg_v4"
    const val MANIFEST_FILE_NAME = "remover_manifest.json"
    const val RESULTS_DIR_NAME = "remover_results"
    const val RESULTS_META_FILE_NAME = "results_meta.json"
    const val EXPECTED_VERSION = "10.12.4"

    const val FILE_MATTING = "withoutbg-open-weights.onnx"
    const val FILE_BIREFNET = "birefnet-general.onnx"
    const val FILE_BACKBONE = "withoutbg-open-weights-backbone.onnx"
    const val FILE_SIDECAR = "withoutbg-open-weights.onnx.json"
    const val FILE_CONFIG = "config.json"
    const val FILE_NOTICES = "THIRD_PARTY_NOTICES.md"

    const val GALLERY_RELATIVE_PATH = "Pictures/S5 Editor/Remover"

    const val BUILTIN_U2NETP_ASSET_DIR = "remover_u2netp"
    const val BUILTIN_U2NETP_FILE_NAME = "u2netp.onnx"
    const val BUILTIN_U2NETP_ASSET_PATH = "$BUILTIN_U2NETP_ASSET_DIR/$BUILTIN_U2NETP_FILE_NAME"
    const val BUILTIN_U2NETP_DIR_NAME = "remover_u2netp"
}

@Serializable
enum class RemoverComponentRole(
    val displayTitle: String,
    val canonicalFileName: String,
    val shortHint: String
) {
    MATTING(
        displayTitle = "withoutBG Matting Model",
        canonicalFileName = RemoverSpec.FILE_MATTING,
        shortHint = "Fine hair, fur, soft details & transparency"
    ),
    BIREFNET(
        displayTitle = "BiRefNet General Model",
        canonicalFileName = RemoverSpec.FILE_BIREFNET,
        shortHint = "Hard opaque objects, flat scenes & vehicles"
    ),
    BACKBONE(
        displayTitle = "Shared Backbone / Router",
        canonicalFileName = RemoverSpec.FILE_BACKBONE,
        shortHint = "Produces router logits & matting features"
    ),
    SIDECAR_METADATA(
        displayTitle = "Official Sidecar Metadata",
        canonicalFileName = RemoverSpec.FILE_SIDECAR,
        shortHint = "Tensor mapping, preprocessing & routing rules"
    ),
    VERSION_CONFIG(
        displayTitle = "Official Version Configuration",
        canonicalFileName = RemoverSpec.FILE_CONFIG,
        shortHint = "Open Weights v4 (10.12.4) config"
    ),
    THIRD_PARTY_NOTICES(
        displayTitle = "Third-party Notices",
        canonicalFileName = RemoverSpec.FILE_NOTICES,
        shortHint = "Open-source license attribution"
    )
}

@Serializable
enum class ComponentImportStatus {
    MISSING,
    IMPORTED,
    INVALID
}

@Serializable
data class ImportedComponentInfo(
    val role: RemoverComponentRole,
    val status: ComponentImportStatus = ComponentImportStatus.MISSING,
    val originalEntryPath: String? = null,
    val storedFileName: String? = null,
    val storedFilePath: String? = null,
    val sizeBytes: Long = 0L,
    val summary: String? = null,
    val errorDetail: String? = null,
    val tensorSignature: String? = null,
    val importedAtMillis: Long = 0L
)

@Serializable
data class RemoverManifest(
    val version: String = "",
    val sourceArchiveName: String = "",
    val importedAtMillis: Long = 0L,
    val ignoredFiles: List<String> = emptyList(),
    val components: Map<String, ImportedComponentInfo> = emptyMap()
) {
    fun component(role: RemoverComponentRole): ImportedComponentInfo {
        return components[role.name] ?: ImportedComponentInfo(role = role)
    }

    val allRequiredReady: Boolean
        get() = RemoverComponentRole.entries.all { role ->
            component(role).status == ComponentImportStatus.IMPORTED
        }

    val importedCount: Int
        get() = RemoverComponentRole.entries.count { role ->
            component(role).status == ComponentImportStatus.IMPORTED
        }
}

@Serializable
enum class RemoverMediaMode {
    PHOTO,
    VIDEO
}

@Serializable
enum class RemoverRouteBranch(val label: String) {
    MATTING("withoutBG Matting"),
    BIREFNET("BiRefNet General"),
    U2NETP("U²-NetP (Built-in)")
}

@Serializable
data class RemoverMemoryStats(
    val baselinePssMb: Float = 0f,
    val peakPssMb: Float = 0f,
    val peakNativeHeapMb: Float = 0f,
    val peakJavaHeapMb: Float = 0f,
    val deviceTotalRamMb: Long = 0L
)

@Serializable
data class RemoverResultItem(
    val id: String,
    val outputPngPath: String,
    val sourceLabel: String,
    val mediaMode: RemoverMediaMode,
    val frameTimestampMs: Long? = null,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long,
    val branch: RemoverRouteBranch,
    val routedCategory: String,
    val routeConfidence: Float,
    val elapsedMs: Long,
    val memoryStats: RemoverMemoryStats,
    val createdAtMillis: Long,
    val savedToGallery: Boolean = false,
    val galleryUriString: String? = null
)

sealed interface RemoverJobState {
    data object Idle : RemoverJobState
    data class Importing(
        val progressPercent: Int,
        val stage: String
    ) : RemoverJobState

    data class Processing(
        val jobId: String,
        val progressPercent: Int,
        val stage: String,
        val sourceLabel: String,
        val mediaMode: RemoverMediaMode,
        val activeBranch: RemoverRouteBranch? = null,
        val routedCategory: String? = null,
        val currentPssMb: Float = 0f,
        val peakPssMb: Float = 0f
    ) : RemoverJobState

    data class Error(
        val title: String,
        val message: String
    ) : RemoverJobState
}

data class RemoverSelectedMedia(
    val uriString: String,
    val displayName: String,
    val mode: RemoverMediaMode,
    val photoWidth: Int = 0,
    val photoHeight: Int = 0,
    val videoDurationMs: Long = 0L,
    val videoFramePositionMs: Long = 0L
)

data class RemoverSessionState(
    val manifest: RemoverManifest = RemoverManifest(),
    val selectedMedia: RemoverSelectedMedia? = null,
    val jobState: RemoverJobState = RemoverJobState.Idle,
    val results: List<RemoverResultItem> = emptyList(),
    val statusBanner: String? = null,
    val noticesText: String? = null,
    val lastMeasuredMemory: RemoverMemoryStats? = null,
    val isBuiltInReady: Boolean = false
) {
    val isPipelineReady: Boolean
        get() = manifest.allRequiredReady || isBuiltInReady

    val isBusy: Boolean
        get() = jobState is RemoverJobState.Importing || jobState is RemoverJobState.Processing

    val isProcessing: Boolean
        get() = jobState is RemoverJobState.Processing

    val canStartGenerate: Boolean
        get() = isPipelineReady && selectedMedia != null && !isBusy
}
