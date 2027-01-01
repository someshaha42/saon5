package com.example.features.caption

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.example.core.export.CodecCapabilityProbe
import com.example.core.export.EglSurfaceRenderer
import com.example.core.export.ExportConfig
import com.example.core.export.ExportSpec
import com.example.core.export.ExportState
import com.example.core.platform.AndroidPlatformCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Video-only HEVC (H.265) MP4 exporter for styled single-row captions.
 *
 * Automatically matches the exact preview stage panel dimensions & aspect ratio (aligned to
 * hardware HEVC codec requirements) and automatically chooses frame rate (24/30/60 FPS)
 * from the caption transition speed — zero manual resolution or frame-rate selection needed.
 *
 * Uses Android's built-in hardware-accelerated `MediaCodec` (`video/hevc`) + [EglSurfaceRenderer]
 * + `MediaMuxer` (`MUXER_OUTPUT_MPEG_4`) and publishes directly to the device Gallery via
 * `MediaStore` (`Movies/S5 Editor`) with zero storage permissions required.
 */
object CaptionVideoExportEngine {

    private const val TIMEOUT_US = 10_000L
    private const val FALLBACK_STAGE_WIDTH_PX = 960
    private const val FALLBACK_STAGE_HEIGHT_PX = 282
    private const val FALLBACK_DENSITY = 3f
    private const val STAGE_PADDING_H_DP = 10f

    suspend fun exportToGallery(
        context: Context,
        segments: List<CaptionSegment>,
        isSample: Boolean,
        styleSettings: CaptionStyleSettings,
        selectedFont: ImportedCaptionFont? = null,
        previewMetrics: CaptionPreviewStageMetrics = CaptionPreviewStageMetrics(),
        sourceName: String?,
        onProgress: (ExportState.Running) -> Unit
    ): ExportState = withContext(Dispatchers.IO) {
        val timeline = CaptionTimingEngine.buildTimeline(segments, isSampleOverride = isSample)
        val effectiveMetrics = normalizeMetrics(previewMetrics)
        val preferredEncoderName = CodecCapabilityProbe.selectVideoEncoderName()
        val encoderCaps = findHevcVideoCapabilities(preferredEncoderName)
        val (outWidth, outHeight) = resolveOutputDimensions(effectiveMetrics, encoderCaps)
        val fps = computeAutoFps(timeline, styleSettings)
        val bitrateBps = computeAutoBitrateBps(outWidth, outHeight, fps)
        val specSummary = "${outWidth}×${outHeight} • $fps FPS"

        val durationMs = timeline.totalDurationMs.coerceAtLeast(1_000L)
        val totalFrames = ((durationMs.toDouble() / 1_000.0) * fps.toDouble())
            .toInt()
            .coerceAtLeast(1)

        val tempDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = sourceName
            ?.substringBeforeLast('.')
            ?.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            ?.trim('_', '-')
            ?.takeIf { it.isNotBlank() }
            ?: "caption"
        val displayName = "${baseName}_caption_$stamp.mp4"
        val tempFile = File(tempDir, displayName)

        var videoEncoder: MediaCodec? = null
        var eglRenderer: EglSurfaceRenderer? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var frameBitmap: Bitmap? = null

        try {
            onProgress(
                ExportState.Running(
                    progress = 0.02f,
                    stage = "$specSummary • Initializing encoder…",
                    currentFrame = 0,
                    totalFrames = totalFrames,
                    audioEncoderUsed = "None"
                )
            )

            val created = createHevcEncoder(preferredEncoderName, outWidth, outHeight, fps, bitrateBps)
            videoEncoder = created.codec
            val encoderName = created.encoderName
            val inputSurface = videoEncoder.createInputSurface()

            val activeMuxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = activeMuxer
            eglRenderer = EglSurfaceRenderer(inputSurface, outWidth, outHeight)
            videoEncoder.start()

            val renderer = CaptionCanvasFrameRenderer(
                timeline = timeline,
                styleSettings = styleSettings,
                selectedFont = selectedFont,
                previewMetrics = effectiveMetrics,
                width = outWidth,
                height = outHeight
            )
            frameBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(frameBitmap)

            val bufferInfo = MediaCodec.BufferInfo()
            var videoTrackIndex = -1

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    videoEncoder.signalEndOfInputStream()
                }
                while (true) {
                    val outIdx = videoEncoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                videoTrackIndex = activeMuxer.addTrack(videoEncoder.outputFormat)
                                activeMuxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = videoEncoder.getOutputBuffer(outIdx)
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (outBuf != null && bufferInfo.size > 0 && !isConfig && muxerStarted && videoTrackIndex >= 0) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                activeMuxer.writeSampleData(videoTrackIndex, outBuf, bufferInfo)
                            }
                            videoEncoder.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            // Cache the last rendered (sentenceId, activeWordIndex) so static frames aren't redrawn;
            // when an animation style is active, redraw every frame so motion stays smooth.
            val hasAnimation = styleSettings.animationStyle != CaptionAnimationStyle.NONE
            var lastSentenceId = Int.MIN_VALUE
            var lastWordIndex = Int.MIN_VALUE
            var hasRenderedFrame = false

            for (frameIdx in 0 until totalFrames) {
                coroutineContext.ensureActive()

                val ptsUs = (frameIdx.toLong() * 1_000_000L) / fps.toLong()
                val timeMs = ptsUs / 1_000L
                val frame = CaptionTimingEngine.resolveFrame(timeline, timeMs)
                val curSentenceId = frame.sentence?.id ?: -1
                val curWordIndex = frame.activeWordIndex

                if (hasAnimation || !hasRenderedFrame || curSentenceId != lastSentenceId || curWordIndex != lastWordIndex) {
                    renderer.renderFrame(canvas, frame, timeMs)
                    lastSentenceId = curSentenceId
                    lastWordIndex = curWordIndex
                    hasRenderedFrame = true
                }

                eglRenderer.drawFrame(frameBitmap, ptsUs)
                drainEncoder(endOfStream = false)

                if (frameIdx == 0 || (frameIdx + 1) % 3 == 0 || frameIdx == totalFrames - 1) {
                    val progress = 0.05f + 0.87f * ((frameIdx + 1).toFloat() / totalFrames.toFloat())
                    onProgress(
                        ExportState.Running(
                            progress = progress,
                            stage = "$specSummary • Frame ${frameIdx + 1} / $totalFrames",
                            currentFrame = frameIdx + 1,
                            totalFrames = totalFrames,
                            videoEncoderUsed = encoderName,
                            audioEncoderUsed = "None"
                        )
                    )
                }
            }

            drainEncoder(endOfStream = true)
            if (muxerStarted) {
                runCatching { muxer.stop() }
                muxerStarted = false
            }
            runCatching { muxer.release() }
            muxer = null

            onProgress(
                ExportState.Running(
                    progress = 0.96f,
                    stage = "Saving MP4 to Gallery…",
                    currentFrame = totalFrames,
                    totalFrames = totalFrames,
                    videoEncoderUsed = encoderName,
                    audioEncoderUsed = "None"
                )
            )

            val savedUri = publishToGallery(context, tempFile, displayName)
                ?: return@withContext ExportState.Error("Could not save video to Gallery.")
            val fileSize = tempFile.length()

            ExportState.Success(
                uri = savedUri,
                displayName = displayName,
                widthPx = outWidth,
                heightPx = outHeight,
                fps = fps,
                fileSizeBytes = fileSize,
                videoEncoderUsed = encoderName,
                audioEncoderUsed = "None"
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ExportState.Error(t.message ?: "Caption video export failed.")
        } finally {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { eglRenderer?.close() }
            runCatching { videoEncoder?.stop() }
            runCatching { videoEncoder?.release() }
            runCatching { frameBitmap?.recycle() }
            runCatching { tempFile.delete() }
        }
    }

    private data class CreatedEncoder(
        val codec: MediaCodec,
        val encoderName: String
    )

    private fun normalizeMetrics(metrics: CaptionPreviewStageMetrics): CaptionPreviewStageMetrics {
        return if (metrics.widthPx >= 16 && metrics.heightPx >= 16) {
            CaptionPreviewStageMetrics(
                widthPx = metrics.widthPx,
                heightPx = metrics.heightPx,
                density = metrics.density.coerceAtLeast(1f),
                fontScale = metrics.fontScale.coerceAtLeast(0.5f)
            )
        } else {
            CaptionPreviewStageMetrics(
                widthPx = FALLBACK_STAGE_WIDTH_PX,
                heightPx = FALLBACK_STAGE_HEIGHT_PX,
                density = FALLBACK_DENSITY,
                fontScale = 1f
            )
        }
    }

    private fun findHevcVideoCapabilities(preferredName: String?): MediaCodecInfo.VideoCapabilities? = runCatching {
        val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val info = codecs.firstOrNull {
            it.isEncoder && preferredName != null && it.name.equals(preferredName, ignoreCase = true)
        } ?: codecs.firstOrNull {
            it.isEncoder && it.supportedTypes.any { t -> t.equals(ExportSpec.VIDEO_MIME_TYPE, ignoreCase = true) }
        }
        info?.getCapabilitiesForType(ExportSpec.VIDEO_MIME_TYPE)?.videoCapabilities
    }.getOrNull()

    /**
     * Resolves video pixel dimensions directly from the measured preview panel while preserving
     * its exact aspect ratio and honoring the hardware HEVC encoder's alignment & min/max limits.
     */
    internal fun resolveOutputDimensions(
        metrics: CaptionPreviewStageMetrics,
        caps: MediaCodecInfo.VideoCapabilities?
    ): Pair<Int, Int> {
        val baseW = metrics.widthPx.toFloat().coerceAtLeast(16f)
        val baseH = metrics.heightPx.toFloat().coerceAtLeast(16f)
        val wAlign = max(2, caps?.widthAlignment ?: 2).let { if (it % 2 == 0) it else it + 1 }
        val hAlign = max(2, caps?.heightAlignment ?: 2).let { if (it % 2 == 0) it else it + 1 }
        val minW = caps?.supportedWidths?.lower ?: 128
        val minH = caps?.supportedHeights?.lower ?: 64
        val maxW = caps?.supportedWidths?.upper ?: 3840
        val maxH = caps?.supportedHeights?.upper ?: 2160

        var scaleFactor = 1f
        if (baseW < minW || baseH < minH) {
            scaleFactor = max(minW / baseW, minH / baseH)
        }
        if (baseW * scaleFactor > maxW || baseH * scaleFactor > maxH) {
            scaleFactor = min(maxW / baseW, maxH / baseH)
        }

        val alignedW = alignToMultiple(baseW * scaleFactor, wAlign).coerceIn(alignUp(minW, wAlign), alignDown(maxW, wAlign).coerceAtLeast(wAlign))
        val alignedH = alignToMultiple(baseH * scaleFactor, hAlign).coerceIn(alignUp(minH, hAlign), alignDown(maxH, hAlign).coerceAtLeast(hAlign))

        if (caps != null && !caps.isSizeSupported(alignedW, alignedH)) {
            val safeW = alignUp(alignedW, max(16, wAlign)).coerceAtMost(alignDown(maxW, max(16, wAlign)))
            val safeH = alignUp(alignedH, max(16, hAlign)).coerceAtMost(alignDown(maxH, max(16, hAlign)))
            if (caps.isSizeSupported(safeW, safeH)) {
                return safeW to safeH
            }
        }
        return alignedW to alignedH
    }

    private fun alignToMultiple(value: Float, multiple: Int): Int {
        val m = multiple.coerceAtLeast(2)
        return ((value / m).roundToInt() * m).coerceAtLeast(m)
    }

    private fun alignUp(value: Int, multiple: Int): Int {
        val m = multiple.coerceAtLeast(2)
        return ((value + m - 1) / m) * m
    }

    private fun alignDown(value: Int, multiple: Int): Int {
        val m = multiple.coerceAtLeast(2)
        return (value / m) * m
    }

    /**
     * Automatically selects 24, 30, or 60 FPS based on animation style and caption cue speed.
     */
    internal fun computeAutoFps(
        timeline: CaptionTimeline,
        styleSettings: CaptionStyleSettings
    ): Int {
        when (styleSettings.animationStyle) {
            CaptionAnimationStyle.SLIDING_BOX,
            CaptionAnimationStyle.WORD_POP,
            CaptionAnimationStyle.ZOOM_BOX -> return 60
            CaptionAnimationStyle.NONE -> Unit
            else -> return 30
        }

        val transitionTimes = sortedSetOf<Long>()
        val trackWords = styleSettings.rowView == CaptionRowViewMode.WORD || styleSettings.highlightEnabled
        for (s in timeline.sentences) {
            transitionTimes.add(s.startMs)
            transitionTimes.add(s.endMs)
            if (trackWords) {
                for (w in s.words) {
                    transitionTimes.add(w.startMs)
                    transitionTimes.add(w.endMs)
                }
            }
        }
        val times = transitionTimes.toList()
        if (times.size < 2) return 30

        var minIntervalMs = Long.MAX_VALUE
        for (i in 1 until times.size) {
            val dt = times[i] - times[i - 1]
            if (dt > 0L && dt < minIntervalMs) {
                minIntervalMs = dt
            }
        }
        val totalSec = (timeline.totalDurationMs / 1000.0).coerceAtLeast(1.0)
        val eventsPerSec = (times.size - 1) / totalSec

        return when {
            minIntervalMs <= 140L || eventsPerSec >= 5.5 -> 60
            minIntervalMs <= 320L || eventsPerSec >= 2.2 -> 30
            else -> 24
        }
    }

    /**
     * Automatically chooses an optimal bitrate within the 7.5–25 Mbps range scaled to pixel rate.
     */
    private fun computeAutoBitrateBps(width: Int, height: Int, fps: Int): Int {
        val pixelsPerSec = width.toDouble() * height.toDouble() * fps.toDouble()
        val rawMbps = ((pixelsPerSec * 0.28) / 1_000_000.0).toFloat()
        val clampedMbps = rawMbps.coerceIn(
            ExportConfig.MIN_VIDEO_BITRATE_MBPS,
            ExportConfig.MAX_VIDEO_BITRATE_MBPS
        )
        return (clampedMbps * 1_000_000f).roundToInt()
    }

    private fun createHevcEncoder(
        preferredName: String?,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int
    ): CreatedEncoder {
        val strictFormat = MediaFormat.createVideoFormat(ExportSpec.VIDEO_MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, ExportSpec.VIDEO_COLOR_FORMAT)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, ExportSpec.VIDEO_IFRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_PROFILE, ExportSpec.VIDEO_PROFILE)
            setInteger(MediaFormat.KEY_LEVEL, ExportSpec.VIDEO_LEVEL)
        }
        val relaxedFormat = MediaFormat.createVideoFormat(ExportSpec.VIDEO_MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, ExportSpec.VIDEO_COLOR_FORMAT)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, ExportSpec.VIDEO_IFRAME_INTERVAL_SEC)
        }

        if (preferredName != null) {
            runCatching {
                val codec = MediaCodec.createByCodecName(preferredName)
                codec.configure(strictFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return CreatedEncoder(codec, codec.name)
            }
            runCatching {
                val codec = MediaCodec.createByCodecName(preferredName)
                codec.configure(relaxedFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return CreatedEncoder(codec, codec.name)
            }
        }
        runCatching {
            val codec = MediaCodec.createEncoderByType(ExportSpec.VIDEO_MIME_TYPE)
            codec.configure(strictFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return CreatedEncoder(codec, codec.name)
        }
        val codec = MediaCodec.createEncoderByType(ExportSpec.VIDEO_MIME_TYPE)
        codec.configure(relaxedFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return CreatedEncoder(codec, codec.name)
    }

    private fun publishToGallery(context: Context, sourceFile: File, displayName: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, ExportSpec.OUTPUT_MIME_TYPE)
            if (AndroidPlatformCompat.supportsScopedMediaStore) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/S5 Editor")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            } ?: return null
            if (AndroidPlatformCompat.supportsScopedMediaStore) {
                val ready = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                resolver.update(uri, ready, null, null)
            }
            uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    /**
     * Stateless Canvas renderer for a single caption frame with uniform font scaling across
     * the entire timeline and exact fidelity to the preview card styling.
     */
    private class CaptionCanvasFrameRenderer(
        private val timeline: CaptionTimeline,
        private val styleSettings: CaptionStyleSettings,
        selectedFont: ImportedCaptionFont?,
        previewMetrics: CaptionPreviewStageMetrics,
        private val width: Int,
        private val height: Int
    ) {
        // Match the preview panel's exact dp/sp coordinate system so text never looks wider or taller
        private val stageScale = min(
            width.toFloat() / previewMetrics.widthPx.toFloat(),
            height.toFloat() / previewMetrics.heightPx.toFloat()
        )
        private val dpScale = previewMetrics.density * stageScale
        private val spScale = previewMetrics.density * previewMetrics.fontScale * stageScale

        private val allCaptionText: String = timeline.sentences.joinToString(" ") { it.text }
        private val resolvedFont: ResolvedCaptionFont = CaptionFontManager.resolveCaptionFont(
            selectedFont = selectedFont,
            sampleText = allCaptionText
        )
        private val captionTypeface: Typeface = resolvedFont.typeface

        private val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = captionTypeface
            isSubpixelText = true
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = captionTypeface
            style = Paint.Style.FILL
            isSubpixelText = true
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = captionTypeface
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isSubpixelText = true
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = captionTypeface
            style = Paint.Style.FILL
            isSubpixelText = true
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = captionTypeface
            style = Paint.Style.FILL
            isSubpixelText = true
        }
        private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = styleSettings.highlightColorArgb.toInt()
        }

        private val bgColor = styleSettings.previewBackgroundColorArgb.toInt()
        private val animStyle = styleSettings.animationStyle
        private val isSentenceMode = styleSettings.rowView == CaptionRowViewMode.SENTENCE &&
            !animStyle.forcesSingleWordInPreview
        private val highlightColor = styleSettings.highlightColorArgb.toInt()
        private val baseShadowColor: Int = if (styleSettings.shadowEnabled) {
            val raw = styleSettings.shadowColorArgb.toInt()
            val opacity = styleSettings.shadowOpacityPercent.coerceIn(0, 100) / 100f
            val alpha = (Color.alpha(raw) * opacity).toInt().coerceIn(0, 255)
            Color.argb(alpha, Color.red(raw), Color.green(raw), Color.blue(raw))
        } else {
            Color.TRANSPARENT
        }
        private val shadowBlurPx: Float = (styleSettings.shadowBlurRadius * 0.6f * dpScale).coerceAtLeast(0.5f)
        private val shadowOffsetXPx: Float = styleSettings.shadowOffsetX * 0.35f * dpScale
        private val shadowOffsetYPx: Float = styleSettings.shadowOffsetY * 0.35f * dpScale
        private val glowBlurPx: Float = styleSettings.shadowBlurRadius.coerceAtLeast(6) * 1.15f * dpScale
        private val animGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = captionTypeface
            style = Paint.Style.FILL
            isSubpixelText = true
        }
        private val stagePadH = STAGE_PADDING_H_DP * dpScale
        private val padH = if (isSentenceMode) {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.14f * dpScale
        } else {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.18f * dpScale
        }
        private val padV = if (isSentenceMode) {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.08f * dpScale
        } else {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.10f * dpScale
        }
        private val cornerRadius = if (isSentenceMode) {
            styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.24f * dpScale
        } else {
            styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.28f * dpScale
        }
        private val wordGapPx = 6f * dpScale
        private val strokeWidthPx = if (styleSettings.strokeEnabled && styleSettings.strokeWidth > 0) {
            styleSettings.strokeWidth * 0.42f * dpScale
        } else {
            0f
        }
        private val outerSafePadH = if (isSentenceMode) {
            if (styleSettings.highlightEnabled) padH + 4f * dpScale else 4f * dpScale
        } else {
            if (styleSettings.highlightEnabled) padH + 6f * dpScale else 6f * dpScale
        }
        private val uniformFontSizePx: Float = computeUniformFontSizePx()
        private val highlightRect = RectF()

        init {
            fillPaint.textSize = uniformFontSizePx
            strokePaint.textSize = uniformFontSizePx
            strokePaint.strokeWidth = strokeWidthPx * 2f
            shadowPaint.textSize = uniformFontSizePx
            glowPaint.textSize = uniformFontSizePx
            animGlowPaint.textSize = uniformFontSizePx

            if (styleSettings.shadowEnabled) {
                shadowPaint.color = baseShadowColor
                shadowPaint.setShadowLayer(shadowBlurPx, shadowOffsetXPx, shadowOffsetYPx, baseShadowColor)

                if (styleSettings.shadowOuterGlowEnabled) {
                    glowPaint.color = baseShadowColor
                    glowPaint.setShadowLayer(glowBlurPx, 0f, 0f, baseShadowColor)
                }
            }
        }

        private fun computeUniformFontSizePx(): Float {
            val containerWidthPx = (width - stagePadH * 2f - outerSafePadH * 2f).coerceAtLeast(40f)
            return if (isSentenceMode) {
                val strokeReserve = if (styleSettings.strokeEnabled) {
                    styleSettings.strokeWidth * 0.85f * dpScale
                } else {
                    0f
                }
                var minSp = 21f
                val floorSp = 8f
                for (sentence in timeline.sentences) {
                    if (sentence.words.isEmpty()) continue
                    val wordGaps = (sentence.words.size - 1).coerceAtLeast(0) * wordGapPx
                    val target = (containerWidthPx - wordGaps - strokeReserve - 8f * dpScale).coerceAtLeast(40f)
                    while (minSp > floorSp) {
                        measurePaint.textSize = minSp * spScale
                        var totalW = 0f
                        for (w in sentence.words) {
                            totalW += measurePaint.measureText(w.text)
                        }
                        if (totalW <= target) break
                        minSp -= 1f
                    }
                }
                minSp.coerceAtLeast(floorSp) * spScale
            } else {
                val strokeReserve = if (styleSettings.strokeEnabled) {
                    styleSettings.strokeWidth * 0.9f * dpScale
                } else {
                    0f
                }
                val target = (containerWidthPx - strokeReserve - 8f * dpScale).coerceAtLeast(40f)
                var minSp = 28f
                val floorSp = 10f
                for (sentence in timeline.sentences) {
                    for (word in sentence.words) {
                        while (minSp > floorSp) {
                            measurePaint.textSize = minSp * spScale
                            if (measurePaint.measureText(word.text) <= target) break
                            minSp -= 1f
                        }
                    }
                }
                minSp.coerceAtLeast(floorSp) * spScale
            }
        }

        fun renderFrame(canvas: Canvas, frame: ActiveCaptionFrame, timeMs: Long) {
            // Composite solid black under preview background so alpha colors render cleanly in MP4
            canvas.drawColor(Color.BLACK)
            canvas.drawColor(bgColor)

            val sentence = frame.sentence ?: return
            val wordsToDraw: List<TimedWord> = if (isSentenceMode) {
                sentence.words
            } else {
                val activeWord = frame.word ?: return
                listOf(activeWord)
            }
            if (wordsToDraw.isEmpty()) return

            val sentenceAnim = if (isSentenceMode) {
                CaptionAnimationEngine.computeSentenceState(
                    style = animStyle,
                    sentence = sentence,
                    activeWordIndex = frame.activeWordIndex,
                    timeMs = timeMs,
                    highlightEnabled = styleSettings.highlightEnabled,
                    dimOpacityPercent = styleSettings.animDimOpacityPercent,
                    glowEnabled = styleSettings.animGlowEnabled,
                    glowIntensityPercent = styleSettings.animGlowIntensityPercent
                )
            } else {
                CaptionAnimSentenceState(
                    wordStates = listOf(
                        CaptionAnimationEngine.computeSingleWordState(
                            style = animStyle,
                            word = wordsToDraw.first(),
                            timeMs = timeMs,
                            dimOpacityPercent = styleSettings.animDimOpacityPercent,
                            glowEnabled = styleSettings.animGlowEnabled,
                            glowIntensityPercent = styleSettings.animGlowIntensityPercent
                        )
                    )
                )
            }
            if (sentenceAnim.alpha <= 0.01f) return

            val fm = fillPaint.fontMetrics
            val textHeight = fm.descent - fm.ascent
            val baselineY = (height / 2f) - ((fm.ascent + fm.descent) / 2f)
            val boxTop = baselineY + fm.ascent
            val boxBottom = baselineY + fm.descent

            val wordWidths = FloatArray(wordsToDraw.size)
            val wordLefts = FloatArray(wordsToDraw.size)
            var totalRowWidth = 0f

            for (i in wordsToDraw.indices) {
                val w = wordsToDraw[i]
                val ww = fillPaint.measureText(w.text)
                wordWidths[i] = ww
                totalRowWidth += ww
                if (i < wordsToDraw.lastIndex) {
                    totalRowWidth += wordGapPx
                }
            }

            var cursorX = (width - totalRowWidth) * 0.5f
            for (i in wordsToDraw.indices) {
                wordLefts[i] = cursorX
                cursorX += wordWidths[i] + if (i < wordsToDraw.lastIndex) wordGapPx else 0f
            }

            val cx = width * 0.5f
            val cy = height * 0.5f
            canvas.save()
            canvas.translate(0f, sentenceAnim.offsetYDp * dpScale)
            if (sentenceAnim.scale != 1f) {
                canvas.scale(sentenceAnim.scale, sentenceAnim.scale, cx, cy)
            }

            // Continuous gliding pill behind the entire row for SLIDING_BOX
            if (isSentenceMode && sentenceAnim.hasSlidingBox && styleSettings.highlightEnabled) {
                val toIdx = sentenceAnim.boxToWordIndex.coerceIn(0, wordsToDraw.lastIndex)
                val fromIdx = sentenceAnim.boxFromWordIndex.coerceIn(0, wordsToDraw.lastIndex)
                val t = sentenceAnim.boxSlideProgress
                val left = CaptionAnimationEngine.lerp(wordLefts[fromIdx], wordLefts[toIdx], t) - padH
                val right = CaptionAnimationEngine.lerp(
                    wordLefts[fromIdx] + wordWidths[fromIdx],
                    wordLefts[toIdx] + wordWidths[toIdx],
                    t
                ) + padH
                val top = boxTop - padV
                val bottom = boxBottom + padV

                if (sentenceAnim.boxGlowAlpha > 0.01f) {
                    val glowPad = (2.5f + sentenceAnim.boxGlowAlpha * 5.5f) * dpScale
                    highlightRect.set(left - glowPad, top - glowPad, right + glowPad, bottom + glowPad)
                    highlightPaint.color = scaleAlpha(
                        highlightColor,
                        sentenceAnim.boxGlowAlpha.coerceIn(0f, 0.7f) * sentenceAnim.alpha
                    )
                    canvas.drawRoundRect(highlightRect, cornerRadius + glowPad, cornerRadius + glowPad, highlightPaint)
                }

                highlightRect.set(left, top, right, bottom)
                highlightPaint.color = scaleAlpha(highlightColor, sentenceAnim.alpha)
                canvas.drawRoundRect(highlightRect, cornerRadius, cornerRadius, highlightPaint)
            }

            for (i in wordsToDraw.indices) {
                val w = wordsToDraw[i]
                val ww = wordWidths[i]
                val wx = wordLefts[i]
                val wordAnim = sentenceAnim.wordStates.getOrNull(i) ?: CaptionAnimWordState()
                val combinedAlpha = (sentenceAnim.alpha * wordAnim.alpha).coerceIn(0f, 1f)
                if (combinedAlpha <= 0.01f) continue

                val isWordActive = !isSentenceMode || w.wordIndex == frame.activeWordIndex
                val showStaticWordBox = styleSettings.highlightEnabled &&
                    isWordActive &&
                    !sentenceAnim.hasSlidingBox &&
                    !animStyle.usesActiveColorShift &&
                    wordAnim.highlightBoxAlpha > 0.01f

                val wordCx = wx + ww * 0.5f
                val wordCy = (boxTop + boxBottom) * 0.5f

                canvas.save()
                canvas.translate(0f, wordAnim.offsetYDp * dpScale)
                if (wordAnim.scale != 1f) {
                    canvas.scale(wordAnim.scale, wordAnim.scale, wordCx, wordCy)
                }

                if (showStaticWordBox) {
                    val boxAlpha = (sentenceAnim.alpha * wordAnim.highlightBoxAlpha).coerceIn(0f, 1f)
                    val fullW = ww + padH * 2f
                    val fullH = textHeight + padV * 2f
                    val scaledW = fullW * wordAnim.highlightBoxScale
                    val scaledH = fullH * wordAnim.highlightBoxScale
                    val bLeft = wordCx - scaledW * 0.5f
                    val bTop = wordCy - scaledH * 0.5f

                    if (wordAnim.glowAlpha > 0.01f) {
                        val gPad = 3.5f * dpScale
                        highlightRect.set(bLeft - gPad, bTop - gPad, bLeft + scaledW + gPad, bTop + scaledH + gPad)
                        highlightPaint.color = scaleAlpha(highlightColor, wordAnim.glowAlpha * boxAlpha * 0.45f)
                        canvas.drawRoundRect(highlightRect, cornerRadius + gPad, cornerRadius + gPad, highlightPaint)
                    }

                    highlightRect.set(bLeft, bTop, bLeft + scaledW, bTop + scaledH)
                    highlightPaint.color = scaleAlpha(highlightColor, boxAlpha)
                    canvas.drawRoundRect(highlightRect, cornerRadius, cornerRadius, highlightPaint)
                }

                val overrideFill = if (wordAnim.useHighlightColor) highlightColor else null
                val hasPartialReveal = wordAnim.revealFraction < 0.99f

                // Karaoke dim base layer
                if (hasPartialReveal && wordAnim.unrevealedAlpha > 0.01f) {
                    drawStyledWord(
                        canvas = canvas,
                        text = w.text,
                        x = wx,
                        baselineY = baselineY,
                        top = boxTop,
                        width = ww,
                        textHeight = textHeight,
                        alphaFactor = (combinedAlpha * wordAnim.unrevealedAlpha).coerceIn(0f, 1f),
                        overrideFillColor = overrideFill
                    )
                }

                // Active color glow halo
                if (wordAnim.glowAlpha > 0.05f && wordAnim.useHighlightColor) {
                    val gColor = scaleAlpha(highlightColor, wordAnim.glowAlpha * combinedAlpha)
                    animGlowPaint.color = gColor
                    animGlowPaint.setShadowLayer(11f * dpScale, 0f, 0f, gColor)
                    canvas.drawText(w.text, wx, baselineY, animGlowPaint)
                }

                if (hasPartialReveal) {
                    val rightClip = wx + ww * wordAnim.revealFraction.coerceIn(0f, 1f)
                    if (rightClip > wx + 0.5f) {
                        val bleed = maxOf(shadowBlurPx, glowBlurPx, strokeWidthPx * 2f) + 28f * dpScale
                        canvas.save()
                        canvas.clipRect(
                            wx - bleed,
                            boxTop - bleed,
                            rightClip,
                            boxBottom + bleed
                        )
                        drawStyledWord(
                            canvas = canvas,
                            text = w.text,
                            x = wx,
                            baselineY = baselineY,
                            top = boxTop,
                            width = ww,
                            textHeight = textHeight,
                            alphaFactor = combinedAlpha,
                            overrideFillColor = overrideFill
                        )
                        canvas.restore()
                    }
                } else {
                    drawStyledWord(
                        canvas = canvas,
                        text = w.text,
                        x = wx,
                        baselineY = baselineY,
                        top = boxTop,
                        width = ww,
                        textHeight = textHeight,
                        alphaFactor = combinedAlpha,
                        overrideFillColor = overrideFill
                    )
                }

                canvas.restore()
            }

            canvas.restore()
        }

        private fun drawStyledWord(
            canvas: Canvas,
            text: String,
            x: Float,
            baselineY: Float,
            top: Float,
            width: Float,
            textHeight: Float,
            alphaFactor: Float,
            overrideFillColor: Int?
        ) {
            if (alphaFactor <= 0.01f) return

            // 1. Outer Glow
            if (styleSettings.shadowEnabled && styleSettings.shadowOuterGlowEnabled) {
                val gCol = scaleAlpha(baseShadowColor, alphaFactor)
                glowPaint.color = gCol
                glowPaint.setShadowLayer(glowBlurPx, 0f, 0f, gCol)
                canvas.drawText(text, x, baselineY, glowPaint)
                canvas.drawText(text, x, baselineY, glowPaint)
            }

            // 2. Shadow
            if (styleSettings.shadowEnabled) {
                val sCol = scaleAlpha(baseShadowColor, alphaFactor)
                shadowPaint.color = sCol
                shadowPaint.setShadowLayer(shadowBlurPx, shadowOffsetXPx, shadowOffsetYPx, sCol)
                canvas.drawText(text, x, baselineY, shadowPaint)
            }

            // 3. Stroke (solid or gradient) behind fill
            if (strokeWidthPx > 0f) {
                if (styleSettings.strokePaintMode == CaptionPaintMode.GRADIENT) {
                    strokePaint.shader = buildLinearShader(
                        config = styleSettings.strokeGradient,
                        left = x,
                        top = top,
                        w = width.coerceAtLeast(1f),
                        h = textHeight.coerceAtLeast(1f)
                    )
                    strokePaint.alpha = (255f * alphaFactor).toInt().coerceIn(0, 255)
                } else {
                    strokePaint.shader = null
                    strokePaint.color = scaleAlpha(styleSettings.strokeColorArgb.toInt(), alphaFactor)
                }
                canvas.drawText(text, x, baselineY, strokePaint)
            }

            // 4. Fill (override animation tint, solid, gradient, or white if Text Color toggle is OFF)
            when {
                overrideFillColor != null -> {
                    fillPaint.shader = null
                    fillPaint.color = scaleAlpha(overrideFillColor, alphaFactor)
                }
                !styleSettings.textColorEnabled -> {
                    fillPaint.shader = null
                    fillPaint.color = scaleAlpha(Color.WHITE, alphaFactor)
                }
                styleSettings.textColorPaintMode == CaptionPaintMode.GRADIENT -> {
                    fillPaint.shader = buildLinearShader(
                        config = styleSettings.textGradient,
                        left = x,
                        top = top,
                        w = width.coerceAtLeast(1f),
                        h = textHeight.coerceAtLeast(1f)
                    )
                    fillPaint.alpha = (255f * alphaFactor).toInt().coerceIn(0, 255)
                }
                else -> {
                    fillPaint.shader = null
                    fillPaint.color = scaleAlpha(styleSettings.textColorArgb.toInt(), alphaFactor)
                }
            }
            canvas.drawText(text, x, baselineY, fillPaint)
        }

        private fun scaleAlpha(argb: Int, factor: Float): Int {
            val a = (Color.alpha(argb) * factor.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
            return Color.argb(a, Color.red(argb), Color.green(argb), Color.blue(argb))
        }

        private fun buildLinearShader(
            config: CaptionGradientConfig,
            left: Float,
            top: Float,
            w: Float,
            h: Float
        ): Shader {
            val safeStops = config.normalizedStops()
            val safeAngle = if (config.angleDegrees.isFinite()) config.angleDegrees else 0f
            val rad = safeAngle * (PI.toFloat() / 180f)
            val dx = cos(rad)
            val dy = sin(rad)
            val halfDiag = hypot(w, h) * 0.5f
            val cx = left + w * 0.5f
            val cy = top + h * 0.5f
            val colors = IntArray(safeStops.size) { safeStops[it].colorArgb.toInt() }
            val positions = FloatArray(safeStops.size) { safeStops[it].position }
            return LinearGradient(
                cx - dx * halfDiag,
                cy - dy * halfDiag,
                cx + dx * halfDiag,
                cy + dy * halfDiag,
                colors,
                positions,
                Shader.TileMode.CLAMP
            )
        }
    }
}
