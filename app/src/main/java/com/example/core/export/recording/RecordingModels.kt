package com.example.core.export.recording

import com.example.core.export.ExportConfig
import com.example.core.model.EditorProject

enum class RecordingMode {
    FULL_SCREEN,
    REGION
}

data class RegionBounds(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f
) {
    fun widthFraction(): Float = (right - left).coerceIn(0.05f, 1f)
    fun heightFraction(): Float = (bottom - top).coerceIn(0.05f, 1f)
}

/**
 * Snapshot of the edited project passed in-memory to [EncodingForegroundService]
 * so the service can render isolated frames & mix isolated audio without exceeding
 * Binder Intent size limits.
 */
data class PendingProjectExport(
    val sessionId: String,
    val project: EditorProject,
    val config: ExportConfig,
    val outputWidth: Int,
    val outputHeight: Int,
    val fps: Int,
    val targetBitrateBps: Int,
    val durationUs: Long,
    val displayName: String,
    val previewCanvasWidthPx: Float = 0f,
    val previewCanvasHeightPx: Float = 0f,
    val previewDensity: Float = 1f
)

/**
 * Computes even-aligned export dimensions matching the project's exact canvas aspect ratio
 * within the device's display bounds (no manual Portrait/Landscape override or letterboxing).
 */
fun resolveProjectExportDimensions(
    displayWidthPx: Int,
    displayHeightPx: Int,
    aspectRatio: Float
): VideoDimensions {
    val safeRatio = aspectRatio.coerceIn(0.3f, 3.0f)
    val shortSide = minOf(displayWidthPx, displayHeightPx).coerceAtLeast(16)
    val longSide = maxOf(displayWidthPx, displayHeightPx).coerceAtLeast(16)
    val (rawW, rawH) = if (safeRatio >= 1f) {
        val candW = (shortSide * safeRatio).toInt()
        if (candW <= longSide) {
            candW to shortSide
        } else {
            longSide to (longSide / safeRatio).toInt()
        }
    } else {
        val candH = (shortSide / safeRatio).toInt()
        if (candH <= longSide) {
            shortSide to candH
        } else {
            (longSide * safeRatio).toInt() to longSide
        }
    }
    return VideoDimensions(rawW, rawH).alignEven()
}
