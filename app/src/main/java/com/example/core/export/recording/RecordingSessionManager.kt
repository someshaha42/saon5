package com.example.core.export.recording

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface RecordingSessionState {
    data object Idle : RecordingSessionState

    data class Recording(
        val elapsedSeconds: Long,
        val totalDurationSeconds: Long,
        val progress: Float,
        val stage: String,
        val currentFrame: Int = 0,
        val totalFrames: Int = 0,
        val outputPath: String = "",
        val summaryText: String = "",
        val videoEncoderUsed: String = "",
        val audioEncoderUsed: String = "",
        val showRegionBorder: Boolean = false,
        val isRegionMode: Boolean = false,
        val isPaused: Boolean = false,
        val sessionId: String = ""
    ) : RecordingSessionState

    data class Stopping(
        val stage: String = "Finalizing MP4 & saving to Gallery…"
    ) : RecordingSessionState

    data class Completed(
        val sessionId: String,
        val uri: Uri?,
        val displayName: String,
        val widthPx: Int,
        val heightPx: Int,
        val fps: Int,
        val fileSizeBytes: Long,
        val videoEncoderUsed: String,
        val audioEncoderUsed: String
    ) : RecordingSessionState

    data class Error(val message: String) : RecordingSessionState
}

/**
 * Process-wide session coordinator for FrameScope's [EncodingForegroundService],
 * adapted to publish live real-time export progress, pause/resume state, elapsed
 * duration, and completed Gallery MP4 details back to S5 Editor's UI.
 */
object RecordingSessionManager {
    private val sessionLock = Any()

    private val _state = MutableStateFlow<RecordingSessionState>(RecordingSessionState.Idle)
    val state: StateFlow<RecordingSessionState> = _state.asStateFlow()

    @Volatile
    var isAppInForeground: Boolean = false
        private set

    @Volatile
    private var activeRecordingSessionId: String? = null

    @Volatile
    private var pendingExport: PendingProjectExport? = null

    fun setAppInForeground(inForeground: Boolean) {
        isAppInForeground = inForeground
    }

    fun stagePendingExport(export: PendingProjectExport) {
        synchronized(sessionLock) {
            pendingExport = export
        }
    }

    fun consumePendingExport(sessionId: String): PendingProjectExport? {
        synchronized(sessionLock) {
            val current = pendingExport
            if (current != null && (sessionId.isBlank() || current.sessionId == sessionId)) {
                pendingExport = null
                return current
            }
            return null
        }
    }

    fun registerActiveSession(sessionId: String) {
        synchronized(sessionLock) {
            activeRecordingSessionId = sessionId
        }
    }

    fun getActiveSessionId(): String? = synchronized(sessionLock) {
        activeRecordingSessionId
    }

    fun clearActiveSession(sessionId: String? = null) {
        synchronized(sessionLock) {
            if (sessionId == null || activeRecordingSessionId == sessionId) {
                activeRecordingSessionId = null
            }
        }
    }

    fun updateState(newState: RecordingSessionState) {
        _state.value = newState
    }

    fun resetToIdle() {
        _state.value = RecordingSessionState.Idle
    }
}
