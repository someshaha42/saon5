package com.example.core.export

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import com.example.core.model.EditorProject
import com.example.core.model.ExportFormatOption
import com.example.core.model.ProjectExportConfig
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Live UI state for the full-screen export flow inside [com.example.features.panels.ProjectSettingsExportPanel].
 */
sealed interface ExportState {
    data object Idle : ExportState

    data class Running(
        val format: ExportFormatOption,
        val progress: Float,
        val stageLabel: String,
        val detailLabel: String,
        val currentFrame: Int = 0,
        val totalFrames: Int = 0,
        val startedAtMillis: Long = System.currentTimeMillis()
    ) : ExportState

    data class Success(
        val format: ExportFormatOption,
        val uri: Uri?,
        val displayName: String,
        val galleryFolder: String,
        val specSummary: String,
        val fileSizeLabel: String,
        val durationLabel: String?,
        val mimeType: String,
        val previewBitmap: Bitmap? = null,
        val isAlreadyExported: Boolean = false,
        val elapsedMillis: Long? = null
    ) : ExportState

    data class Error(
        val format: ExportFormatOption,
        val message: String
    ) : ExportState
}

data class ExportProgressUpdate(
    val progress: Float,
    val stageLabel: String,
    val detailLabel: String,
    val currentFrame: Int = 0,
    val totalFrames: Int = 0
)

data class ExportOutputResult(
    val uri: Uri?,
    val displayName: String,
    val galleryFolder: String,
    val specSummary: String,
    val sizeBytes: Long,
    val sizeMb: Float,
    val mimeType: String,
    val durationLabel: String?,
    val previewBitmap: Bitmap?
) {
    val fileSizeLabel: String
        get() = ProjectMediaExporter.formatFileSize(sizeBytes)
}

/**
 * Public export facade delegating strictly to the pure Java **OpenGL ES 3.2** GPU export engine
 * via [GlEs32ExportBridge].
 */
object ProjectMediaExporter {

    fun resolveExportDimensions(
        aspectRatio: Float,
        config: ProjectExportConfig
    ): Pair<Int, Int> {
        val ratio = aspectRatio.coerceIn(0.3f, 3.0f)
        val shortTarget = min(config.widthPx, config.heightPx).coerceIn(240, 2160)
        val maxLongBudget = 3840
        val (rawW, rawH) = if (ratio >= 1f) {
            val w = (shortTarget * ratio).coerceAtMost(maxLongBudget.toFloat())
            w to (w / ratio)
        } else {
            val h = (shortTarget / ratio).coerceAtMost(maxLongBudget.toFloat())
            (h * ratio) to h
        }
        val evenW = (rawW.roundToInt().coerceAtLeast(64) + 1) and 1.inv()
        val evenH = (rawH.roundToInt().coerceAtLeast(64) + 1) and 1.inv()
        return evenW to evenH
    }

    fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
        }
    }

    fun formatDuration(durationUs: Long): String {
        val totalSec = (durationUs / 1_000_000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }

    fun formatElapsedMinutes(elapsedMillis: Long): String {
        val totalMinutes = elapsedMillis.coerceAtLeast(0L).toDouble() / 60_000.0
        return String.format(Locale.US, "%05.2f min", totalMinutes)
    }

    suspend fun exportMp4Video(
        context: Context,
        project: EditorProject,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int,
        fallbackPreviewBitmap: Bitmap?,
        onProgress: (ExportProgressUpdate) -> Unit
    ): ExportOutputResult = GlEs32ExportBridge.exportProject(
        context = context,
        project = project,
        previewFrameWidthPx = previewFrameWidthPx,
        previewFrameHeightPx = previewFrameHeightPx,
        fallbackPreviewBitmap = fallbackPreviewBitmap,
        onProgress = onProgress
    )

    fun shareExportedMedia(context: Context, uri: Uri, mimeType: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Share exported file").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
    }

    fun openExportedMedia(context: Context, uri: Uri, mimeType: String) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    suspend fun copyExportToSafUri(
        context: Context,
        sourceUri: Uri,
        targetSafUri: Uri
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.example.core.export.gles32.GlEs32ExportEngine.copyExportToSafUri(
            context, sourceUri, targetSafUri
        )
    }

    fun formatFrameIntervalMs(fps: Int): String {
        val safeFps = fps.coerceIn(1, 240)
        return String.format(Locale.US, "%.2f ms", 1000.0 / safeFps)
    }

    fun estimateFileSizeBytes(
        durationUs: Long,
        videoBitrateMbps: Float,
        audioBitrateKbps: Int
    ): Long {
        val seconds = (durationUs.coerceAtLeast(1_000_000L) / 1_000_000.0)
        val totalBps = (videoBitrateMbps.coerceAtLeast(0.5f) * 1_000_000.0) + (audioBitrateKbps.coerceAtLeast(0) * 1000.0)
        return ((totalBps / 8.0) * seconds).toLong().coerceAtLeast(1024L)
    }

    fun queryFreeStorageBytes(context: Context): Long = runCatching {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val stat = android.os.StatFs(dir.absolutePath)
        stat.availableBlocksLong * stat.blockSizeLong
    }.getOrDefault(0L)

    fun formatStorageSize(bytes: Long): String {
        if (bytes <= 0L) return "—"
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.2f GB free", gb)
        } else {
            val mb = bytes / (1024.0 * 1024.0)
            String.format(Locale.US, "%.0f MB free", mb)
        }
    }
}
