package com.example.features.tts

import kotlinx.serialization.Serializable

/**
 * The two Kokoro-82M ONNX model variants supported by the TTS tool.
 * Importing either ONE (or both) is sufficient to synthesize speech offline.
 */
@Serializable
enum class KokoroModelVariant(
    val id: String,
    val displayName: String,
    val shortName: String,
    val fileNameHint: String,
    val storedFileName: String
) {
    STANDARD(
        id = "standard",
        displayName = "Standard (FP32)",
        shortName = "Standard",
        fileNameHint = "model.onnx",
        storedFileName = "kokoro_model.onnx"
    ),
    QUANTIZED(
        id = "quantized",
        displayName = "Quantized (INT8)",
        shortName = "Quantized",
        fileNameHint = "model_quantized.onnx",
        storedFileName = "kokoro_model_quantized.onnx"
    )
}

@Serializable
data class KokoroModelSlot(
    val variant: KokoroModelVariant,
    val originalFileName: String,
    val filePath: String,
    val sizeBytes: Long,
    val importedAtMillis: Long
)

@Serializable
data class KokoroModelManifest(
    val slots: Map<String, KokoroModelSlot> = emptyMap(),
    val activeVariantId: String? = null
) {
    fun getSlot(variant: KokoroModelVariant): KokoroModelSlot? = slots[variant.id]

    fun hasAnyModel(): Boolean = slots.isNotEmpty()

    fun isReady(variant: KokoroModelVariant): Boolean = slots.containsKey(variant.id)

    /**
     * Always resolves a usable imported model:
     * prefers the user's active choice, otherwise seamlessly falls back to whichever single model is imported.
     */
    fun resolveActiveVariant(): KokoroModelVariant? {
        val preferred = KokoroModelVariant.entries.firstOrNull { it.id == activeVariantId }
        if (preferred != null && isReady(preferred)) return preferred
        return KokoroModelVariant.entries.firstOrNull { isReady(it) }
    }
}

sealed class TtsJobState {
    data object Idle : TtsJobState()

    data class Importing(
        val progressPercent: Int,
        val message: String
    ) : TtsJobState()

    data class Synthesizing(
        val progressPercent: Int,
        val message: String
    ) : TtsJobState()

    data class SavingMp3(
        val progressPercent: Int,
        val message: String
    ) : TtsJobState()

    data class Error(
        val title: String,
        val message: String,
        val details: String? = null
    ) : TtsJobState()
}

data class GeneratedSpeechAudio(
    val text: String,
    val sampleRate: Int,
    val pcmFloat: FloatArray,
    val durationMs: Long,
    val modelVariantUsed: KokoroModelVariant,
    val voiceName: String = "af_sarah",
    val speed: Float = 1.0f,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val savedMp3Uri: String? = null,
    val savedMp3DisplayName: String? = null,
    val savedMp3SizeBytes: Long = 0L
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GeneratedSpeechAudio) return false
        return createdAtMillis == other.createdAtMillis &&
            savedMp3Uri == other.savedMp3Uri &&
            savedMp3DisplayName == other.savedMp3DisplayName &&
            durationMs == other.durationMs &&
            modelVariantUsed == other.modelVariantUsed
    }

    override fun hashCode(): Int {
        var result = createdAtMillis.hashCode()
        result = 31 * result + (savedMp3Uri?.hashCode() ?: 0)
        result = 31 * result + durationMs.hashCode()
        return result
    }
}

data class TtsUiState(
    val initialized: Boolean = false,
    val manifest: KokoroModelManifest = KokoroModelManifest(),
    val builtInVoiceReady: Boolean = true,
    val builtInVoiceName: String = "Sarah (af_sarah)",
    val inputText: String = "",
    val speed: Float = 1.0f,
    val jobState: TtsJobState = TtsJobState.Idle,
    val generatedAudio: GeneratedSpeechAudio? = null,
    val isPlaying: Boolean = false,
    val playbackPositionMs: Long = 0L,
    val statusBanner: String? = null
) {
    val activeVariant: KokoroModelVariant? get() = manifest.resolveActiveVariant()
    val hasAnyModel: Boolean get() = manifest.hasAnyModel()
    val isBusy: Boolean
        get() = jobState is TtsJobState.Importing ||
            jobState is TtsJobState.Synthesizing ||
            jobState is TtsJobState.SavingMp3
}
