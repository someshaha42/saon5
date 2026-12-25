package com.example.core.emboss

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lightweight Android Canvas/ColorMatrix emboss adapter.
 * Replaces heavy custom per-pixel CPU height-map/lighting engines with standard system APIs.
 */
class EmbossEngine {

    suspend fun process(
        sourceBitmap: Bitmap,
        style: EmbossStyle,
        depth: Float,
        quality: EmbossRenderQuality = EmbossRenderQuality.PREVIEW
    ): Bitmap = withContext(Dispatchers.Default) {
        val working = CPUImageProcessor.prepareWorkingBitmap(sourceBitmap, quality.maxDimension)
        val strength = (depth.coerceIn(EmbossEffectData.MIN_DEPTH, EmbossEffectData.MAX_DEPTH) / 100f)
        applySystemEmboss(working, style, strength)
    }

    suspend fun generateThumbnail(
        sourceBitmap: Bitmap,
        style: EmbossStyle,
        thumbMaxDim: Int = 220
    ): Bitmap = withContext(Dispatchers.Default) {
        val working = CPUImageProcessor.prepareWorkingBitmap(sourceBitmap, thumbMaxDim)
        applySystemEmboss(working, style, 0.55f)
    }

    fun releaseCaches() {
        // No heavy CPU buffer pools retained.
    }

    private fun applySystemEmboss(
        src: Bitmap,
        style: EmbossStyle,
        strength: Float
    ): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val raised = style.ordinal % 2 == 0
        val contrast = 1f + (if (raised) 0.20f else -0.10f) * strength
        val bias = (if (raised) 10f else -10f) * strength
        val cm = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, bias,
                0f, contrast, 0f, 0f, bias,
                0f, 0f, contrast, 0f, bias,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }
}
