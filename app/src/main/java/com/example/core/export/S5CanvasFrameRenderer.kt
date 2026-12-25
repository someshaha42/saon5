package com.example.core.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.core.depth.processing.RenderedEffectFrame
import com.example.core.model.CanvasBackgroundMode
import com.example.core.model.CanvasExportBackground
import com.example.core.model.DrawingLayerData
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.EffectPlacement
import com.example.core.model.FilterSettings
import com.example.core.model.LayerType
import com.example.core.model.StrokeCornerStyle
import com.example.core.model.TextAlignMode
import com.example.core.model.TextCaseMode
import com.example.core.model.TransformState
import com.example.core.platform.AndroidPlatformCompat
import com.example.core.service.ClipSpeedCurveService
import com.example.core.service.KeyframeInterpolationService
import com.example.core.service.SelectionService
import com.example.features.drawing.DrawingCanvasEngine
import com.example.features.editor.LayerEraserMaskRenderer
import com.example.features.editor.LayerMaskRenderer
import com.example.features.panels.findCanvasReferenceLayer
import com.example.features.panels.tools.EmbossLayerSourceLoader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-canvas WYSIWYG frame renderer feeding S5 Editor's exact canvas size, aspect ratio, zoom,
 * pan, 2D/3D rotation, background, layers, filters, unified/depth/emboss effects (including outward
 * padding), masks, eraser, shadows, borders, strokes, keyframes, speed curves, text, and drawings
 * into FrameScope's VideoCropProcessor.
 *
 * Uses a per-layer [SequentialVideoFrameDecoder] so video frames are decoded once sequentially
 * without redundant GOP backward scanning, and skips re-drawing + GPU texture upload when a frame's
 * visible content signature is unchanged.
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
    private data class PreparedLayerFrame(
        val layer: EditorLayer,
        val remappedUs: Long,
        val transform: TransformState,
        val videoFrame: SequentialVideoFrameDecoder.DecodedFrame?
    )

    private val bitmapCache = HashMap<String, Bitmap>()
    private val videoDecoders = HashMap<String, SequentialVideoFrameDecoder>()
    private val colorFilterCache = HashMap<String, ColorMatrixColorFilter?>()
    private val shadowPaintCache = HashMap<String, Paint>()
    private val insideShadowPaintCache = HashMap<String, Paint>()
    private val borderPaintCache = HashMap<String, Paint>()
    private val strokePaintCache = HashMap<String, Paint>()
    private val effectFrameCache = HashMap<String, Pair<RenderedEffectFrame, Bitmap>>()
    private val effectOwnedBitmaps = mutableListOf<Bitmap>()
    private val textBitmapCache = HashMap<String, Bitmap>()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fallbackFillPaint = Paint()
    private val reusableBgRect = Rect(0, 0, outW, outH)
    private val reusableDstRect = RectF()
    private val reusableCamera = Camera()
    private val reusableMatrix = Matrix()
    private val projectAspectRatio = project.resolvedAspectRatio()

    // Guarantee uniform scaling from preview coordinates to output canvas so zoom/pan never distorts.
    private val hasValidPreviewSize = previewFrameW > 1 && previewFrameH > 1
    private val effectivePreviewW = if (hasValidPreviewSize) previewFrameW.toFloat() else outW.toFloat()
    private val effectivePreviewH = if (hasValidPreviewSize) previewFrameH.toFloat() else outH.toFloat()
    private val scaleXFromPreview = outW.toFloat() / effectivePreviewW
    private val scaleYFromPreview = outH.toFloat() / effectivePreviewH
    private val uniformScaleFromPreview = if (hasValidPreviewSize) {
        val ratioDiff = abs((effectivePreviewW / effectivePreviewH) - (outW.toFloat() / outH.toFloat()))
        if (ratioDiff < 0.05f) {
            (scaleXFromPreview + scaleYFromPreview) * 0.5f
        } else {
            min(scaleXFromPreview, scaleYFromPreview)
        }
    } else {
        1f
    }
    private val densityScale = uniformScaleFromPreview.coerceIn(0.25f, 8f)
    private val appDensity = context.resources.displayMetrics.density.coerceAtLeast(1f)
    private val pxUnit = 0.45f * appDensity * densityScale

    private val orderedVisualLayers: List<EditorLayer> = project.layers
        .filter { !it.isHidden && it.type != LayerType.AUDIO }
        .sortedBy { it.trackIndex }
    private val hasShapeMaskByLayer = HashMap<String, Boolean>(orderedVisualLayers.size)
    private val hasBrushEraseByLayer = HashMap<String, Boolean>(orderedVisualLayers.size)
    private var cachedBlurBitmap: Bitmap? = null

    private var hasRenderedFrame = false
    private var lastFrameSignature: String? = null

    /**
     * Must be called before encoding so every active unified, depth, or emboss effect is rendered
     * (even if the user reopened the project or the effect wasn't cached yet in memory).
     */
    suspend fun prepareEffects() {
        val refLayer = findCanvasReferenceLayer(project.layers)
        val refBitmap = refLayer?.let { loadStaticLayerBitmap(it) }
            ?: refLayer?.takeIf { it.type == LayerType.VIDEO && !it.mediaUri.isNullOrBlank() }?.let { layer ->
                // Reuse the layer's sequential decoder so frame 0 is never decoded twice.
                getOrCreateVideoDecoder(layer)?.getFrameAt(0L)?.bitmap
            }
        val bg = project.canvasBackground
        if (bg.mode == CanvasBackgroundMode.BLUR && refBitmap != null && !refBitmap.isRecycled) {
            cachedBlurBitmap = createBlurredBackground(refBitmap, outW, outH, bg.blurIntensity)
        }

        for (layer in orderedVisualLayers) {
            colorFilterCache[layer.id] = buildAndroidColorFilter(layer.filter)
            hasShapeMaskByLayer[layer.id] = layer.mask.hasActiveMasks()
            hasBrushEraseByLayer[layer.id] = LayerEraserMaskRenderer.hasBrushStrokes(layer.eraserMask, null)

            val sh = layer.shadowEffects.shadow
            if (sh.enabled && sh.alpha > 0.005f) {
                val base = sh.colorArgb.toInt()
                val a = (sh.alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                val resolvedColor = Color.argb(a, Color.red(base), Color.green(base), Color.blue(base))
                if (sh.placement != EffectPlacement.INSIDE) {
                    shadowPaintCache[layer.id] = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = resolvedColor
                        style = Paint.Style.FILL
                        val blurPx = (sh.size * 0.55f * appDensity * densityScale).coerceAtLeast(0f)
                        if (blurPx > 0.5f) {
                            runCatching { maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL) }
                        }
                    }
                } else {
                    insideShadowPaintCache[layer.id] = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = resolvedColor
                        style = Paint.Style.STROKE
                        strokeWidth = (sh.size * 0.35f * appDensity * densityScale).coerceAtLeast(4f)
                        val blurPx = (sh.size * 0.3f * appDensity * densityScale).coerceAtLeast(0f)
                        if (blurPx > 0.5f) {
                            runCatching { maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL) }
                        }
                    }
                }
            }

            val bd = layer.shadowEffects.border
            if (bd.enabled && bd.size > 0.05f) {
                borderPaintCache[layer.id] = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = bd.colorArgb.toInt()
                    style = Paint.Style.STROKE
                    strokeWidth = bd.size * pxUnit
                    strokeJoin = Paint.Join.MITER
                }
            }

            val st = layer.shadowEffects.stroke
            if (st.enabled && st.size > 0.05f) {
                strokePaintCache[layer.id] = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = st.colorArgb.toInt()
                    style = Paint.Style.STROKE
                    strokeWidth = st.size * pxUnit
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

    /**
     * Renders the frame ONLY if visible layers, transforms, or decoded video frames changed
     * compared to the previous output frame. Returns true when [canvas] was updated.
     */
    fun renderFrameIfDirty(canvas: Canvas, timeUs: Long): Boolean {
        val prepared = prepareVisibleLayers(timeUs)
        val signature = buildFrameSignature(prepared)
        if (hasRenderedFrame && signature == lastFrameSignature) {
            return false
        }
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        renderPreparedFrame(canvas, prepared)
        hasRenderedFrame = true
        lastFrameSignature = signature
        return true
    }

    fun renderFrameAt(canvas: Canvas, timeUs: Long) {
        val prepared = prepareVisibleLayers(timeUs)
        renderPreparedFrame(canvas, prepared)
        hasRenderedFrame = true
        lastFrameSignature = buildFrameSignature(prepared)
    }

    private fun prepareVisibleLayers(timeUs: Long): List<PreparedLayerFrame> {
        val result = ArrayList<PreparedLayerFrame>(orderedVisualLayers.size)
        for (i in orderedVisualLayers.indices) {
            val layer = orderedVisualLayers[i]
            if (timeUs !in layer.startTimeUs..layer.endTimeUs) continue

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
            val hasCachedEffect = effectFrameCache.containsKey(layer.id)
            val videoFrame = if (layer.type == LayerType.VIDEO && !hasCachedEffect && !layer.mediaUri.isNullOrBlank()) {
                val localUs = (remappedUs - layer.startTimeUs).coerceAtLeast(0L)
                getOrCreateVideoDecoder(layer)?.getFrameAt(localUs)
            } else {
                null
            }
            result.add(PreparedLayerFrame(layer, remappedUs, transform, videoFrame))
        }
        return result
    }

    private fun buildFrameSignature(prepared: List<PreparedLayerFrame>): String {
        if (prepared.isEmpty()) return "EMPTY"
        val sb = StringBuilder(prepared.size * 64)
        for (i in prepared.indices) {
            val item = prepared[i]
            val t = item.transform
            sb.append(item.layer.id).append(':')
                .append(item.videoFrame?.token ?: -1L).append(':')
                .append((t.positionX * 10f).roundToInt()).append(',')
                .append((t.positionY * 10f).roundToInt()).append(',')
                .append((t.positionZ * 10f).roundToInt()).append(',')
                .append((t.scaleX * 1000f).roundToInt()).append(',')
                .append((t.scaleY * 1000f).roundToInt()).append(',')
                .append((t.rotationDeg * 100f).roundToInt()).append(',')
                .append((t.rotationXDeg * 100f).roundToInt()).append(',')
                .append((t.rotationYDeg * 100f).roundToInt()).append(',')
                .append((t.opacity * 1000f).roundToInt()).append(',')
                .append(if (t.flipX) '1' else '0')
                .append(if (t.flipY) '1' else '0')
                .append(';')
        }
        return sb.toString()
    }

    private fun renderPreparedFrame(canvas: Canvas, prepared: List<PreparedLayerFrame>) {
        // Strictly clip to the exact visible canvas viewport [0, 0, outW, outH]
        canvas.save()
        canvas.clipRect(0f, 0f, outW.toFloat(), outH.toFloat())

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
        if (prepared.isNotEmpty()) {
            for (i in prepared.indices) {
                drawSingleLayer(canvas, prepared[i])
            }
        } else if (fallbackPreviewBitmap != null && !fallbackPreviewBitmap.isRecycled) {
            val safeFallback = ensureSoftwareBitmap(fallbackPreviewBitmap)
            canvas.drawBitmap(safeFallback, null, reusableBgRect, bgPaint)
            if (safeFallback !== fallbackPreviewBitmap && !safeFallback.isRecycled) safeFallback.recycle()
        }

        canvas.restore()
    }

    private fun drawSingleLayer(canvas: Canvas, item: PreparedLayerFrame) {
        val layer = item.layer
        val transform = item.transform
        val zScale = (1f + transform.positionZ / 1000f).coerceIn(0.15f, 4.0f)

        canvas.save()
        val cx = outW * 0.5f
        val cy = outH * 0.5f
        canvas.translate(
            cx + transform.positionX * uniformScaleFromPreview,
            cy + transform.positionY * uniformScaleFromPreview
        )
        // Match Compose graphicsLayer 3D tilt (rotationX / rotationY) + Z rotation
        if (abs(transform.rotationXDeg) > 0.05f || abs(transform.rotationYDeg) > 0.05f) {
            reusableCamera.save()
            val camInches = (-(14f * appDensity * densityScale) / 3f).coerceIn(-40f, -4f)
            reusableCamera.setLocation(0f, 0f, camInches)
            reusableCamera.rotateX(transform.rotationXDeg)
            reusableCamera.rotateY(transform.rotationYDeg)
            reusableCamera.getMatrix(reusableMatrix)
            reusableCamera.restore()
            canvas.concat(reusableMatrix)
        }
        canvas.rotate(transform.rotationDeg)
        canvas.scale(
            transform.scaleX * zScale * (if (transform.flipX) -1f else 1f),
            transform.scaleY * zScale * (if (transform.flipY) -1f else 1f)
        )
        canvas.translate(-cx, -cy)

        val alpha = (transform.opacity.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        layerPaint.alpha = alpha
        layerPaint.colorFilter = colorFilterCache[layer.id]

        // 1. Outside / Center Shadow
        val shadowPaint = shadowPaintCache[layer.id]
        if (shadowPaint != null) {
            val sh = layer.shadowEffects.shadow
            val dx = if (sh.placement == EffectPlacement.OUTSIDE) sh.offsetX * pxUnit else sh.offsetX * pxUnit * 0.35f
            val dy = if (sh.placement == EffectPlacement.OUTSIDE) sh.offsetY * pxUnit else sh.offsetY * pxUnit * 0.35f
            val expand = if (sh.placement == EffectPlacement.CENTER) (sh.size * 0.12f * appDensity * densityScale) else 0f
            canvas.drawRect(-expand + dx, -expand + dy, outW + expand + dx, outH + expand + dy, shadowPaint)
        }

        // 2. Main layer content (shape mask + brush erase mask)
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
                            drawLayerContent = { drawLayerBody(canvas, item, layerPaint) }
                        )
                    } else {
                        drawLayerBody(canvas, item, layerPaint)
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
                drawLayerContent = { drawLayerBody(canvas, item, layerPaint) }
            )
        } else {
            drawLayerBody(canvas, item, layerPaint)
        }

        // 3. Inside Shadow
        val insideShadowPaint = insideShadowPaintCache[layer.id]
        if (insideShadowPaint != null) {
            val sh = layer.shadowEffects.shadow
            val spread = insideShadowPaint.strokeWidth
            val dx = sh.offsetX * pxUnit
            val dy = sh.offsetY * pxUnit
            canvas.save()
            canvas.clipRect(0f, 0f, outW.toFloat(), outH.toFloat())
            canvas.drawRect(
                -spread * 0.5f + dx,
                -spread * 0.5f + dy,
                outW + spread * 0.5f + dx,
                outH + spread * 0.5f + dy,
                insideShadowPaint
            )
            canvas.restore()
        }

        // 4. Border effect
        val borderPaint = borderPaintCache[layer.id]
        if (borderPaint != null) {
            val bd = layer.shadowEffects.border
            val half = borderPaint.strokeWidth * 0.5f
            val inset = when (bd.placement) {
                EffectPlacement.INSIDE -> half
                EffectPlacement.CENTER -> 0f
                EffectPlacement.OUTSIDE -> -half
            }
            canvas.drawRect(inset, inset, outW - inset, outH - inset, borderPaint)
        }

        // 5. Stroke effect
        val strokePaint = strokePaintCache[layer.id]
        if (strokePaint != null) {
            val st = layer.shadowEffects.stroke
            val half = strokePaint.strokeWidth * 0.5f
            val inset = when (st.placement) {
                EffectPlacement.INSIDE -> half
                EffectPlacement.CENTER -> 0f
                EffectPlacement.OUTSIDE -> -half
            }
            canvas.drawRect(inset, inset, outW - inset, outH - inset, strokePaint)
        }

        canvas.restore()
    }

    private fun drawLayerBody(canvas: Canvas, item: PreparedLayerFrame, paint: Paint) {
        val layer = item.layer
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
                val bmp = item.videoFrame?.bitmap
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

    private fun getOrCreateVideoDecoder(layer: EditorLayer): SequentialVideoFrameDecoder? {
        val uri = layer.mediaUri?.takeIf { it.isNotBlank() } ?: return null
        return videoDecoders.getOrPut(layer.id) {
            SequentialVideoFrameDecoder(context, uri)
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
        val horizontalPadPx = (24f * appDensity * densityScale).roundToInt()
        val maxTextW = (outW - horizontalPadPx).coerceAtLeast(64)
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
        videoDecoders.values.forEach { runCatching { it.release() } }
        videoDecoders.clear()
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
        insideShadowPaintCache.clear()
        borderPaintCache.clear()
        strokePaintCache.clear()
        hasShapeMaskByLayer.clear()
        hasBrushEraseByLayer.clear()
    }
}
