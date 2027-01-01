package com.example.features.remover

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Persistent foreground service (`dataSync`) executing the routed withoutBG ONNX
 * inference pipeline so background removal continues safely even when the user
 * navigates away from the Remover screen or backgrounds the app.
 */
class RemoverForegroundService : Service() {

    companion object {
        const val ACTION_START_REMOVE = "com.example.remover.ACTION_START_REMOVE"
        private const val EXTRA_JOB_ID = "extra_job_id"
        private const val EXTRA_MEDIA_URI = "extra_media_uri"
        private const val EXTRA_MEDIA_NAME = "extra_media_name"
        private const val EXTRA_MEDIA_MODE = "extra_media_mode"
        private const val EXTRA_FRAME_MS = "extra_frame_ms"

        private const val CHANNEL_ID = "s5_editor_remover_processing"
        private const val NOTIFICATION_ID = 4201

        fun createStartIntent(
            context: Context,
            jobId: String,
            mediaUriString: String,
            mediaDisplayName: String,
            mediaMode: RemoverMediaMode,
            frameTimestampMs: Long
        ): Intent = Intent(context, RemoverForegroundService::class.java).apply {
            action = ACTION_START_REMOVE
            putExtra(EXTRA_JOB_ID, jobId)
            putExtra(EXTRA_MEDIA_URI, mediaUriString)
            putExtra(EXTRA_MEDIA_NAME, mediaDisplayName)
            putExtra(EXTRA_MEDIA_MODE, mediaMode.name)
            putExtra(EXTRA_FRAME_MS, frameTimestampMs)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START_REMOVE) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: run {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val mediaUriStr = intent.getStringExtra(EXTRA_MEDIA_URI) ?: run {
            RemoverSessionManager.onProcessingError("Remover Failed", "Missing media URI.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val mediaName = intent.getStringExtra(EXTRA_MEDIA_NAME) ?: "image"
        val mode = runCatching {
            RemoverMediaMode.valueOf(intent.getStringExtra(EXTRA_MEDIA_MODE) ?: RemoverMediaMode.PHOTO.name)
        }.getOrDefault(RemoverMediaMode.PHOTO)
        val frameMs = intent.getLongExtra(EXTRA_FRAME_MS, 0L)

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Preparing $mediaName…", 2),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        serviceScope.launch {
            runJob(jobId, Uri.parse(mediaUriStr), mediaName, mode, frameMs, startId)
        }
        return START_NOT_STICKY
    }

    private fun runJob(
        jobId: String,
        mediaUri: Uri,
        mediaName: String,
        mode: RemoverMediaMode,
        frameMs: Long,
        startId: Int
    ) {
        try {
            val mgr = RemoverSessionManager.getModelManager(applicationContext)
            val backboneFile = mgr.getComponentFile(RemoverComponentRole.BACKBONE)
            val mattingFile = mgr.getComponentFile(RemoverComponentRole.MATTING)
            val birefnetFile = mgr.getComponentFile(RemoverComponentRole.BIREFNET)
            val sidecarFile = mgr.getComponentFile(RemoverComponentRole.SIDECAR_METADATA)
            val configFile = mgr.getComponentFile(RemoverComponentRole.VERSION_CONFIG)

            val hasWithoutBgPipeline = backboneFile != null && mattingFile != null && birefnetFile != null
            val u2netpFile = if (!hasWithoutBgPipeline) {
                mgr.ensureBuiltInU2NetPExtracted()
            } else {
                null
            }

            if (!hasWithoutBgPipeline && u2netpFile == null) {
                RemoverSessionManager.onProcessingError(
                    "Model Unavailable",
                    "Built-in U²-NetP model could not be extracted. You can also import the 6-file v4 ZIP archive."
                )
                return
            }

            updateProgress(
                jobId = jobId,
                pct = 5,
                stage = if (mode == RemoverMediaMode.VIDEO) {
                    "Extracting video frame at ${formatMs(frameMs)}…"
                } else {
                    "Decoding full-resolution photo…"
                },
                sourceLabel = mediaName,
                mode = mode
            )

            val bitmap = if (mode == RemoverMediaMode.VIDEO) {
                WithoutBgOnnxEngine.extractVideoFrameAt(applicationContext, mediaUri, frameMs)
            } else {
                WithoutBgOnnxEngine.decodePhotoFullResolution(applicationContext, mediaUri)
            } ?: run {
                RemoverSessionManager.onProcessingError(
                    "Media Read Failed",
                    if (mode == RemoverMediaMode.VIDEO) "Could not extract the selected video frame."
                    else "Could not decode the selected photo."
                )
                return
            }

            val outPng = mgr.createOutputPngFile(jobId)
            val engine = WithoutBgOnnxEngine(applicationContext)
            val outcome = try {
                if (hasWithoutBgPipeline) {
                    engine.runPipeline(
                        sourceBitmap = bitmap,
                        outputPngFile = outPng,
                        backboneFile = backboneFile!!,
                        mattingFile = mattingFile!!,
                        birefnetFile = birefnetFile!!,
                        sidecarFile = sidecarFile,
                        configFile = configFile
                    ) { pct, stage, branch, category, curPss, peakPss ->
                        updateProgress(jobId, pct, stage, mediaName, mode, branch, category, curPss, peakPss)
                    }
                } else {
                    engine.runU2NetP(
                        sourceBitmap = bitmap,
                        outputPngFile = outPng,
                        u2netpFile = u2netpFile!!
                    ) { pct, stage, branch, category, curPss, peakPss ->
                        updateProgress(jobId, pct, stage, mediaName, mode, branch, category, curPss, peakPss)
                    }
                }
            } finally {
                bitmap.recycle()
            }

            val resultItem = RemoverResultItem(
                id = jobId,
                outputPngPath = outcome.outputPngFile.absolutePath,
                sourceLabel = mediaName,
                mediaMode = mode,
                frameTimestampMs = if (mode == RemoverMediaMode.VIDEO) frameMs else null,
                width = outcome.width,
                height = outcome.height,
                fileSizeBytes = outcome.fileSizeBytes,
                branch = outcome.branch,
                routedCategory = outcome.routedCategory,
                routeConfidence = outcome.routeConfidence,
                elapsedMs = outcome.elapsedMs,
                memoryStats = outcome.memoryStats,
                createdAtMillis = System.currentTimeMillis()
            )
            RemoverSessionManager.onProcessingSuccess(resultItem)
        } catch (t: Throwable) {
            RemoverSessionManager.onProcessingError(
                title = "Background Removal Failed",
                message = t.message ?: "Unexpected ONNX inference error."
            )
        } finally {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
    }

    private fun updateProgress(
        jobId: String,
        pct: Int,
        stage: String,
        sourceLabel: String,
        mode: RemoverMediaMode,
        branch: RemoverRouteBranch? = null,
        category: String? = null,
        curPss: Float = 0f,
        peakPss: Float = 0f
    ) {
        RemoverSessionManager.onProcessingProgress(
            jobId = jobId,
            progressPercent = pct,
            stage = stage,
            sourceLabel = sourceLabel,
            mediaMode = mode,
            activeBranch = branch,
            routedCategory = category,
            currentPssMb = curPss,
            peakPssMb = peakPss
        )
        notificationManager.notify(NOTIFICATION_ID, buildNotification(stage, pct))
    }

    private fun buildNotification(stage: String, progressPercent: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.remover_notification_title))
            .setContentText(stage)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPercent.coerceIn(0, 100), false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.remover_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress for local background removal jobs"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun formatMs(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(0L)
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
