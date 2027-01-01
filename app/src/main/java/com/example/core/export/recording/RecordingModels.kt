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
    val durationUs: Long,
    val displayName: String
)
