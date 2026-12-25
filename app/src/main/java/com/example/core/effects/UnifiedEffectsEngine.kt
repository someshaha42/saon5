package com.example.core.effects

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
 * Lightweight Android Canvas/ColorMatrix effects adapter.
 * Replaces heavy custom per-pixel CPU effect engines with standard system APIs.
 */
class UnifiedEffectsEngine {

    suspend fun processFrame(
        sourceBitmap: Bitmap,
        effect: UnifiedEffectData,
        quality: EffectRenderQuality = EffectRenderQuality.PREVIEW
    ): RenderedEffectFrame = withContext(Dispatchers.Default) {
        val working = CPUImageCompositor.prepareWorkingBitmap(sourceBitmap, quality.maxDimension)
        val type = effect.type ?: return@withContext RenderedEffectFrame(working)
        val strength = (effect.clampedIntensity() / 100f).coerceIn(0f, 1f)
        if (strength <= 0.01f) return@withContext RenderedEffectFrame(working)
        RenderedEffectFrame(applySystemEffect(working, type, strength, effect.shadowColorArgb.toInt()))
    }

    suspend fun generateThumbnail(
        sourceBitmap: Bitmap,
        type: UnifiedEffectType,
        thumbMaxDim: Int = 220
    ): Bitmap = withContext(Dispatchers.Default) {
        val working = CPUImageCompositor.prepareWorkingBitmap(sourceBitmap, thumbMaxDim)
        applySystemEffect(working, type, 0.5f, Color.BLACK)
    }

    fun releaseBuffers() {
        // No heavy CPU buffer pools retained.
    }

    private fun applySystemEffect(
        src: Bitmap,
        type: UnifiedEffectType,
        strength: Float,
        tintColor: Int
    ): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val name = type.name
        if (name.contains("SHADOW")) {
            val offset = (strength * 12f).roundToInt().toFloat()
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = tintColor
                alpha = (110f * strength).roundToInt().coerceIn(0, 180)
            }
            canvas.save()
            canvas.translate(offset, offset)
            canvas.drawBitmap(src.extractAlpha(), 0f, 0f, shadowPaint)
            canvas.restore()
            canvas.drawBitmap(src, 0f, 0f, paint)
        } else {
            val contrast = 1f + 0.16f * strength
            val shift = if (name.contains("INSET") || name.contains("BEVEL")) -6f * strength else 6f * strength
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
        return out
    }
}
