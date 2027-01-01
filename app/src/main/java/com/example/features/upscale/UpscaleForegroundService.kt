package com.example.features.upscale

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
 * Persistent foreground service (`dataSync`) executing offline Real-ESRGAN x4plus upscaling.
 */
class UpscaleForegroundService : Service() {

    companion object {
        const val ACTION_START_UPSCALE = "com.example.upscale.ACTION_START_UPSCALE"
        private const val EXTRA_JOB_ID = "extra_job_id"
        private const val EXTRA_IMAGE_URI = "extra_image_uri"
        private const val EXTRA_IMAGE_NAME = "extra_image_name"

        private const val CHANNEL_ID = "s5_editor_upscale_processing"
        private const val NOTIFICATION_ID = 4401

        fun createStartIntent(
            context: Context,
            jobId: String,
            imageUriString: String,
            imageDisplayName: String
        ): Intent = Intent(context, UpscaleForegroundService::class.java).apply {
            action = ACTION_START_UPSCALE
            putExtra(EXTRA_JOB_ID, jobId)
            putExtra(EXTRA_IMAGE_URI, imageUriString)
            putExtra(EXTRA_IMAGE_NAME, imageDisplayName)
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
        if (intent?.action != ACTION_START_UPSCALE) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: run {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val uriStr = intent.getStringExtra(EXTRA_IMAGE_URI) ?: run {
            UpscaleSessionManager.onProcessingError("Upscale Failed", "Missing image URI.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val name = intent.getStringExtra(EXTRA_IMAGE_NAME) ?: "image.png"

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Preparing $name…", 2),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        serviceScope.launch {
            runUpscaleJob(jobId, Uri.parse(uriStr), name, startId)
        }
        return START_NOT_STICKY
    }

    private fun runUpscaleJob(
        jobId: String,
        uri: Uri,
        name: String,
        startId: Int
    ) {
        try {
            val mgr = UpscaleSessionManager.getModelManager(applicationContext)
            val modelFile = mgr.getModelFile() ?: run {
                UpscaleSessionManager.onProcessingError(
                    "Model Missing",
                    "Could not load the built-in Real-ESRGAN General x4v3 model."
                )
                return
            }

            updateProgress(jobId, 6, "Decoding source image…", name)
            val bitmap = RealEsrganEngine.decodeImageFullResolution(applicationContext, uri)
                ?: run {
                    UpscaleSessionManager.onProcessingError("Image Read Failed", "Could not decode the selected image.")
                    return
                }

            val outPng = mgr.createOutputPngFile(jobId)
            val engine = RealEsrganEngine(applicationContext)
            val outcome = try {
                engine.runUpscale(
                    sourceBitmap = bitmap,
                    modelFile = modelFile,
                    outputPngFile = outPng
                ) { pct, stage, curPss, peakPss ->
                    updateProgress(jobId, pct, stage, name, curPss, peakPss)
                }
            } finally {
                bitmap.recycle()
            }

            val item = UpscaleResultItem(
                id = jobId,
                outputPngPath = outcome.outputPngFile.absolutePath,
                sourceLabel = name,
                sourceWidth = outcome.sourceWidth,
                sourceHeight = outcome.sourceHeight,
                width = outcome.width,
                height = outcome.height,
                fileSizeBytes = outcome.fileSizeBytes,
                tileSummary = outcome.tileSummary,
                elapsedMs = outcome.elapsedMs,
                memoryStats = outcome.memoryStats,
                createdAtMillis = System.currentTimeMillis()
            )
            UpscaleSessionManager.onProcessingSuccess(item)
        } catch (t: Throwable) {
            UpscaleSessionManager.onProcessingError(
                title = "Upscale Failed",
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
        UpscaleSessionManager.onProcessingProgress(jobId, pct, stage, sourceLabel, curPss, peakPss)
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
            .setContentTitle(getString(R.string.upscale_notification_title))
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
            getString(R.string.upscale_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress for offline 4x image upscaling jobs"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
