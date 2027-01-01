package com.example.core.export

import android.content.Context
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
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.core.model.CanvasBackgroundMode
import com.example.core.model.CanvasBackgroundSettings
import com.example.core.model.ClipSpeedMode
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.EffectPlacement
import com.example.core.model.FilterSettings
import com.example.core.model.LayerType
import com.example.core.model.StrokeCornerStyle
import com.example.core.model.TextAlignMode
import com.example.core.model.TextCaseMode
import com.example.core.model.TextStyleSettings
import com.example.core.platform.AndroidPlatformCompat
import com.example.core.service.ClipSpeedCurveService
import com.example.core.service.KeyframeInterpolationService
import com.example.core.service.SelectionService
import com.example.core.storage.SourceMediaResolver
import com.example.features.drawing.DrawingCanvasEngine
import com.example.features.editor.LayerEraserMaskRenderer
import com.example.features.editor.LayerMaskRenderer
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Composes an exact ARGB_8888 frame of an [EditorProject] at a discrete presentation timestamp,
 * matching `CanvasPreviewSection.kt` 1:1:
 * - Exact center-crop framing (`ContentScale.Crop` / `VideoLayerSurface` crop matrix)
 * - Exact `TransformOrigin.Center` and preview-canvas-relative translation/scale/rotation
 * - Per-layer background, shadows, border, stroke, shape masks, eraser masks, and DrawingCanvasEngine
 * - Exact `OPTION_CLOSEST` frame lookup + `ClipSpeedCurveService` time mapping (never keyframe-snapped)
 */
class ProjectFrameRenderer(
    private val context: Context,
    private val project: EditorProject,
    private val width: Int,
    private val height: Int,
    private val previewCanvasWidthPx: Float = 0f,
    private val previewCanvasHeightPx: Float = 0f,
    private val previewDensity: Float = 1f
) : AutoCloseable {

    private val frameBitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val frameCanvas: Canvas = Canvas(frameBitmap)
    private val bitmapCache = mutableMapOf<String, Bitmap?>()
    private val videoRetrievers = mutableMapOf<String, MediaMetadataRetriever>()
    private val videoDurationsMs = mutableMapOf<String, Long>()
    private val lastDecodedFrames = mutableMapOf<String, Pair<Long, Bitmap>>()
    private val resolvedUris = mutableMapOf<String, String?>()

    private val refCanvasW: Float = if (previewCanvasWidthPx > 16f) previewCanvasWidthPx else 360f * previewDensity.coerceAtLeast(1f)
    private val refCanvasH: Float = if (previewCanvasHeightPx > 16f) previewCanvasHeightPx else refCanvasW / project.resolvedAspectRatio().coerceIn(0.3f, 3.0f)
    private val transScaleX: Float = width.toFloat() / refCanvasW
    private val transScaleY: Float = height.toFloat() / refCanvasH
    private val effectiveDensity: Float = (previewDensity.coerceAtLeast(1f) * transScaleX).coerceAtLeast(1f)

    private val demoBitmap: Bitmap? by lazy {
        runCatching {
            BitmapFactory.decodeResource(context.resources, R.drawable.img_demo_scene)
        }.getOrNull()
    }

    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /**
     * Pre-opens video retrievers & source durations BEFORE the shared real-time A/V clock starts,
     * eliminating first-frame startup drift against the audio stream.
     */
    fun warmUp() {
        project.layers
            .filter { !it.isHidden && it.type == LayerType.VIDEO && !it.mediaUri.isNullOrBlank() }
            .forEach { layer ->
                val raw = layer.mediaUri ?: return@forEach
                getOrCreateRetriever(raw)
            }
    }

    fun renderFrame(timestampUs: Long): Bitmap {
        frameCanvas.drawColor(Color.BLACK)

        // 1. Project canvas background
        drawBackground(frameCanvas, project.canvasBackground, null, timestampUs)

        // 2. Visible layers ordered identically to CanvasPreviewSection
        val visibleLayers = project.layers
            .filter {
                !it.isHidden &&
                    it.type != LayerType.AUDIO &&
                    timestampUs in it.startTimeUs..it.endTimeUs
            }
            .sortedBy { it.trackIndex }

        for (layer in visibleLayers) {
            layer.background?.let { bg ->
                if (bg.mode != CanvasBackgroundMode.CHECKERBOARD) {
                    drawBackground(frameCanvas, bg, layer, timestampUs)
                }
            }
            drawLayer(layer, timestampUs)
        }

        return frameBitmap
    }

    private fun drawBackground(
        canvas: Canvas,
        bg: CanvasBackgroundSettings,
        referenceLayer: EditorLayer?,
        timestampUs: Long
    ) {
        when (bg.mode) {
            CanvasBackgroundMode.CHECKERBOARD -> {
                canvas.drawColor(Color.BLACK)
            }
            CanvasBackgroundMode.SOLID_COLOR -> {
                canvas.drawColor(bg.colorArgb.toInt())
            }
            CanvasBackgroundMode.IMAGE -> {
                val bmp = bg.imageUri?.let { loadImageBitmap(it) }
                if (bmp != null) {
                    drawCenterCropBitmap(canvas, bmp, width, height, layerPaint)
                } else {
                    canvas.drawColor(bg.colorArgb.toInt())
                }
            }
            CanvasBackgroundMode.BLUR -> {
                val baseLayer = referenceLayer
                    ?: project.layers.firstOrNull { it.isBaseLayer && it.type != LayerType.AUDIO }
                    ?: project.layers.firstOrNull { it.type != LayerType.AUDIO }
                val bmp = baseLayer?.let { resolveLayerBitmap(it, timestampUs) }
                if (bmp != null) {
                    val softPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                        alpha = 200
                    }
                    val scaledW = (width / 16).coerceAtLeast(16)
                    val scaledH = (height / 16).coerceAtLeast(16)
                    val tiny = Bitmap.createScaledBitmap(bmp, scaledW, scaledH, true)
                    drawCenterCropBitmap(canvas, tiny, width, height, softPaint)
                    if (tiny !== bmp) tiny.recycle()
                } else {
                    canvas.drawColor(bg.colorArgb.toInt())
                }
            }
        }
    }

    private fun drawLayer(layer: EditorLayer, timestampUs: Long) {
        val track = project.keyframeTracks[layer.id]
        val rawTransform = KeyframeInterpolationService.evaluateTrackAt(
            track = track,
            timestampUs = timestampUs,
            fallbackTransform = layer.baseTransform
        )
        val tf = SelectionService.sanitizeTransform(rawTransform)
        val alphaFloat = tf.opacity.coerceIn(0f, 1f)
        val alpha = (alphaFloat * 255f).roundToInt()
        if (alpha <= 0) return

        val saveCount = frameCanvas.save()
        try {
            // Exact TransformOrigin.Center + preview-canvas-relative translation matching CanvasPreviewSection
            val cx = width * 0.5f
            val cy = height * 0.5f
            val zScale = (1f + tf.positionZ / 1000f).coerceIn(0.15f, 4.0f)
            val sx = tf.scaleX * zScale * (if (tf.flipX) -1f else 1f)
            val sy = tf.scaleY * zScale * (if (tf.flipY) -1f else 1f)

            frameCanvas.translate(cx + tf.positionX * transScaleX, cy + tf.positionY * transScaleY)
            frameCanvas.rotate(tf.rotationDeg)
            frameCanvas.scale(sx, sy)
            frameCanvas.translate(-cx, -cy)

            val pxUnit = 0.45f * effectiveDensity
            val sh = layer.shadowEffects.shadow
            val bd = layer.shadowEffects.border
            val st = layer.shadowEffects.stroke

            // 1. Outside / Center Shadow
            if (sh.enabled && sh.alpha > 0.005f && sh.placement != EffectPlacement.INSIDE) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    val baseColor = sh.colorArgb.toInt()
                    val a = ((sh.alpha.coerceIn(0f, 1f) * alphaFloat) * 255f).roundToInt().coerceIn(0, 255)
                    color = Color.argb(a, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                    style = Paint.Style.FILL
                    val blurPx = (sh.size * 0.55f * effectiveDensity).coerceAtLeast(0f)
                    if (blurPx > 0.5f) {
                        runCatching { maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL) }
                    }
                }
                val dx = if (sh.placement == EffectPlacement.OUTSIDE) sh.offsetX * pxUnit else sh.offsetX * pxUnit * 0.35f
                val dy = if (sh.placement == EffectPlacement.OUTSIDE) sh.offsetY * pxUnit else sh.offsetY * pxUnit * 0.35f
                val expand = if (sh.placement == EffectPlacement.CENTER) sh.size * 0.12f * effectiveDensity else 0f
                frameCanvas.drawRect(-expand + dx, -expand + dy, width + expand + dx, height + expand + dy, paint)
            }

            // 2. Main content with shape mask & brush eraser mask
            val drawContent: (Canvas) -> Unit = { c ->
                when (layer.type) {
                    LayerType.TEXT -> drawTextLayer(c, layer.textStyle ?: TextStyleSettings(), alpha)
                    LayerType.DRAWING -> {
                        val dd = layer.drawingData
                        if (dd != null) {
                            val drawSave = if (alpha < 255) {
                                c.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), alpha)
                            } else {
                                c.save()
                            }
                            DrawingCanvasEngine.drawDrawingLayer(
                                canvas = c,
                                width = width.toFloat(),
                                height = height.toFloat(),
                                data = dd,
                                density = effectiveDensity
                            )
                            c.restoreToCount(drawSave)
                        }
                    }
                    LayerType.VIDEO, LayerType.PHOTO, LayerType.PNG, LayerType.VECTOR -> {
                        val bmp = resolveLayerBitmap(layer, timestampUs)
                        if (bmp != null) {
                            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                                this.alpha = alpha
                                colorFilter = buildColorFilter(layer.filter)
                            }
                            // Exact center-crop matching ContentScale.Crop and VideoLayerSurface transform
                            drawCenterCropBitmap(c, bmp, width, height, paint)
                        }
                    }
                    LayerType.AUDIO -> Unit
                }
            }

            val hasShapeMask = layer.mask.hasActiveMasks()
            val hasBrushErase = LayerEraserMaskRenderer.hasBrushStrokes(layer.eraserMask, null)
            val drawWithEraser: () -> Unit = {
                if (hasBrushErase) {
                    LayerEraserMaskRenderer.drawErasedContent(
                        canvas = frameCanvas,
                        width = width.toFloat(),
                        height = height.toFloat(),
                        eraserMask = layer.eraserMask,
                        activeStroke = null,
                        density = effectiveDensity,
                        drawLayerContent = { drawContent(frameCanvas) }
                    )
                } else {
                    drawContent(frameCanvas)
                }
            }

            if (hasShapeMask) {
                LayerMaskRenderer.drawMaskedContent(
                    canvas = frameCanvas,
                    width = width.toFloat(),
                    height = height.toFloat(),
                    mask = layer.mask,
                    density = effectiveDensity,
                    drawLayerContent = drawWithEraser
                )
            } else {
                drawWithEraser()
            }

            // 3. Inside shadow
            if (sh.enabled && sh.alpha > 0.005f && sh.placement == EffectPlacement.INSIDE) {
                frameCanvas.save()
                frameCanvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
                val spread = (sh.size * 0.35f * effectiveDensity).coerceAtLeast(4f)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    val baseColor = sh.colorArgb.toInt()
                    val a = ((sh.alpha.coerceIn(0f, 1f) * alphaFloat) * 255f).roundToInt().coerceIn(0, 255)
                    color = Color.argb(a, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                    style = Paint.Style.STROKE
                    strokeWidth = spread
                    val blurPx = (sh.size * 0.3f * effectiveDensity).coerceAtLeast(0f)
                    if (blurPx > 0.5f) {
                        runCatching { maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL) }
                    }
                }
                val dx = sh.offsetX * pxUnit
                val dy = sh.offsetY * pxUnit
                frameCanvas.drawRect(-spread * 0.5f + dx, -spread * 0.5f + dy, width + spread * 0.5f + dx, height + spread * 0.5f + dy, paint)
                frameCanvas.restore()
            }

            // 4. Border effect
            if (bd.enabled && bd.size > 0.05f) {
                val strokePx = bd.size * pxUnit
                val half = strokePx / 2f
                val inset = when (bd.placement) {
                    EffectPlacement.INSIDE -> half
                    EffectPlacement.CENTER -> 0f
                    EffectPlacement.OUTSIDE -> -half
                }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = bd.colorArgb.toInt()
                    style = Paint.Style.STROKE
                    strokeWidth = strokePx
                    strokeJoin = Paint.Join.MITER
                }
                frameCanvas.drawRect(inset, inset, width - inset, height - inset, paint)
            }

            // 5. Stroke effect
            if (st.enabled && st.size > 0.05f) {
                val strokePx = st.size * pxUnit
                val half = strokePx / 2f
                val inset = when (st.placement) {
                    EffectPlacement.INSIDE -> half
                    EffectPlacement.CENTER -> 0f
                    EffectPlacement.OUTSIDE -> -half
                }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = st.colorArgb.toInt()
                    style = Paint.Style.STROKE
                    strokeWidth = strokePx
                    strokeJoin = when (st.cornerStyle) {
                        StrokeCornerStyle.MITER -> Paint.Join.MITER
                        StrokeCornerStyle.ROUND -> Paint.Join.ROUND
                        StrokeCornerStyle.BEVEL -> Paint.Join.BEVEL
                    }
                    strokeCap = when (st.cornerStyle) {
                        StrokeCornerStyle.ROUND -> Paint.Cap.ROUND
                        else -> Paint.Cap.SQUARE
                    }
                }
                frameCanvas.drawRect(inset, inset, width - inset, height - inset, paint)
            }
        } finally {
            frameCanvas.restoreToCount(saveCount)
        }
    }

    private fun drawTextLayer(canvas: Canvas, style: TextStyleSettings, alpha: Int) {
        val rawText = style.text.ifBlank { return }
        val displayText = when (style.caseMode) {
            TextCaseMode.UPPER -> rawText.uppercase(Locale.getDefault())
            TextCaseMode.LOWER -> rawText.lowercase(Locale.getDefault())
            TextCaseMode.TITLE -> rawText.replaceFirstChar { it.uppercase() }
        }
        val baseFont = loadTypeface(style.fontName)
        val styleFlag = when {
            style.isBold && style.isItalic -> Typeface.BOLD_ITALIC
            style.isBold -> Typeface.BOLD
            style.isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            val baseColor = style.colorArgb.toInt()
            color = Color.argb(
                ((Color.alpha(baseColor) / 255f) * (alpha / 255f) * 255f).roundToInt(),
                Color.red(baseColor),
                Color.green(baseColor),
                Color.blue(baseColor)
            )
            // Exact match to CanvasTextDisplay sp -> px scaled by preview-to-export ratio
            textSize = style.fontSizeSp * effectiveDensity
            typeface = Typeface.create(baseFont, styleFlag)
            isUnderlineText = style.isUnderline
            letterSpacing = if (style.fontSizeSp > 0f) (style.letterSpacing / style.fontSizeSp) else 0f
            if (style.hasShadow) {
                setShadowLayer(6f * transScaleX, 2f * transScaleX, 3f * transScaleX, Color.argb(191, 0, 0, 0))
            }
        }
        val alignment = when (style.alignMode) {
            TextAlignMode.START -> Layout.Alignment.ALIGN_NORMAL
            TextAlignMode.CENTER -> Layout.Alignment.ALIGN_CENTER
            TextAlignMode.END -> Layout.Alignment.ALIGN_OPPOSITE
        }
        val padPx = (12f * effectiveDensity).roundToInt()
        val maxTextWidth = (width - padPx * 2).coerceAtLeast(16)
        val lineHeightExtra = (style.lineSpacing + 4f) * effectiveDensity
        val layout = StaticLayout.Builder.obtain(displayText, 0, displayText.length, paint, maxTextWidth)
            .setAlignment(alignment)
            .setLineSpacing(lineHeightExtra, 1.0f)
            .build()

        canvas.save()
        canvas.translate((width - maxTextWidth) / 2f, (height - layout.height) / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun resolveLayerBitmap(layer: EditorLayer, timestampUs: Long): Bitmap? {
        if (layer.useDemoArt) return demoBitmap
        val uri = layer.mediaUri ?: return null
        return if (layer.type == LayerType.VIDEO) {
            loadVideoFrame(uri, layer, timestampUs)
        } else {
            loadImageBitmap(uri)
        }
    }

    private fun getOrCreateRetriever(rawUri: String): MediaMetadataRetriever? {
        val resolvedUri = resolveUri(rawUri) ?: return null
        videoRetrievers[resolvedUri]?.let { return it }
        return runCatching {
            val retriever = MediaMetadataRetriever().apply {
                setDataSource(context, Uri.parse(resolvedUri))
            }
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L) ?: 0L
            videoRetrievers[resolvedUri] = retriever
            videoDurationsMs[resolvedUri] = durMs
            retriever
        }.getOrNull()
    }

    private fun loadVideoFrame(rawUri: String, layer: EditorLayer, timestampUs: Long): Bitmap? {
        val resolvedUri = resolveUri(rawUri) ?: return null
        val retriever = getOrCreateRetriever(rawUri) ?: return null
        val maxMs = videoDurationsMs[resolvedUri] ?: 0L
        val relUs = (timestampUs - layer.startTimeUs).coerceAtLeast(0L)
        val useCurve = layer.speedMode == ClipSpeedMode.GRAPH
        val normT = if (layer.durationUs > 0L) {
            (relUs.toDouble() / layer.durationUs.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val sourceTimeUs = when {
            useCurve && layer.speedCurve.isTimeRemap && maxMs > 0L -> {
                val sample = ClipSpeedCurveService.evaluateTimeRemapState(layer.speedCurve, normT)
                (sample.sourceProgress * maxMs.toDouble() * 1000.0).roundToLong()
                    .coerceIn(0L, maxMs * 1000L)
            }
            useCurve && maxMs > 0L -> {
                (ClipSpeedCurveService.evaluateFrameProgress(layer.speedCurve, normT) * maxMs.toDouble() * 1000.0)
                    .roundToLong()
                    .coerceIn(0L, maxMs * 1000L)
            }
            else -> {
                val rawUs = (relUs.toDouble() * layer.speedMultiplier.coerceIn(0.1f, 10f).toDouble()).roundToLong()
                if (maxMs > 0L) rawUs.coerceIn(0L, maxMs * 1000L) else rawUs.coerceAtLeast(0L)
            }
        }

        // Reuse identical decoded frame within a 16ms bucket to stay silky smooth in real time
        val bucket = sourceTimeUs / 16_000L
        lastDecodedFrames[resolvedUri]?.let { (cachedBucket, cachedBmp) ->
            if (cachedBucket == bucket && !cachedBmp.isRecycled) {
                return cachedBmp
            }
        }

        val decoded = runCatching {
            val frame = if (AndroidPlatformCompat.supportsScaledFrameRetrieval) {
                retriever.getScaledFrameAtTime(
                    sourceTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    width,
                    height
                ) ?: retriever.getScaledFrameAtTime(
                    sourceTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    width,
                    height
                )
            } else {
                retriever.getFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            frame?.let { AndroidPlatformCompat.ensureSoftwareBitmap(it) }
        }.getOrNull()

        if (decoded != null) {
            val previous = lastDecodedFrames.put(resolvedUri, bucket to decoded)?.second
            if (previous != null && previous !== decoded && !previous.isRecycled) {
                runCatching { previous.recycle() }
            }
            return decoded
        }
        return lastDecodedFrames[resolvedUri]?.second?.takeIf { !it.isRecycled }
    }

    private fun loadImageBitmap(rawUri: String): Bitmap? {
        if (bitmapCache.containsKey(rawUri)) return bitmapCache[rawUri]
        val resolvedUri = resolveUri(rawUri)
        val loaded = resolvedUri?.let { uriStr ->
            runCatching {
                val uri = Uri.parse(uriStr)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, width, height)
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                }
            }.getOrNull()
        }
        bitmapCache[rawUri] = loaded
        return loaded
    }

    private fun resolveUri(rawUri: String): String? {
        if (resolvedUris.containsKey(rawUri)) return resolvedUris[rawUri]
        val resolved = SourceMediaResolver.resolveSingle(context, rawUri)
        val uri = if (resolved.exists) resolved.resolvedUri else null
        resolvedUris[rawUri] = uri
        return uri
    }

    private fun buildColorFilter(filter: FilterSettings): ColorMatrixColorFilter? {
        val isIdentity = filter.brightness == 0f &&
            filter.contrast == 1f &&
            filter.saturation == 1f &&
            filter.warmth == 0f &&
            filter.coolness == 0f &&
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
        val adjust = ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, translate + warm,
                0f, c, 0f, 0f, translate,
                0f, 0f, c, 0f, translate + cool,
                0f, 0f, 0f, 1f, 0f
            )
        )
        cm.postConcat(adjust)
        return ColorMatrixColorFilter(cm)
    }

    private fun loadTypeface(fontName: String): Typeface {
        val resId = when {
            fontName.contains("Bebas", ignoreCase = true) -> R.font.bebas_neue
            fontName.contains("Mono", ignoreCase = true) -> R.font.jetbrains_mono
            fontName.contains("Marker", ignoreCase = true) -> R.font.permanent_marker
            else -> R.font.inter
        }
        return runCatching { ResourcesCompat.getFont(context, resId) }.getOrNull() ?: Typeface.DEFAULT_BOLD
    }

    private fun drawCenterCropBitmap(canvas: Canvas, bmp: Bitmap, dstW: Int, dstH: Int, paint: Paint) {
        val srcRatio = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
        val dstRatio = dstW.toFloat() / dstH.coerceAtLeast(1)
        val srcRect = if (srcRatio > dstRatio) {
            val cropW = (bmp.height * dstRatio).roundToInt().coerceAtLeast(1)
            val left = (bmp.width - cropW) / 2
            Rect(left, 0, left + cropW, bmp.height)
        } else {
            val cropH = (bmp.width / dstRatio).roundToInt().coerceAtLeast(1)
            val top = (bmp.height - cropH) / 2
            Rect(0, top, bmp.width, top + cropH)
        }
        canvas.drawBitmap(bmp, srcRect, RectF(0f, 0f, dstW.toFloat(), dstH.toFloat()), paint)
    }

    private fun computeInSampleSize(srcW: Int, srcH: Int, reqW: Int, reqH: Int): Int {
        var sample = 1
        if (srcH > reqH || srcW > reqW) {
            val halfH = srcH / 2
            val halfW = srcW / 2
            while (halfH / sample >= reqH && halfW / sample >= reqW) {
                sample *= 2
            }
        }
        return sample.coerceAtLeast(1)
    }

    override fun close() {
        lastDecodedFrames.values.forEach { (_, bmp) ->
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
        lastDecodedFrames.clear()
        videoRetrievers.values.forEach { runCatching { it.release() } }
        videoRetrievers.clear()
        videoDurationsMs.clear()
        bitmapCache.values.forEach { bmp ->
            if (bmp != null && !bmp.isRecycled) runCatching { bmp.recycle() }
        }
        bitmapCache.clear()
        if (!frameBitmap.isRecycled) runCatching { frameBitmap.recycle() }
    }
}
