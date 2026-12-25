package com.example.core.depth

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.example.core.depth.processing.CPUImageCompositor
import com.example.core.depth.processing.RenderedEffectFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Lightweight Android Canvas/ColorMatrix depth effect adapter.
 * Replaces heavy custom per-pixel CPU extrusion/normal-map engines with standard system APIs.
 */
class DepthEffectEngine {

    suspend fun processFrame(
        sourceBitmap: Bitmap,
        effect: DepthEffectData,
        quality: DepthRenderQuality = DepthRenderQuality.PREVIEW
    ): RenderedEffectFrame = withContext(Dispatchers.Default) {
        val working = CPUImageCompositor.prepareWorkingBitmap(sourceBitmap, quality.maxDimension)
        val type = effect.type ?: return@withContext RenderedEffectFrame(working)
        val strength = (effect.clampedDepth() / 100f).coerceIn(0f, 1f)
        if (strength <= 0.01f) return@withContext RenderedEffectFrame(working)
        RenderedEffectFrame(applySystemDepthOverlay(working, type, strength, effect.solidColorArgb.toInt()))
    }

    suspend fun generateThumbnail(
        sourceBitmap: Bitmap,
        type: DepthEffectType,
        thumbMaxDim: Int = 220
    ): Bitmap = withContext(Dispatchers.Default) {
        val working = CPUImageCompositor.prepareWorkingBitmap(sourceBitmap, thumbMaxDim)
        applySystemDepthOverlay(working, type, 0.5f, Color.BLACK)
    }

    fun releaseBuffers() {
        // No pooled CPU arrays retained.
    }

    private fun applySystemDepthOverlay(
        src: Bitmap,
        type: DepthEffectType,
        strength: Float,
        tintColor: Int
    ): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        when (type) {
            DepthEffectType.DROP_SHADOW_3D, DepthEffectType.SOLID_COLOR_EXTRUSION -> {
                val offset = (strength * 14f).roundToInt().toFloat()
                val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = tintColor
                    alpha = (110f * strength).roundToInt().coerceIn(0, 180)
                }
                canvas.save()
                canvas.translate(offset, offset)
                canvas.drawBitmap(src.extractAlpha(), 0f, 0f, shadowPaint)
                canvas.restore()
                canvas.drawBitmap(src, 0f, 0f, paint)
            }
            DepthEffectType.INSET_DEPTH, DepthEffectType.INFLATED_3D -> {
                val contrast = if (type == DepthEffectType.INFLATED_3D) 1f + 0.18f * strength else 1f - 0.12f * strength
                val shift = if (type == DepthEffectType.INFLATED_3D) 6f * strength else -10f * strength
                val cm = ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, shift,
                        0f, contrast, 0f, 0f, shift,
                        0f, 0f, contrast, 0f, shift,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                paint.colorFilter = ColorMatrixColorFilter(cm)
                canvas.drawBitmap(src, 0f, 0f, paint)
            }
        }
        return out
    }
}
