package com.example.core.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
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
import com.example.core.model.DrawingLayerData
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.FilterSettings
import com.example.core.model.LayerType
import com.example.core.model.TextAlignMode
import com.example.core.model.TextCaseMode
import com.example.core.model.TextStyleSettings
import com.example.core.platform.AndroidPlatformCompat
import com.example.core.service.KeyframeInterpolationService
import com.example.core.storage.SourceMediaResolver
import com.example.features.editor.LayerMaskRenderer
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Composes an exact ARGB_8888 frame of an [EditorProject] at a discrete presentation timestamp
 * using standard Android Canvas, MediaMetadataRetriever, bundled fonts, filters, and keyframes.
 */
class ProjectFrameRenderer(
    private val context: Context,
    private val project: EditorProject,
    private val width: Int,
    private val height: Int
) : AutoCloseable {

    private val frameBitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val frameCanvas: Canvas = Canvas(frameBitmap)
    private val bitmapCache = mutableMapOf<String, Bitmap?>()
    private val videoRetrievers = mutableMapOf<String, MediaMetadataRetriever>()
    private val resolvedUris = mutableMapOf<String, String?>()
    private val demoBitmap: Bitmap? by lazy {
        runCatching {
            BitmapFactory.decodeResource(context.resources, R.drawable.img_demo_scene)
        }.getOrNull()
    }

    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun renderFrame(timestampUs: Long): Bitmap {
        frameCanvas.drawColor(Color.BLACK)

        // 1. Canvas background (checkerboard resolves to solid black in MP4)
        drawCanvasBackground(timestampUs)

        // 2. Visible layers ordered by trackIndex
        val visibleLayers = project.layers
            .filter {
                !it.isHidden &&
                    it.type != LayerType.AUDIO &&
                    timestampUs in it.startTimeUs..it.endTimeUs
            }
            .sortedBy { it.trackIndex }

        for (layer in visibleLayers) {
            drawLayer(layer, timestampUs)
        }

        return frameBitmap
    }

    private fun drawCanvasBackground(timestampUs: Long) {
        val bg = project.canvasBackground
        when (bg.mode) {
            CanvasBackgroundMode.CHECKERBOARD -> {
                frameCanvas.drawColor(Color.BLACK)
            }
            CanvasBackgroundMode.SOLID_COLOR -> {
                frameCanvas.drawColor(bg.colorArgb.toInt())
            }
            CanvasBackgroundMode.IMAGE -> {
                val bmp = bg.imageUri?.let { loadImageBitmap(it) }
                if (bmp != null) {
                    drawCenterCropBitmap(frameCanvas, bmp, width, height, layerPaint)
                } else {
                    frameCanvas.drawColor(bg.colorArgb.toInt())
                }
            }
            CanvasBackgroundMode.BLUR -> {
                val baseLayer = project.layers.firstOrNull {
                    it.isBaseLayer && it.type != LayerType.AUDIO
                } ?: project.layers.firstOrNull { it.type != LayerType.AUDIO }
                val bmp = baseLayer?.let { resolveLayerBitmap(it, timestampUs) }
                if (bmp != null) {
                    val softPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                        alpha = 180
                    }
                    val scaledW = (width / 16).coerceAtLeast(16)
                    val scaledH = (height / 16).coerceAtLeast(16)
                    val tiny = Bitmap.createScaledBitmap(bmp, scaledW, scaledH, true)
                    drawCenterCropBitmap(frameCanvas, tiny, width, height, softPaint)
                    if (tiny !== bmp) tiny.recycle()
                } else {
                    frameCanvas.drawColor(bg.colorArgb.toInt())
                }
            }
        }
    }

    private fun drawLayer(layer: EditorLayer, timestampUs: Long) {
        val track = project.keyframeTracks[layer.id]
        val tf = KeyframeInterpolationService.evaluateTrackAt(
            track = track,
            timestampUs = timestampUs,
            fallbackTransform = layer.baseTransform
        )
        val alpha = (tf.opacity.coerceIn(0f, 1f) * 255f).roundToInt()
        if (alpha <= 0) return

        val saveCount = frameCanvas.save()
        try {
            // Apply canvas transform centered at (width/2, height/2)
            val cx = width * tf.anchorX.coerceIn(0f, 1f)
            val cy = height * tf.anchorY.coerceIn(0f, 1f)
            val zScale = (1f + tf.positionZ * 0.001f).coerceIn(0.2f, 5f)
            val sx = tf.scaleX * zScale * (if (tf.flipX) -1f else 1f)
            val sy = tf.scaleY * zScale * (if (tf.flipY) -1f else 1f)
            // Scale preview offset proportionally relative to 1080px reference width
            val offsetScale = width / 360f
            frameCanvas.translate(cx + tf.positionX * offsetScale, cy + tf.positionY * offsetScale)
            frameCanvas.rotate(tf.rotationDeg)
            frameCanvas.scale(sx, sy)
            frameCanvas.translate(-cx, -cy)

            val drawContent: (Canvas) -> Unit = { c ->
                when (layer.type) {
                    LayerType.TEXT -> drawTextLayer(c, layer.textStyle ?: TextStyleSettings(), alpha)
                    LayerType.DRAWING -> drawDrawingLayer(c, layer.drawingData, alpha)
                    LayerType.VIDEO, LayerType.PHOTO, LayerType.PNG, LayerType.VECTOR -> {
                        val bmp = resolveLayerBitmap(layer, timestampUs)
                        if (bmp != null) {
                            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                                this.alpha = alpha
                                colorFilter = buildColorFilter(layer.filter)
                            }
                            drawFitBitmap(c, bmp, width, height, paint)
                        }
                    }
                    LayerType.AUDIO -> Unit
                }
            }

            if (layer.mask.hasActiveMasks()) {
                LayerMaskRenderer.drawMaskedContent(
                    canvas = frameCanvas,
                    width = width.toFloat(),
                    height = height.toFloat(),
                    mask = layer.mask,
                    density = (width / 360f).coerceAtLeast(1f)
                ) {
                    drawContent(frameCanvas)
                }
            } else {
                drawContent(frameCanvas)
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
            TextCaseMode.TITLE -> rawText.split(" ").joinToString(" ") { w ->
                w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
            }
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
            textSize = style.fontSizeSp * (width / 360f)
            typeface = Typeface.create(baseFont, styleFlag)
            isUnderlineText = style.isUnderline
            letterSpacing = style.letterSpacing * 0.05f
            if (style.hasShadow) {
                setShadowLayer(8f * (width / 720f), 0f, 3f * (width / 720f), Color.argb(180, 0, 0, 0))
            }
        }
        val alignment = when (style.alignMode) {
            TextAlignMode.START -> Layout.Alignment.ALIGN_NORMAL
            TextAlignMode.CENTER -> Layout.Alignment.ALIGN_CENTER
            TextAlignMode.END -> Layout.Alignment.ALIGN_OPPOSITE
        }
        val maxTextWidth = (width * 0.88f).roundToInt().coerceAtLeast(16)
        val layout = StaticLayout.Builder.obtain(displayText, 0, displayText.length, paint, maxTextWidth)
            .setAlignment(alignment)
            .setLineSpacing(style.lineSpacing * (width / 360f), 1.0f)
            .build()

        canvas.save()
        canvas.translate((width - maxTextWidth) / 2f, (height - layout.height) / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawDrawingLayer(canvas: Canvas, data: DrawingLayerData?, alpha: Int) {
        if (data == null) return
        if (data.fillColorArgb != null) {
            val fill = data.fillColorArgb.toInt()
            val fillAlpha = ((Color.alpha(fill) / 255f) * (alpha / 255f) * 255f).roundToInt()
            canvas.drawColor(Color.argb(fillAlpha, Color.red(fill), Color.green(fill), Color.blue(fill)))
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val sizeScale = width / 360f
        for (stroke in data.strokes) {
            if (stroke.isEraser || stroke.isMaskCut || stroke.points.isEmpty()) continue
            val c = stroke.colorArgb.toInt()
            strokePaint.color = Color.argb(
                ((Color.alpha(c) / 255f) * stroke.opacity.coerceIn(0f, 1f) * (alpha / 255f) * 255f).roundToInt(),
                Color.red(c),
                Color.green(c),
                Color.blue(c)
            )
            strokePaint.strokeWidth = (stroke.sizePx * sizeScale).coerceAtLeast(1f)
            if (stroke.points.size == 1) {
                val p = stroke.points[0]
                strokePaint.style = Paint.Style.FILL
                canvas.drawCircle(p.x * width, p.y * height, strokePaint.strokeWidth / 2f, strokePaint)
                strokePaint.style = Paint.Style.STROKE
            } else {
                val path = Path()
                path.moveTo(stroke.points[0].x * width, stroke.points[0].y * height)
                for (i in 1 until stroke.points.size) {
                    path.lineTo(stroke.points[i].x * width, stroke.points[i].y * height)
                }
                canvas.drawPath(path, strokePaint)
            }
        }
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

    private fun loadVideoFrame(rawUri: String, layer: EditorLayer, timestampUs: Long): Bitmap? {
        val resolvedUri = resolveUri(rawUri) ?: return null
        val retriever = videoRetrievers.getOrPut(resolvedUri) {
            MediaMetadataRetriever().apply {
                setDataSource(context, Uri.parse(resolvedUri))
            }
        }
        val clipOffsetUs = (timestampUs - layer.startTimeUs).coerceAtLeast(0L)
        val sourceTimeUs = (clipOffsetUs.toDouble() * layer.speedMultiplier.coerceIn(0.1f, 8f).toDouble()).toLong()
        return runCatching {
            val frame = if (AndroidPlatformCompat.supportsScaledFrameRetrieval) {
                retriever.getScaledFrameAtTime(
                    sourceTimeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    width,
                    height
                )
            } else {
                retriever.getFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            frame?.let { AndroidPlatformCompat.ensureSoftwareBitmap(it) }
        }.getOrNull()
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
        } else if (filter.saturation != 1f) {
            cm.setSaturation(filter.saturation.coerceIn(0f, 3f))
        }
        val contrast = filter.contrast.coerceIn(0.2f, 3f)
        val brightnessOffset = filter.brightness * 128f
        val warmR = (filter.warmth - filter.coolness) * 28f
        val warmB = (filter.coolness - filter.warmth) * 28f
        val adjust = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, brightnessOffset + warmR,
                0f, contrast, 0f, 0f, brightnessOffset,
                0f, 0f, contrast, 0f, brightnessOffset + warmB,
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

    private fun drawFitBitmap(canvas: Canvas, bmp: Bitmap, dstW: Int, dstH: Int, paint: Paint) {
        val scale = min(dstW.toFloat() / bmp.width.coerceAtLeast(1), dstH.toFloat() / bmp.height.coerceAtLeast(1))
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (dstW - drawW) / 2f
        val top = (dstH - drawH) / 2f
        canvas.drawBitmap(bmp, null, RectF(left, top, left + drawW, top + drawH), paint)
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
        canvas.drawBitmap(bmp, srcRect, Rect(0, 0, dstW, dstH), paint)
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
        videoRetrievers.values.forEach { runCatching { it.release() } }
        videoRetrievers.clear()
        bitmapCache.values.forEach { bmp ->
            if (bmp != null && !bmp.isRecycled) runCatching { bmp.recycle() }
        }
        bitmapCache.clear()
        if (!frameBitmap.isRecycled) runCatching { frameBitmap.recycle() }
    }
}
