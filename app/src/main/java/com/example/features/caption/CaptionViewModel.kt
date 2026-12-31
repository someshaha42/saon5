package com.example.features.caption

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class CaptionViewModel(application: Application) : AndroidViewModel(application) {
    private val modelManager = WhisperModelManager(application.applicationContext)
    private val engine = WhisperCaptionEngine(application.applicationContext, modelManager)

    private val _uiState = MutableStateFlow(
        CaptionUiState(
            engineAvailable = WhisperNativeBridge.isLibraryLoaded,
            engineInfo = engine.getEngineInfo(),
            engineLoadError = WhisperNativeBridge.loadError
        )
    )
    val uiState: StateFlow<CaptionUiState> = _uiState.asStateFlow()

    private var importJob: Job? = null
    private var captionJob: Job? = null
    private val cancelImportFlag = AtomicBoolean(false)

    init {
        refreshModelState()
    }

    fun refreshModelState() {
        if (_uiState.value.isImportingModel || _uiState.value.isProcessing) return
        viewModelScope.launch {
            _uiState.update { it.copy(modelState = CaptionModelState.Checking) }
            val state = withContext(Dispatchers.IO) { modelManager.loadPersistedState() }
            _uiState.update { it.copy(modelState = state) }
        }
    }

    fun importOrReplaceModel(uri: Uri) {
        if (_uiState.value.isProcessing) {
            _uiState.update {
                it.copy(statusMessage = "Cancel the active caption job before replacing the model.")
            }
            return
        }
        if (_uiState.value.isImportingModel) return

        cancelImportFlag.set(false)
        val previousModelState = _uiState.value.modelState

        importJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    modelState = CaptionModelState.Importing(1, "Preparing model import…"),
                    statusMessage = null
                )
            }

            val result = withContext(Dispatchers.IO) {
                modelManager.importModel(
                    sourceUri = uri,
                    isCancelled = { cancelImportFlag.get() },
                    onProgress = { pct, stage ->
                        _uiState.update { current ->
                            if (current.isImportingModel) {
                                current.copy(modelState = CaptionModelState.Importing(pct, stage))
                            } else {
                                current
                            }
                        }
                    }
                )
            }

            if (result is CaptionModelState.Ready) {
                // Free any previously cached context so the newly validated file is loaded cleanly
                withContext(Dispatchers.IO) { engine.releaseModel() }
                _uiState.update {
                    it.copy(
                        modelState = result,
                        statusMessage = "Multilingual Whisper Small model verified and stored offline."
                    )
                }
            } else if (result is CaptionModelState.Error && previousModelState is CaptionModelState.Ready) {
                // Preserve existing valid model when a replacement import fails validation
                _uiState.update {
                    it.copy(
                        modelState = previousModelState,
                        statusMessage = "Replacement rejected: ${result.message}" +
                            (result.details?.let { d -> " ($d)" } ?: "")
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        modelState = result,
                        statusMessage = null
                    )
                }
            }
        }
    }

    fun cancelModelImport() {
        cancelImportFlag.set(true)
    }

    fun selectAudio(uri: Uri) {
        if (_uiState.value.isProcessing) {
            _uiState.update {
                it.copy(statusMessage = "Wait for or cancel the current job before switching audio.")
            }
            return
        }
        viewModelScope.launch {
            val (name, size) = withContext(Dispatchers.IO) {
                modelManager.queryDisplayNameAndSize(uri)
            }
            _uiState.update {
                it.copy(
                    selectedAudioUri = uri,
                    selectedAudioName = name.ifBlank { "Selected audio" },
                    selectedAudioSizeBytes = size.coerceAtLeast(0L),
                    processingState = CaptionProcessingState.Idle,
                    statusMessage = null
                )
            }
        }
    }

    fun startCaptioning() {
        val current = _uiState.value
        val modelReady = current.modelState as? CaptionModelState.Ready ?: return
        val audioUri = current.selectedAudioUri ?: return
        val audioName = current.selectedAudioName ?: "audio"
        if (current.isProcessing || current.isImportingModel) return

        captionJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    processingState = CaptionProcessingState.Running(
                        progress = 1,
                        stage = "Preparing offline pipeline…",
                        audioFileName = audioName
                    ),
                    statusMessage = null
                )
            }

            val outcome = withContext(Dispatchers.IO) {
                engine.processAudio(
                    audioUri = audioUri,
                    audioFileName = audioName,
                    modelPath = modelReady.filePath,
                    onProgress = { pct, stage ->
                        _uiState.update { st ->
                            if (st.isProcessing) {
                                st.copy(
                                    processingState = CaptionProcessingState.Running(
                                        progress = pct,
                                        stage = stage,
                                        audioFileName = audioName
                                    )
                                )
                            } else {
                                st
                            }
                        }
                    }
                )
            }

            _uiState.update { st ->
                when (outcome) {
                    is WhisperCaptionEngine.EngineOutcome.Success -> st.copy(
                        processingState = CaptionProcessingState.Success(outcome.result),
                        statusMessage = if (outcome.result.segments.isEmpty()) {
                            "No speech detected in this audio file."
                        } else {
                            null
                        }
                    )
                    is WhisperCaptionEngine.EngineOutcome.Cancelled -> st.copy(
                        processingState = CaptionProcessingState.Cancelled(outcome.message),
                        statusMessage = null
                    )
                    is WhisperCaptionEngine.EngineOutcome.Error -> st.copy(
                        processingState = CaptionProcessingState.Error(outcome.message),
                        statusMessage = null
                    )
                }
            }
        }
    }

    fun cancelCaptioning() {
        engine.requestCancel()
        _uiState.update { st ->
            val running = st.processingState as? CaptionProcessingState.Running ?: return@update st
            st.copy(
                processingState = running.copy(stage = "Cancelling…")
            )
        }
    }

    fun saveSrtToUri(destinationUri: Uri) {
        val result = (_uiState.value.processingState as? CaptionProcessingState.Success)?.result ?: return
        if (result.srtContent.isBlank()) {
            _uiState.update { it.copy(statusMessage = "No subtitle cues to export.") }
            return
        }
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openOutputStream(destinationUri)?.use { out ->
                        out.write(result.srtContent.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: throw IOException("Could not open destination file for writing.")
                }
            }
            _uiState.update {
                it.copy(
                    statusMessage = saved.fold(
                        onSuccess = { "SRT subtitle file saved." },
                        onFailure = { err -> "Failed to save SRT: ${err.message}" }
                    )
                )
            }
        }
    }

    fun copySrtToClipboard() {
        val result = (_uiState.value.processingState as? CaptionProcessingState.Success)?.result ?: return
        if (result.srtContent.isBlank()) return
        val clipboard = getApplication<Application>()
            .getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("English SRT Captions", result.srtContent))
        _uiState.update { it.copy(statusMessage = "SRT copied to clipboard.") }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    override fun onCleared() {
        cancelImportFlag.set(true)
        engine.requestCancel()
        importJob?.cancel()
        captionJob?.cancel()
        engine.releaseModel()
        super.onCleared()
    }
}
