package com.example.features.remover

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped state & single-job coordinator for the Remover tool.
 *
 * Ensures:
 * - State, progress, active job, and generated results survive Back navigation
 *   and Activity recreation.
 * - Strictly ONE active inference/import job at a time (duplicate Start Generate
 *   presses during an active job are ignored safely).
 * - After completion, the user can immediately re-generate the same photo or frame.
 */
object RemoverSessionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobGuard = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)

    private val _state = MutableStateFlow(RemoverSessionState())
    val state: StateFlow<RemoverSessionState> = _state.asStateFlow()

    @Volatile
    private var modelManager: RemoverModelManager? = null

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        if (modelManager == null) {
            modelManager = RemoverModelManager(appCtx)
        }
        if (initialized.compareAndSet(false, true)) {
            val mgr = modelManager!!
            val hasAsset = mgr.hasBuiltInU2NetPAsset()
            if (hasAsset) {
                _state.update { it.copy(isBuiltInReady = true) }
            }
            scope.launch {
                val manifest = mgr.loadManifest()
                val results = mgr.loadResults()
                val notices = mgr.readThirdPartyNotices()
                val builtInFile = if (hasAsset) mgr.ensureBuiltInU2NetPExtracted() else null
                _state.update {
                    it.copy(
                        manifest = manifest,
                        results = results,
                        noticesText = notices,
                        isBuiltInReady = builtInFile != null
                    )
                }
            }
        }
    }

    fun importZipArchive(context: Context, zipUri: Uri) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        if (!activeJobGuard.compareAndSet(false, true)) {
            _state.update { it.copy(statusBanner = "Another task is already running.") }
            return
        }

        val mgr = modelManager!!
        _state.update {
            it.copy(
                jobState = RemoverJobState.Importing(progressPercent = 2, stage = "Opening ZIP archive…"),
                statusBanner = null
            )
        }

        scope.launch {
            try {
                val manifest = mgr.importFromZipUri(
                    zipUri = zipUri,
                    onProgress = { pct, stage ->
                        _state.update {
                            it.copy(jobState = RemoverJobState.Importing(pct, stage))
                        }
                    }
                )
                val notices = mgr.readThirdPartyNotices()
                val readyMsg = if (manifest.allRequiredReady) {
                    "All 6 required pipeline files imported and ready."
                } else {
                    "Imported ${manifest.importedCount}/6 required files. Check missing components below."
                }
                _state.update {
                    it.copy(
                        manifest = manifest,
                        noticesText = notices,
                        jobState = RemoverJobState.Idle,
                        statusBanner = readyMsg
                    )
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        jobState = RemoverJobState.Error(
                            title = "Model Import Failed",
                            message = t.message ?: "Could not inspect or import the selected ZIP archive."
                        )
                    )
                }
            } finally {
                activeJobGuard.set(false)
            }
        }
    }

    fun selectPhoto(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        scope.launch {
            runCatching {
                appCtx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = queryDisplayName(appCtx, uri, "photo.jpg")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching {
                appCtx.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, bounds)
                }
            }
            _state.update {
                it.copy(
                    selectedMedia = RemoverSelectedMedia(
                        uriString = uri.toString(),
                        displayName = displayName,
                        mode = RemoverMediaMode.PHOTO,
                        photoWidth = bounds.outWidth.coerceAtLeast(0),
                        photoHeight = bounds.outHeight.coerceAtLeast(0)
                    ),
                    statusBanner = null
                )
            }
        }
    }

    fun selectVideo(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        scope.launch {
            runCatching {
                appCtx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = queryDisplayName(appCtx, uri, "video.mp4")
            val durationMs = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(appCtx, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrDefault(0L)

            _state.update {
                it.copy(
                    selectedMedia = RemoverSelectedMedia(
                        uriString = uri.toString(),
                        displayName = displayName,
                        mode = RemoverMediaMode.VIDEO,
                        videoDurationMs = durationMs.coerceAtLeast(0L),
                        videoFramePositionMs = 0L
                    ),
                    statusBanner = null
                )
            }
        }
    }

    fun updateVideoFramePosition(positionMs: Long) {
        _state.update { current ->
            val media = current.selectedMedia ?: return@update current
            if (media.mode != RemoverMediaMode.VIDEO) return@update current
            val clamped = positionMs.coerceIn(0L, media.videoDurationMs.coerceAtLeast(0L))
            current.copy(selectedMedia = media.copy(videoFramePositionMs = clamped))
        }
    }

    /**
     * Starts a persistent foreground-service background removal job.
     * Strictly single-active-job: ignores repeated presses while running.
     */
    fun startGenerate(context: Context): Boolean {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val snap = _state.value
        val media = snap.selectedMedia
        if (!snap.isPipelineReady) {
            _state.update { it.copy(statusBanner = "Built-in model is preparing, or import the v4 model ZIP.") }
            return false
        }
        if (media == null) {
            _state.update { it.copy(statusBanner = "Select a photo or video frame first.") }
            return false
        }
        if (!activeJobGuard.compareAndSet(false, true)) {
            return false
        }

        val jobId = UUID.randomUUID().toString()
        _state.update {
            it.copy(
                jobState = RemoverJobState.Processing(
                    jobId = jobId,
                    progressPercent = 2,
                    stage = "Starting background job…",
                    sourceLabel = media.displayName,
                    mediaMode = media.mode
                ),
                statusBanner = null
            )
        }

        val intent = RemoverForegroundService.createStartIntent(
            context = appCtx,
            jobId = jobId,
            mediaUriString = media.uriString,
            mediaDisplayName = media.displayName,
            mediaMode = media.mode,
            frameTimestampMs = media.videoFramePositionMs
        )
        return try {
            ContextCompat.startForegroundService(appCtx, intent)
            true
        } catch (t: Throwable) {
            activeJobGuard.set(false)
            _state.update {
                it.copy(
                    jobState = RemoverJobState.Error(
                        title = "Background Job Failed",
                        message = t.message ?: "Could not start Remover foreground service."
                    )
                )
            }
            false
        }
    }

    internal fun onProcessingProgress(
        jobId: String,
        progressPercent: Int,
        stage: String,
        sourceLabel: String,
        mediaMode: RemoverMediaMode,
        activeBranch: RemoverRouteBranch?,
        routedCategory: String?,
        currentPssMb: Float,
        peakPssMb: Float
    ) {
        _state.update {
            it.copy(
                jobState = RemoverJobState.Processing(
                    jobId = jobId,
                    progressPercent = progressPercent.coerceIn(0, 100),
                    stage = stage,
                    sourceLabel = sourceLabel,
                    mediaMode = mediaMode,
                    activeBranch = activeBranch,
                    routedCategory = routedCategory,
                    currentPssMb = currentPssMb,
                    peakPssMb = peakPssMb
                )
            )
        }
    }

    internal fun onProcessingSuccess(item: RemoverResultItem) {
        val mgr = modelManager
        _state.update { current ->
            val updatedList = current.results + item
            mgr?.saveResults(updatedList)
            current.copy(
                results = updatedList,
                jobState = RemoverJobState.Idle,
                lastMeasuredMemory = item.memoryStats,
                statusBanner = "Generated ${item.width}×${item.height} PNG via ${item.branch.label} (peak RAM: ${"%.0f".format(item.memoryStats.peakPssMb)} MB)."
            )
        }
        activeJobGuard.set(false)
    }

    internal fun onProcessingError(title: String, message: String) {
        _state.update {
            it.copy(jobState = RemoverJobState.Error(title = title, message = message))
        }
        activeJobGuard.set(false)
    }

    fun dismissStatusBanner() {
        _state.update { it.copy(statusBanner = null) }
    }

    fun dismissError() {
        _state.update {
            if (it.jobState is RemoverJobState.Error) it.copy(jobState = RemoverJobState.Idle) else it
        }
    }

    fun saveResultToGallery(context: Context, resultId: String) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val target = _state.value.results.firstOrNull { it.id == resultId } ?: return
        val pngFile = File(target.outputPngPath)
        if (!pngFile.exists()) {
            _state.update { it.copy(statusBanner = "Result PNG file is no longer available.") }
            return
        }

        scope.launch {
            val baseName = target.sourceLabel.substringBeforeLast('.')
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "remover" }
            val frameSuffix = target.frameTimestampMs?.let { "_${it}ms" } ?: ""
            val fileName = "${baseName}${frameSuffix}_removed_${target.id.take(6)}.png"

            val savedUri = WithoutBgOnnxEngine.savePngToGallery(appCtx, pngFile, fileName)
            withContext(Dispatchers.Main) {
                if (savedUri != null) {
                    _state.update { current ->
                        val updated = current.results.map { item ->
                            if (item.id == resultId) item.copy(
                                savedToGallery = true,
                                galleryUriString = savedUri.toString()
                            ) else item
                        }
                        modelManager?.saveResults(updated)
                        current.copy(
                            results = updated,
                            statusBanner = "Saved transparent PNG to Gallery (${RemoverSpec.GALLERY_RELATIVE_PATH})."
                        )
                    }
                } else {
                    _state.update { it.copy(statusBanner = "Could not save PNG to Gallery.") }
                }
            }
        }
    }

    fun getModelManager(context: Context): RemoverModelManager {
        ensureInitialized(context)
        return modelManager!!
    }

    private fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }
}
