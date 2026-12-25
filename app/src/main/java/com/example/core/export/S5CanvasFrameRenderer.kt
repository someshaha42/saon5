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
import com.example.core.model.CanvasExportBackground
import com.example.core.model.DrawingLayerData
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.EffectPlacement
import com.example.core.model.FilterSettings
import com.example.core.model.LayerType
import com.example.core.model.TextAlignMode
import com.example.core.model.TextCaseMode
import com.example.core.platform.AndroidPlatformCompat
import com.example.core.service.ClipSpeedCurveService
import com.example.core.service.KeyframeInterpolationService
import com.example.core.service.SelectionService
import com.example.features.drawing.DrawingCanvasEngine
import com.example.features.editor.LayerEraserMaskRenderer
import com.example.features.editor.LayerMaskRenderer
import com.example.features.panels.findCanvasReferenceLayer
import com.example.core.depth.processing.RenderedEffectFrame
import com.example.features.panels.tools.EmbossLayerSourceLoader
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-canvas frame renderer feeding S5 Editor's exact canvas size, aspect ratio, background,
 * layers, filters, unified/depth/emboss effects (including outward padding), masks, eraser,
 * shadows, keyframes, speed curves, text, and drawings into FrameScope's VideoCropProcessor.
 */
internal class S5CanvasFrameRenderer(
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
    private val effectFrameCache = HashMap<String, Pair<RenderedEffectFrame, Bitmap>>()
    private val effectOwnedBitmaps = mutableListOf<Bitmap>()
    private val textBitmapCache = HashMap<String, Bitmap>()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fallbackFillPaint = Paint()
    private val reusableBgRect = Rect(0, 0, outW, outH)
    private val reusableDstRect = RectF()
    private val projectAspectRatio = project.resolvedAspectRatio()

    // Keep uniform scaling from preview coordinates to output canvas so layers never stretch.
    private val effectivePreviewW = previewFrameW.toFloat().coerceAtLeast(1f)
    private val effectivePreviewH = previewFrameH.toFloat().coerceAtLeast(1f)
    private val scaleXFromPreview = outW.toFloat() / effectivePreviewW
    private val scaleYFromPreview = outH.toFloat() / effectivePreviewH
    private val densityScale = min(scaleXFromPreview, scaleYFromPreview).coerceIn(0.25f, 8f)
    private val appDensity = context.resources.displayMetrics.density.coerceAtLeast(1f)

    private val orderedVisualLayers: List<EditorLayer> = project.layers
        .filter { !it.isHidden && it.type != LayerType.AUDIO }
        .sortedBy { it.trackIndex }
    private val hasShapeMaskByLayer = HashMap<String, Boolean>(orderedVisualLayers.size)
    private val hasBrushEraseByLayer = HashMap<String, Boolean>(orderedVisualLayers.size)
    private var cachedBlurBitmap: Bitmap? = null

    /**
     * Must be called before encoding so every active unified, depth, or emboss effect is rendered
     * (even if the user reopened the project or the effect wasn't cached yet in memory).
     */
    suspend fun prepareEffects() {
        val refLayer = findCanvasReferenceLayer(project.layers)
        val refBitmap = refLayer?.let { loadStaticLayerBitmap(it) }
            ?: refLayer?.mediaUri?.takeIf { refLayer.type == LayerType.VIDEO }?.let { decodeVideoFrame(it, 0L) }
        val bg = project.canvasBackground
        if (bg.mode == CanvasBackgroundMode.BLUR && refBitmap != null && !refBitmap.isRecycled) {
            cachedBlurBitmap = createBlurredBackground(refBitmap, outW, outH, bg.blurIntensity)
        }

        for (layer in orderedVisualLayers) {
            colorFilterCache[layer.id] = buildAndroidColorFilter(layer.filter)
            hasShapeMaskByLayer[layer.id] = layer.mask.hasActiveMasks()
            hasBrushEraseByLayer[layer.id] = LayerEraserMaskRenderer.hasBrushStrokes(layer.eraserMask, null)

            val sh = layer.shadowEffects.shadow
            if (sh.enabled && sh.alpha > 0.005f && sh.placement != EffectPlacement.INSIDE) {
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

            val savedUnified = layer.unifiedEffect?.takeIf { it.isActive && it.type != null }
            val savedDepth = layer.depthEffect?.takeIf { it.isActive && it.type != null }
            val savedEmboss = layer.embossEffect?.takeIf { it.isActive && it.style != null }
            if (savedUnified != null || savedDepth != null || savedEmboss != null) {
                val (finalKey, previewKey) = when {
                    savedUnified != null ->
                        EmbossLayerSourceLoader.buildUnifiedEffectRenderKey(layer, savedUnified, "FINAL", projectAspectRatio) to
                            EmbossLayerSourceLoader.buildUnifiedEffectRenderKey(layer, savedUnified, "PREVIEW", projectAspectRatio)
                    savedDepth != null ->
                        EmbossLayerSourceLoader.buildDepthRenderKey(layer, savedDepth, "FINAL", projectAspectRatio) to
                            EmbossLayerSourceLoader.buildDepthRenderKey(layer, savedDepth, "PREVIEW", projectAspectRatio)
                    else ->
                        EmbossLayerSourceLoader.buildRenderKey(layer, savedEmboss!!, "FINAL", projectAspectRatio) to
                            EmbossLayerSourceLoader.buildRenderKey(layer, savedEmboss, "PREVIEW", projectAspectRatio)
                }

                val cachedFrame = EmbossLayerSourceLoader.getBestCachedRender(finalKey, previewKey)?.first
                    ?: runCatching {
                        EmbossLayerSourceLoader.renderSavedEffectWithFallback(
                            context = context,
                            layer = layer,
                            savedUnified = savedUnified,
                            savedDepth = savedDepth,
                            savedEmboss = savedEmboss,
                            finalKey = finalKey,
                            targetAspectRatio = projectAspectRatio
                        )
                    }.getOrNull()

                val rawBmp = cachedFrame?.bitmap
                if (cachedFrame != null && rawBmp != null && !rawBmp.isRecycled) {
                    val safe = ensureSoftwareBitmap(rawBmp)
                    if (safe !== rawBmp) effectOwnedBitmaps.add(safe)
                    effectFrameCache[layer.id] = cachedFrame to safe
                }
            }

            if (layer.type == LayerType.TEXT && !effectFrameCache.containsKey(layer.id)) {
                renderTextLayerToBitmap(layer)?.let { textBitmapCache[layer.id] = it }
            }
        }
    }

    fun renderFrameAt(canvas: Canvas, timeUs: Long) {
        // 1. Exact Canvas Background matching Export tab (Color / Black / Blur / Image)
        val bg = project.canvasBackground
        when (bg.resolveForExport("MP4")) {
            CanvasExportBackground.SOLID_COLOR -> canvas.drawColor(bg.colorArgb.toInt())
            CanvasExportBackground.SOLID_BLACK, CanvasExportBackground.TRANSPARENT -> canvas.drawColor(Color.BLACK)
            CanvasExportBackground.BLUR -> {
                val blurred = cachedBlurBitmap
                if (blurred != null && !blurred.isRecycled) {
                    canvas.drawBitmap(blurred, null, reusableBgRect, bgPaint)
                } else {
                    canvas.drawColor(bg.colorArgb.toInt())
                }
            }
            CanvasExportBackground.IMAGE -> {
                val bmp = bg.imageUri?.let { loadBitmapFromUri(it) }
                if (bmp != null && !bmp.isRecycled) {
                    drawBitmapCenterCrop(canvas, bmp, 0f, 0f, outW.toFloat(), outH.toFloat(), bgPaint)
                } else {
                    canvas.drawColor(Color.BLACK)
                }
            }
        }

        // 2. Visible layers in ascending track order
        var drewAnyLayer = false
        for (i in orderedVisualLayers.indices) {
            val layer = orderedVisualLayers[i]
            if (timeUs in layer.startTimeUs..layer.endTimeUs) {
                drewAnyLayer = true
                drawSingleLayer(canvas, layer, timeUs)
            }
        }

        if (!drewAnyLayer && fallbackPreviewBitmap != null && !fallbackPreviewBitmap.isRecycled) {
            val safeFallback = ensureSoftwareBitmap(fallbackPreviewBitmap)
            canvas.drawBitmap(safeFallback, null, reusableBgRect, bgPaint)
            if (safeFallback !== fallbackPreviewBitmap && !safeFallback.isRecycled) safeFallback.recycle()
        }
    }

    private fun drawSingleLayer(canvas: Canvas, layer: EditorLayer, timeUs: Long) {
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
        val effectEntry = effectFrameCache[layer.id]
        if (effectEntry != null) {
            val (frame, bmp) = effectEntry
            if (!bmp.isRecycled) {
                if (frame.hasOutwardPadding) {
                    val padX = outW * frame.padFracX
                    val padY = outH * frame.padFracY
                    reusableDstRect.set(-padX, -padY, outW + padX, outH + padY)
                    canvas.drawBitmap(bmp, null, reusableDstRect, paint)
                } else if (layer.type == LayerType.TEXT || layer.type == LayerType.DRAWING) {
                    drawBitmapFit(canvas, bmp, outW.toFloat(), outH.toFloat(), paint)
                } else {
                    drawBitmapCenterCrop(canvas, bmp, 0f, 0f, outW.toFloat(), outH.toFloat(), paint)
                }
                return
            }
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
                val bmp = layer.mediaUri?.let {
                    decodeVideoFrame(it, (remappedUs - layer.startTimeUs).coerceAtLeast(0L))
                }
                if (bmp != null && !bmp.isRecycled) {
                    drawBitmapCenterCrop(canvas, bmp, 0f, 0f, outW.toFloat(), outH.toFloat(), paint)
                } else {
                    fallbackFillPaint.color = layer.accentColorHex.toInt()
                    fallbackFillPaint.alpha = paint.alpha
                    canvas.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), fallbackFillPaint)
                }
            }
            else -> {
                val bmp = loadStaticLayerBitmap(layer)
                if (bmp != null && !bmp.isRecycled) {
                    drawBitmapCenterCrop(canvas, bmp, 0f, 0f, outW.toFloat(), outH.toFloat(), paint)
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
            drawTextLayer(canvas, layer, Paint().apply { alpha = 255 })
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
        val safeUs = localTimeUs.coerceAtLeast(0L)
        return runCatching {
            retriever.getFrameAtTime(safeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.getFrameAtTime(safeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull()
    }

    private fun ensureSoftwareBitmap(src: Bitmap): Bitmap =
        AndroidPlatformCompat.ensureSoftwareBitmap(src)

    private fun drawBitmapCenterCrop(
        canvas: Canvas,
        bmp: Bitmap,
        dstLeft: Float,
        dstTop: Float,
        dstW: Float,
        dstH: Float,
        paint: Paint
    ) {
        val safeBmp = ensureSoftwareBitmap(bmp)
        val scale = max(dstW / safeBmp.width.toFloat(), dstH / safeBmp.height.toFloat())
        val drawW = safeBmp.width * scale
        val drawH = safeBmp.height * scale
        val left = dstLeft + (dstW - drawW) * 0.5f
        val top = dstTop + (dstH - drawH) * 0.5f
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
        val safeSrc = ensureSoftwareBitmap(src)
        val factor = (0.04f + (1f - intensity.coerceIn(0f, 1f)) * 0.20f).coerceIn(0.03f, 0.24f)
        val smallW = (w * factor).roundToInt().coerceAtLeast(16)
        val smallH = (h * factor).roundToInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(safeSrc, smallW, smallH, true)
        val up = Bitmap.createScaledBitmap(small, w, h, true)
        if (!small.isRecycled) small.recycle()
        if (safeSrc !== src && !safeSrc.isRecycled) safeSrc.recycle()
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
        effectFrameCache.clear()
        colorFilterCache.clear()
        shadowPaintCache.clear()
        hasShapeMaskByLayer.clear()
        hasBrushEraseByLayer.clear()
    }
}
