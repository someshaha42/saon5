package com.example.features.caption

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.export.ExportState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class CaptionViewModel(application: Application) : AndroidViewModel(application) {
    private val modelManager = WhisperOnnxModelManager(application.applicationContext)
    private val fontManager = CaptionFontManager(application.applicationContext)
    private val engine = WhisperOnnxEngine(application.applicationContext)
    private val parakeetEngine = ParakeetOnnxEngine(application.applicationContext)

    private val _uiState = MutableStateFlow(
        CaptionUiState(
            processingState = CaptionProcessingState.Success(
                CaptionTimingEngine.createSampleJobResult()
            ),
            engineInfo = parakeetEngine.getEngineInfo()
        )
    )
    val uiState: StateFlow<CaptionUiState> = _uiState.asStateFlow()

    private val styleJson = Json { ignoreUnknownKeys = true }
    private val styleSettingsFile: File
        get() = File(
            File(getApplication<Application>().filesDir, WhisperOnnxSpec.MODEL_DIR_NAME),
            WhisperOnnxSpec.STYLE_SETTINGS_FILE_NAME
        )
    private val legacyStyleSettingsFile: File
        get() = File(
            File(getApplication<Application>().filesDir, WhisperOnnxSpec.FONTS_PARENT_DIR_NAME),
            WhisperOnnxSpec.STYLE_SETTINGS_FILE_NAME
        )

    private var importJob: Job? = null
    private var captionJob: Job? = null
    private var styleSaveJob: Job? = null
    private var videoExportJob: Job? = null
    private val cancelImportFlag = AtomicBoolean(false)

    init {
        refreshModelState()
        loadStyleSettings()
        loadImportedFonts()
    }

    private fun loadImportedFonts() {
        viewModelScope.launch {
            val fonts = withContext(Dispatchers.IO) { fontManager.loadFonts() }
            _uiState.update { st ->
                val validSelectedId = st.styleSettings.selectedFontId?.takeIf { id ->
                    fonts.any { it.id == id }
                }
                st.copy(
                    importedFonts = fonts,
                    styleSettings = if (validSelectedId != st.styleSettings.selectedFontId) {
                        st.styleSettings.copy(selectedFontId = validSelectedId)
                    } else {
                        st.styleSettings
                    }
                )
            }
        }
    }

    fun importFont(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { fontManager.importFont(uri) }
            result.fold(
                onSuccess = { imported ->
                    val updatedList = withContext(Dispatchers.IO) { fontManager.loadFonts() }
                    val updatedStyle = _uiState.value.styleSettings.copy(selectedFontId = imported.id)
                    _uiState.update {
                        it.copy(
                            importedFonts = updatedList,
                            styleSettings = updatedStyle,
                            statusMessage = "Font imported: ${imported.displayName}"
                        )
                    }
                    persistStyleSettings(updatedStyle)
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(statusMessage = err.message ?: "Could not import font file.")
                    }
                }
            )
        }
    }

    fun selectFont(fontId: String?) {
        val updated = _uiState.value.styleSettings.copy(selectedFontId = fontId)
        _uiState.update { it.copy(styleSettings = updated) }
        persistStyleSettings(updated)
    }

    fun deleteFont(fontId: String) {
        viewModelScope.launch {
            val remaining = withContext(Dispatchers.IO) { fontManager.deleteFont(fontId) }
            val currentStyle = _uiState.value.styleSettings
            val updatedStyle = if (currentStyle.selectedFontId == fontId) {
                currentStyle.copy(selectedFontId = null)
            } else {
                currentStyle
            }
            _uiState.update {
                it.copy(
                    importedFonts = remaining,
                    styleSettings = updatedStyle
                )
            }
            if (updatedStyle != currentStyle) {
                persistStyleSettings(updatedStyle)
            }
        }
    }

    private fun loadStyleSettings() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val file = when {
                        styleSettingsFile.isFile -> styleSettingsFile
                        legacyStyleSettingsFile.isFile -> legacyStyleSettingsFile
                        else -> null
                    }
                    file?.let {
                        styleJson.decodeFromString<CaptionStyleSettings>(it.readText(Charsets.UTF_8))
                    }
                }.getOrNull()
            }
            if (loaded != null) {
                _uiState.update { it.copy(styleSettings = loaded) }
            }
        }
    }

    private fun persistStyleSettings(settings: CaptionStyleSettings) {
        styleSaveJob?.cancel()
        styleSaveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(200L)
            runCatching {
                val targetFile = styleSettingsFile
                targetFile.parentFile?.mkdirs()
                val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
                tmpFile.writeText(
                    styleJson.encodeToString(CaptionStyleSettings.serializer(), settings),
                    Charsets.UTF_8
                )
                if (!tmpFile.renameTo(targetFile)) {
                    targetFile.writeText(tmpFile.readText(Charsets.UTF_8), Charsets.UTF_8)
                    tmpFile.delete()
                }
            }
        }
    }

    fun updateStyleSettings(transform: (CaptionStyleSettings) -> CaptionStyleSettings) {
        val updated = transform(_uiState.value.styleSettings)
        _uiState.update { it.copy(styleSettings = updated) }
        persistStyleSettings(updated)
    }

    fun refreshModelState() {
        if (_uiState.value.isImportingModel || _uiState.value.isProcessing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isCheckingModels = true) }
            val (manifest, savedLang) = withContext(Dispatchers.IO) {
                modelManager.loadManifest() to modelManager.loadSelectedLanguage()
            }
            _uiState.update {
                it.copy(
                    manifest = manifest,
                    selectedLanguage = savedLang,
                    isCheckingModels = false,
                    engineInfo = engineInfoFor(savedLang)
                )
            }
        }
    }

    fun selectLanguage(language: CaptionLanguage) {
        if (_uiState.value.selectedLanguage == language) return
        _uiState.update {
            it.copy(
                selectedLanguage = language,
                engineInfo = engineInfoFor(language)
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            modelManager.saveSelectedLanguage(language)
        }
    }

    private fun engineInfoFor(language: CaptionLanguage): String {
        return when (language) {
            CaptionLanguage.ENGLISH -> parakeetEngine.getEngineInfo()
            CaptionLanguage.HINDI -> engine.getEngineInfo()
        }
    }

    /**
     * Keeps Caption bound directly to the currently selected editor timeline layer.
     * Clears stale caption results if the user switched to a different layer.
     */
    fun bindLayerTarget(target: CaptionLayerTarget) {
        _uiState.update { current ->
            if (current.layerTarget == target) return@update current
            val newLayerId = (target as? CaptionLayerTarget.Ready)?.layerId
            val existingResult = (current.processingState as? CaptionProcessingState.Success)?.result
            val shouldResetToSample = !current.isProcessing &&
                existingResult != null &&
                !existingResult.isSample &&
                existingResult.layerId != newLayerId
            current.copy(
                layerTarget = target,
                processingState = if (shouldResetToSample) {
                    CaptionProcessingState.Success(CaptionTimingEngine.createSampleJobResult())
                } else {
                    current.processingState
                }
            )
        }
    }

    fun importModelsUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (_uiState.value.isProcessing) {
            _uiState.update {
                it.copy(statusMessage = "Cancel the active caption job before importing models.")
            }
            return
        }
        if (_uiState.value.isImportingModel) return

        val preferredLang = _uiState.value.selectedLanguage
        cancelImportFlag.set(false)
        importJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    importState = WhisperImportState.Importing(1, "Opening selected files…"),
                    statusMessage = null
                )
            }

            val outcome = withContext(Dispatchers.IO) {
                modelManager.importFromUris(
                    uris = uris,
                    preferredLanguage = preferredLang,
                    isCancelled = { cancelImportFlag.get() },
                    onProgress = { pct, stage ->
                        _uiState.update { current ->
                            if (current.isImportingModel) {
                                current.copy(importState = WhisperImportState.Importing(pct, stage))
                            } else {
                                current
                            }
                        }
                    }
                )
            }

            if (outcome.success) {
                withContext(Dispatchers.IO) {
                    engine.releaseModel()
                    parakeetEngine.releaseModel()
                }
                _uiState.update {
                    it.copy(
                        manifest = outcome.manifest,
                        importState = WhisperImportState.Idle,
                        statusMessage = outcome.summaryMessage
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        manifest = outcome.manifest,
                        importState = WhisperImportState.Error(
                            message = outcome.errorMessage ?: "Model import failed.",
                            details = outcome.errorDetails
                        ),
                        statusMessage = null
                    )
                }
            }
        }
    }

    fun importSingleModel(uri: Uri, language: CaptionLanguage, part: WhisperOnnxPart) {
        if (_uiState.value.isProcessing) {
            _uiState.update {
                it.copy(statusMessage = "Cancel the active caption job before replacing a model.")
            }
            return
        }
        if (_uiState.value.isImportingModel) return

        cancelImportFlag.set(false)
        importJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    importState = WhisperImportState.Importing(1, "Preparing ${language.displayName} ${part.label}…"),
                    statusMessage = null
                )
            }

            val outcome = withContext(Dispatchers.IO) {
                modelManager.importSingleModel(
                    sourceUri = uri,
                    language = language,
                    part = part,
                    isCancelled = { cancelImportFlag.get() },
                    onProgress = { pct, stage ->
                        _uiState.update { current ->
                            if (current.isImportingModel) {
                                current.copy(importState = WhisperImportState.Importing(pct, stage))
                            } else {
                                current
                            }
                        }
                    }
                )
            }

            if (outcome.success) {
                withContext(Dispatchers.IO) {
                    engine.releaseModel()
                    parakeetEngine.releaseModel()
                }
                _uiState.update {
                    it.copy(
                        manifest = outcome.manifest,
                        importState = WhisperImportState.Idle,
                        statusMessage = outcome.summaryMessage
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        manifest = outcome.manifest,
                        importState = WhisperImportState.Error(
                            message = outcome.errorMessage ?: "Import failed.",
                            details = outcome.errorDetails
                        ),
                        statusMessage = null
                    )
                }
            }
        }
    }

    fun cancelModelImport() {
        cancelImportFlag.set(true)
    }

    fun dismissImportError() {
        if (_uiState.value.importState is WhisperImportState.Error) {
            _uiState.update { it.copy(importState = WhisperImportState.Idle) }
        }
    }

    fun startCaptioning() {
        val current = _uiState.value
        val language = current.selectedLanguage
        val readyTarget = current.layerTarget as? CaptionLayerTarget.Ready ?: return
        if (!current.manifest.isLanguageReady(language)) {
            val missing = current.manifest.missingParts(language).joinToString(", ") { it.label }
            _uiState.update {
                it.copy(
                    statusMessage = "Please import ${language.displayName} model files first ($missing)."
                )
            }
            return
        }
        if (current.isProcessing || current.isImportingModel) return

        captionJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    processingState = CaptionProcessingState.Running(
                        progress = 1,
                        stage = if (language == CaptionLanguage.ENGLISH) {
                            "Preparing Parakeet TDT 0.6B v2 INT8 pipeline…"
                        } else {
                            "Preparing ${language.displayName} ONNX pipeline…"
                        },
                        sourceName = readyTarget.layerName
                    ),
                    statusMessage = null
                )
            }

            val onProgressCallback: (Int, String) -> Unit = { pct, stage ->
                _uiState.update { st ->
                    if (st.isProcessing) {
                        st.copy(
                            processingState = CaptionProcessingState.Running(
                                progress = pct,
                                stage = stage,
                                sourceName = readyTarget.layerName
                            )
                        )
                    } else {
                        st
                    }
                }
            }

            val outcome = withContext(Dispatchers.IO) {
                if (language == CaptionLanguage.ENGLISH) {
                    engine.releaseModel()
                    val encFile = modelManager.getSlotFile(current.manifest, CaptionLanguage.ENGLISH, WhisperOnnxPart.ENCODER)
                    val wtsFile = modelManager.getSlotFile(current.manifest, CaptionLanguage.ENGLISH, WhisperOnnxPart.ENCODER_WEIGHTS)
                    val decFile = modelManager.getSlotFile(current.manifest, CaptionLanguage.ENGLISH, WhisperOnnxPart.DECODER)
                    val joinFile = modelManager.getSlotFile(current.manifest, CaptionLanguage.ENGLISH, WhisperOnnxPart.JOINER)
                    val tokFile = modelManager.getSlotFile(current.manifest, CaptionLanguage.ENGLISH, WhisperOnnxPart.TOKENS)
                    val ortCfg = modelManager.getParakeetOrtConfigFile()

                    if (encFile == null || decFile == null || joinFile == null || tokFile == null) {
                        WhisperOnnxEngine.EngineOutcome.Error(
                            "English Parakeet TDT model files are incomplete. Please import them again."
                        )
                    } else {
                        parakeetEngine.processLayerAudio(
                            layerId = readyTarget.layerId,
                            mediaUri = readyTarget.mediaUri,
                            sourceName = readyTarget.layerName,
                            encoderFile = encFile,
                            encoderWeightsFile = wtsFile,
                            decoderFile = decFile,
                            joinerFile = joinFile,
                            tokensFile = tokFile,
                            ortConfigFile = ortCfg,
                            onProgress = onProgressCallback
                        )
                    }
                } else {
                    parakeetEngine.releaseModel()
                    val encoderFile = modelManager.getSlotFile(current.manifest, language, WhisperOnnxPart.ENCODER)
                    val decoderFile = modelManager.getSlotFile(current.manifest, language, WhisperOnnxPart.DECODER)
                    if (encoderFile == null || decoderFile == null) {
                        WhisperOnnxEngine.EngineOutcome.Error(
                            "${language.displayName} Encoder & Decoder model files are required."
                        )
                    } else {
                        engine.processLayerAudio(
                            layerId = readyTarget.layerId,
                            mediaUri = readyTarget.mediaUri,
                            sourceName = readyTarget.layerName,
                            language = language,
                            encoderFile = encoderFile,
                            decoderFile = decoderFile,
                            onProgress = onProgressCallback
                        )
                    }
                }
            }

            _uiState.update { st ->
                when (outcome) {
                    is WhisperOnnxEngine.EngineOutcome.Success -> st.copy(
                        processingState = CaptionProcessingState.Success(outcome.result),
                        statusMessage = if (outcome.result.segments.isEmpty()) {
                            "No speech detected in this layer."
                        } else {
                            null
                        }
                    )
                    is WhisperOnnxEngine.EngineOutcome.Cancelled -> st.copy(
                        processingState = CaptionProcessingState.Cancelled(outcome.message),
                        statusMessage = null
                    )
                    is WhisperOnnxEngine.EngineOutcome.Error -> st.copy(
                        processingState = CaptionProcessingState.Error(outcome.message),
                        statusMessage = null
                    )
                }
            }
        }
    }

    fun cancelCaptioning() {
        engine.requestCancel()
        parakeetEngine.requestCancel()
        _uiState.update { st ->
            val running = st.processingState as? CaptionProcessingState.Running ?: return@update st
            st.copy(
                processingState = running.copy(stage = "Cancelling…")
            )
        }
    }

    fun saveSrtToUri(destinationUri: Uri) {
        val state = _uiState.value
        val result = (state.processingState as? CaptionProcessingState.Success)?.result ?: return
        val srtOutput = SrtFormatter.formatSrt(result.segments)
        if (srtOutput.isBlank()) {
            _uiState.update { it.copy(statusMessage = "No subtitle cues to export.") }
            return
        }
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openOutputStream(destinationUri)?.use { out ->
                        out.write(srtOutput.toByteArray(Charsets.UTF_8))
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
        val state = _uiState.value
        val result = (state.processingState as? CaptionProcessingState.Success)?.result ?: return
        val srtOutput = SrtFormatter.formatSrt(result.segments)
        if (srtOutput.isBlank()) return
        val clipboard = getApplication<Application>()
            .getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("SRT Captions", srtOutput))
        _uiState.update { it.copy(statusMessage = "SRT copied to clipboard.") }
    }

    fun updateSegmentText(segmentIndex: Int, newText: String) {
        val cleaned = newText.replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty()) return
        _uiState.update { st ->
            val success = st.processingState as? CaptionProcessingState.Success ?: return@update st
            val updatedRaw = success.result.segments.map { seg ->
                if (seg.index == segmentIndex) {
                    seg.copy(text = cleaned, wordTimings = emptyList())
                } else {
                    seg
                }
            }
            val normalized = SrtFormatter.normalizeSegments(updatedRaw)
            val updatedSrt = SrtFormatter.formatSrt(normalized)
            st.copy(
                processingState = CaptionProcessingState.Success(
                    success.result.copy(
                        segments = normalized,
                        srtContent = updatedSrt
                    )
                )
            )
        }
    }

    fun updatePreviewStageMetrics(metrics: CaptionPreviewStageMetrics) {
        if (metrics.widthPx <= 0 || metrics.heightPx <= 0) return
        _uiState.update { cur ->
            if (cur.previewStageMetrics == metrics) cur
            else cur.copy(previewStageMetrics = metrics)
        }
    }

    fun startCaptionVideoExport() {
        val state = _uiState.value
        val result = (state.processingState as? CaptionProcessingState.Success)?.result ?: return
        if (state.videoExportState is ExportState.Running) return

        videoExportJob?.cancel()
        videoExportJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    videoExportState = ExportState.Running(
                        progress = 0.01f,
                        stage = "Preparing export…",
                        audioEncoderUsed = "None"
                    )
                )
            }
            val selectedFont = state.styleSettings.selectedFontId?.let { id ->
                state.importedFonts.firstOrNull { it.id == id }
            }
            val finalState = try {
                CaptionVideoExportEngine.exportToGallery(
                    context = getApplication<Application>().applicationContext,
                    segments = result.segments,
                    isSample = result.isSample,
                    styleSettings = state.styleSettings,
                    selectedFont = selectedFont,
                    previewMetrics = state.previewStageMetrics,
                    sourceName = result.sourceName,
                    onProgress = { running ->
                        _uiState.update { cur -> cur.copy(videoExportState = running) }
                    }
                )
            } catch (_: CancellationException) {
                ExportState.Idle
            } catch (t: Throwable) {
                ExportState.Error(t.message ?: "Caption video export failed.")
            }
            _uiState.update { it.copy(videoExportState = finalState) }
        }
    }

    fun cancelCaptionVideoExport() {
        videoExportJob?.cancel()
        videoExportJob = null
        _uiState.update { it.copy(videoExportState = ExportState.Idle) }
    }

    fun resetCaptionVideoExportState() {
        if (_uiState.value.videoExportState is ExportState.Running) return
        _uiState.update { it.copy(videoExportState = ExportState.Idle) }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    override fun onCleared() {
        cancelImportFlag.set(true)
        engine.requestCancel()
        parakeetEngine.requestCancel()
        importJob?.cancel()
        captionJob?.cancel()
        videoExportJob?.cancel()
        engine.releaseModel()
        parakeetEngine.releaseModel()
        super.onCleared()
    }
}
