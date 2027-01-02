package com.example.features.tts

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped session manager for the offline Kokoro-82M TTS tool.
 * Keeps imported model state, synthesized waveform, playback, and MP3 export responsive across tab switches.
 */
object TtsSessionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(TtsUiState())
    val state: StateFlow<TtsUiState> = _state.asStateFlow()

    @Volatile
    private var modelManager: TtsModelManager? = null

    @Volatile
    private var engine: KokoroOnnxEngine? = null

    @Volatile
    private var player: TtsAudioPlayer? = null

    private var activeJob: Job? = null
    private val cancelFlag = AtomicBoolean(false)

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        if (modelManager == null) {
            modelManager = TtsModelManager(appCtx)
        }
        if (engine == null) {
            engine = KokoroOnnxEngine(appCtx)
        }
        if (player == null) {
            player = TtsAudioPlayer { isPlaying, positionMs ->
                _state.update {
                    it.copy(isPlaying = isPlaying, playbackPositionMs = positionMs)
                }
            }
        }
        if (!_state.value.initialized) {
            val mgr = modelManager ?: return
            val manifest = mgr.loadManifest()
            val voiceReady = mgr.isBuiltInVoiceReady()
            _state.update {
                it.copy(
                    initialized = true,
                    manifest = manifest,
                    builtInVoiceReady = voiceReady
                )
            }
        }
    }

    fun updateInputText(text: String) {
        _state.update { it.copy(inputText = text) }
    }

    fun selectSpeedPreset(preset: TtsSpeedPreset) {
        _state.update { it.copy(speedPreset = preset) }
    }

    fun selectSpeakingStyle(style: TtsSpeakingStyle) {
        _state.update { it.copy(speakingStyle = style) }
    }

    fun selectQualityMode(mode: TtsQualityMode) {
        _state.update { it.copy(qualityMode = mode) }
    }

    fun dismissStatusBanner() {
        _state.update { it.copy(statusBanner = null) }
    }

    fun dismissError() {
        _state.update {
            if (it.jobState is TtsJobState.Error) it.copy(jobState = TtsJobState.Idle) else it
        }
    }

    fun selectModelVariant(context: Context, variant: KokoroModelVariant) {
        ensureInitialized(context)
        val mgr = modelManager ?: return
        val updated = mgr.selectActiveVariant(variant)
        _state.update {
            it.copy(
                manifest = updated,
                statusBanner = "Active model: ${variant.displayName}"
            )
        }
    }

    fun removeModelVariant(context: Context, variant: KokoroModelVariant) {
        ensureInitialized(context)
        if (_state.value.isBusy) return
        val mgr = modelManager ?: return
        engine?.release()
        val updated = mgr.removeVariant(variant)
        _state.update {
            it.copy(
                manifest = updated,
                statusBanner = "${variant.shortName} model removed."
            )
        }
    }

    fun importModel(
        context: Context,
        uri: Uri,
        explicitVariant: KokoroModelVariant? = null
    ) {
        ensureInitialized(context)
        val mgr = modelManager ?: return
        if (_state.value.isBusy) return

        cancelFlag.set(false)
        engine?.release()

        _state.update {
            it.copy(
                jobState = TtsJobState.Importing(2, "Starting import…"),
                statusBanner = null
            )
        }

        activeJob = scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                mgr.importFromUri(
                    sourceUri = uri,
                    explicitVariant = explicitVariant,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { pct, msg ->
                        _state.update { st ->
                            st.copy(jobState = TtsJobState.Importing(pct, msg))
                        }
                    }
                )
            }
            if (outcome.success) {
                _state.update {
                    it.copy(
                        manifest = outcome.manifest,
                        jobState = TtsJobState.Idle,
                        statusBanner = outcome.summaryMessage
                    )
                }
            } else {
                _state.update {
                    it.copy(
                        jobState = if (cancelFlag.get()) {
                            TtsJobState.Idle
                        } else {
                            TtsJobState.Error(
                                title = "Import Failed",
                                message = outcome.errorMessage ?: "Could not import model.",
                                details = outcome.errorDetails
                            )
                        }
                    )
                }
            }
        }
    }

    fun generateSpeech(context: Context) {
        ensureInitialized(context)
        val mgr = modelManager ?: return
        val eng = engine ?: return
        val current = _state.value
        if (current.isBusy) return

        val text = current.inputText.trim()
        if (text.isEmpty()) {
            _state.update {
                it.copy(
                    jobState = TtsJobState.Error(
                        title = "Enter Text",
                        message = "Type or paste English text before generating speech."
                    )
                )
            }
            return
        }

        val activePair = mgr.getActiveModelFile(current.manifest)
        if (activePair == null) {
            _state.update {
                it.copy(
                    jobState = TtsJobState.Error(
                        title = "Model Required",
                        message = "Import either model.onnx or model_quantized.onnx first (or both)."
                    )
                )
            }
            return
        }

        val (variant, modelFile) = activePair
        val speedPreset = current.speedPreset
        val speakingStyle = current.speakingStyle
        val qualityMode = current.qualityMode
        player?.stop()
        cancelFlag.set(false)

        _state.update {
            it.copy(
                jobState = TtsJobState.Synthesizing(3, "Starting synthesis…"),
                statusBanner = null,
                isPlaying = false,
                playbackPositionMs = 0L
            )
        }

        activeJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    eng.synthesize(
                        modelFile = modelFile,
                        text = text,
                        speedPreset = speedPreset,
                        speakingStyle = speakingStyle,
                        qualityMode = qualityMode,
                        isCancelled = { cancelFlag.get() },
                        onProgress = { pct, msg ->
                            _state.update { st ->
                                st.copy(jobState = TtsJobState.Synthesizing(pct, msg))
                            }
                        }
                    )
                }
                val generated = GeneratedSpeechAudio(
                    text = text,
                    sampleRate = result.sampleRate,
                    pcmFloat = result.pcmFloat,
                    durationMs = result.durationMs,
                    modelVariantUsed = variant,
                    speedPreset = speedPreset,
                    speakingStyle = speakingStyle,
                    qualityMode = qualityMode
                )
                player?.load(result.pcmFloat, result.sampleRate)
                _state.update {
                    it.copy(
                        generatedAudio = generated,
                        jobState = TtsJobState.Idle,
                        statusBanner = "Ready ${formatDuration(result.durationMs)} • ${speakingStyle.label} • ${speedPreset.label} • ${qualityMode.title}",
                        isPlaying = false,
                        playbackPositionMs = 0L
                    )
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(jobState = TtsJobState.Idle) }
            } catch (_: InterruptedException) {
                _state.update { it.copy(jobState = TtsJobState.Idle, statusBanner = "Generation cancelled.") }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        jobState = TtsJobState.Error(
                            title = "Generation Failed",
                            message = "Could not synthesize speech with ${variant.displayName}.",
                            details = t.message
                        )
                    )
                }
            }
        }
    }

    fun togglePlayPause() {
        player?.togglePlayPause()
    }

    fun stopPlayback() {
        player?.stop()
    }

    fun seekToMs(ms: Long) {
        player?.seekToMs(ms)
    }

    fun saveAsMp3(context: Context) {
        ensureInitialized(context)
        val audio = _state.value.generatedAudio ?: return
        if (_state.value.isBusy) return

        val appCtx = context.applicationContext
        _state.update {
            it.copy(
                jobState = TtsJobState.SavingMp3(5, "Encoding MP3 (${audio.qualityMode.mp3BitrateKbps} kbps)…"),
                statusBanner = null
            )
        }

        activeJob = scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val mp3Bytes = Mp3Encoder.encodeFloatPcmToMp3Bytes(
                        pcmFloat = audio.pcmFloat,
                        sampleRate = audio.sampleRate,
                        bitrateKbps = audio.qualityMode.mp3BitrateKbps,
                        onProgress = { pct ->
                            _state.update { st ->
                                st.copy(jobState = TtsJobState.SavingMp3(pct, "Encoding MP3 ($pct%)…"))
                            }
                        }
                    )
                    _state.update { st ->
                        st.copy(jobState = TtsJobState.SavingMp3(96, "Saving to Music/S5 Editor…"))
                    }
                    Mp3Encoder.saveMp3ToMusic(
                        context = appCtx,
                        mp3Bytes = mp3Bytes,
                        textSnippet = audio.text
                    )
                }
                _state.update { st ->
                    st.copy(
                        generatedAudio = st.generatedAudio?.copy(
                            savedMp3Uri = saved.uri.toString(),
                            savedMp3DisplayName = saved.displayName,
                            savedMp3SizeBytes = saved.sizeBytes
                        ),
                        jobState = TtsJobState.Idle,
                        statusBanner = "Saved MP3: ${saved.displayName} (${formatKbMb(saved.sizeBytes)})"
                    )
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        jobState = TtsJobState.Error(
                            title = "MP3 Save Failed",
                            message = "Could not export MP3 file.",
                            details = t.message
                        )
                    )
                }
            }
        }
    }

    fun cancelActiveJob() {
        cancelFlag.set(true)
        activeJob?.cancel()
        activeJob = null
        _state.update { it.copy(jobState = TtsJobState.Idle) }
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000.0).coerceAtLeast(0.0)
        val mins = (totalSec / 60).toInt()
        val secs = (totalSec % 60).toInt()
        return if (mins > 0) {
            "%d:%02d".format(mins, secs)
        } else {
            "%.1fs".format(totalSec)
        }
    }

    fun formatKbMb(bytes: Long): String {
        if (bytes <= 0L) return "0 KB"
        val kb = bytes / 1024.0
        return if (kb >= 1024.0) {
            String.format(java.util.Locale.US, "%.2f MB", kb / 1024.0)
        } else {
            String.format(java.util.Locale.US, "%.0f KB", kb)
        }
    }
}
