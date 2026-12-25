package com.example.core.export

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import com.example.core.model.AspectRatioPreset
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.LayerType
import com.example.core.storage.SourceMediaResolver
import com.example.framescope.crop.CropExportState
import com.example.framescope.crop.VideoCropProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Adapter from S5 Editor projects to FrameScope's [VideoCropProcessor.exportRenderedCanvasVideo].
 *
 * Preserves:
 * - Exact project canvas size & aspect ratio (9:16, 16:9, 4:5, Custom)
 * - Exact canvas background (color, black, blur, image)
 * - All active effects (unified, depth, emboss + outward padding, filters, masks, eraser, shadows)
 * - All layers, transforms, keyframes, speed curves, text, and drawings
 * - Source video FPS, bitrate, color metadata, and audio passthrough via VideoCropProcessor
 */
internal object FrameScopeExportAdapter {

    private const val GALLERY_ALBUM = "S5Editor"

    private data class SourceMediaSpecs(
        val displayWidth: Int,
        val displayHeight: Int,
        val fps: Int,
        val bitrateBps: Long?,
        val videoMime: String?,
        val colorStandard: Int?,
        val colorRange: Int?,
        val colorTransfer: Int?
    )

    suspend fun exportProject(
        context: Context,
        project: EditorProject,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int,
        fallbackPreviewBitmap: Bitmap?,
        onProgress: (ExportProgressUpdate) -> Unit
    ): ExportOutputResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()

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
        val effectiveProject = project.copy(layers = effectiveLayers)

        val primaryVideo = effectiveProject.layers
            .filter { !it.isHidden && it.type == LayerType.VIDEO && !it.mediaUri.isNullOrBlank() }
            .minByOrNull { it.trackIndex }

        val videoSpecs = primaryVideo?.mediaUri?.let {
            inspectSourceMedia(context, Uri.parse(it))
        }

        val (outW, outH) = resolveCanvasOutputDimensions(
            project = effectiveProject,
            sourceSpecs = videoSpecs,
            previewFrameWidthPx = previewFrameWidthPx,
            previewFrameHeightPx = previewFrameHeightPx
        )

        val fps = (videoSpecs?.fps ?: 30).coerceIn(1, 60)
        val visibleLayersEndUs = effectiveProject.layers
            .filter { !it.isHidden }
            .maxOfOrNull { it.endTimeUs }
        val durationUs = (visibleLayersEndUs ?: effectiveProject.endingPointUs).coerceAtLeast(1_000_000L)
        val targetBitrateBps = resolveTargetBitrateBps(videoSpecs, outW, outH, fps)

        val audioLayer = effectiveProject.layers
            .filter {
                !it.isHidden &&
                    (it.type == LayerType.AUDIO || it.type == LayerType.VIDEO) &&
                    !it.mediaUri.isNullOrBlank() &&
                    !it.audio.isMuted &&
                    it.audio.volume > 0.01f
            }
            .sortedBy { if (it.type == LayerType.AUDIO) 0 else 1 }
            .firstOrNull()

        val audioUri = audioLayer?.mediaUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val audioVolume = audioLayer?.audio?.volume?.coerceIn(0f, 1f) ?: 0f
        val audioStartMs = 0L
        val audioEndMs = (durationUs / 1_000L).coerceAtLeast(100L)

        onProgress(
            ExportProgressUpdate(
                progress = 0.02f,
                stageLabel = "Preparing effects & canvas…",
                detailLabel = "$outW × $outH · $fps FPS"
            )
        )

        val exportFingerprint = ExportCacheStore.computeFingerprint(project)

        val safePreviewW = if (previewFrameWidthPx > 1) previewFrameWidthPx else outW
        val safePreviewH = if (previewFrameHeightPx > 1) previewFrameHeightPx else outH

        val renderer = S5CanvasFrameRenderer(
            context = context,
            project = effectiveProject,
            outW = outW,
            outH = outH,
            previewFrameW = safePreviewW,
            previewFrameH = safePreviewH,
            fallbackPreviewBitmap = fallbackPreviewBitmap
        )

        try {
            renderer.prepareEffects()
            currentCoroutineContext().ensureActive()

            val cropState = VideoCropProcessor.exportRenderedCanvasVideo(
                context = context,
                outputWidth = outW,
                outputHeight = outH,
                fps = fps,
                durationUs = durationUs,
                targetBitrateBps = targetBitrateBps,
                preferredMime = videoSpecs?.videoMime ?: MediaFormat.MIMETYPE_VIDEO_AVC,
                colorStandard = videoSpecs?.colorStandard,
                colorRange = videoSpecs?.colorRange,
                colorTransfer = videoSpecs?.colorTransfer,
                audioSourceUri = audioUri,
                audioStartMs = audioStartMs,
                audioEndMs = audioEndMs,
                audioVolume = audioVolume,
                renderFrame = { canvas, ptsUs ->
                    renderer.renderFrameAt(canvas, ptsUs)
                },
                renderFrameIfDirty = { canvas, ptsUs ->
                    renderer.renderFrameIfDirty(canvas, ptsUs)
                },
                onProgress = { progress, statusText ->
                    onProgress(
                        ExportProgressUpdate(
                            progress = progress.coerceIn(0f, 1f),
                            stageLabel = statusText.ifBlank { "Exporting..." },
                            detailLabel = "$outW × $outH · $fps FPS · FrameScope"
                        )
                    )
                }
            )

            currentCoroutineContext().ensureActive()

            when (cropState) {
                is CropExportState.Success -> {
                    val outFile = File(cropState.outputPath)
                    val uri = cropState.galleryUriString?.let { Uri.parse(it) }
                        ?: if (outFile.exists()) Uri.fromFile(outFile) else null
                    val sizeBytes = resolveOutputSizeBytes(context, uri, outFile)
                    val durationLabel = ProjectMediaExporter.formatDuration(durationUs)
                    val specSummary = "$outW × $outH · $fps FPS · MP4 · FrameScope"
                    val galleryFolder = "${Environment.DIRECTORY_MOVIES}/$GALLERY_ALBUM"

                    if (uri != null) {
                        ExportCacheStore.saveExportMetadata(
                            context = context,
                            projectId = project.id,
                            fingerprint = exportFingerprint,
                            uri = uri,
                            displayName = cropState.fileName,
                            galleryFolder = galleryFolder,
                            specSummary = specSummary,
                            sizeBytes = sizeBytes,
                            durationLabel = durationLabel,
                            mimeType = "video/mp4"
                        )
                    }

                    val thumbnail = uri?.let { ExportCacheStore.loadThumbnailFromUri(context, it) }
                        ?: fallbackPreviewBitmap?.copy(Bitmap.Config.ARGB_8888, false)

                    ExportOutputResult(
                        uri = uri,
                        displayName = cropState.fileName,
                        galleryFolder = galleryFolder,
                        specSummary = specSummary,
                        sizeBytes = sizeBytes,
                        sizeMb = sizeBytes / (1024f * 1024f),
                        mimeType = "video/mp4",
                        durationLabel = durationLabel,
                        previewBitmap = thumbnail
                    )
                }
                is CropExportState.Error -> throw IllegalStateException(cropState.message)
                else -> throw IllegalStateException("FrameScope export did not complete.")
            }
        } finally {
            renderer.release()
        }
    }

    private fun resolveCanvasOutputDimensions(
        project: EditorProject,
        sourceSpecs: SourceMediaSpecs?,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int
    ): Pair<Int, Int> {
        val ratio = project.resolvedAspectRatio().coerceIn(0.3f, 3.0f)

        val (rawW, rawH) = if (project.aspectRatio == AspectRatioPreset.CUSTOM &&
            project.customAspectWidth >= 64 && project.customAspectHeight >= 64
        ) {
            // Preserve the user's exact custom canvas resolution (capped safely for mobile encoders).
            val cw = project.customAspectWidth.toFloat()
            val ch = project.customAspectHeight.toFloat()
            val longest = max(cw, ch)
            val scale = if (longest > 2160f) 2160f / longest else 1f
            (cw * scale) to (ch * scale)
        } else {
            // Preserve source video's native long-side resolution (or 1080p for non-video canvases)
            // mapped strictly to the project's exact canvas aspect ratio.
            val srcLong = sourceSpecs?.let { max(it.displayWidth, it.displayHeight) }
                ?: max(previewFrameWidthPx, previewFrameHeightPx).takeIf { it >= 720 }
                ?: 1080
            val targetLong = srcLong.coerceIn(720, 1920).toFloat()
            if (ratio >= 1f) {
                targetLong to (targetLong / ratio)
            } else {
                (targetLong * ratio) to targetLong
            }
        }

        val evenW = ((rawW.roundToInt().coerceAtLeast(64)) + 1) and 1.inv()
        val evenH = ((rawH.roundToInt().coerceAtLeast(64)) + 1) and 1.inv()
        return evenW to evenH
    }

    private fun inspectSourceMedia(context: Context, uri: Uri): SourceMediaSpecs {
        var rawWidth = 0
        var rawHeight = 0
        var rotation = 0
        var bitrateBps: Long? = null
        var fps = 30
        var videoMime: String? = null
        var colorStandard: Int? = null
        var colorRange: Int? = null
        var colorTransfer: Int? = null

        val mmr = MediaMetadataRetriever()
        runCatching {
            mmr.setDataSource(context, uri)
            rawWidth = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            rawHeight = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            bitrateBps = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.takeIf { it > 0L }
        }
        runCatching { mmr.release() }

        val extractor = MediaExtractor()
        runCatching {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoMime = mime
                    if (rawWidth <= 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                        rawWidth = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (rawHeight <= 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                        rawHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = fmt.getInteger(MediaFormat.KEY_ROTATION)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        val f = runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE) }
                            .getOrElse { runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE).roundToInt() }.getOrDefault(0) }
                        if (f in 1..120) fps = f
                    }
                    if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                        colorStandard = fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        colorRange = fmt.getInteger(MediaFormat.KEY_COLOR_RANGE)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        colorTransfer = fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    }
                    break
                }
            }
        }
        runCatching { extractor.release() }

        val safeW = rawWidth.coerceAtLeast(128)
        val safeH = rawHeight.coerceAtLeast(128)
        val normRot = ((rotation % 360) + 360) % 360
        val swapped = normRot == 90 || normRot == 270
        return SourceMediaSpecs(
            displayWidth = if (swapped) safeH else safeW,
            displayHeight = if (swapped) safeW else safeH,
            fps = fps,
            bitrateBps = bitrateBps,
            videoMime = videoMime,
            colorStandard = colorStandard,
            colorRange = colorRange,
            colorTransfer = colorTransfer
        )
    }

    private fun resolveTargetBitrateBps(
        sourceSpecs: SourceMediaSpecs?,
        outW: Int,
        outH: Int,
        fps: Int
    ): Int {
        val srcBitrate = sourceSpecs?.bitrateBps
        if (srcBitrate != null && srcBitrate > 0L) {
            return srcBitrate.coerceIn(500_000L, 40_000_000L).toInt()
        }
        val estimated = (outW.toLong() * outH.toLong() * max(1, fps) * 0.14).roundToInt()
        return estimated.coerceIn(500_000, 40_000_000)
    }

    private fun resolveOutputSizeBytes(context: Context, uri: Uri?, file: File): Long {
        if (file.exists() && file.length() > 0L) return file.length()
        if (uri != null) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) return afd.length
                }
            }
        }
        return 1L
    }
}
