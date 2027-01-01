package com.example.features.eraser

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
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
 * Process-scoped state & single-job coordinator for the offline LaMa Eraser tool.
 *
 * State, active background job progress, painted mask strokes, imported model status,
 * and erased results survive Back navigation and Activity recreation.
 */
object EraserSessionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobGuard = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)

    private val _state = MutableStateFlow(EraserSessionState())
    val state: StateFlow<EraserSessionState> = _state.asStateFlow()

    @Volatile
    private var modelManager: EraserModelManager? = null

    /** Snapshot of strokes handed off to the foreground service for the active job. */
    @Volatile
    internal var pendingJobStrokes: List<EraserStroke> = emptyList()

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        if (modelManager == null) {
            modelManager = EraserModelManager(appCtx)
        }
        if (initialized.compareAndSet(false, true)) {
            val mgr = modelManager!!
            scope.launch {
                val info = mgr.loadModelInfo()
                val results = mgr.loadResults()
                _state.update {
                    it.copy(
                        modelInfo = info,
                        results = results
                    )
                }
            }
        }
    }

    fun importModel(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        if (!activeJobGuard.compareAndSet(false, true)) {
            _state.update { it.copy(statusBanner = "Another task is already running.") }
            return
        }

        val mgr = modelManager!!
        _state.update {
            it.copy(
                jobState = EraserJobState.Importing(progressPercent = 2, stage = "Opening model file…"),
                statusBanner = null
            )
        }

        scope.launch {
            try {
                val info = mgr.importModelFromUri(uri) { pct, stage ->
                    _state.update {
                        it.copy(jobState = EraserJobState.Importing(pct, stage))
                    }
                }
                _state.update {
                    it.copy(
                        modelInfo = info,
                        jobState = EraserJobState.Idle,
                        statusBanner = "LaMa model imported (${EraserModelManager.formatSize(info.sizeBytes)}) and ready offline."
                    )
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        jobState = EraserJobState.Error(
                            title = "Model Import Failed",
                            message = t.message ?: "Could not import the selected ONNX model."
                        )
                    )
                }
            } finally {
                activeJobGuard.set(false)
            }
        }
    }

    fun selectGalleryImage(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        scope.launch {
            runCatching {
                appCtx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = queryDisplayName(appCtx, uri, "image.jpg")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching {
                appCtx.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, bounds)
                }
            }
            _state.update {
                it.copy(
                    selectedImage = EraserSelectedImage(
                        uriString = uri.toString(),
                        displayName = displayName,
                        width = bounds.outWidth.coerceAtLeast(0),
                        height = bounds.outHeight.coerceAtLeast(0),
                        isLocalFile = false
                    ),
                    strokes = emptyList(),
                    statusBanner = null
                )
            }
        }
    }

    fun useResultAsCanvas(item: EraserResultItem) {
        val file = File(item.outputPngPath)
        if (!file.exists()) return
        _state.update {
            it.copy(
                selectedImage = EraserSelectedImage(
                    uriString = Uri.fromFile(file).toString(),
                    displayName = "${item.sourceLabel.substringBeforeLast('.')}_clean.png",
                    width = item.width,
                    height = item.height,
                    isLocalFile = true
                ),
                strokes = emptyList(),
                statusBanner = "Loaded result onto canvas — paint another area to erase."
            )
        }
    }

    fun setBrushSizeFraction(fraction: Float) {
        _state.update { it.copy(brushSizeFraction = fraction.coerceIn(0.02f, 0.22f)) }
    }

    fun addStroke(stroke: EraserStroke) {
        if (stroke.points.isEmpty()) return
        _state.update { it.copy(strokes = it.strokes + stroke) }
    }

    fun undoStroke() {
        _state.update {
            if (it.strokes.isEmpty()) it else it.copy(strokes = it.strokes.dropLast(1))
        }
    }

    fun clearStrokes() {
        _state.update { it.copy(strokes = emptyList()) }
    }

    fun startErase(context: Context): Boolean {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val snap = _state.value
        val image = snap.selectedImage
        if (!snap.modelInfo.isReady) {
            _state.update { it.copy(statusBanner = "Import lama_fp32.onnx offline first.") }
            return false
        }
        if (image == null) {
            _state.update { it.copy(statusBanner = "Pick an image from gallery first.") }
            return false
        }
        if (snap.strokes.isEmpty()) {
            _state.update { it.copy(statusBanner = "Paint over the object you want to erase.") }
            return false
        }
        if (!activeJobGuard.compareAndSet(false, true)) {
            return false
        }

        val jobId = UUID.randomUUID().toString()
        pendingJobStrokes = snap.strokes.toList()
        _state.update {
            it.copy(
                jobState = EraserJobState.Processing(
                    jobId = jobId,
                    progressPercent = 2,
                    stage = "Starting offline LaMa job…",
                    sourceLabel = image.displayName
                ),
                statusBanner = null
            )
        }

        val intent = EraserForegroundService.createStartIntent(
            context = appCtx,
            jobId = jobId,
            imageUriString = image.uriString,
            imageDisplayName = image.displayName,
            isLocalFile = image.isLocalFile
        )
        return try {
            ContextCompat.startForegroundService(appCtx, intent)
            true
        } catch (t: Throwable) {
            pendingJobStrokes = emptyList()
            activeJobGuard.set(false)
            _state.update {
                it.copy(
                    jobState = EraserJobState.Error(
                        title = "Background Job Failed",
                        message = t.message ?: "Could not start Eraser foreground service."
                    )
                )
            }
            false
        }
    }

    internal fun onProcessingProgress(
        jobId: String,
        pct: Int,
        stage: String,
        sourceLabel: String,
        curPssMb: Float,
        peakPssMb: Float
    ) {
        _state.update {
            it.copy(
                jobState = EraserJobState.Processing(
                    jobId = jobId,
                    progressPercent = pct.coerceIn(0, 100),
                    stage = stage,
                    sourceLabel = sourceLabel,
                    currentPssMb = curPssMb,
                    peakPssMb = peakPssMb
                )
            )
        }
    }

    internal fun onProcessingSuccess(item: EraserResultItem) {
        val mgr = modelManager
        pendingJobStrokes = emptyList()
        _state.update { current ->
            val updated = current.results + item
            mgr?.saveResults(updated)
            current.copy(
                results = updated,
                jobState = EraserJobState.Idle,
                statusBanner = "Erased ${item.width}×${item.height} PNG (peak RAM: ${"%.0f".format(item.memoryStats.peakPssMb)} MB)."
            )
        }
        activeJobGuard.set(false)
    }

    internal fun onProcessingError(title: String, message: String) {
        pendingJobStrokes = emptyList()
        _state.update {
            it.copy(jobState = EraserJobState.Error(title = title, message = message))
        }
        activeJobGuard.set(false)
    }

    fun dismissStatusBanner() {
        _state.update { it.copy(statusBanner = null) }
    }

    fun dismissError() {
        _state.update {
            if (it.jobState is EraserJobState.Error) it.copy(jobState = EraserJobState.Idle) else it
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
                .ifBlank { "eraser" }
            val fileName = "${baseName}_erased_${target.id.take(6)}.png"
            val savedUri = LamaInpaintingEngine.savePngToGallery(appCtx, pngFile, fileName)
            withContext(Dispatchers.Main) {
                if (savedUri != null) {
                    _state.update { current ->
                        val updated = current.results.map {
                            if (it.id == resultId) it.copy(
                                savedToGallery = true,
                                galleryUriString = savedUri.toString()
                            ) else it
                        }
                        modelManager?.saveResults(updated)
                        current.copy(
                            results = updated,
                            statusBanner = "Saved to Gallery (${EraserSpec.GALLERY_RELATIVE_PATH})."
                        )
                    }
                } else {
                    _state.update { it.copy(statusBanner = "Could not save PNG to Gallery.") }
                }
            }
        }
    }

    fun getModelManager(context: Context): EraserModelManager {
        ensureInitialized(context)
        return modelManager!!
    }

    private fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }
}
