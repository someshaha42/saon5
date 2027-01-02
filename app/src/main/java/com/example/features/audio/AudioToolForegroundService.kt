package com.example.features.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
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
 * Persistent `dataSync` foreground service that runs Audio Separation (HTDemucs) or
 * Noise Removal (DPDFNet) safely in the background with live progress notifications.
 */
class AudioToolForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START_JOB) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: return START_NOT_STICKY
        val taskName = intent.getStringExtra(EXTRA_TASK_TYPE) ?: AudioTaskType.SEPARATION.name
        val taskType = runCatching { AudioTaskType.valueOf(taskName) }.getOrDefault(AudioTaskType.SEPARATION)
        val inputUriString = intent.getStringExtra(EXTRA_INPUT_URI) ?: return START_NOT_STICKY
        val sourceLabel = intent.getStringExtra(EXTRA_SOURCE_LABEL) ?: "Audio"

        val startTitle = when (taskType) {
            AudioTaskType.SEPARATION -> "Audio Separation"
            AudioTaskType.NOISE_REMOVE -> "Noise Remover"
            AudioTaskType.ENHANCE_SPEECH -> "Enhanced Speech"
            AudioTaskType.MOSSFORMER_SE -> "MossFormer2 SE 48K"
        }
        startForeground(NOTIFICATION_ID, buildNotification(startTitle, "Starting…", 2))

        scope.launch {
            try {
                val mm = AudioToolSessionManager.getModelManager(applicationContext)
                val targetRate = when (taskType) {
                    AudioTaskType.SEPARATION -> AudioToolSpec.HTDEMUCS_SAMPLE_RATE
                    AudioTaskType.NOISE_REMOVE -> AudioToolSpec.DPDFNET_SAMPLE_RATE
                    AudioTaskType.ENHANCE_SPEECH -> AudioToolSpec.DPDFNET_SAMPLE_RATE
                    AudioTaskType.MOSSFORMER_SE -> AudioToolSpec.MOSSFORMER_SAMPLE_RATE
                }
                val targetChannels = when (taskType) {
                    AudioTaskType.SEPARATION -> AudioToolSpec.HTDEMUCS_CHANNELS
                    AudioTaskType.NOISE_REMOVE -> AudioToolSpec.DPDFNET_CHANNELS
                    AudioTaskType.ENHANCE_SPEECH -> AudioToolSpec.DPDFNET_CHANNELS
                    AudioTaskType.MOSSFORMER_SE -> AudioToolSpec.MOSSFORMER_CHANNELS
                }

                val modelFile = when (taskType) {
                    AudioTaskType.SEPARATION -> mm.getModelFile(AudioModelRole.SEPARATION)
                        ?: throw IllegalStateException("${AudioToolModelManager.roleDisplayName(AudioModelRole.SEPARATION)} model is not imported yet.")
                    AudioTaskType.NOISE_REMOVE -> mm.getModelFile(AudioModelRole.NOISE_REMOVER)
                        ?: throw IllegalStateException("${AudioToolModelManager.roleDisplayName(AudioModelRole.NOISE_REMOVER)} model is not imported yet.")
                    AudioTaskType.ENHANCE_SPEECH -> null // Built-in DeepFilterNet3 INT8 assets
                    AudioTaskType.MOSSFORMER_SE -> mm.getModelFile(AudioModelRole.MOSSFORMER_SE)
                        ?: throw IllegalStateException("${AudioToolModelManager.roleDisplayName(AudioModelRole.MOSSFORMER_SE)} model is not imported yet.")
                }

                val decodeStage = "Extracting audio (${targetRate / 1000.0} kHz)…"
                AudioToolSessionManager.updateProcessingProgress(jobId, taskType, 5, decodeStage, sourceLabel)
                updateNotification(startTitle, decodeStage, 5)

                val decoded = AudioStreamDecoder.decode(
                    context = applicationContext,
                    uri = Uri.parse(inputUriString),
                    targetSampleRate = targetRate,
                    targetChannels = targetChannels
                ) { pct ->
                    val scaled = 5 + (pct * 15 / 100)
                    AudioToolSessionManager.updateProcessingProgress(
                        jobId = jobId,
                        taskType = taskType,
                        percent = scaled,
                        stage = "Extracting audio… $pct%",
                        sourceLabel = sourceLabel
                    )
                }

                val engineResult = when (taskType) {
                    AudioTaskType.SEPARATION -> AudioInferenceEngine().runSeparation(
                        modelFile = modelFile!!,
                        decoded = decoded,
                        outputDir = mm.getResultsDir(),
                        jobId = jobId
                    ) { pct, stage, curPss, peakPss ->
                        AudioToolSessionManager.updateProcessingProgress(
                            jobId, taskType, pct, stage, sourceLabel, curPss, peakPss
                        )
                        updateNotification(startTitle, stage, pct)
                    }
                    AudioTaskType.NOISE_REMOVE -> AudioInferenceEngine().runNoiseRemove(
                        modelFile = modelFile!!,
                        decoded = decoded,
                        outputDir = mm.getResultsDir(),
                        jobId = jobId
                    ) { pct, stage, curPss, peakPss ->
                        AudioToolSessionManager.updateProcessingProgress(
                            jobId, taskType, pct, stage, sourceLabel, curPss, peakPss
                        )
                        updateNotification(startTitle, stage, pct)
                    }
                    AudioTaskType.ENHANCE_SPEECH -> DeepFilterNet3Engine(applicationContext).runEnhanceSpeech(
                        decoded = decoded,
                        outputDir = mm.getResultsDir(),
                        jobId = jobId
                    ) { pct, stage, curPss, peakPss ->
                        AudioToolSessionManager.updateProcessingProgress(
                            jobId, taskType, pct, stage, sourceLabel, curPss, peakPss
                        )
                        updateNotification(startTitle, stage, pct)
                    }
                    AudioTaskType.MOSSFORMER_SE -> MossFormer2SeEngine().runEnhance48k(
                        modelFile = modelFile!!,
                        decoded = decoded,
                        outputDir = mm.getResultsDir(),
                        jobId = jobId
                    ) { pct, stage, curPss, peakPss ->
                        AudioToolSessionManager.updateProcessingProgress(
                            jobId, taskType, pct, stage, sourceLabel, curPss, peakPss
                        )
                        updateNotification(startTitle, stage, pct)
                    }
                }

                val now = System.currentTimeMillis()
                val items = engineResult.outputs.mapIndexed { idx, out ->
                    AudioOutputItem(
                        id = "${jobId}_$idx",
                        taskType = taskType,
                        stemLabel = out.stemLabel,
                        sourceLabel = sourceLabel,
                        wavFilePath = out.wavFile.absolutePath,
                        sampleRate = out.sampleRate,
                        channelCount = out.channelCount,
                        durationMs = out.durationMs,
                        fileSizeBytes = out.wavFile.length(),
                        elapsedMs = engineResult.elapsedMs,
                        memoryStats = engineResult.memoryStats,
                        createdAtMillis = now
                    )
                }

                val banner = when (taskType) {
                    AudioTaskType.SEPARATION -> "Separated into ${items.size} stems (native 44.1 kHz WAV)."
                    AudioTaskType.NOISE_REMOVE -> "Noise removed (native 48 kHz WAV)."
                    AudioTaskType.ENHANCE_SPEECH -> "Speech enhanced with DeepFilterNet3 (48 kHz WAV)."
                    AudioTaskType.MOSSFORMER_SE -> "Speech enhanced with MossFormer2-SE-48K (48 kHz WAV)."
                }
                AudioToolSessionManager.completeJob(applicationContext, items, banner)
            } catch (t: Throwable) {
                AudioToolSessionManager.failJob(
                    title = "$startTitle Failed",
                    message = t.message ?: "Unexpected error during audio processing."
                )
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.audio_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification(title: String, text: String, progress: Int) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, text, progress))
    }

    private fun buildNotification(title: String, text: String, progress: Int): Notification {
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
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .build()
    }

    companion object {
        const val ACTION_START_JOB = "com.example.features.audio.ACTION_START_JOB"
        const val EXTRA_JOB_ID = "extra_job_id"
        const val EXTRA_TASK_TYPE = "extra_task_type"
        const val EXTRA_INPUT_URI = "extra_input_uri"
        const val EXTRA_SOURCE_LABEL = "extra_source_label"
        private const val CHANNEL_ID = "s5_audio_tool_channel"
        private const val NOTIFICATION_ID = 4209
    }
}
