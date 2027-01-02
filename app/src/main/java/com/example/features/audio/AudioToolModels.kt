package com.example.features.audio

import kotlinx.serialization.Serializable

object AudioToolSpec {
    const val MODELS_DIR_NAME = "audio_models"
    const val RESULTS_DIR_NAME = "audio_results"
    const val SEPARATION_FILE_NAME = "htdemucs_model.onnx"
    const val NOISE_REMOVER_FILE_NAME = "dpdfnet_model.onnx"
    const val MANIFEST_FILE_NAME = "audio_tool_manifest.json"
    const val RESULTS_META_FILE_NAME = "audio_tool_results.json"

    // Native model rates & shapes
    const val HTDEMUCS_SAMPLE_RATE = 44_100
    const val HTDEMUCS_CHANNELS = 2
    const val HTDEMUCS_CHUNK_SAMPLES = 343_980 // 7.8s @ 44.1 kHz

    const val DPDFNET_SAMPLE_RATE = 48_000
    const val DPDFNET_CHANNELS = 1
    const val DPDFNET_DEFAULT_NFFT = 960
    const val DPDFNET_DEFAULT_HOP = 480

    const val MOSSFORMER_FILE_NAME = "mossformer2_se_48k.onnx"
    const val MOSSFORMER_SAMPLE_RATE = 48_000
    const val MOSSFORMER_CHANNELS = 1
    const val MOSSFORMER_FFT_LEN = 1920
    const val MOSSFORMER_HOP_LEN = 384
    const val MOSSFORMER_FREQ_BINS = 961
    const val MOSSFORMER_MEL_BINS = 60
    const val MOSSFORMER_FEATURE_DIM = 180
    const val MOSSFORMER_CHUNK_SAMPLES = 192_000 // 4.0s @ 48 kHz

    const val EXPORT_RELATIVE_PATH = "Music/S5 Editor/Audio"

    val HTDEMUCS_STEM_LABELS = listOf("Drums", "Bass", "Other", "Vocals")
}

@Serializable
enum class AudioModelRole {
    SEPARATION,
    NOISE_REMOVER,
    MOSSFORMER_SE
}

@Serializable
enum class AudioInputSourceType {
    VIDEO,
    MUSIC
}

@Serializable
enum class AudioTaskType {
    SEPARATION,
    NOISE_REMOVE,
    ENHANCE_SPEECH,
    MOSSFORMER_SE
}

@Serializable
data class AudioModelInfo(
    val role: AudioModelRole,
    val isReady: Boolean = false,
    val originalFileName: String? = null,
    val storedFilePath: String? = null,
    val sizeBytes: Long = 0L,
    val tensorSignature: String? = null,
    val importedAtMillis: Long = 0L
)

@Serializable
data class AudioToolManifest(
    val separation: AudioModelInfo = AudioModelInfo(AudioModelRole.SEPARATION),
    val noiseRemover: AudioModelInfo = AudioModelInfo(AudioModelRole.NOISE_REMOVER),
    val mossformerSe: AudioModelInfo = AudioModelInfo(AudioModelRole.MOSSFORMER_SE)
)

data class DeviceMusicItem(
    val id: Long,
    val contentUriString: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val mimeType: String
)

data class AudioSelectedInput(
    val sourceType: AudioInputSourceType,
    val uriString: String,
    val displayName: String,
    val subtitle: String,
    val durationMs: Long
)

@Serializable
data class AudioMemoryStats(
    val baselinePssMb: Float = 0f,
    val peakPssMb: Float = 0f,
    val peakNativeHeapMb: Float = 0f,
    val peakJavaHeapMb: Float = 0f
)

@Serializable
data class AudioOutputItem(
    val id: String,
    val taskType: AudioTaskType,
    val stemLabel: String,
    val sourceLabel: String,
    val wavFilePath: String,
    val sampleRate: Int,
    val channelCount: Int,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val elapsedMs: Long,
    val memoryStats: AudioMemoryStats = AudioMemoryStats(),
    val createdAtMillis: Long,
    val exportedToGallery: Boolean = false,
    val exportedUriString: String? = null
)

sealed interface AudioJobState {
    data object Idle : AudioJobState

    data class Importing(
        val progressPercent: Int,
        val stage: String
    ) : AudioJobState

    data class Processing(
        val jobId: String,
        val taskType: AudioTaskType,
        val progressPercent: Int,
        val stage: String,
        val sourceLabel: String,
        val currentPssMb: Float = 0f,
        val peakPssMb: Float = 0f
    ) : AudioJobState

    data class Error(
        val title: String,
        val message: String
    ) : AudioJobState
}

data class AudioToolSessionState(
    val manifest: AudioToolManifest = AudioToolManifest(),
    val selectedInput: AudioSelectedInput? = null,
    val jobState: AudioJobState = AudioJobState.Idle,
    val results: List<AudioOutputItem> = emptyList(),
    val activePlayingId: String? = null,
    val statusBanner: String? = null,
    val musicList: List<DeviceMusicItem> = emptyList(),
    val hasMusicPermission: Boolean = false
) {
    val isBusy: Boolean
        get() = jobState is AudioJobState.Importing || jobState is AudioJobState.Processing

    val canGenerateSeparation: Boolean
        get() = manifest.separation.isReady && selectedInput != null && !isBusy

    val canGenerateNoiseRemove: Boolean
        get() = manifest.noiseRemover.isReady && selectedInput != null && !isBusy

    val canGenerateEnhanceSpeech: Boolean
        get() = selectedInput != null && !isBusy

    val canGenerateMossformerSe: Boolean
        get() = manifest.mossformerSe.isReady && selectedInput != null && !isBusy
}
