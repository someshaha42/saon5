package com.example.core.export.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.core.content.IntentCompat
import com.example.MainActivity
import com.example.R
import com.example.core.export.EglSurfaceRenderer
import com.example.core.export.ExportMediaUtils
import com.example.core.export.ProjectFrameRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Integrated FrameScope (Engines5) Background `mediaProjection` Foreground Service,
 * replacing S5 Editor's previous `Mp4ExportEngine` as the sole main Video Export Engine.
 *
 * Preserves FrameScope's exact encoding & notification stack:
 * - `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` with real system consent (`MediaProjectionManager`)
 * - `AspectRatioCropRenderer` → `NativeVideoEncoder` (HEVC H.265 hardware CBR)
 * - `NativeAudioEncoder` (AAC 48 kHz)
 * - `NativeMuxer` (zero-based keyframe-aligned MP4 container)
 * - Ongoing compact notification with Pause / Continue / Stop controls
 *
 * Isolation guarantee: rather than mirroring the physical display (which would capture other apps,
 * notifications, overlays, and touches), this service renders the edited project's isolated frames
 * offscreen into FrameScope's `AspectRatioCropRenderer.inputSurface` and streams isolated project
 * audio into `NativeAudioEncoder` at 1:1 real-time wall-clock duration.
 */
class EncodingForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.example.export.recording.ACTION_START"
        const val ACTION_PAUSE = "com.example.export.recording.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.export.recording.ACTION_RESUME"
        const val ACTION_TOGGLE_PAUSE = "com.example.export.recording.ACTION_TOGGLE_PAUSE"
        const val ACTION_STOP = "com.example.export.recording.ACTION_STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SESSION_ID = "session_id"

        private const val CHANNEL_ID = "s5_editor_export_encoding"
        private const val NOTIFICATION_ID = 4101
        private const val COMPLETE_CHANNEL_ID = "s5_editor_export_complete"
        private const val COMPLETE_NOTIFICATION_ID = 4102

        fun createStartIntent(
            context: Context,
            sessionId: String,
            resultCode: Int,
            resultData: Intent
        ): Intent = Intent(context, EncodingForegroundService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
        }

        fun createTogglePauseIntent(context: Context): Intent =
            Intent(context, EncodingForegroundService::class.java).apply {
                action = ACTION_TOGGLE_PAUSE
            }

        fun createStopIntent(context: Context, sessionId: String? = null): Intent =
            Intent(context, EncodingForegroundService::class.java).apply {
                action = ACTION_STOP
                if (!sessionId.isNullOrBlank()) {
                    putExtra(EXTRA_SESSION_ID, sessionId)
                }
            }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val teardownLock = Any()
    private val sessionActive = AtomicBoolean(false)
    private val tearingDown = AtomicBoolean(false)

    @Volatile
    private var teardownLatch: CountDownLatch? = null

    private var timerJob: Job? = null
    private var renderJob: Job? = null

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var muxer: NativeMuxer? = null
    private var videoEncoder: NativeVideoEncoder? = null
    private var audioEncoder: NativeAudioEncoder? = null
    private var cropRenderer: AspectRatioCropRenderer? = null
    private var eglRenderer: EglSurfaceRenderer? = null
    private var frameRenderer: ProjectFrameRenderer? = null
    private var audioMixer: ProjectAudioPcmMixer? = null

    @Volatile
    private var currentOutputPath: String? = null
    @Volatile
    private var currentSessionId: String? = null
    @Volatile
    private var activeExport: PendingProjectExport? = null

    @Volatile
    private var isPaused = false
    @Volatile
    private var pauseStartedUs = -1L
    @Volatile
    private var totalPausedUs = 0L
    @Volatile
    private var baseWallPtsUs = 0L

    @Volatile
    private var elapsedSeconds = 0L
    @Volatile
    private var totalDurationSeconds = 1L
    @Volatile
    private var currentFrameCount = 0
    @Volatile
    private var totalFrameCount = 1
    @Volatile
    private var currentProgress = 0f
    @Volatile
    private var currentStage = "Preparing export…"
    @Volatile
    private var activeSummary = ""
    @Volatile
    private var activeVideoCodecName = ""
    @Volatile
    private var activeAudioCodecName = ""
    @Volatile
    private var completedNaturally = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (sessionActive.compareAndSet(false, true)) {
                    startRecording(intent)
                }
            }
            ACTION_PAUSE -> setPausedState(true)
            ACTION_RESUME -> setPausedState(false)
            ACTION_TOGGLE_PAUSE -> setPausedState(!isPaused)
            ACTION_STOP -> {
                val requestedSessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                val activeId = currentSessionId
                if (requestedSessionId != null && activeId != null && requestedSessionId != activeId) {
                    return START_NOT_STICKY
                }
                stopRecording(fatalError = null, savePartial = false)
            }
        }
        return START_NOT_STICKY
    }

    private fun currentPauseOffsetUs(): Long {
        val started = pauseStartedUs
        val extra = if (isPaused && started >= 0L) {
            ((System.nanoTime() / 1_000L) - started).coerceAtLeast(0L)
        } else {
            0L
        }
        return totalPausedUs + extra
    }

    private fun setPausedState(pause: Boolean) {
        if (!sessionActive.get() || tearingDown.get() || isPaused == pause) return
        val nowUs = System.nanoTime() / 1_000L
        if (pause) {
            isPaused = true
            pauseStartedUs = nowUs
            cropRenderer?.setPaused(true)
            muxer?.setPaused(true)
        } else {
            if (pauseStartedUs >= 0L) {
                totalPausedUs += (nowUs - pauseStartedUs).coerceAtLeast(0L)
            }
            pauseStartedUs = -1L
            muxer?.setPaused(false)
            cropRenderer?.setPaused(false)
            isPaused = false
        }
        publishLiveState()
        updateNotification(paused = pause)
    }

    private fun startRecording(intent: Intent) {
        tearingDown.set(false)
        completedNaturally = false
        isPaused = false
        pauseStartedUs = -1L
        totalPausedUs = 0L
        elapsedSeconds = 0L
        currentFrameCount = 0
        currentProgress = 0.01f
        currentStage = "Starting MediaProjection export service…"

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        currentSessionId = sessionId
        RecordingSessionManager.registerActiveSession(sessionId)
        teardownLatch = CountDownLatch(1)

        createNotificationChannel()
        val initialNotif = createNotification(
            elapsedFormatted = "00:00:00",
            totalFormatted = "00:00:00",
            paused = false
        )
        startForeground(
            NOTIFICATION_ID,
            initialNotif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        try {
            val export = RecordingSessionManager.consumePendingExport(sessionId)
                ?: error("Export project data was missing. Please start the export again.")
            activeExport = export

            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val resultData = IntentCompat.getParcelableExtra(
                intent,
                EXTRA_RESULT_DATA,
                Intent::class.java
            ) ?: error("MediaProjection consent data is missing.")

            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
                ?: error("MediaProjection could not be initialized.")
            projection = mediaProjection

            val targetW = (export.outputWidth and 1.inv()).coerceAtLeast(16)
            val targetH = (export.outputHeight and 1.inv()).coerceAtLeast(16)
            val fps = export.fps.coerceAtLeast(1)
            val durationUs = export.durationUs.coerceAtLeast(1_000_000L)
            totalDurationSeconds = ((durationUs + 500_000L) / 1_000_000L).coerceAtLeast(1L)
            totalFrameCount = ((durationUs.toDouble() / 1_000_000.0) * fps.toDouble())
                .toInt()
                .coerceAtLeast(1)

            val tempDir = File(cacheDir, "exports").apply { mkdirs() }
            val outFile = File(tempDir, export.displayName)
            currentOutputPath = outFile.absolutePath

            val activeMuxer = NativeMuxer(outFile.absolutePath)
            muxer = activeMuxer

            val tab = EncodingTab.H265
            val requestedBitrate = export.targetBitrateBps
                .takeIf { it > 0 }
                ?: EncodingSpec.queryMaxHardwareBitrateBps(tab.mimeType)

            val vEncoder = NativeVideoEncoder(
                tab = tab,
                width = targetW,
                height = targetH,
                existingProjectVideoBitrate = requestedBitrate,
                muxer = activeMuxer,
                preferredFrameRate = fps,
                iFrameIntervalSeconds = export.config.iFrameIntervalSeconds.coerceAtLeast(1),
                keyframeIntervalSeconds = export.config.keyframeIntervalSeconds.coerceAtLeast(1),
                idrIntervalSeconds = export.config.idrIntervalSeconds.coerceAtLeast(1),
                maxBFrames = export.config.bFrames.coerceAtLeast(0),
                onFatalError = { err ->
                    stopRecording(fatalError = err.message ?: "Video encoder error", savePartial = false)
                }
            )
            videoEncoder = vEncoder
            vEncoder.start()

            val outW = vEncoder.configuredWidth
            val outH = vEncoder.configuredHeight
            activeVideoCodecName = "${tab.shortName} (${outW}×${outH} @ ${fps} FPS)"

            val (audioRate, audioChannels) = resolveNativeAudioFormat()
            val aEncoder = NativeAudioEncoder(
                muxer = activeMuxer,
                sampleRate = audioRate,
                channelCount = audioChannels,
                onFatalError = { err ->
                    stopRecording(fatalError = err.message ?: "Audio encoder error", savePartial = false)
                }
            )
            audioEncoder = aEncoder
            aEncoder.start()
            activeAudioCodecName = "AAC ${audioRate / 1000} kHz ${if (audioChannels > 1) "Stereo" else "Mono"}"

            val cRenderer = AspectRatioCropRenderer(
                outputSurface = vEncoder.inputSurface,
                outputWidth = outW,
                outputHeight = outH,
                initialSourceWidth = targetW,
                initialSourceHeight = targetH,
                initialRotationQuarterTurns = 0,
                onFatalError = { err ->
                    stopRecording(fatalError = err.message ?: "Crop renderer error", savePartial = false)
                }
            )
            cropRenderer = cRenderer
            cRenderer.start()

            val mainHandler = Handler(Looper.getMainLooper())
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!tearingDown.get() && !completedNaturally) {
                        stopRecording(
                            fatalError = "Screen capture session stopped by system before export finished.",
                            savePartial = false
                        )
                    }
                }
            }
            projectionCallback = callback
            mediaProjection.registerCallback(callback, mainHandler)

            val summary = "${tab.shortName} (${outW}×${outH}) • $fps FPS • $activeAudioCodecName"
            activeSummary = summary
            currentStage = "Preparing video & audio decoders…"
            publishLiveState()
            updateNotification(paused = false)

            // Shared start barrier ensures video frame 0 and audio sample 0 start at the EXACT same wall-clock instant
            val startBarrier = CountDownLatch(1)

            // Isolated project audio stream (never captures device/other-app audio)
            val mixer = ProjectAudioPcmMixer(
                context = applicationContext,
                project = export.project,
                durationUs = durationUs,
                encoder = aEncoder,
                sampleRate = audioRate,
                channelCount = audioChannels,
                startBarrier = startBarrier,
                baseWallPtsUsProvider = { baseWallPtsUs },
                isPausedProvider = { isPaused },
                pauseOffsetUsProvider = { currentPauseOffsetUs() },
                onError = { err ->
                    stopRecording(fatalError = err.message ?: "Audio mixing failed", savePartial = false)
                }
            )
            audioMixer = mixer
            mixer.start()

            // Isolated real-time 1:1 project frame rendering into FrameScope's AspectRatioCropRenderer
            renderJob = serviceScope.launch(Dispatchers.Default) {
                runIsolatedRealtimeRenderLoop(
                    export = export,
                    renderWidth = targetW,
                    renderHeight = targetH,
                    fps = fps,
                    durationUs = durationUs,
                    cropSurface = cRenderer.inputSurface,
                    startBarrier = startBarrier
                )
            }

            // Live elapsed timer & ongoing notification updater
            timerJob?.cancel()
            timerJob = serviceScope.launch {
                while (isActive && sessionActive.get() && !tearingDown.get()) {
                    delay(1_000L)
                    if (!isPaused && baseWallPtsUs > 0L) {
                        val activeUs = ((System.nanoTime() / 1_000L) - baseWallPtsUs - currentPauseOffsetUs())
                            .coerceAtLeast(0L)
                        elapsedSeconds = (activeUs / 1_000_000L).coerceAtMost(totalDurationSeconds)
                        publishLiveState()
                        updateNotification(paused = false)
                    }
                }
            }
        } catch (t: Throwable) {
            stopRecording(
                fatalError = t.message ?: "Unable to start MediaProjection export service.",
                savePartial = false
            )
        }
    }

    private suspend fun runIsolatedRealtimeRenderLoop(
        export: PendingProjectExport,
        renderWidth: Int,
        renderHeight: Int,
        fps: Int,
        durationUs: Long,
        cropSurface: android.view.Surface,
        startBarrier: CountDownLatch
    ) {
        var localEgl: EglSurfaceRenderer? = null
        var localFrameRenderer: ProjectFrameRenderer? = null
        try {
            localEgl = EglSurfaceRenderer(cropSurface, renderWidth, renderHeight)
            eglRenderer = localEgl
            localFrameRenderer = ProjectFrameRenderer(
                context = applicationContext,
                project = export.project,
                width = renderWidth,
                height = renderHeight,
                previewCanvasWidthPx = export.previewCanvasWidthPx,
                previewCanvasHeightPx = export.previewCanvasHeightPx,
                previewDensity = export.previewDensity
            )
            frameRenderer = localFrameRenderer
            localFrameRenderer.warmUp()

            // Anchor BOTH audio and video clocks simultaneously right after decoders/EGL are ready
            baseWallPtsUs = System.nanoTime() / 1_000L
            currentStage = "Exporting in background…"
            startBarrier.countDown()

            val frameIntervalUs = (1_000_000L / fps.coerceAtLeast(1).toLong()).coerceAtLeast(8_000L)
            var nextFrameTargetUs = 0L
            var lastRenderedWallPtsUs = -1L
            var renderedFrames = 0

            while (sessionActive.get() && !tearingDown.get()) {
                if (isPaused) {
                    delay(20L)
                    continue
                }

                val elapsedActiveUs = ((System.nanoTime() / 1_000L) - baseWallPtsUs - currentPauseOffsetUs())
                    .coerceAtLeast(0L)
                if (elapsedActiveUs > durationUs) {
                    break
                }

                val waitUs = nextFrameTargetUs - elapsedActiveUs
                if (waitUs > 2_000L) {
                    val waitMs = (waitUs / 1_000L).coerceAtMost(20L)
                    SystemClock.sleep(waitMs)
                    continue
                }

                // Drive BOTH content time and presentation timestamp from exact wall-clock activeUs
                // so heavy frames never cause slow-motion video drift behind real-time audio!
                val sampleTimeUs = elapsedActiveUs.coerceIn(0L, durationUs)
                val frameBitmap = localFrameRenderer.renderFrame(sampleTimeUs)
                val candidateWallPtsUs = baseWallPtsUs + currentPauseOffsetUs() + sampleTimeUs
                val wallPtsUs = if (candidateWallPtsUs <= lastRenderedWallPtsUs) {
                    lastRenderedWallPtsUs + 1L
                } else {
                    candidateWallPtsUs
                }
                lastRenderedWallPtsUs = wallPtsUs
                localEgl.drawFrame(frameBitmap, wallPtsUs)

                renderedFrames++
                currentFrameCount = renderedFrames
                currentProgress = (sampleTimeUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 0.99f)
                currentStage = if (isPaused) {
                    "Paused • Frame $renderedFrames"
                } else {
                    "Exporting in background • Frame $renderedFrames"
                }

                nextFrameTargetUs += frameIntervalUs
                // Catch up target slot cleanly if rendering fell behind real time
                val postRenderActiveUs = ((System.nanoTime() / 1_000L) - baseWallPtsUs - currentPauseOffsetUs())
                    .coerceAtLeast(0L)
                if (nextFrameTargetUs < postRenderActiveUs - frameIntervalUs) {
                    nextFrameTargetUs = postRenderActiveUs
                }
            }

            if (sessionActive.get() && !tearingDown.get()) {
                // Push exact final frame at durationUs so total length matches project duration 1:1
                val finalBitmap = localFrameRenderer.renderFrame(durationUs)
                val finalPtsUs = maxOf(
                    lastRenderedWallPtsUs + 1L,
                    baseWallPtsUs + currentPauseOffsetUs() + durationUs
                )
                localEgl.drawFrame(finalBitmap, finalPtsUs)
                delay(220L)
                completedNaturally = true
                elapsedSeconds = totalDurationSeconds
                currentProgress = 1f
                stopRecording(fatalError = null, savePartial = true)
            }
        } catch (t: Throwable) {
            startBarrier.countDown()
            if (!tearingDown.get()) {
                stopRecording(
                    fatalError = t.message ?: "Frame rendering failed during export.",
                    savePartial = false
                )
            }
        } finally {
            startBarrier.countDown()
            synchronized(teardownLock) {
                runCatching { localFrameRenderer?.close() }
                runCatching { localEgl?.close() }
                if (frameRenderer === localFrameRenderer) frameRenderer = null
                if (eglRenderer === localEgl) eglRenderer = null
            }
        }
    }

    private fun resolveNativeAudioFormat(): Pair<Int, Int> {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager
        val mixerRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it == 44_100 || it == 48_000 }
            ?: EncodingSpec.AUDIO_SAMPLE_RATE
        val effectiveChannels = if (
            AudioRecord.getMinBufferSize(
                mixerRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ) > 0
        ) {
            2
        } else {
            1
        }
        val effectiveMask = if (effectiveChannels == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val effectiveRate = if (
            AudioRecord.getMinBufferSize(
                mixerRate,
                effectiveMask,
                AudioFormat.ENCODING_PCM_16BIT
            ) > 0
        ) {
            mixerRate
        } else {
            EncodingSpec.AUDIO_SAMPLE_RATE
        }
        return effectiveRate to effectiveChannels
    }

    private fun publishLiveState() {
        RecordingSessionManager.updateState(
            RecordingSessionState.Recording(
                elapsedSeconds = elapsedSeconds,
                totalDurationSeconds = totalDurationSeconds,
                progress = currentProgress,
                stage = if (isPaused) "Export paused" else currentStage,
                currentFrame = currentFrameCount,
                totalFrames = totalFrameCount,
                outputPath = currentOutputPath.orEmpty(),
                summaryText = activeSummary,
                videoEncoderUsed = activeVideoCodecName,
                audioEncoderUsed = activeAudioCodecName,
                isPaused = isPaused,
                sessionId = currentSessionId.orEmpty()
            )
        )
    }

    private fun stopRecording(fatalError: String?, savePartial: Boolean) {
        if (!tearingDown.compareAndSet(false, true)) return
        RecordingSessionManager.updateState(RecordingSessionState.Stopping())
        timerJob?.cancel()
        timerJob = null
        val jobToJoin = renderJob
        renderJob = null
        val completedPath = currentOutputPath
        val completedSessionId = currentSessionId ?: UUID.randomUUID().toString()
        val exportMeta = activeExport

        serviceScope.launch(Dispatchers.IO) {
            runCatching { jobToJoin?.cancel() }
            runCatching { jobToJoin?.join() }
            performTeardown(fatalError, completedPath, completedSessionId, exportMeta, savePartial)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun performTeardown(
        fatalError: String?,
        completedPath: String?,
        completedSessionId: String,
        exportMeta: PendingProjectExport?,
        savePartial: Boolean
    ) {
        try {
            var hasSamples = false
            val outW = videoEncoder?.configuredWidth ?: exportMeta?.outputWidth ?: 0
            val outH = videoEncoder?.configuredHeight ?: exportMeta?.outputHeight ?: 0

            synchronized(teardownLock) {
                runCatching { audioMixer?.stop() }
                audioMixer = null

                runCatching { frameRenderer?.close() }
                frameRenderer = null

                runCatching { eglRenderer?.close() }
                eglRenderer = null

                runCatching { cropRenderer?.stop() }
                cropRenderer = null

                runCatching { videoEncoder?.stop() }
                videoEncoder = null

                runCatching { audioEncoder?.stop() }
                audioEncoder = null

                projectionCallback?.let { cb ->
                    runCatching { projection?.unregisterCallback(cb) }
                }
                projectionCallback = null

                runCatching { projection?.stop() }
                projection = null

                muxer?.let { activeMuxer ->
                    runCatching { activeMuxer.stopAndRelease() }
                    hasSamples = activeMuxer.hasRecordedSamples()
                }
                muxer = null
            }

            if (fatalError == null && savePartial && completedPath != null && exportMeta != null) {
                val outFile = File(completedPath)
                if (outFile.exists() && outFile.length() > 0L && hasSamples) {
                    val fileSizeBytes = outFile.length()
                    val savedUri = ExportMediaUtils.publishToGallery(
                        applicationContext,
                        outFile,
                        exportMeta.displayName
                    )
                    runCatching { outFile.delete() }
                    RecordingSessionManager.updateState(
                        RecordingSessionState.Completed(
                            sessionId = completedSessionId,
                            uri = savedUri,
                            displayName = exportMeta.displayName,
                            widthPx = outW,
                            heightPx = outH,
                            fps = exportMeta.fps,
                            fileSizeBytes = fileSizeBytes,
                            videoEncoderUsed = activeVideoCodecName.ifBlank { "H.265 (HEVC)" },
                            audioEncoderUsed = activeAudioCodecName.ifBlank { "AAC 48 kHz" }
                        )
                    )
                    if (!RecordingSessionManager.isAppInForeground) {
                        postExportCompleteNotification(exportMeta.displayName, savedUri)
                    }
                } else {
                    runCatching { outFile.delete() }
                    RecordingSessionManager.updateState(
                        RecordingSessionState.Error("Export produced no encoded frames.")
                    )
                }
            } else if (fatalError != null) {
                completedPath?.let { path -> runCatching { File(path).delete() } }
                RecordingSessionManager.updateState(RecordingSessionState.Error(fatalError))
            } else {
                completedPath?.let { path -> runCatching { File(path).delete() } }
                RecordingSessionManager.updateState(RecordingSessionState.Idle)
            }
        } finally {
            RecordingSessionManager.clearActiveSession(completedSessionId)
            currentSessionId = null
            currentOutputPath = null
            activeExport = null
            sessionActive.set(false)
            teardownLatch?.countDown()
        }
    }

    private fun postExportCompleteNotification(displayName: String, uri: Uri?) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            COMPLETE_CHANNEL_ID,
            getString(R.string.export_complete_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        manager.createNotificationChannel(channel)

        val openIntent = if (uri != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val pending = PendingIntent.getActivity(
            this,
            COMPLETE_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, COMPLETE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.export_complete_title))
            .setContentText(displayName)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(COMPLETE_NOTIFICATION_ID, notification) }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(paused: Boolean) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            nm.notify(
                NOTIFICATION_ID,
                createNotification(
                    elapsedFormatted = formatElapsed(elapsedSeconds),
                    totalFormatted = formatElapsed(totalDurationSeconds),
                    paused = paused
                )
            )
        }
    }

    private fun createNotification(
        elapsedFormatted: String,
        totalFormatted: String,
        paused: Boolean
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = Intent(this, EncodingForegroundService::class.java).apply {
            action = ACTION_PAUSE
        }
        val pausePending = PendingIntent.getService(
            this,
            2,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val resumeIntent = Intent(this, EncodingForegroundService::class.java).apply {
            action = ACTION_RESUME
        }
        val resumePending = PendingIntent.getService(
            this,
            3,
            resumeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, EncodingForegroundService::class.java).apply {
            action = ACTION_STOP
            currentSessionId?.let { putExtra(EXTRA_SESSION_ID, it) }
        }
        val stopRequestCode = currentSessionId?.let { (it.hashCode() and 0x7FFFFFFF).coerceAtLeast(1) } ?: 1
        val stopPending = PendingIntent.getService(
            this,
            stopRequestCode,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dotRes = if (paused) android.R.drawable.presence_away else android.R.drawable.presence_busy
        val toggleText = if (paused) {
            getString(R.string.notification_action_continue)
        } else {
            getString(R.string.notification_action_pause)
        }
        val togglePending = if (paused) resumePending else pausePending
        val toggleBg = if (paused) R.drawable.bg_notif_pill_resume else R.drawable.bg_notif_pill_pause
        val pct = (currentProgress * 100f).toInt().coerceIn(0, 100)
        val timerText = "$elapsedFormatted / $totalFormatted ($pct%)"

        val compactViews = RemoteViews(packageName, R.layout.notification_recording_compact).apply {
            setImageViewResource(R.id.notif_compact_dot, dotRes)
            setTextViewText(R.id.notif_compact_timer, timerText)
            setTextViewText(R.id.notif_compact_pause_resume, toggleText)
            setInt(R.id.notif_compact_pause_resume, "setBackgroundResource", toggleBg)
            setOnClickPendingIntent(R.id.notif_compact_pause_resume, togglePending)
            setTextViewText(R.id.notif_compact_stop, getString(R.string.notification_action_stop))
            setOnClickPendingIntent(R.id.notif_compact_stop, stopPending)
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openPending)
            .setOnlyAlertOnce(true)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(compactViews)
            .setOngoing(true)
            .build()
    }

    private fun formatElapsed(totalSeconds: Long): String {
        val safe = totalSeconds.coerceAtLeast(0L)
        val hrs = safe / 3600
        val mins = (safe % 3600) / 60
        val secs = safe % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopRecording(fatalError = "Export foreground service timed out.", savePartial = false)
        super.onTimeout(startId, fgsType)
    }

    override fun onDestroy() {
        if (sessionActive.get() || tearingDown.get()) {
            stopRecording(fatalError = null, savePartial = false)
            runCatching { teardownLatch?.await(3_500, TimeUnit.MILLISECONDS) }
        }
        serviceScope.cancel()
        super.onDestroy()
    }
}
