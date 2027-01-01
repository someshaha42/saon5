package com.example.features.eraser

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
 * Persistent foreground service (`dataSync`) executing offline LaMa-ONNX object erasure
 * so active jobs finish cleanly even if the user navigates away from the Eraser tab.
 */
class EraserForegroundService : Service() {

    companion object {
        const val ACTION_START_ERASE = "com.example.eraser.ACTION_START_ERASE"
        private const val EXTRA_JOB_ID = "extra_job_id"
        private const val EXTRA_IMAGE_URI = "extra_image_uri"
        private const val EXTRA_IMAGE_NAME = "extra_image_name"
        private const val EXTRA_IS_LOCAL = "extra_is_local"

        private const val CHANNEL_ID = "s5_editor_eraser_processing"
        private const val NOTIFICATION_ID = 4301

        fun createStartIntent(
            context: Context,
            jobId: String,
            imageUriString: String,
            imageDisplayName: String,
            isLocalFile: Boolean
        ): Intent = Intent(context, EraserForegroundService::class.java).apply {
            action = ACTION_START_ERASE
            putExtra(EXTRA_JOB_ID, jobId)
            putExtra(EXTRA_IMAGE_URI, imageUriString)
            putExtra(EXTRA_IMAGE_NAME, imageDisplayName)
            putExtra(EXTRA_IS_LOCAL, isLocalFile)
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
        if (intent?.action != ACTION_START_ERASE) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: run {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val uriStr = intent.getStringExtra(EXTRA_IMAGE_URI) ?: run {
            EraserSessionManager.onProcessingError("Eraser Failed", "Missing image URI.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val name = intent.getStringExtra(EXTRA_IMAGE_NAME) ?: "image.png"
        val isLocal = intent.getBooleanExtra(EXTRA_IS_LOCAL, false)

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Preparing $name…", 2),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        serviceScope.launch {
            runEraseJob(jobId, Uri.parse(uriStr), name, isLocal, startId)
        }
        return START_NOT_STICKY
    }

    private fun runEraseJob(
        jobId: String,
        uri: Uri,
        name: String,
        isLocal: Boolean,
        startId: Int
    ) {
        try {
            val mgr = EraserSessionManager.getModelManager(applicationContext)
            val modelFile = mgr.getModelFile() ?: run {
                EraserSessionManager.onProcessingError(
                    "Model Missing",
                    "Import lama_fp32.onnx offline inside the Eraser tab first."
                )
                return
            }
            val strokes = EraserSessionManager.pendingJobStrokes
            if (strokes.isEmpty()) {
                EraserSessionManager.onProcessingError("Mask Empty", "Paint over the object to erase.")
                return
            }

            updateProgress(jobId, 6, "Decoding full-resolution image…", name)
            val bitmap = LamaInpaintingEngine.decodeImageFullResolution(applicationContext, uri, isLocal)
                ?: run {
                    EraserSessionManager.onProcessingError("Image Read Failed", "Could not decode the selected image.")
                    return
                }

            val outPng = mgr.createOutputPngFile(jobId)
            val engine = LamaInpaintingEngine(applicationContext)
            val outcome = try {
                engine.runErase(
                    sourceBitmap = bitmap,
                    strokes = strokes,
                    modelFile = modelFile,
                    outputPngFile = outPng
                ) { pct, stage, curPss, peakPss ->
                    updateProgress(jobId, pct, stage, name, curPss, peakPss)
                }
            } finally {
                bitmap.recycle()
            }

            val resultItem = EraserResultItem(
                id = jobId,
                outputPngPath = outcome.outputPngFile.absolutePath,
                sourceLabel = name,
                width = outcome.width,
                height = outcome.height,
                fileSizeBytes = outcome.fileSizeBytes,
                cropInfo = outcome.cropInfo,
                elapsedMs = outcome.elapsedMs,
                memoryStats = outcome.memoryStats,
                createdAtMillis = System.currentTimeMillis()
            )
            EraserSessionManager.onProcessingSuccess(resultItem)
        } catch (t: Throwable) {
            EraserSessionManager.onProcessingError(
                title = "Object Erase Failed",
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
        curPss: Float = 0f,
        peakPss: Float = 0f
    ) {
        EraserSessionManager.onProcessingProgress(jobId, pct, stage, sourceLabel, curPss, peakPss)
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
            .setContentTitle(getString(R.string.eraser_notification_title))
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
            getString(R.string.eraser_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress for offline object erasure jobs"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
