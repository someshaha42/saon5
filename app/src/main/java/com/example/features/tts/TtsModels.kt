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

/**
 * Locked speed presets directly coupled with the active voice & Kokoro model.
 * Keeps speech pacing uniform between short and long texts and never exceeds the chosen ceiling.
 */
@Serializable
enum class TtsSpeedPreset(
    val factor: Float,
    val label: String,
    val lockBadge: String
) {
    HALF(0.5f, "0.5x", "Locked 0.5x"),
    NORMAL(1.0f, "1x", "Locked 1x"),
    FAST(2.5f, "2.5x", "Locked 2.5x"),
    TURBO(5.0f, "5x", "Locked 5x")
}

/**
 * Speaking style presets shaping Kokoro's prosody vector dimensions [128..255],
 * rhythm anchor, and natural punctuation/stanza pauses while keeping timbre locked to Sarah.
 */
@Serializable
enum class TtsSpeakingStyle(
    val id: String,
    val label: String,
    val hint: String,
    val tempoFactor: Float,
    val prosodyScale: Float,
    val anchorRow: Int,
    val commaPauseMs: Int,
    val sentencePauseMs: Int,
    val linePauseMs: Int
) {
    NORMAL(
        id = "normal",
        label = "Normal",
        hint = "Balanced natural speech",
        tempoFactor = 1.00f,
        prosodyScale = 1.00f,
        anchorRow = 80,
        commaPauseMs = 95,
        sentencePauseMs = 200,
        linePauseMs = 240
    ),
    STORY(
        id = "story",
        label = "Story",
        hint = "Expressive storytelling flow",
        tempoFactor = 0.93f,
        prosodyScale = 1.20f,
        anchorRow = 96,
        commaPauseMs = 155,
        sentencePauseMs = 320,
        linePauseMs = 380
    ),
    POETRY(
        id = "poetry",
        label = "Poetry",
        hint = "Lyrical cadence & verse pauses",
        tempoFactor = 0.85f,
        prosodyScale = 1.30f,
        anchorRow = 112,
        commaPauseMs = 200,
        sentencePauseMs = 410,
        linePauseMs = 480
    ),
    NEWS(
        id = "news",
        label = "News",
        hint = "Crisp anchor articulation",
        tempoFactor = 1.00f,
        prosodyScale = 0.88f,
        anchorRow = 68,
        commaPauseMs = 70,
        sentencePauseMs = 150,
        linePauseMs = 190
    ),
    CALM(
        id = "calm",
        label = "Calm",
        hint = "Soft unhurried tone",
        tempoFactor = 0.88f,
        prosodyScale = 0.84f,
        anchorRow = 104,
        commaPauseMs = 170,
        sentencePauseMs = 350,
        linePauseMs = 420
    )
}

/**
 * Multi-pass audio mastering presets controlling noise cleanup, clarity EQ,
 * resampling, and MP3 export bitrate.
 */
@Serializable
enum class TtsQualityMode(
    val id: String,
    val passes: Int,
    val shortLabel: String,
    val title: String,
    val hint: String,
    val outputSampleRate: Int,
    val mp3BitrateKbps: Int
) {
    FAST_1X(
        id = "1x",
        passes = 1,
        shortLabel = "1x",
        title = "1x Fast",
        hint = "1-pass • 24 kHz • 128k MP3",
        outputSampleRate = 24_000,
        mp3BitrateKbps = 128
    ),
    CLEAR_3X(
        id = "3x",
        passes = 3,
        shortLabel = "3x",
        title = "3x Clear",
        hint = "3-pass clarity • 192k MP3",
        outputSampleRate = 24_000,
        mp3BitrateKbps = 192
    ),
    STUDIO_5X(
        id = "5x",
        passes = 5,
        shortLabel = "5x",
        title = "5x Studio",
        hint = "5-pass 48 kHz HD • 320k MP3",
        outputSampleRate = 48_000,
        mp3BitrateKbps = 320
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
    val speedPreset: TtsSpeedPreset = TtsSpeedPreset.NORMAL,
    val speakingStyle: TtsSpeakingStyle = TtsSpeakingStyle.NORMAL,
    val qualityMode: TtsQualityMode = TtsQualityMode.CLEAR_3X,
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
            modelVariantUsed == other.modelVariantUsed &&
            speedPreset == other.speedPreset &&
            speakingStyle == other.speakingStyle &&
            qualityMode == other.qualityMode
    }

    override fun hashCode(): Int {
        var result = createdAtMillis.hashCode()
        result = 31 * result + (savedMp3Uri?.hashCode() ?: 0)
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + speedPreset.hashCode()
        result = 31 * result + speakingStyle.hashCode()
        result = 31 * result + qualityMode.hashCode()
        return result
    }
}

data class TtsUiState(
    val initialized: Boolean = false,
    val manifest: KokoroModelManifest = KokoroModelManifest(),
    val builtInVoiceReady: Boolean = true,
    val builtInVoiceName: String = "Sarah (af_sarah)",
    val inputText: String = "",
    val speedPreset: TtsSpeedPreset = TtsSpeedPreset.NORMAL,
    val speakingStyle: TtsSpeakingStyle = TtsSpeakingStyle.NORMAL,
    val qualityMode: TtsQualityMode = TtsQualityMode.CLEAR_3X,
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
