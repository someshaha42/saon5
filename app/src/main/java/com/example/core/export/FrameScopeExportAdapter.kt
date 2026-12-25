package com.example.core.export

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.LayerType
import com.example.core.storage.SourceMediaResolver
import com.example.framescope.crop.CropExportState
import com.example.framescope.crop.CropMediaType
import com.example.framescope.crop.ImportedMediaInfo
import com.example.framescope.crop.NormalizedCropRect
import com.example.framescope.crop.PipExportSpec
import com.example.framescope.crop.TimelineSegment
import com.example.framescope.crop.VideoContainerFormat
import com.example.framescope.crop.VideoCropProcessor
import com.example.framescope.crop.VideoExportFormatOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Direct adapter from S5 Editor projects to the imported FrameScope [VideoCropProcessor].
 * All video exports run strictly through [VideoCropProcessor.exportCroppedVideo].
 */
internal object FrameScopeExportAdapter {

    private const val GALLERY_ALBUM = "S5Editor"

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

        val visibleVideos = effectiveProject.layers
            .filter { !it.isHidden && it.type == LayerType.VIDEO && !it.mediaUri.isNullOrBlank() }
            .sortedBy { it.trackIndex }

        val mainLayer = visibleVideos.firstOrNull()
            ?: throw IllegalStateException("FrameScope export engine requires at least one video layer.")

        val mainUri = Uri.parse(mainLayer.mediaUri!!)
        val mediaInfo = inspectVideoMediaInfo(context, mainUri, mainLayer)

        val targetAspect = effectiveProject.resolvedAspectRatio().coerceIn(0.2f, 5.0f)
        val cropRect = computeAspectCropRect(
            displayWidth = mediaInfo.displayWidth,
            displayHeight = mediaInfo.displayHeight,
            targetAspect = targetAspect
        )

        val cropW = (mediaInfo.displayWidth * cropRect.widthFraction).roundToInt().coerceAtLeast(64)
        val cropH = (mediaInfo.displayHeight * cropRect.heightFraction).roundToInt().coerceAtLeast(64)
        val targetBitrateBps = resolveTargetBitrateBps(mediaInfo, cropW, cropH)

        val sourceDurationMs = mediaInfo.durationMs.coerceAtLeast(100L)
        val trimStartMs = 0L
        val trimEndMs = minOf(sourceDurationMs, mainLayer.durationUs.coerceAtLeast(100_000L) / 1000L)
            .coerceAtLeast(100L)
        val mainSegments = listOf(
            TimelineSegment(
                id = mainLayer.id,
                sourceStartMs = trimStartMs,
                sourceEndMs = trimEndMs
            )
        )
        val mainVolume = if (mainLayer.audio.isMuted) 0f else mainLayer.audio.volume.coerceIn(0f, 1f)

        val pipOverlays = buildPipOverlays(
            context = context,
            layers = effectiveProject.layers,
            excludeLayerId = mainLayer.id,
            previewFrameWidthPx = previewFrameWidthPx.coerceAtLeast(1),
            previewFrameHeightPx = previewFrameHeightPx.coerceAtLeast(1)
        )

        val formatOption = VideoExportFormatOption(
            label = "MP4",
            container = VideoContainerFormat.MP4,
            isOriginal = true
        )

        val exportFingerprint = ExportCacheStore.computeFingerprint(project)

        val cropState = VideoCropProcessor.exportCroppedVideo(
            context = context,
            media = mediaInfo,
            cropRect = cropRect,
            formatOption = formatOption,
            targetBitrateBps = targetBitrateBps,
            trimStartMs = trimStartMs,
            trimEndMs = trimEndMs,
            allowLosslessPassthrough = false,
            mainSegments = mainSegments,
            mainVolume = mainVolume,
            pipOverlays = pipOverlays,
            onProgress = { progress, statusText ->
                onProgress(
                    ExportProgressUpdate(
                        progress = progress.coerceIn(0f, 1f),
                        stageLabel = statusText.ifBlank { "Exporting..." },
                        detailLabel = "${cropW} × ${cropH} · FrameScope"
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
                val durationLabel = ProjectMediaExporter.formatDuration((trimEndMs - trimStartMs).coerceAtLeast(0L) * 1000L)
                val specSummary = "${cropW} × ${cropH} · ${mediaInfo.fps} FPS · MP4 · FrameScope"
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
    }

    private fun inspectVideoMediaInfo(
        context: Context,
        uri: Uri,
        layer: EditorLayer
    ): ImportedMediaInfo {
        var rawWidth = 0
        var rawHeight = 0
        var rotation = 0
        var durationMs = (layer.durationUs / 1000L).coerceAtLeast(1000L)
        var bitrateBps: Long? = null
        var fps = 30
        var videoMime: String? = null
        var colorStandard: Int? = null
        var colorRange: Int? = null
        var colorTransfer: Int? = null
        var audioMime: String? = null
        var audioChannels: Int? = null
        var audioSampleRate: Int? = null
        var audioBitrate: Long? = null

        val mmr = MediaMetadataRetriever()
        runCatching {
            mmr.setDataSource(context, uri)
            rawWidth = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            rawHeight = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0L }?.let {
                durationMs = it
            }
            bitrateBps = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.takeIf { it > 0L }
        }
        runCatching { mmr.release() }

        val extractor = MediaExtractor()
        runCatching {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (videoMime == null && mime.startsWith("video/")) {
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
                        if (f in 1..240) fps = f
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
                } else if (audioMime == null && mime.startsWith("audio/")) {
                    audioMime = mime
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        audioChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        audioSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        audioBitrate = fmt.getInteger(MediaFormat.KEY_BIT_RATE).toLong().takeIf { it > 0L }
                    }
                }
            }
        }
        runCatching { extractor.release() }

        val safeRawW = rawWidth.coerceAtLeast(128)
        val safeRawH = rawHeight.coerceAtLeast(128)
        val normRot = ((rotation % 360) + 360) % 360
        val swapped = normRot == 90 || normRot == 270
        val dispW = if (swapped) safeRawH else safeRawW
        val dispH = if (swapped) safeRawW else safeRawH

        return ImportedMediaInfo(
            uri = uri,
            displayName = layer.name.ifBlank { "video.mp4" },
            mimeType = context.contentResolver.getType(uri) ?: "video/mp4",
            extension = "mp4",
            mediaType = CropMediaType.VIDEO,
            rawWidth = safeRawW,
            rawHeight = safeRawH,
            rotationDegrees = normRot,
            displayWidth = dispW,
            displayHeight = dispH,
            durationMs = durationMs,
            fps = fps,
            originalBitrateBps = bitrateBps,
            colorStandard = colorStandard,
            colorRange = colorRange,
            colorTransfer = colorTransfer,
            sourceVideoMime = videoMime,
            audioMime = audioMime,
            audioChannelCount = audioChannels,
            audioSampleRateHz = audioSampleRate,
            audioBitrateBps = audioBitrate
        )
    }

    private fun computeAspectCropRect(
        displayWidth: Int,
        displayHeight: Int,
        targetAspect: Float
    ): NormalizedCropRect {
        val srcAspect = displayWidth.toFloat() / displayHeight.toFloat().coerceAtLeast(1f)
        if (abs(srcAspect - targetAspect) <= 0.01f) {
            return NormalizedCropRect(0f, 0f, 1f, 1f)
        }
        return if (srcAspect > targetAspect) {
            val widthFraction = (targetAspect / srcAspect).coerceIn(0.05f, 1f)
            val left = (1f - widthFraction) * 0.5f
            NormalizedCropRect(left = left, top = 0f, right = left + widthFraction, bottom = 1f)
        } else {
            val heightFraction = (srcAspect / targetAspect).coerceIn(0.05f, 1f)
            val top = (1f - heightFraction) * 0.5f
            NormalizedCropRect(left = 0f, top = top, right = 1f, bottom = top + heightFraction)
        }
    }

    private fun resolveTargetBitrateBps(media: ImportedMediaInfo, cropW: Int, cropH: Int): Int {
        val srcBitrate = media.originalBitrateBps
        if (srcBitrate != null && srcBitrate > 0L) {
            return srcBitrate.coerceIn(500_000L, 40_000_000L).toInt()
        }
        val estimated = (cropW.toLong() * cropH.toLong() * max(1, media.fps) * 0.14).roundToInt()
        return estimated.coerceIn(500_000, 40_000_000)
    }

    private fun buildPipOverlays(
        context: Context,
        layers: List<EditorLayer>,
        excludeLayerId: String,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int
    ): List<PipExportSpec> {
        return layers
            .filter {
                !it.isHidden &&
                    it.id != excludeLayerId &&
                    (it.type == LayerType.VIDEO || it.type == LayerType.PHOTO || it.type == LayerType.PNG) &&
                    !it.mediaUri.isNullOrBlank()
            }
            .sortedBy { it.trackIndex }
            .mapNotNull { layer ->
                val uri = runCatching { Uri.parse(layer.mediaUri!!) }.getOrNull() ?: return@mapNotNull null
                val isVideo = layer.type == LayerType.VIDEO
                val durMs = (layer.durationUs / 1000L).coerceAtLeast(100L)
                val t = layer.baseTransform
                val cx = (0.5f + t.positionX / previewFrameWidthPx.toFloat()).coerceIn(0f, 1f)
                val cy = (0.5f + t.positionY / previewFrameHeightPx.toFloat()).coerceIn(0f, 1f)
                val boxW = t.scaleX.coerceIn(0.05f, 2f)
                PipExportSpec(
                    id = layer.id,
                    uri = uri,
                    mediaType = if (isVideo) CropMediaType.VIDEO else CropMediaType.IMAGE,
                    displayWidth = previewFrameWidthPx,
                    displayHeight = previewFrameHeightPx,
                    timelineStartMs = (layer.startTimeUs / 1000L).coerceAtLeast(0L),
                    segments = listOf(
                        TimelineSegment(
                            id = layer.id,
                            sourceStartMs = 0L,
                            sourceEndMs = durMs
                        )
                    ),
                    boxCenterX = cx,
                    boxCenterY = cy,
                    boxWidthFraction = boxW,
                    cropRect = NormalizedCropRect(0f, 0f, 1f, 1f),
                    volume = if (layer.audio.isMuted) 0f else layer.audio.volume.coerceIn(0f, 1f),
                    opacity = t.opacity.coerceIn(0f, 1f)
                )
            }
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
