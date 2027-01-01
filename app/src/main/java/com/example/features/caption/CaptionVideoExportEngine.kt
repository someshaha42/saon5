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
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.res.ResourcesCompat
import com.example.R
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
import kotlin.math.sin

/**
 * Video-only HEVC (H.265) MP4 exporter for styled single-row captions.
 *
 * Uses Android's built-in hardware-accelerated `MediaCodec` (`video/hevc`) + [EglSurfaceRenderer]
 * + `MediaMuxer` (`MUXER_OUTPUT_MPEG_4`) and publishes directly to the device Gallery via
 * `MediaStore` (`Movies/S5 Editor`) with zero storage permissions required.
 *
 * Renders the exact current Caption Style (uniform font scale, preview background color,
 * word-only highlight pill with radius/size, solid/gradient text, shadow/outer glow,
 * solid/gradient stroke, and optional word-attached emojis) with ZERO animations.
 */
object CaptionVideoExportEngine {

    private const val TIMEOUT_US = 10_000L
    private const val REF_STAGE_WIDTH = 320f
    private const val EXPORT_ASPECT_RATIO = 16f / 9f

    suspend fun exportToGallery(
        context: Context,
        segments: List<CaptionSegment>,
        isSample: Boolean,
        styleSettings: CaptionStyleSettings,
        config: ExportConfig,
        sourceName: String?,
        onProgress: (ExportState.Running) -> Unit
    ): ExportState = withContext(Dispatchers.IO) {
        val timeline = CaptionTimingEngine.buildTimeline(segments, isSampleOverride = isSample)
        val (outWidth, outHeight) = config.resolution.resolveDimensions(EXPORT_ASPECT_RATIO)
        val fps = config.frameRate.fps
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
                    stage = "Initializing HEVC encoder…",
                    currentFrame = 0,
                    totalFrames = totalFrames,
                    audioEncoderUsed = "None"
                )
            )

            val created = createHevcEncoder(outWidth, outHeight, fps, config.videoBitrateBps)
            videoEncoder = created.codec
            val encoderName = created.encoderName
            val inputSurface = videoEncoder.createInputSurface()

            val activeMuxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = activeMuxer
            eglRenderer = EglSurfaceRenderer(inputSurface, outWidth, outHeight)
            videoEncoder.start()

            val renderer = CaptionCanvasFrameRenderer(
                context = context,
                timeline = timeline,
                styleSettings = styleSettings,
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

            // Cache the last rendered (sentenceId, activeWordIndex) so static frames aren't redrawn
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

                if (!hasRenderedFrame || curSentenceId != lastSentenceId || curWordIndex != lastWordIndex) {
                    renderer.renderFrame(canvas, frame)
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
                            stage = "Encoding frame ${frameIdx + 1} / $totalFrames",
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

    private fun createHevcEncoder(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int
    ): CreatedEncoder {
        val preferredName = CodecCapabilityProbe.selectVideoEncoderName()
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
        context: Context,
        private val timeline: CaptionTimeline,
        private val styleSettings: CaptionStyleSettings,
        private val width: Int,
        private val height: Int
    ) {
        private val scale = width.toFloat() / REF_STAGE_WIDTH
        private val boldTypeface: Typeface = runCatching {
            val base = ResourcesCompat.getFont(context, R.font.inter)
            if (base != null) Typeface.create(base, Typeface.BOLD)
            else Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }.getOrElse { Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) }

        private val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            isSubpixelText = true
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            style = Paint.Style.FILL
            isSubpixelText = true
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isSubpixelText = true
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            style = Paint.Style.FILL
            isSubpixelText = true
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = boldTypeface
            style = Paint.Style.FILL
            isSubpixelText = true
        }
        private val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isSubpixelText = true
        }
        private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = styleSettings.highlightColorArgb.toInt()
        }

        private val bgColor = styleSettings.previewBackgroundColorArgb.toInt()
        private val isSentenceMode = styleSettings.rowView == CaptionRowViewMode.SENTENCE
        private val padH = if (isSentenceMode) {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.14f * scale
        } else {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.18f * scale
        }
        private val padV = if (isSentenceMode) {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.08f * scale
        } else {
            styleSettings.highlightSizePercent.coerceIn(0, 100) * 0.10f * scale
        }
        private val cornerRadius = if (isSentenceMode) {
            styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.24f * scale
        } else {
            styleSettings.highlightRadiusPercent.coerceIn(0, 100) * 0.28f * scale
        }
        private val wordGapPx = 6f * scale
        private val emojiGapPx = if (isSentenceMode) 3f * scale else 6f * scale
        private val strokeWidthPx = if (styleSettings.strokeEnabled && styleSettings.strokeWidth > 0) {
            styleSettings.strokeWidth * 0.42f * scale
        } else {
            0f
        }
        private val outerSafePadH = if (styleSettings.highlightEnabled) padH + 10f * scale else 12f * scale
        private val uniformFontSizePx: Float = computeUniformFontSizePx()
        private val emojiFontSizePx: Float = uniformFontSizePx * 0.92f
        private val highlightRect = RectF()

        init {
            fillPaint.textSize = uniformFontSizePx
            strokePaint.textSize = uniformFontSizePx
            strokePaint.strokeWidth = strokeWidthPx * 2f
            shadowPaint.textSize = uniformFontSizePx
            glowPaint.textSize = uniformFontSizePx
            emojiPaint.textSize = emojiFontSizePx

            if (styleSettings.shadowEnabled) {
                val baseColor = styleSettings.shadowColorArgb.toInt()
                val opacity = styleSettings.shadowOpacityPercent.coerceIn(0, 100) / 100f
                val alpha = (Color.alpha(baseColor) * opacity).toInt().coerceIn(0, 255)
                val shadowColor = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                val blur = (styleSettings.shadowBlurRadius * 0.6f * scale).coerceAtLeast(0.5f)
                val ox = styleSettings.shadowOffsetX * 0.35f * scale
                val oy = styleSettings.shadowOffsetY * 0.35f * scale
                shadowPaint.color = shadowColor
                shadowPaint.setShadowLayer(blur, ox, oy, shadowColor)

                if (styleSettings.shadowOuterGlowEnabled) {
                    val glowBlur = (styleSettings.shadowBlurRadius.coerceAtLeast(6) * 1.15f * scale)
                    glowPaint.color = shadowColor
                    glowPaint.setShadowLayer(glowBlur, 0f, 0f, shadowColor)
                }
            }
        }

        private fun computeUniformFontSizePx(): Float {
            val availableWidth = (width - outerSafePadH * 2f).coerceAtLeast(100f)
            val strokeReserve = strokeWidthPx * 2f
            return if (isSentenceMode) {
                var minPx = 21f * scale
                val floorPx = 8f * scale
                for (sentence in timeline.sentences) {
                    if (sentence.words.isEmpty()) continue
                    val wordGaps = (sentence.words.size - 1).coerceAtLeast(0) * wordGapPx
                    val emojiGaps = if (styleSettings.emojiEnabled) {
                        sentence.words.count { it.emoji != null } * emojiGapPx
                    } else {
                        0f
                    }
                    val target = (availableWidth - wordGaps - emojiGaps - strokeReserve).coerceAtLeast(60f)
                    while (minPx > floorPx) {
                        measurePaint.textSize = minPx
                        emojiPaint.textSize = minPx * 0.92f
                        var totalW = 0f
                        for (w in sentence.words) {
                            totalW += measurePaint.measureText(w.text)
                            if (styleSettings.emojiEnabled && w.emoji != null) {
                                totalW += emojiPaint.measureText(w.emoji)
                            }
                        }
                        if (totalW <= target) break
                        minPx -= 0.75f * scale
                    }
                }
                minPx.coerceAtLeast(floorPx)
            } else {
                var minPx = 28f * scale
                val floorPx = 10f * scale
                for (sentence in timeline.sentences) {
                    for (word in sentence.words) {
                        val showEmoji = styleSettings.emojiEnabled && word.emoji != null
                        val reserve = (if (showEmoji) emojiGapPx else 0f) + strokeReserve
                        val target = (availableWidth - reserve).coerceAtLeast(60f)
                        while (minPx > floorPx) {
                            measurePaint.textSize = minPx
                            emojiPaint.textSize = minPx * 0.92f
                            var totalW = measurePaint.measureText(word.text)
                            if (showEmoji && word.emoji != null) {
                                totalW += emojiPaint.measureText(word.emoji)
                            }
                            if (totalW <= target) break
                            minPx -= 0.75f * scale
                        }
                    }
                }
                minPx.coerceAtLeast(floorPx)
            }
        }

        fun renderFrame(canvas: Canvas, frame: ActiveCaptionFrame) {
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

            val fm = fillPaint.fontMetrics
            val textHeight = fm.descent - fm.ascent
            val baselineY = (height / 2f) - ((fm.ascent + fm.descent) / 2f)
            val boxTop = baselineY + fm.ascent
            val boxBottom = baselineY + fm.descent

            val wordWidths = FloatArray(wordsToDraw.size)
            val emojiWidths = FloatArray(wordsToDraw.size)
            var totalRowWidth = 0f

            for (i in wordsToDraw.indices) {
                val w = wordsToDraw[i]
                val ww = fillPaint.measureText(w.text)
                wordWidths[i] = ww
                val ew = if (styleSettings.emojiEnabled && w.emoji != null) {
                    emojiPaint.measureText(w.emoji)
                } else {
                    0f
                }
                emojiWidths[i] = ew
                totalRowWidth += ww
                if (ew > 0f) {
                    totalRowWidth += emojiGapPx + ew
                }
                if (i < wordsToDraw.lastIndex) {
                    totalRowWidth += wordGapPx
                }
            }

            var cursorX = (width - totalRowWidth) * 0.5f

            for (i in wordsToDraw.indices) {
                val w = wordsToDraw[i]
                val ww = wordWidths[i]
                val ew = emojiWidths[i]
                val isHighlighted = styleSettings.highlightEnabled &&
                    (!isSentenceMode || w.wordIndex == frame.activeWordIndex)

                if (isHighlighted) {
                    highlightRect.set(
                        cursorX - padH,
                        boxTop - padV,
                        cursorX + ww + padH,
                        boxBottom + padV
                    )
                    canvas.drawRoundRect(highlightRect, cornerRadius, cornerRadius, highlightPaint)
                }

                // 1. Outer Glow
                if (styleSettings.shadowEnabled && styleSettings.shadowOuterGlowEnabled) {
                    canvas.drawText(w.text, cursorX, baselineY, glowPaint)
                    canvas.drawText(w.text, cursorX, baselineY, glowPaint)
                }

                // 2. Shadow
                if (styleSettings.shadowEnabled) {
                    canvas.drawText(w.text, cursorX, baselineY, shadowPaint)
                }

                // 3. Stroke (solid or gradient) behind fill
                if (strokeWidthPx > 0f) {
                    if (styleSettings.strokePaintMode == CaptionPaintMode.GRADIENT) {
                        strokePaint.shader = buildLinearShader(
                            config = styleSettings.strokeGradient,
                            left = cursorX,
                            top = boxTop,
                            w = ww.coerceAtLeast(1f),
                            h = textHeight.coerceAtLeast(1f)
                        )
                    } else {
                        strokePaint.shader = null
                        strokePaint.color = styleSettings.strokeColorArgb.toInt()
                    }
                    canvas.drawText(w.text, cursorX, baselineY, strokePaint)
                }

                // 4. Fill (solid, gradient, or white if Text Color toggle is OFF)
                when {
                    !styleSettings.textColorEnabled -> {
                        fillPaint.shader = null
                        fillPaint.color = Color.WHITE
                    }
                    styleSettings.textColorPaintMode == CaptionPaintMode.GRADIENT -> {
                        fillPaint.shader = buildLinearShader(
                            config = styleSettings.textGradient,
                            left = cursorX,
                            top = boxTop,
                            w = ww.coerceAtLeast(1f),
                            h = textHeight.coerceAtLeast(1f)
                        )
                    }
                    else -> {
                        fillPaint.shader = null
                        fillPaint.color = styleSettings.textColorArgb.toInt()
                    }
                }
                canvas.drawText(w.text, cursorX, baselineY, fillPaint)

                cursorX += ww
                if (ew > 0f && w.emoji != null) {
                    cursorX += emojiGapPx
                    canvas.drawText(w.emoji, cursorX, baselineY, emojiPaint)
                    cursorX += ew
                }
                if (i < wordsToDraw.lastIndex) {
                    cursorX += wordGapPx
                }
            }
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
