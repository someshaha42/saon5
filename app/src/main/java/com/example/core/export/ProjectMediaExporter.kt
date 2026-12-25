package com.example.core.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import com.example.core.platform.AndroidPlatformCompat
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.core.model.CanvasBackgroundMode
import com.example.core.model.CanvasExportBackground
import com.example.core.model.DrawingLayerData
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.EffectPlacement
import com.example.core.model.ExportFormatOption
import com.example.core.model.FilterSettings
import com.example.core.model.LayerType
import com.example.core.model.ProjectExportConfig
import com.example.core.model.TextAlignMode
import com.example.core.model.TextCaseMode
import com.example.core.service.ClipSpeedCurveService
import com.example.core.service.KeyframeInterpolationService
import com.example.core.service.SelectionService
import com.example.features.drawing.DrawingCanvasEngine
import com.example.features.editor.LayerEraserMaskRenderer
import com.example.features.editor.LayerMaskRenderer
import com.example.features.panels.findCanvasReferenceLayer
import com.example.core.storage.SourceMediaResolver
import com.example.features.panels.tools.EmbossLayerSourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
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
 * Real on-device exporter producing playable H.264/AVC MP4 video (+ optional AAC-LC audio) saved in Movies/S5Editor via MediaStore.
 */
object ProjectMediaExporter {

    private const val GALLERY_ALBUM = "S5Editor"
    private const val VIDEO_MIME = "video/avc"
    private const val AUDIO_MIME = "audio/mp4a-latm"

    fun resolveExportDimensions(
        aspectRatio: Float,
        config: ProjectExportConfig
    ): Pair<Int, Int> {
        val ratio = aspectRatio.coerceIn(0.3f, 3.0f)
        val longTarget = max(config.widthPx, config.heightPx).coerceIn(320, 3840)
        val shortTarget = min(config.widthPx, config.heightPx).coerceIn(240, 2160)
        val rawW: Float
        val rawH: Float
        if (ratio >= 1f) {
            rawW = longTarget.toFloat()
            rawH = rawW / ratio
        } else {
            // Preserve crisp portrait resolution inside the configured resolution budget
            val maxHeightForPortrait = max(longTarget, (shortTarget / ratio).roundToInt().coerceAtMost(longTarget))
            rawH = maxHeightForPortrait.toFloat()
            rawW = rawH * ratio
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

    private fun buildFileName(projectName: String, ext: String): String {
        val clean = projectName
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .trim('_')
            .ifBlank { "S5Project" }
            .take(24)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${clean}_${stamp}.$ext"
    }

    /**
     * Renders every real timeline frame + mixes optional audio into a playable H.264 MP4 saved in Movies/S5Editor.
     */
    suspend fun exportMp4Video(
        context: Context,
        project: EditorProject,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int,
        fallbackPreviewBitmap: Bitmap?,
        onProgress: (ExportProgressUpdate) -> Unit
    ): ExportOutputResult = FrameScopeExportAdapter.exportProject(
        context = context,
        project = project,
        previewFrameWidthPx = previewFrameWidthPx,
        previewFrameHeightPx = previewFrameHeightPx,
        fallbackPreviewBitmap = fallbackPreviewBitmap,
        onProgress = onProgress
    )

    private suspend fun legacyExportMp4VideoUnused(
        context: Context,
        project: EditorProject,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int,
        fallbackPreviewBitmap: Bitmap?,
        onProgress: (ExportProgressUpdate) -> Unit
    ): ExportOutputResult = withContext(Dispatchers.Default) {
        currentCoroutineContext().ensureActive()
        val config = project.exportConfig
        val (outW, outH) = resolveExportDimensions(project.resolvedAspectRatio(), config)
        val fps = config.frameRate.coerceAtLeast(1)
        val bitrateBps = (config.videoBitrateMbps * 1_000_000f).roundToInt().coerceIn(500_000, 40_000_000)
        // Strictly maintain Stereo (2 Channels: L/R) at 44,100 Hz (44 kHz), 96 kbps, hardware audio codecs only
        val targetChannels = 2
        val targetSampleRateHz = ProjectExportConfig.DEFAULT_SAMPLE_RATE_HZ
        val durationUs = project.endingPointUs.coerceAtLeast(1_000_000L)
        val totalFrames = max(1, ((durationUs.toDouble() / 1_000_000.0) * fps).roundToInt())
        val frameDurationUs = 1_000_000L / fps
        val specSummary = "$outW × $outH · $fps FPS · ${config.videoBitrateLabel} · ${config.audioBitrateLabel} · Media3 / System APIs"

        // Resolve source media on device: hide genuinely deleted files while keeping hidden/dot-prefixed/trashed copies.
        val resolvedMedia = SourceMediaResolver.resolveAll(context, project.layers)
        val effectiveLayers = project.layers.mapNotNull { layer ->
            val info = resolvedMedia[layer.id]
            when {
                info == null -> layer
                !info.exists -> null
                info.resolvedUri != null && info.resolvedUri != layer.mediaUri -> layer.copy(mediaUri = info.resolvedUri)
                else -> layer
            }
        }
        val effectiveProject = project.copy(layers = effectiveLayers, exportConfig = config)

        val tempVideoOnly = File(context.cacheDir, "s5_vid_${System.currentTimeMillis()}.mp4")
        val tempAudioFile = File(context.cacheDir, "s5_aud_${System.currentTimeMillis()}.m4a")
        val tempFinalFile = File(context.cacheDir, buildFileName(project.name, "mp4"))

        val exportFingerprint = ExportCacheStore.computeFingerprint(project.copy(exportConfig = config))

        var thumbnail: Bitmap? = null
        try {
            val audioSources = collectAudioLayers(context, effectiveProject)
            val hasAudio = audioSources.isNotEmpty()
            val videoProgressWeight = if (hasAudio) 0.86f else 0.94f
            val videoTarget = if (hasAudio) tempVideoOnly else tempFinalFile

            // PRIMARY PATH: Android Jetpack Media3 Transformer (100% system-managed codecs & muxing)
            val media3VideoLayer = Media3TransformerExporter.findEligibleVideoLayer(effectiveProject)
            val media3HandleAudioInline = media3VideoLayer != null && Media3TransformerExporter.canHandleAudioInline(
                videoLayer = media3VideoLayer,
                hasExternalAudioLayers = audioSources.any { it.layer.id != media3VideoLayer.id },
                videoLayerHasAudioTrack = audioSources.any { it.layer.id == media3VideoLayer.id }
            )
            if (media3VideoLayer != null && (media3HandleAudioInline || !hasAudio)) {
                val outcome = Media3TransformerExporter.exportVideo(
                    context = context,
                    videoLayer = media3VideoLayer,
                    handleAudioInline = media3HandleAudioInline,
                    removeAudio = !media3HandleAudioInline,
                    outputFile = tempFinalFile,
                    outW = outW,
                    outH = outH,
                    fps = fps,
                    bitrateBps = bitrateBps,
                    keyframeIntervalSec = config.keyframeIntervalSec,
                    totalFrames = totalFrames,
                    progressWeight = 0.94f,
                    specSummary = specSummary,
                    onProgress = onProgress
                )
                if (outcome is Media3ExportOutcome.Success) {
                    currentCoroutineContext().ensureActive()
                    val fileName = tempFinalFile.name
                    onProgress(
                        ExportProgressUpdate(
                            progress = 0.96f,
                            stageLabel = "Saving to Gallery...",
                            detailLabel = "Movies/$GALLERY_ALBUM",
                            currentFrame = totalFrames,
                            totalFrames = totalFrames
                        )
                    )
                    val uri = saveFileToMediaStore(
                        context = context,
                        sourceFile = tempFinalFile,
                        displayName = fileName,
                        mimeType = "video/mp4",
                        relativeFolder = Environment.DIRECTORY_MOVIES + "/$GALLERY_ALBUM",
                        mediaType = MediaStoreType.VIDEO
                    )
                    val sizeBytes = tempFinalFile.length().coerceAtLeast(1L)
                    val durationText = formatDuration(durationUs)
                    ExportCacheStore.saveExportMetadata(
                        context = context,
                        projectId = project.id,
                        fingerprint = exportFingerprint,
                        uri = uri,
                        displayName = fileName,
                        galleryFolder = "Movies/$GALLERY_ALBUM",
                        specSummary = specSummary,
                        sizeBytes = sizeBytes,
                        durationLabel = durationText,
                        mimeType = "video/mp4"
                    )
                    thumbnail = fallbackPreviewBitmap?.let { createThumbnail(it, 720) }
                    onProgress(
                        ExportProgressUpdate(
                            progress = 1f,
                            stageLabel = "Saved to Gallery!",
                            detailLabel = fileName,
                            currentFrame = totalFrames,
                            totalFrames = totalFrames
                        )
                    )
                    return@withContext ExportOutputResult(
                        uri = uri,
                        displayName = fileName,
                        galleryFolder = "Movies/$GALLERY_ALBUM",
                        specSummary = specSummary,
                        sizeBytes = sizeBytes,
                        sizeMb = sizeBytes / (1024f * 1024f),
                        mimeType = "video/mp4",
                        durationLabel = durationText,
                        previewBitmap = thumbnail
                    )
                }
                tempFinalFile.delete()
            }

            onProgress(
                ExportProgressUpdate(
                    progress = 0.03f,
                    stageLabel = "Preparing system encoder...",
                    detailLabel = specSummary,
                    currentFrame = 0,
                    totalFrames = totalFrames
                )
            )

            val renderer = ProjectFrameRenderer(
                context = context,
                project = effectiveProject,
                outW = outW,
                outH = outH,
                previewFrameW = previewFrameWidthPx.coerceAtLeast(1),
                previewFrameH = previewFrameHeightPx.coerceAtLeast(1),
                fallbackPreviewBitmap = fallbackPreviewBitmap
            )

            var videoEncodingFinished = false

            // Extract primary audio track via standard Android MediaExtractor/MediaMuxer in parallel.
            val audioReady: Boolean = coroutineScope {
                val audioDeferred = if (hasAudio) {
                    async(Dispatchers.IO) {
                        runCatching {
                            val primaryAudio = audioSources.first()
                            copyAudioTrackToM4a(
                                context = context,
                                uri = primaryAudio.uri,
                                maxDurationUs = durationUs,
                                outputFile = tempAudioFile
                            ) && tempAudioFile.exists() && tempAudioFile.length() > 0L
                        }.getOrElse { err ->
                            if (err is kotlinx.coroutines.CancellationException) {
                                throw err
                            }
                            false
                        }
                    }
                } else null

                try {
                    var exportedWithMedia3 = false
                    if (media3VideoLayer != null && hasAudio && !media3HandleAudioInline) {
                        val m3Outcome = Media3TransformerExporter.exportVideo(
                            context = context,
                            videoLayer = media3VideoLayer,
                            handleAudioInline = false,
                            removeAudio = true,
                            outputFile = videoTarget,
                            outW = outW,
                            outH = outH,
                            fps = fps,
                            bitrateBps = bitrateBps,
                            keyframeIntervalSec = config.keyframeIntervalSec,
                            totalFrames = totalFrames,
                            progressWeight = videoProgressWeight,
                            specSummary = specSummary,
                            onProgress = onProgress
                        )
                        exportedWithMedia3 = m3Outcome is Media3ExportOutcome.Success &&
                            videoTarget.exists() && videoTarget.length() > 0L
                        if (!exportedWithMedia3) {
                            videoTarget.delete()
                        }
                    }

                    // FALLBACK PATH: Standard Android MediaCodec Surface encoder + Canvas for multi-layer/masked scenes
                    if (!exportedWithMedia3) {
                        thumbnail = encodeVideoWithSystemSurface(
                            outputFile = videoTarget,
                            width = outW,
                            height = outH,
                            fps = fps,
                            bitrateBps = bitrateBps,
                            keyframeIntervalSec = config.keyframeIntervalSec,
                            totalFrames = totalFrames,
                            frameDurationUs = frameDurationUs,
                            renderer = renderer,
                            specSummary = specSummary,
                            progressWeight = videoProgressWeight,
                            onProgress = onProgress
                        )
                    }
                } finally {
                    renderer.release()
                }

                videoEncodingFinished = true
                if (audioDeferred != null && !audioDeferred.isCompleted) {
                    onProgress(
                        ExportProgressUpdate(
                            progress = 0.87f,
                            stageLabel = "Finalizing audio...",
                            detailLabel = specSummary,
                            currentFrame = totalFrames,
                            totalFrames = totalFrames
                        )
                    )
                }
                audioDeferred?.await() ?: false
            }

            currentCoroutineContext().ensureActive()
            val fileName = tempFinalFile.name
            val (savedUri, sizeBytes) = if (hasAudio && audioReady) {
                onProgress(
                    ExportProgressUpdate(
                        progress = 0.92f,
                        stageLabel = "Muxing & saving to Gallery...",
                        detailLabel = "Movies/$GALLERY_ALBUM",
                        currentFrame = totalFrames,
                        totalFrames = totalFrames
                    )
                )
                val (uri, sizeBytes) = writeDirectlyToMediaStore(
                    context = context,
                    displayName = fileName,
                    mimeType = "video/mp4",
                    relativeFolder = Environment.DIRECTORY_MOVIES + "/$GALLERY_ALBUM",
                    mediaType = MediaStoreType.VIDEO,
                    fallbackFile = tempFinalFile
                ) { fd, file ->
                    muxVideoAndAudio(tempVideoOnly, tempAudioFile, outputFile = file, outputFd = fd)
                }
                ExportCacheStore.saveExportMetadata(
                    context = context,
                    projectId = project.id,
                    fingerprint = exportFingerprint,
                    uri = uri,
                    displayName = fileName,
                    galleryFolder = "Movies/$GALLERY_ALBUM",
                    specSummary = specSummary,
                    sizeBytes = sizeBytes,
                    durationLabel = formatDuration(durationUs),
                    mimeType = "video/mp4"
                )
                uri to sizeBytes
            } else {
                val src = if (hasAudio) tempVideoOnly else tempFinalFile
                onProgress(
                    ExportProgressUpdate(
                        progress = 0.95f,
                        stageLabel = "Saving to Gallery...",
                        detailLabel = "Movies/$GALLERY_ALBUM",
                        currentFrame = totalFrames,
                        totalFrames = totalFrames
                    )
                )
                val uri = saveFileToMediaStore(
                    context = context,
                    sourceFile = src,
                    displayName = fileName,
                    mimeType = "video/mp4",
                    relativeFolder = Environment.DIRECTORY_MOVIES + "/$GALLERY_ALBUM",
                    mediaType = MediaStoreType.VIDEO
                )
                val sizeBytes = src.length().coerceAtLeast(1L)
                ExportCacheStore.saveExportMetadata(
                    context = context,
                    projectId = project.id,
                    fingerprint = exportFingerprint,
                    uri = uri,
                    displayName = fileName,
                    galleryFolder = "Movies/$GALLERY_ALBUM",
                    specSummary = specSummary,
                    sizeBytes = sizeBytes,
                    durationLabel = formatDuration(durationUs),
                    mimeType = "video/mp4"
                )
                uri to sizeBytes
            }

            if (thumbnail == null) {
                thumbnail = fallbackPreviewBitmap?.let { createThumbnail(it, 720) }
            }

            onProgress(
                ExportProgressUpdate(
                    progress = 1f,
                    stageLabel = "Saved to Gallery!",
                    detailLabel = fileName,
                    currentFrame = totalFrames,
                    totalFrames = totalFrames
                )
            )

            ExportOutputResult(
                uri = savedUri,
                displayName = fileName,
                galleryFolder = "Movies/$GALLERY_ALBUM",
                specSummary = specSummary,
                sizeBytes = sizeBytes,
                sizeMb = sizeBytes / (1024f * 1024f),
                mimeType = "video/mp4",
                durationLabel = formatDuration(durationUs),
                previewBitmap = thumbnail
            )
        } finally {
            tempVideoOnly.delete()
            tempAudioFile.delete()
            tempFinalFile.delete()
        }
    }

    // ---- Standard Android System MediaCodec Surface Encoding ----

    private suspend fun encodeVideoWithSystemSurface(
        outputFile: File,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        keyframeIntervalSec: Int,
        totalFrames: Int,
        frameDurationUs: Long,
        renderer: ProjectFrameRenderer,
        specSummary: String,
        progressWeight: Float,
        onProgress: (ExportProgressUpdate) -> Unit
    ): Bitmap? {
        val format = MediaFormat.createVideoFormat(VIDEO_MIME, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeIntervalSec.coerceAtLeast(1))
        }
        val encoder = MediaCodec.createEncoderByType(VIDEO_MIME)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        val muxerSession = SingleTrackMuxerSession(outputFile)
        val bufferInfo = MediaCodec.BufferInfo()
        val isStaticScene = renderer.isCompletelyStaticScene()
        val frameBitmap = if (isStaticScene) Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) else null
        val frameCanvas = frameBitmap?.let { Canvas(it) }
        var renderedStaticOnce = false
        var useHardwareCanvas = renderer.supportsHardwareCanvas && AndroidPlatformCompat.supportsHardwareBitmaps
        val startMs = System.currentTimeMillis()
        var lastEmitMs = 0L

        try {
            for (i in 0 until totalFrames) {
                currentCoroutineContext().ensureActive()
                val timeUs = i * frameDurationUs
                if (isStaticScene && !renderedStaticOnce && frameCanvas != null) {
                    renderer.renderFrameAt(frameCanvas, timeUs)
                    renderedStaticOnce = true
                }

                val surfaceCanvas = if (useHardwareCanvas) {
                    try {
                        inputSurface.lockHardwareCanvas()
                    } catch (_: Exception) {
                        useHardwareCanvas = false
                        inputSurface.lockCanvas(null)
                    }
                } else {
                    inputSurface.lockCanvas(null)
                } ?: throw IllegalStateException("Input surface lockCanvas returned null")
                try {
                    if (isStaticScene && frameBitmap != null) {
                        surfaceCanvas.drawBitmap(frameBitmap, 0f, 0f, null)
                    } else {
                        renderer.renderFrameAt(surfaceCanvas, timeUs)
                    }
                } finally {
                    inputSurface.unlockCanvasAndPost(surfaceCanvas)
                }

                drainEncoder(encoder, muxerSession, bufferInfo, endOfStream = false)

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastEmitMs >= 60L || i == totalFrames - 1) {
                    val elapsedSec = ((nowMs - startMs) / 1000f).coerceAtLeast(0.05f)
                    val throughputFps = ((i + 1) / elapsedSec).roundToInt()
                    val p = ((i + 1).toFloat() / totalFrames.toFloat()) * progressWeight
                    onProgress(
                        ExportProgressUpdate(
                            progress = p.coerceIn(0.03f, progressWeight.coerceAtLeast(0.03f)),
                            stageLabel = "Encoding video...",
                            detailLabel = "Frame ${i + 1} / $totalFrames · ~${throughputFps} fps · $specSummary",
                            currentFrame = i + 1,
                            totalFrames = totalFrames
                        )
                    )
                    lastEmitMs = nowMs
                }
            }

            encoder.signalEndOfInputStream()
            drainEncoder(encoder, muxerSession, bufferInfo, endOfStream = true)
            if (muxerSession.samplesWritten == 0) {
                throw IllegalStateException("System video encoder produced no frames.")
            }
        } finally {
            if (frameBitmap != null && !frameBitmap.isRecycled) frameBitmap.recycle()
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { inputSurface.release() }
            muxerSession.stopAndRelease()
        }
        return null
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        muxerSession: SingleTrackMuxerSession,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean
    ) {
        var emptyLoops = 0
        var totalIterations = 0
        val timeoutUs = if (endOfStream) 10_000L else 0L
        while (totalIterations < 3000) {
            totalIterations++
            val outIndex = encoder.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    emptyLoops++
                    if (emptyLoops > 150) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyLoops++
                    if (!muxerSession.started && muxerSession.pendingFormat == null) {
                        muxerSession.pendingFormat = encoder.outputFormat
                    }
                    if (endOfStream && emptyLoops > 150) break
                }
                outIndex >= 0 -> {
                    emptyLoops = 0
                    val encodedData = encoder.getOutputBuffer(outIndex)
                    if (encodedData != null) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size > 0) {
                            muxerSession.writeSample(encodedData, bufferInfo)
                        }
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
                else -> {
                    if (!endOfStream) break
                    emptyLoops++
                    if (emptyLoops > 150) break
                }
            }
        }
    }

    private class SingleTrackMuxerSession(private val outputFile: File) {
        private var muxer: MediaMuxer? = null
        private var trackIndex: Int = -1
        var pendingFormat: MediaFormat? = null
        var started: Boolean = false
            private set
        var samplesWritten: Int = 0
            private set

        fun writeSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (!started) {
                val format = pendingFormat ?: return
                val created = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                trackIndex = created.addTrack(format)
                created.start()
                muxer = created
                started = true
            }
            if (trackIndex >= 0 && info.size > 0) {
                muxer?.writeSampleData(trackIndex, buffer, info)
                samplesWritten++
            }
        }

        fun stopAndRelease() {
            if (started && samplesWritten > 0) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            muxer = null
            started = false
        }
    }

    // ---- Audio Extraction, Mixing & Real AAC-LC Encoding ----

    private data class DecodedAudioLayer(
        val layer: EditorLayer,
        val uri: Uri
    )

    private fun collectAudioLayers(context: Context, project: EditorProject): List<DecodedAudioLayer> {
        return project.layers.mapNotNull { layer ->
            if (layer.isHidden || layer.audio.isMuted || layer.audio.volume <= 0.001f) return@mapNotNull null
            if (layer.type != LayerType.AUDIO && layer.type != LayerType.VIDEO) return@mapNotNull null
            val uriStr = layer.mediaUri ?: return@mapNotNull null
            val uri = Uri.parse(uriStr)
            if (hasAudioTrack(context, uri)) DecodedAudioLayer(layer, uri) else null
        }
    }

    private fun hasAudioTrack(context: Context, uri: Uri): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            (0 until extractor.trackCount).any { idx ->
                extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
        } catch (_: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun copyAudioTrackToM4a(
        context: Context,
        uri: Uri,
        maxDurationUs: Long,
        outputFile: File
    ): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var samples = 0
        return try {
            extractor.setDataSource(context, uri, null)
            val audioTrack = (0 until extractor.trackCount).firstOrNull { idx ->
                val mime = extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)
                mime == AUDIO_MIME || mime?.startsWith("audio/mp4") == true
            } ?: return false
            extractor.selectTrack(audioTrack)
            val format = extractor.getTrackFormat(audioTrack)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val dstTrack = muxer.addTrack(format)
            muxer.start()
            started = true
            val buffer = ByteBuffer.allocateDirect(512 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val pts = extractor.sampleTime
                if (pts > maxDurationUs) break
                val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                info.set(0, size, pts.coerceAtLeast(0L), flags)
                muxer.writeSampleData(dstTrack, buffer, info)
                samples++
                if (!extractor.advance()) break
            }
            samples > 0
        } catch (_: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
            if (started && samples > 0) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    private suspend fun muxVideoAndAudio(
        videoFile: File,
        audioFile: File,
        outputFile: File? = null,
        outputFd: java.io.FileDescriptor? = null
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var allTracksWroteSamples = false
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val vSrcTrack = (0 until videoExtractor.trackCount).firstOrNull {
                videoExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: error("Video track missing during mux.")
            if (!fileTrackHasAtLeastOneSample(videoFile, vSrcTrack)) {
                error("Video file contains no samples during mux.")
            }
            val aSrcTrack = (0 until audioExtractor.trackCount).firstOrNull {
                audioExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }?.takeIf { fileTrackHasAtLeastOneSample(audioFile, it) }

            muxer = if (outputFd != null) {
                MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val outPath = outputFile?.absolutePath ?: error("Output file missing during mux.")
                MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            videoExtractor.selectTrack(vSrcTrack)
            val vDstTrack = muxer.addTrack(videoExtractor.getTrackFormat(vSrcTrack))
            val aDstTrack = if (aSrcTrack != null) {
                audioExtractor.selectTrack(aSrcTrack)
                muxer.addTrack(audioExtractor.getTrackFormat(aSrcTrack))
            } else {
                -1
            }

            muxer.start()
            started = true

            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var videoSamples = 0
            var audioSamples = 0
            var seenVideoKeyframe = false
            var lastVideoPtsUs = -1L
            var lastAudioPtsUs = -1L
            var videoDone = false
            var audioDone = aDstTrack < 0

            while (!videoDone || !audioDone) {
                currentCoroutineContext().ensureActive()
                val vPts = if (!videoDone) videoExtractor.sampleTime else Long.MAX_VALUE
                val aPts = if (!audioDone) audioExtractor.sampleTime else Long.MAX_VALUE
                val pickVideo = if (videoDone) false else if (audioDone) true else vPts <= aPts

                if (pickVideo) {
                    buffer.clear()
                    val sampleSize = videoExtractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) {
                        videoDone = true
                    } else if (sampleSize > 0) {
                        val safeFlags = if ((videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        if (!seenVideoKeyframe && safeFlags == 0) {
                            if (!videoExtractor.advance()) videoDone = true
                            continue
                        }
                        seenVideoKeyframe = true
                        var ptsUs = videoExtractor.sampleTime.coerceAtLeast(0L)
                        if (lastVideoPtsUs >= 0L && ptsUs <= lastVideoPtsUs) {
                            ptsUs = lastVideoPtsUs + 1L
                        }
                        lastVideoPtsUs = ptsUs
                        info.set(0, sampleSize, ptsUs, safeFlags)
                        muxer.writeSampleData(vDstTrack, buffer, info)
                        videoSamples++
                        if (!videoExtractor.advance()) videoDone = true
                    } else {
                        if (!videoExtractor.advance()) videoDone = true
                    }
                } else {
                    buffer.clear()
                    val sampleSize = audioExtractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) {
                        audioDone = true
                    } else if (sampleSize > 0) {
                        val safeFlags = if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        var ptsUs = audioExtractor.sampleTime.coerceAtLeast(0L)
                        if (lastAudioPtsUs >= 0L && ptsUs <= lastAudioPtsUs) {
                            ptsUs = lastAudioPtsUs + 1L
                        }
                        lastAudioPtsUs = ptsUs
                        info.set(0, sampleSize, ptsUs, safeFlags)
                        muxer.writeSampleData(aDstTrack, buffer, info)
                        audioSamples++
                        if (!audioExtractor.advance()) audioDone = true
                    } else {
                        if (!audioExtractor.advance()) audioDone = true
                    }
                }
            }
            allTracksWroteSamples = videoSamples > 0 && (aDstTrack < 0 || audioSamples > 0)
        } finally {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            if (started && allTracksWroteSamples) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    private fun fileTrackHasAtLeastOneSample(file: File, trackIndex: Int): Boolean {
        val probe = MediaExtractor()
        return try {
            probe.setDataSource(file.absolutePath)
            probe.selectTrack(trackIndex)
            probe.sampleTrackIndex == trackIndex &&
                AndroidPlatformCompat.hasValidSampleSize(probe)
        } catch (_: Exception) {
            false
        } finally {
            runCatching { probe.release() }
        }
    }

    // ---- MediaStore Gallery Persistence (Android 8–16, zero broad permissions!) ----

    private enum class MediaStoreType { IMAGE, VIDEO, AUDIO }

    /**
     * Writes media directly into MediaStore via ParcelFileDescriptor on Android 10+
     * (zero temp-file write + zero final copy pass). Falls back to [fallbackFile] on Android 8–9.
     */
    private suspend fun writeDirectlyToMediaStore(
        context: Context,
        displayName: String,
        mimeType: String,
        relativeFolder: String,
        mediaType: MediaStoreType,
        fallbackFile: File,
        writer: suspend (fd: java.io.FileDescriptor?, file: File?) -> Unit
    ): Pair<Uri, Long> {
        val resolver = context.contentResolver
        if (AndroidPlatformCompat.supportsScopedMediaStore) {
            val collection = when (mediaType) {
                MediaStoreType.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                MediaStoreType.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                MediaStoreType.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeFolder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: error("Could not create MediaStore entry in $relativeFolder.")
            return try {
                var writtenSize = 0L
                resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    writer(pfd.fileDescriptor, null)
                    writtenSize = pfd.statSize.coerceAtLeast(1L)
                } ?: error("Could not open MediaStore descriptor for $displayName.")
                val publish = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, publish, null, null)
                uri to writtenSize
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            writer(null, fallbackFile)
            val uri = saveFileToMediaStore(
                context = context,
                sourceFile = fallbackFile,
                displayName = displayName,
                mimeType = mimeType,
                relativeFolder = relativeFolder,
                mediaType = mediaType
            )
            return uri to fallbackFile.length().coerceAtLeast(1L)
        }
    }

    private fun saveFileToMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        relativeFolder: String,
        mediaType: MediaStoreType
    ): Uri {
        val resolver = context.contentResolver
        if (AndroidPlatformCompat.supportsScopedMediaStore) {
            val collection = when (mediaType) {
                MediaStoreType.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                MediaStoreType.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                MediaStoreType.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeFolder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: error("Could not create MediaStore entry in $relativeFolder.")
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                    }
                    out.flush()
                } ?: error("Could not open output stream for $displayName.")

                val publish = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, publish, null, null)
                uri
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val baseDir = when (mediaType) {
                MediaStoreType.IMAGE -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                MediaStoreType.VIDEO -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                MediaStoreType.AUDIO -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            }
            val targetDir = File(baseDir, GALLERY_ALBUM).apply { mkdirs() }
            val targetFile = File(targetDir, displayName)
            sourceFile.copyTo(targetFile, overwrite = true)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            return Uri.fromFile(targetFile)
        }
    }

    private fun grabQuickVideoThumbnail(videoFile: File): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return runCatching {
            mmr.setDataSource(videoFile.absolutePath)
            val frame = AndroidPlatformCompat.getScaledFrameAtZero(mmr, 720, 720)
            frame?.let {
                val thumb = createThumbnail(it, 720)
                if (thumb !== it && !it.isRecycled) it.recycle()
                thumb
            }
        }.getOrNull().also { runCatching { mmr.release() } }
    }

    private fun createThumbnail(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val longest = max(w, h)
        if (longest <= maxDim) return src.copy(Bitmap.Config.ARGB_8888, false)
        val scale = maxDim.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (w * scale).roundToInt().coerceAtLeast(1),
            (h * scale).roundToInt().coerceAtLeast(1),
            true
        )
    }

    // ---- Share & Open in Gallery Intents ----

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
}

/**
 * Software frame renderer used by MP4 video export so every timeline frame renders real
 * backgrounds, images, video frames, text, drawings, keyframes, masks, shadows, and filters.
 */
private class ProjectFrameRenderer(
    private val context: Context,
    private val project: EditorProject,
    private val outW: Int,
    private val outH: Int,
    private val previewFrameW: Int,
    private val previewFrameH: Int,
    private val fallbackPreviewBitmap: Bitmap?
) {
    private val bitmapCache = HashMap<String, Bitmap>()
    private val videoRetrievers = HashMap<String, MediaMetadataRetriever>()
    private val colorFilterCache = HashMap<String, ColorMatrixColorFilter?>()
    private val shadowPaintCache = HashMap<String, Paint>()
    private val effectBitmapCache = HashMap<String, Bitmap>()
    private val effectOwnedBitmaps = mutableListOf<Bitmap>()
    private val textBitmapCache = HashMap<String, Bitmap>()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fallbackFillPaint = Paint()
    private val reusableBgRect = Rect(0, 0, outW, outH)
    private val reusableDstRect = RectF()
    private val densityScale = (outW.toFloat() / previewFrameW.toFloat().coerceAtLeast(1f)).coerceIn(0.25f, 8f)
    private val appDensity = context.resources.displayMetrics.density.coerceAtLeast(1f)
    private val cachedBgRefBitmap: Bitmap?
    private var cachedBlurBitmap: Bitmap? = null
    private val projectAspectRatio = project.resolvedAspectRatio()
    private val orderedVisualLayers: List<EditorLayer> = project.layers
        .filter { !it.isHidden && it.type != LayerType.AUDIO }
        .sortedBy { it.trackIndex }
    private val hasShapeMaskByLayer = HashMap<String, Boolean>(orderedVisualLayers.size)
    private val hasBrushEraseByLayer = HashMap<String, Boolean>(orderedVisualLayers.size)
    val supportsHardwareCanvas: Boolean

    init {
        val refLayer = findCanvasReferenceLayer(project.layers)
        cachedBgRefBitmap = refLayer?.let { loadStaticLayerBitmap(it) }
        val bg = project.canvasBackground
        if (bg.mode == CanvasBackgroundMode.BLUR && cachedBgRefBitmap != null) {
            cachedBlurBitmap = createBlurredBackground(cachedBgRefBitmap, outW, outH, bg.blurIntensity)
        }
        var anyComplexOverlay = false
        for (layer in orderedVisualLayers) {
            colorFilterCache[layer.id] = buildAndroidColorFilter(layer.filter)
            val hasMask = layer.mask.hasActiveMasks()
            val hasErase = LayerEraserMaskRenderer.hasBrushStrokes(layer.eraserMask, null)
            hasShapeMaskByLayer[layer.id] = hasMask
            hasBrushEraseByLayer[layer.id] = hasErase

            val sh = layer.shadowEffects.shadow
            val hasShadow = sh.enabled && sh.alpha > 0.005f && sh.placement != EffectPlacement.INSIDE
            if (hasShadow) {
                shadowPaintCache[layer.id] = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    val base = sh.colorArgb.toInt()
                    val a = (sh.alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    color = Color.argb(a, Color.red(base), Color.green(base), Color.blue(base))
                    style = Paint.Style.FILL
                    val blurPx = sh.size * 0.55f * appDensity * densityScale
                    if (blurPx > 0.5f) {
                        maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
                    }
                }
            }
            if (hasMask || hasErase || hasShadow) {
                anyComplexOverlay = true
            }
            // Pre-resolve cached effect bitmaps once instead of rebuilding cache keys every frame
            val savedUnified = layer.unifiedEffect?.takeIf { it.isActive && it.type != null }
            val savedDepth = layer.depthEffect?.takeIf { it.isActive && it.type != null }
            val savedEmboss = layer.embossEffect?.takeIf { it.isActive && it.style != null }
            if (savedUnified != null || savedDepth != null || savedEmboss != null) {
                val keys = when {
                    savedUnified != null ->
                        EmbossLayerSourceLoader.buildUnifiedEffectRenderKey(layer, savedUnified, "FINAL", projectAspectRatio) to
                            EmbossLayerSourceLoader.buildUnifiedEffectRenderKey(layer, savedUnified, "PREVIEW", projectAspectRatio)
                    savedDepth != null ->
                        EmbossLayerSourceLoader.buildDepthRenderKey(layer, savedDepth, "FINAL", projectAspectRatio) to
                            EmbossLayerSourceLoader.buildDepthRenderKey(layer, savedDepth, "PREVIEW", projectAspectRatio)
                    savedEmboss != null ->
                        EmbossLayerSourceLoader.buildRenderKey(layer, savedEmboss, "FINAL", projectAspectRatio) to
                            EmbossLayerSourceLoader.buildRenderKey(layer, savedEmboss, "PREVIEW", projectAspectRatio)
                    else -> null
                }
                val cached = keys?.let {
                    EmbossLayerSourceLoader.getBestCachedRender(it.first, it.second)?.first?.bitmap
                }
                if (cached != null && !cached.isRecycled) {
                    val safe = ensureSoftwareBitmap(cached)
                    if (safe !== cached) effectOwnedBitmaps.add(safe)
                    effectBitmapCache[layer.id] = safe
                }
            }
            if (layer.type == LayerType.TEXT && !effectBitmapCache.containsKey(layer.id)) {
                renderTextLayerToBitmap(layer)?.let { textBitmapCache[layer.id] = it }
            }
        }
        supportsHardwareCanvas = !anyComplexOverlay
    }

    fun isCompletelyStaticScene(): Boolean {
        val visibleVisuals = project.layers.filter { !it.isHidden && it.type != LayerType.AUDIO }
        if (visibleVisuals.any { it.type == LayerType.VIDEO }) return false
        if (visibleVisuals.any { project.keyframeTracks[it.id]?.keyframes?.isNotEmpty() == true }) return false
        return true
    }

    fun findSingleFastGlVideoLayer(): EditorLayer? {
        val visibleVisuals = project.layers.filter { !it.isHidden && it.type != LayerType.AUDIO }
        val videoLayers = visibleVisuals.filter { it.type == LayerType.VIDEO && !it.mediaUri.isNullOrBlank() }
        if (videoLayers.size != 1) return null
        val videoLayer = videoLayers.first()
        if (videoLayer.mask.hasActiveMasks()) return null
        if (videoLayer.eraserMask.strokes.isNotEmpty()) return null
        if (videoLayer.shadowEffects.shadow.enabled) return null
        if (videoLayer.unifiedEffect?.isActive == true) return null
        if (videoLayer.depthEffect?.isActive == true) return null
        if (videoLayer.embossEffect?.isActive == true) return null

        // Overlays must be static (no animated keyframes and present for full timeline) so they bake once into a GL texture
        val overlays = visibleVisuals.filter { it.id != videoLayer.id }
        val overlaysAreStatic = overlays.all { ov ->
            val track = project.keyframeTracks[ov.id]
            val noAnim = track == null || track.keyframes.isEmpty()
            val fullSpan = ov.startTimeUs <= 100_000L && ov.endTimeUs >= project.endingPointUs - 100_000L
            noAnim && fullSpan
        }
        return if (overlaysAreStatic) videoLayer else null
    }

    fun prepareBackgroundForGl(): Pair<Bitmap?, Int> {
        val bg = project.canvasBackground
        return when (bg.resolveForExport("MP4")) {
            CanvasExportBackground.SOLID_COLOR -> null to bg.colorArgb.toInt()
            CanvasExportBackground.SOLID_BLACK, CanvasExportBackground.TRANSPARENT -> null to Color.BLACK
            CanvasExportBackground.BLUR -> cachedBlurBitmap to bg.colorArgb.toInt()
            CanvasExportBackground.IMAGE -> {
                val bmp = bg.imageUri?.let { loadBitmapFromUri(it) }
                bmp to Color.BLACK
            }
        }
    }

    fun prepareStaticOverlayForGl(excludeLayerId: String): Bitmap? {
        val overlays = project.layers
            .filter { !it.isHidden && it.type != LayerType.AUDIO && it.id != excludeLayerId }
            .sortedBy { it.trackIndex }
        if (overlays.isEmpty()) return null

        val overlayBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(overlayBmp)
        val scaleXFromPreview = outW.toFloat() / previewFrameW.toFloat()
        val scaleYFromPreview = outH.toFloat() / previewFrameH.toFloat()
        for (layer in overlays) {
            drawSingleLayer(canvas, layer, layer.startTimeUs, scaleXFromPreview, scaleYFromPreview)
        }
        return overlayBmp
    }

    fun renderFrameAt(canvas: Canvas, timeUs: Long) {
        // 1. Background
        val bg = project.canvasBackground
        when (bg.resolveForExport("MP4")) {
            CanvasExportBackground.SOLID_COLOR -> {
                canvas.drawColor(bg.colorArgb.toInt())
            }
            CanvasExportBackground.SOLID_BLACK, CanvasExportBackground.TRANSPARENT -> {
                canvas.drawColor(Color.BLACK)
            }
            CanvasExportBackground.BLUR -> {
                val blurred = cachedBlurBitmap
                if (blurred != null && !blurred.isRecycled) {
                    canvas.drawBitmap(blurred, null, reusableBgRect, bgPaint)
                } else {
                    canvas.drawColor(bg.colorArgb.toInt())
                }
            }
            CanvasExportBackground.IMAGE -> {
                val uri = bg.imageUri
                val bmp = uri?.let { loadBitmapFromUri(it) }
                if (bmp != null) {
                    drawBitmapCenterCrop(canvas, bmp, outW.toFloat(), outH.toFloat(), bgPaint)
                } else {
                    canvas.drawColor(Color.BLACK)
                }
            }
        }

        // 2. Visible layers in pre-sorted ascending track order (zero per-frame list allocations)
        var drewAnyLayer = false
        val scaleXFromPreview = outW.toFloat() / previewFrameW.toFloat()
        val scaleYFromPreview = outH.toFloat() / previewFrameH.toFloat()

        for (i in orderedVisualLayers.indices) {
            val layer = orderedVisualLayers[i]
            if (timeUs in layer.startTimeUs..layer.endTimeUs) {
                drewAnyLayer = true
                drawSingleLayer(canvas, layer, timeUs, scaleXFromPreview, scaleYFromPreview)
            }
        }

        if (!drewAnyLayer && fallbackPreviewBitmap != null && !fallbackPreviewBitmap.isRecycled) {
            val safeFallback = ensureSoftwareBitmap(fallbackPreviewBitmap)
            canvas.drawBitmap(safeFallback, null, reusableBgRect, bgPaint)
            if (safeFallback !== fallbackPreviewBitmap && !safeFallback.isRecycled) safeFallback.recycle()
        }
    }

    private fun drawSingleLayer(
        canvas: Canvas,
        layer: EditorLayer,
        timeUs: Long,
        scaleXFromPreview: Float,
        scaleYFromPreview: Float
    ) {
        val layerDurUs = layer.durationUs.coerceAtLeast(50_000L)
        val remappedUs = ClipSpeedCurveService.remapLayerTimestampUs(
            startTimeUs = layer.startTimeUs,
            timelineTimeUs = timeUs,
            speedMode = layer.speedMode,
            speedCurve = layer.speedCurve,
            effectiveOutputDurationUs = layerDurUs,
            trackSpanDurationUs = layerDurUs
        )
        val transform = SelectionService.sanitizeTransform(
            KeyframeInterpolationService.evaluateTrackAt(
                track = project.keyframeTracks[layer.id],
                timestampUs = remappedUs,
                fallbackTransform = layer.baseTransform
            )
        )
        val zScale = (1f + transform.positionZ / 1000f).coerceIn(0.15f, 4.0f)

        canvas.save()
        val cx = outW * 0.5f
        val cy = outH * 0.5f
        canvas.translate(
            cx + transform.positionX * scaleXFromPreview,
            cy + transform.positionY * scaleYFromPreview
        )
        canvas.rotate(transform.rotationDeg)
        canvas.scale(
            transform.scaleX * zScale * (if (transform.flipX) -1f else 1f),
            transform.scaleY * zScale * (if (transform.flipY) -1f else 1f)
        )
        canvas.translate(-cx, -cy)

        val alpha = (transform.opacity.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        layerPaint.alpha = alpha
        layerPaint.colorFilter = colorFilterCache[layer.id]

        // Outside/center shadow (reuses cached Paint + BlurMaskFilter)
        val shadowPaint = shadowPaintCache[layer.id]
        if (shadowPaint != null) {
            val sh = layer.shadowEffects.shadow
            val dx = sh.offsetX * 0.45f * appDensity * densityScale
            val dy = sh.offsetY * 0.45f * appDensity * densityScale
            canvas.drawRect(dx, dy, outW + dx, outH + dy, shadowPaint)
        }

        val hasShapeMask = hasShapeMaskByLayer[layer.id] == true
        val hasBrushErase = hasBrushEraseByLayer[layer.id] == true
        if (hasShapeMask) {
            LayerMaskRenderer.drawMaskedContent(
                canvas = canvas,
                width = outW.toFloat(),
                height = outH.toFloat(),
                mask = layer.mask,
                density = appDensity * densityScale,
                drawLayerContent = {
                    if (hasBrushErase) {
                        LayerEraserMaskRenderer.drawErasedContent(
                            canvas = canvas,
                            width = outW.toFloat(),
                            height = outH.toFloat(),
                            eraserMask = layer.eraserMask,
                            activeStroke = null,
                            density = appDensity * densityScale,
                            drawLayerContent = { drawLayerBody(canvas, layer, remappedUs, layerPaint) }
                        )
                    } else {
                        drawLayerBody(canvas, layer, remappedUs, layerPaint)
                    }
                }
            )
        } else if (hasBrushErase) {
            LayerEraserMaskRenderer.drawErasedContent(
                canvas = canvas,
                width = outW.toFloat(),
                height = outH.toFloat(),
                eraserMask = layer.eraserMask,
                activeStroke = null,
                density = appDensity * densityScale,
                drawLayerContent = { drawLayerBody(canvas, layer, remappedUs, layerPaint) }
            )
        } else {
            drawLayerBody(canvas, layer, remappedUs, layerPaint)
        }

        canvas.restore()
    }

    private fun drawLayerBody(canvas: Canvas, layer: EditorLayer, remappedUs: Long, paint: Paint) {
        val cachedEffect = effectBitmapCache[layer.id]
        if (cachedEffect != null && !cachedEffect.isRecycled) {
            if (layer.type == LayerType.TEXT || layer.type == LayerType.DRAWING) {
                drawBitmapFit(canvas, cachedEffect, outW.toFloat(), outH.toFloat(), paint)
            } else {
                drawBitmapCenterCrop(canvas, cachedEffect, outW.toFloat(), outH.toFloat(), paint)
            }
            return
        }

        when (layer.type) {
            LayerType.TEXT -> {
                val cachedText = textBitmapCache[layer.id]
                if (cachedText != null && !cachedText.isRecycled) {
                    canvas.drawBitmap(cachedText, 0f, 0f, paint)
                } else {
                    drawTextLayer(canvas, layer, paint)
                }
            }
            LayerType.DRAWING -> {
                DrawingCanvasEngine.drawDrawingLayer(
                    canvas = canvas,
                    width = outW.toFloat(),
                    height = outH.toFloat(),
                    data = layer.drawingData ?: DrawingLayerData(),
                    density = appDensity * densityScale,
                    backdropBitmap = null
                )
            }
            LayerType.VIDEO -> {
                val bmp = layer.mediaUri?.let { decodeVideoFrame(it, (remappedUs - layer.startTimeUs).coerceAtLeast(0L)) }
                if (bmp != null && !bmp.isRecycled) {
                    drawBitmapCenterCrop(canvas, bmp, outW.toFloat(), outH.toFloat(), paint)
                } else {
                    fallbackFillPaint.color = layer.accentColorHex.toInt()
                    fallbackFillPaint.alpha = paint.alpha
                    canvas.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), fallbackFillPaint)
                }
            }
            else -> {
                val bmp = loadStaticLayerBitmap(layer)
                if (bmp != null) {
                    drawBitmapCenterCrop(canvas, bmp, outW.toFloat(), outH.toFloat(), paint)
                } else {
                    fallbackFillPaint.color = layer.accentColorHex.toInt()
                    fallbackFillPaint.alpha = paint.alpha
                    canvas.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), fallbackFillPaint)
                }
            }
        }
    }

    private fun renderTextLayerToBitmap(layer: EditorLayer): Bitmap? {
        if (layer.textStyle == null) return null
        return runCatching {
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val fullAlphaPaint = Paint().apply { alpha = 255 }
            drawTextLayer(canvas, layer, fullAlphaPaint)
            bmp
        }.getOrNull()
    }

    private fun drawTextLayer(canvas: Canvas, layer: EditorLayer, basePaint: Paint) {
        val style = layer.textStyle ?: return
        val displayText = when (style.caseMode) {
            TextCaseMode.UPPER -> style.text.uppercase()
            TextCaseMode.LOWER -> style.text.lowercase()
            TextCaseMode.TITLE -> style.text.replaceFirstChar { it.uppercase() }
        }
        val fontRes = when (style.fontName) {
            "Bebas Neue" -> R.font.bebas_neue
            "Permanent Marker" -> R.font.permanent_marker
            "JetBrains Mono" -> R.font.jetbrains_mono
            else -> R.font.inter
        }
        val baseTypeface = runCatching { ResourcesCompat.getFont(context, fontRes) }.getOrNull() ?: Typeface.DEFAULT
        val tfStyle = when {
            style.isBold && style.isItalic -> Typeface.BOLD_ITALIC
            style.isBold -> Typeface.BOLD
            style.isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = style.colorArgb.toInt()
            alpha = (Color.alpha(style.colorArgb.toInt()) * (basePaint.alpha / 255f)).roundToInt().coerceIn(0, 255)
            textSize = (style.fontSizeSp * appDensity * densityScale).coerceAtLeast(12f)
            typeface = Typeface.create(baseTypeface, tfStyle)
            isUnderlineText = style.isUnderline
            letterSpacing = if (style.fontSizeSp > 0f) (style.letterSpacing / style.fontSizeSp) else 0f
            if (style.hasShadow) {
                setShadowLayer(6f * densityScale, 2f * densityScale, 3f * densityScale, Color.argb(190, 0, 0, 0))
            }
        }
        val maxTextW = (outW - (24f * densityScale).roundToInt()).coerceAtLeast(100)
        val align = when (style.alignMode) {
            TextAlignMode.START -> Layout.Alignment.ALIGN_NORMAL
            TextAlignMode.CENTER -> Layout.Alignment.ALIGN_CENTER
            TextAlignMode.END -> Layout.Alignment.ALIGN_OPPOSITE
        }
        val layout = StaticLayout.Builder.obtain(displayText, 0, displayText.length, textPaint, maxTextW)
            .setAlignment(align)
            .setLineSpacing((style.lineSpacing + 4f) * densityScale, 1f)
            .setIncludePad(false)
            .build()
        canvas.save()
        canvas.translate((outW - layout.width) * 0.5f, (outH - layout.height) * 0.5f)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun loadStaticLayerBitmap(layer: EditorLayer): Bitmap? {
        layer.mediaUri?.let { uriStr ->
            loadBitmapFromUri(uriStr)?.let { return it }
        }
        if (layer.useDemoArt) {
            val key = "__demo_scene__"
            bitmapCache[key]?.takeIf { !it.isRecycled }?.let { return it }
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val decoded = BitmapFactory.decodeResource(context.resources, R.drawable.img_demo_scene, opts)
            if (decoded != null) bitmapCache[key] = decoded
            return decoded
        }
        return null
    }

    private fun loadBitmapFromUri(uriStr: String): Bitmap? {
        bitmapCache[uriStr]?.takeIf { !it.isRecycled }?.let { return it }
        return runCatching {
            val uri = Uri.parse(uriStr)
            // Decode at full original resolution (no downscaling or compression).
            val fullOpts = BitmapFactory.Options().apply {
                inSampleSize = 1
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = try {
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, fullOpts)
                }
            } catch (_: OutOfMemoryError) {
                val safeOpts = BitmapFactory.Options().apply {
                    inSampleSize = 2
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, safeOpts)
                }
            }
            if (bmp != null) bitmapCache[uriStr] = bmp
            bmp
        }.getOrNull()
    }

    private fun decodeVideoFrame(uriStr: String, localTimeUs: Long): Bitmap? {
        val retriever = videoRetrievers.getOrPut(uriStr) {
            MediaMetadataRetriever().apply {
                runCatching { setDataSource(context, Uri.parse(uriStr)) }
            }
        }
        return runCatching {
            retriever.getFrameAtTime(localTimeUs.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull()
    }

    private fun ensureSoftwareBitmap(src: Bitmap): Bitmap {
        return AndroidPlatformCompat.ensureSoftwareBitmap(src)
    }

    private fun drawBitmapCenterCrop(canvas: Canvas, bmp: Bitmap, dstW: Float, dstH: Float, paint: Paint) {
        val safeBmp = ensureSoftwareBitmap(bmp)
        val scale = max(dstW / safeBmp.width.toFloat(), dstH / safeBmp.height.toFloat())
        val drawW = safeBmp.width * scale
        val drawH = safeBmp.height * scale
        val left = (dstW - drawW) * 0.5f
        val top = (dstH - drawH) * 0.5f
        reusableDstRect.set(left, top, left + drawW, top + drawH)
        canvas.drawBitmap(safeBmp, null, reusableDstRect, paint)
        if (safeBmp !== bmp && !safeBmp.isRecycled) safeBmp.recycle()
    }

    private fun drawBitmapFit(canvas: Canvas, bmp: Bitmap, dstW: Float, dstH: Float, paint: Paint) {
        val safeBmp = ensureSoftwareBitmap(bmp)
        val scale = min(dstW / safeBmp.width.toFloat(), dstH / safeBmp.height.toFloat())
        val drawW = safeBmp.width * scale
        val drawH = safeBmp.height * scale
        val left = (dstW - drawW) * 0.5f
        val top = (dstH - drawH) * 0.5f
        reusableDstRect.set(left, top, left + drawW, top + drawH)
        canvas.drawBitmap(safeBmp, null, reusableDstRect, paint)
        if (safeBmp !== bmp && !safeBmp.isRecycled) safeBmp.recycle()
    }

    private fun buildAndroidColorFilter(filter: FilterSettings): ColorMatrixColorFilter? {
        val isIdentity = filter.brightness == 0f && filter.contrast == 1f &&
            filter.saturation == 1f && filter.warmth == 0f && filter.coolness == 0f &&
            !filter.blackAndWhite
        if (isIdentity) return null
        val cm = ColorMatrix()
        if (filter.blackAndWhite) {
            cm.setSaturation(0f)
        } else {
            cm.setSaturation(filter.saturation.coerceIn(0f, 2f))
        }
        val c = filter.contrast.coerceIn(0.5f, 2f)
        val b = filter.brightness * 120f
        val warm = filter.warmth * 30f - filter.coolness * 25f
        val cool = filter.coolness * 30f - filter.warmth * 15f
        val translate = (1f - c) * 128f + b
        cm.postConcat(
            ColorMatrix(
                floatArrayOf(
                    c, 0f, 0f, 0f, translate + warm,
                    0f, c, 0f, 0f, translate,
                    0f, 0f, c, 0f, translate + cool,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
        return ColorMatrixColorFilter(cm)
    }

    private fun createBlurredBackground(src: Bitmap, w: Int, h: Int, intensity: Float): Bitmap {
        val factor = (0.04f + (1f - intensity.coerceIn(0f, 1f)) * 0.20f).coerceIn(0.03f, 0.24f)
        val smallW = (w * factor).roundToInt().coerceAtLeast(16)
        val smallH = (h * factor).roundToInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(src, smallW, smallH, true)
        val up = Bitmap.createScaledBitmap(small, w, h, true)
        if (!small.isRecycled) small.recycle()
        return up
    }

    fun release() {
        videoRetrievers.values.forEach { runCatching { it.release() } }
        videoRetrievers.clear()
        cachedBlurBitmap?.takeIf { !it.isRecycled }?.recycle()
        cachedBlurBitmap = null
        bitmapCache.values.forEach { if (!it.isRecycled) it.recycle() }
        bitmapCache.clear()
        textBitmapCache.values.forEach { if (!it.isRecycled) it.recycle() }
        textBitmapCache.clear()
        effectOwnedBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        effectOwnedBitmaps.clear()
        effectBitmapCache.clear()
        colorFilterCache.clear()
        shadowPaintCache.clear()
        hasShapeMaskByLayer.clear()
        hasBrushEraseByLayer.clear()
    }
}
