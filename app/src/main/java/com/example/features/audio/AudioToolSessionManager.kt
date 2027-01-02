package com.example.features.audio

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped state holder & coordinator for the Audio tool.
 *
 * Manages:
 * - User-imported HTDemucs & DPDFNet models (ZIP or single-file)
 * - Selected Gallery Video or Device Music input
 * - Live MediaStore Music sync (`DATE_ADDED DESC` + `ContentObserver`)
 * - Single active background job guard (`AtomicBoolean`)
 * - Inline `MediaPlayer` preview for generated `.wav` results
 * - Direct uncompressed `.wav` export to Android Music/Gallery
 */
object AudioToolSessionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(AudioToolSessionState())
    val state: StateFlow<AudioToolSessionState> = _state.asStateFlow()

    private val isInitialized = AtomicBoolean(false)
    private val isJobRunning = AtomicBoolean(false)

    @Volatile
    private var modelManager: AudioToolModelManager? = null

    @Volatile
    private var musicRepository: DeviceMusicRepository? = null

    @Volatile
    private var previewPlayer: MediaPlayer? = null

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        if (isInitialized.compareAndSet(false, true)) {
            val mm = AudioToolModelManager(appCtx)
            val mr = DeviceMusicRepository(appCtx)
            modelManager = mm
            musicRepository = mr

            val manifest = mm.loadManifest()
            val results = mm.loadResults()
            val hasPerm = mr.hasAudioPermission()
            _state.update {
                it.copy(
                    manifest = manifest,
                    results = results,
                    hasMusicPermission = hasPerm
                )
            }
            if (hasPerm) {
                startMusicAutoSync()
                refreshMusicList(appCtx)
            }
        } else {
            refreshPermissionAndMusic(appCtx)
        }
    }

    fun getModelManager(context: Context): AudioToolModelManager {
        ensureInitialized(context)
        return modelManager ?: AudioToolModelManager(context.applicationContext).also { modelManager = it }
    }

    fun refreshPermissionAndMusic(context: Context) {
        val repo = musicRepository ?: DeviceMusicRepository(context.applicationContext).also { musicRepository = it }
        val granted = repo.hasAudioPermission()
        _state.update { it.copy(hasMusicPermission = granted) }
        if (granted) {
            startMusicAutoSync()
            refreshMusicList(context.applicationContext)
        }
    }

    private fun startMusicAutoSync() {
        val repo = musicRepository ?: return
        repo.startAutoSync {
            scope.launch {
                val list = repo.queryAllMusicNewestFirst()
                _state.update { it.copy(musicList = list) }
            }
        }
    }

    fun refreshMusicList(context: Context) {
        val repo = musicRepository ?: DeviceMusicRepository(context.applicationContext).also { musicRepository = it }
        val granted = repo.hasAudioPermission()
        if (!granted) {
            _state.update { it.copy(hasMusicPermission = false) }
            return
        }
        startMusicAutoSync()
        scope.launch {
            val list = repo.queryAllMusicNewestFirst()
            _state.update { it.copy(hasMusicPermission = true, musicList = list) }
        }
    }

    fun selectVideo(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        runCatching {
            appCtx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val name = resolveDisplayName(appCtx, uri) ?: "Selected Video"
        _state.update {
            it.copy(
                selectedInput = AudioSelectedInput(
                    sourceType = AudioInputSourceType.VIDEO,
                    uriString = uri.toString(),
                    displayName = name,
                    subtitle = "Gallery Video • Audio will be extracted",
                    durationMs = 0L
                ),
                jobState = if (it.jobState is AudioJobState.Error) AudioJobState.Idle else it.jobState,
                statusBanner = null
            )
        }
    }

    fun selectMusic(item: DeviceMusicItem) {
        val dur = if (item.durationMs > 0L) AudioToolModelManager.formatDuration(item.durationMs) else ""
        val subtitle = if (dur.isNotEmpty()) "${item.artist} • $dur" else item.artist
        _state.update {
            it.copy(
                selectedInput = AudioSelectedInput(
                    sourceType = AudioInputSourceType.MUSIC,
                    uriString = item.contentUriString,
                    displayName = item.title,
                    subtitle = subtitle,
                    durationMs = item.durationMs
                ),
                jobState = if (it.jobState is AudioJobState.Error) AudioJobState.Idle else it.jobState,
                statusBanner = null
            )
        }
    }

    fun importModel(context: Context, uri: Uri) {
        if (!isJobRunning.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val mm = getModelManager(appCtx)
        scope.launch {
            try {
                _state.update {
                    it.copy(
                        jobState = AudioJobState.Importing(5, "Starting model import…"),
                        statusBanner = null
                    )
                }
                val outcome = mm.importFromUri(uri) { pct, stage ->
                    _state.update { st ->
                        st.copy(jobState = AudioJobState.Importing(pct, stage))
                    }
                }
                _state.update {
                    it.copy(
                        manifest = outcome.manifest,
                        jobState = AudioJobState.Idle,
                        statusBanner = outcome.summaryMessage
                    )
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        jobState = AudioJobState.Error(
                            title = "Model Import Failed",
                            message = t.message ?: "Unable to import the selected file."
                        )
                    )
                }
            } finally {
                isJobRunning.set(false)
            }
        }
    }

    fun startGenerate(context: Context, taskType: AudioTaskType) {
        val current = _state.value
        val input = current.selectedInput ?: return
        val requiredReady = when (taskType) {
            AudioTaskType.SEPARATION -> current.manifest.separation.isReady
            AudioTaskType.NOISE_REMOVE -> current.manifest.noiseRemover.isReady
            AudioTaskType.ENHANCE_SPEECH -> true // Built-in DeepFilterNet3 INT8 assets
            AudioTaskType.MOSSFORMER_SE -> current.manifest.mossformerSe.isReady
        }
        if (!requiredReady) return
        if (!isJobRunning.compareAndSet(false, true)) return

        val jobId = "aud_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val stageLabel = when (taskType) {
            AudioTaskType.SEPARATION -> "Preparing Audio Separation…"
            AudioTaskType.NOISE_REMOVE -> "Preparing Noise Removal…"
            AudioTaskType.ENHANCE_SPEECH -> "Preparing Speech Enhancement…"
            AudioTaskType.MOSSFORMER_SE -> "Preparing MossFormer2 SE 48K…"
        }
        _state.update {
            it.copy(
                jobState = AudioJobState.Processing(
                    jobId = jobId,
                    taskType = taskType,
                    progressPercent = 2,
                    stage = stageLabel,
                    sourceLabel = input.displayName
                ),
                statusBanner = null
            )
        }

        val intent = Intent(context.applicationContext, AudioToolForegroundService::class.java).apply {
            action = AudioToolForegroundService.ACTION_START_JOB
            putExtra(AudioToolForegroundService.EXTRA_JOB_ID, jobId)
            putExtra(AudioToolForegroundService.EXTRA_TASK_TYPE, taskType.name)
            putExtra(AudioToolForegroundService.EXTRA_INPUT_URI, input.uriString)
            putExtra(AudioToolForegroundService.EXTRA_SOURCE_LABEL, input.displayName)
        }
        runCatching {
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }.onFailure { err ->
            isJobRunning.set(false)
            _state.update {
                it.copy(
                    jobState = AudioJobState.Error(
                        title = "Background Service Error",
                        message = err.message ?: "Could not start audio processing."
                    )
                )
            }
        }
    }

    fun updateProcessingProgress(
        jobId: String,
        taskType: AudioTaskType,
        percent: Int,
        stage: String,
        sourceLabel: String,
        currentPssMb: Float = 0f,
        peakPssMb: Float = 0f
    ) {
        _state.update {
            it.copy(
                jobState = AudioJobState.Processing(
                    jobId = jobId,
                    taskType = taskType,
                    progressPercent = percent.coerceIn(0, 100),
                    stage = stage,
                    sourceLabel = sourceLabel,
                    currentPssMb = currentPssMb,
                    peakPssMb = peakPssMb
                )
            )
        }
    }

    fun completeJob(context: Context, newItems: List<AudioOutputItem>, banner: String) {
        val mm = getModelManager(context)
        val merged = newItems + _state.value.results
        mm.saveResults(merged)
        isJobRunning.set(false)
        _state.update {
            it.copy(
                results = merged,
                jobState = AudioJobState.Idle,
                statusBanner = banner
            )
        }
    }

    fun failJob(title: String, message: String) {
        isJobRunning.set(false)
        _state.update {
            it.copy(
                jobState = AudioJobState.Error(title, message)
            )
        }
    }

    fun togglePlayResult(item: AudioOutputItem) {
        val currentPlaying = _state.value.activePlayingId
        if (currentPlaying == item.id) {
            stopPreviewPlayback()
            return
        }
        stopPreviewPlayback()
        val file = File(item.wavFilePath)
        if (!file.exists()) return
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    stopPreviewPlayback()
                }
                setOnErrorListener { _, _, _ ->
                    stopPreviewPlayback()
                    true
                }
                prepare()
                start()
            }
            previewPlayer = mp
            _state.update { it.copy(activePlayingId = item.id) }
        }
    }

    fun stopPreviewPlayback() {
        val mp = previewPlayer
        previewPlayer = null
        if (mp != null) {
            runCatching { mp.stop() }
            runCatching { mp.release() }
        }
        _state.update { it.copy(activePlayingId = null) }
    }

    fun exportResultDirect(context: Context, itemId: String) {
        val appCtx = context.applicationContext
        val mm = getModelManager(appCtx)
        val item = _state.value.results.firstOrNull { it.id == itemId } ?: return
        scope.launch {
            runCatching {
                val base = item.sourceLabel.substringBeforeLast('.').take(28).ifBlank { "S5_Audio" }
                val fileName = "${base}_${item.stemLabel}_${item.sampleRate}Hz.wav"
                val uri = WavExportUtils.exportWavDirectToMediaStore(
                    context = appCtx,
                    wavFile = File(item.wavFilePath),
                    displayName = fileName
                )
                val updated = _state.value.results.map {
                    if (it.id == itemId) it.copy(exportedToGallery = true, exportedUriString = uri.toString())
                    else it
                }
                mm.saveResults(updated)
                _state.update {
                    it.copy(
                        results = updated,
                        statusBanner = "Exported directly as WAV to ${AudioToolSpec.EXPORT_RELATIVE_PATH}"
                    )
                }
                refreshMusicList(appCtx)
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        jobState = AudioJobState.Error(
                            title = "Export Failed",
                            message = err.message ?: "Could not save WAV to Music/Gallery."
                        )
                    )
                }
            }
        }
    }

    fun dismissStatusBanner() {
        _state.update { it.copy(statusBanner = null) }
    }

    fun dismissError() {
        _state.update {
            if (it.jobState is AudioJobState.Error) it.copy(jobState = AudioJobState.Idle) else it
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }
}
