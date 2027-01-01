package com.example.features.upscale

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
 * Process-scoped state & single-job coordinator for the offline Real-ESRGAN x4plus Upscale tool.
 */
object UpscaleSessionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobGuard = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)

    private val _state = MutableStateFlow(UpscaleSessionState())
    val state: StateFlow<UpscaleSessionState> = _state.asStateFlow()

    @Volatile
    private var modelManager: UpscaleModelManager? = null

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        if (modelManager == null) {
            modelManager = UpscaleModelManager(appCtx)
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

    fun getModelManager(context: Context): UpscaleModelManager {
        ensureInitialized(context)
        return modelManager!!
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
                jobState = UpscaleJobState.Importing(progressPercent = 2, stage = "Opening model file…"),
                statusBanner = null
            )
        }

        scope.launch {
            try {
                val info = mgr.importModelFromUri(uri) { pct, stage ->
                    _state.update {
                        it.copy(jobState = UpscaleJobState.Importing(pct, stage))
                    }
                }
                _state.update {
                    it.copy(
                        modelInfo = info,
                        jobState = UpscaleJobState.Idle,
                        statusBanner = "Real-ESRGAN x4plus imported (${UpscaleModelManager.formatSize(info.sizeBytes)}) and ready offline."
                    )
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        jobState = UpscaleJobState.Error(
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
                    selectedImage = UpscaleSelectedImage(
                        uriString = uri.toString(),
                        displayName = displayName,
                        width = bounds.outWidth.coerceAtLeast(0),
                        height = bounds.outHeight.coerceAtLeast(0)
                    ),
                    statusBanner = null
                )
            }
        }
    }

    fun startUpscale(context: Context): Boolean {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val snap = _state.value
        val image = snap.selectedImage
        if (!snap.modelInfo.isReady) {
            val builtIn = modelManager?.loadModelInfo()
            if (builtIn?.isReady == true) {
                _state.update { it.copy(modelInfo = builtIn) }
            } else {
                _state.update { it.copy(statusBanner = "Built-in Real-ESRGAN model is unavailable. You can import an ONNX model manually.") }
                return false
            }
        }
        if (image == null) {
            _state.update { it.copy(statusBanner = "Pick an image from your gallery first.") }
            return false
        }
        if (!activeJobGuard.compareAndSet(false, true)) {
            return false
        }

        val jobId = UUID.randomUUID().toString()
        _state.update {
            it.copy(
                jobState = UpscaleJobState.Processing(
                    jobId = jobId,
                    progressPercent = 2,
                    stage = "Starting offline 4× upscale…",
                    sourceLabel = image.displayName
                ),
                statusBanner = null
            )
        }

        val intent = UpscaleForegroundService.createStartIntent(
            context = appCtx,
            jobId = jobId,
            imageUriString = image.uriString,
            imageDisplayName = image.displayName
        )
        return try {
            ContextCompat.startForegroundService(appCtx, intent)
            true
        } catch (t: Throwable) {
            activeJobGuard.set(false)
            _state.update {
                it.copy(
                    jobState = UpscaleJobState.Error(
                        title = "Background Job Failed",
                        message = t.message ?: "Could not start Upscale foreground service."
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
                jobState = UpscaleJobState.Processing(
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

    internal fun onProcessingSuccess(item: UpscaleResultItem) {
        val mgr = modelManager
        _state.update { current ->
            val updated = listOf(item) + current.results
            mgr?.saveResults(updated)
            current.copy(
                results = updated,
                jobState = UpscaleJobState.Idle,
                statusBanner = "Upscaled ${item.sourceWidth}×${item.sourceHeight} → ${item.width}×${item.height} PNG."
            )
        }
        activeJobGuard.set(false)
    }

    internal fun onProcessingError(title: String, message: String) {
        _state.update {
            it.copy(jobState = UpscaleJobState.Error(title = title, message = message))
        }
        activeJobGuard.set(false)
    }

    fun saveResultToGallery(context: Context, resultId: String) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val target = _state.value.results.firstOrNull { it.id == resultId } ?: return
        val pngFile = File(target.outputPngPath)
        if (!pngFile.exists()) {
            _state.update { it.copy(statusBanner = "Upscaled PNG file is no longer available.") }
            return
        }

        scope.launch {
            val baseName = target.sourceLabel.substringBeforeLast('.')
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "upscale" }
            val fileName = "${baseName}_x4_${target.id.take(6)}.png"
            val savedUri = RealEsrganEngine.savePngToGallery(appCtx, pngFile, fileName)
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
                            statusBanner = "Saved to Gallery (${UpscaleSpec.GALLERY_RELATIVE_PATH})."
                        )
                    }
                } else {
                    _state.update { it.copy(statusBanner = "Could not save upscaled PNG to Gallery.") }
                }
            }
        }
    }

    fun dismissStatusBanner() {
        _state.update { it.copy(statusBanner = null) }
    }

    fun dismissError() {
        _state.update {
            if (it.jobState is UpscaleJobState.Error) it.copy(jobState = UpscaleJobState.Idle) else it
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }
}
