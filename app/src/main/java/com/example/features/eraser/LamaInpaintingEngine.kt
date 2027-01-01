package com.example.features.eraser

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Debug
import android.provider.MediaStore
import com.example.core.platform.AndroidPlatformCompat
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline ONNX Runtime engine for `Carve/LaMa-ONNX` (`lama_fp32.onnx`, fixed 512×512).
 *
 * Strategy for high quality & low RAM:
 * 1. Renders painted normalized strokes onto a tight square context crop centered around
 *    the erased region (giving maximum detail per pixel while preserving surrounding context).
 * 2. Feeds `image` `[1, 3, 512, 512]` (RGB `[0, 1]`) and `mask` `[1, 1, 512, 512]` (`0` keep / `1` erase)
 *    into ONNX Runtime with arena/mem-pattern disabled and path-based session loading.
 * 3. Auto-detects `[0, 255]` vs `[0, 1]` output range, upsamples only the inpainted patch
 *    back to exact crop dimensions, and soft-alpha blends ONLY the masked pixels onto the
 *    original full-resolution bitmap (leaving untouched pixels 100% lossless!).
 */
class LamaInpaintingEngine(private val context: Context) {

    data class EraseOutcome(
        val outputPngFile: File,
        val width: Int,
        val height: Int,
        val fileSizeBytes: Long,
        val cropInfo: String,
        val elapsedMs: Long,
        val memoryStats: EraserMemoryStats
    )

    private class MemoryTracker(context: Context) {
        private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        private val deviceTotalRamMb: Long = run {
            val info = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(info)
            info.totalMem / (1024L * 1024L)
        }
        val baselinePssMb: Float = samplePssMb()
        var peakPssMb: Float = baselinePssMb
            private set
        var peakNativeMb: Float = sampleNativeMb()
            private set
        var peakJavaMb: Float = sampleJavaMb()
            private set

        fun sample(): Float {
            val pss = samplePssMb()
            val nat = sampleNativeMb()
            val jvm = sampleJavaMb()
            if (pss > peakPssMb) peakPssMb = pss
            if (nat > peakNativeMb) peakNativeMb = nat
            if (jvm > peakJavaMb) peakJavaMb = jvm
            return pss
        }

        fun snapshot(): EraserMemoryStats {
            sample()
            return EraserMemoryStats(
                baselinePssMb = baselinePssMb,
                peakPssMb = peakPssMb,
                peakNativeHeapMb = peakNativeMb,
                peakJavaHeapMb = peakJavaMb,
                deviceTotalRamMb = deviceTotalRamMb
            )
        }

        private fun samplePssMb(): Float = runCatching {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            info.totalPss / 1024f
        }.getOrDefault(0f)

        private fun sampleNativeMb(): Float = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)

        private fun sampleJavaMb(): Float {
            val rt = Runtime.getRuntime()
            return (rt.totalMemory() - rt.freeMemory()) / (1024f * 1024f)
        }
    }

    fun runErase(
        sourceBitmap: Bitmap,
        strokes: List<EraserStroke>,
        modelFile: File,
        outputPngFile: File,
        onProgress: (percent: Int, stage: String, curPssMb: Float, peakPssMb: Float) -> Unit
    ): EraseOutcome {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker(context)
        val origW = sourceBitmap.width
        val origH = sourceBitmap.height

        fun report(pct: Int, stage: String) {
            val cur = mem.sample()
            onProgress(pct, stage, cur, mem.peakPssMb)
        }

        report(12, "Building erase mask & context crop…")
        val cropRect = computeContextCropRect(origW, origH, strokes)
        val cropW = cropRect.width().coerceAtLeast(1)
        val cropH = cropRect.height().coerceAtLeast(1)
        val isFullImage = (cropRect.left == 0 && cropRect.top == 0 && cropW == origW && cropH == origH)
        val cropInfo = if (isFullImage) {
            "Full frame • 512×512"
        } else {
            "Crop ${cropW}×${cropH} • 512×512"
        }

        // Crop RGB region & scale to 512x512 for LaMa
        val croppedSrc = Bitmap.createBitmap(sourceBitmap, cropRect.left, cropRect.top, cropW, cropH)
        val modelSize = EraserSpec.LAMA_INPUT_SIZE
        val resizedImg = if (cropW == modelSize && cropH == modelSize) croppedSrc
        else Bitmap.createScaledBitmap(croppedSrc, modelSize, modelSize, true)

        // Render binary mask directly at 512x512 for model input
        val modelMaskBmp = renderMaskBitmap(
            origW = origW,
            origH = origH,
            cropRect = cropRect,
            outW = modelSize,
            outH = modelSize,
            strokes = strokes,
            featherPx = 0f
        )

        val imgTensorData = bitmapToRgbNchw01(resizedImg, modelSize, modelSize)
        val maskTensorData = bitmapToBinaryMaskNchw(modelMaskBmp, modelSize, modelSize)

        if (resizedImg !== croppedSrc) resizedImg.recycle()
        modelMaskBmp.recycle()

        val env = OrtEnvironment.getEnvironment()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

        report(28, "Loading offline LaMa model…")
        val outputRgbData: FloatArray
        val outH: Int
        val outW: Int

        OrtSession.SessionOptions().apply {
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }.use { opts ->
            env.createSession(modelFile.absolutePath, opts).use { session ->
                report(45, "Running LaMa inpainting…")
                val inputNames = resolveInputNames(session)
                val imgShape = longArrayOf(1L, 3L, modelSize.toLong(), modelSize.toLong())
                val maskShape = longArrayOf(1L, 1L, modelSize.toLong(), modelSize.toLong())

                OnnxTensor.createTensor(env, FloatBuffer.wrap(imgTensorData), imgShape).use { imgTensor ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(maskTensorData), maskShape).use { maskTensor ->
                        val feeds = linkedMapOf(
                            inputNames.first to imgTensor,
                            inputNames.second to maskTensor
                        )
                        session.run(feeds).use { outputs ->
                            report(74, "Decoding inpainted patch…")
                            val firstTensor = outputs.firstOrNull { it.value is OnnxTensor }?.value as? OnnxTensor
                                ?: throw IllegalStateException("LaMa model did not emit an output tensor.")
                            val shape = firstTensor.info.shape
                            outH = shape.getOrNull(shape.size - 2)?.toInt()?.coerceAtLeast(1) ?: modelSize
                            outW = shape.getOrNull(shape.size - 1)?.toInt()?.coerceAtLeast(1) ?: modelSize
                            val fb = firstTensor.floatBuffer?.duplicate()
                                ?: throw IllegalStateException("Unsupported LaMa output tensor format.")
                            fb.rewind()
                            outputRgbData = FloatArray(fb.remaining())
                            fb.get(outputRgbData)
                        }
                    }
                }
            }
        }
        System.gc()

        report(86, "Blending result at full resolution…")
        val patchBmp = rgbNchwToBitmap(outputRgbData, outW, outH)
        val scaledPatch = if (outW == cropW && outH == cropH) patchBmp
        else Bitmap.createScaledBitmap(patchBmp, cropW, cropH, true).also { patchBmp.recycle() }

        // Soft feathered mask at crop resolution so the erased patch blends seamlessly
        val featherPx = (min(cropW, cropH) * 0.015f).coerceIn(2f, 14f)
        val blendMaskBmp = renderMaskBitmap(
            origW = origW,
            origH = origH,
            cropRect = cropRect,
            outW = cropW,
            outH = cropH,
            strokes = strokes,
            featherPx = featherPx
        )

        val finalBmp = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
        compositeSoftPatch(finalBmp, cropRect, scaledPatch, blendMaskBmp)

        scaledPatch.recycle()
        blendMaskBmp.recycle()
        croppedSrc.recycle()

        val tmpFile = File(outputPngFile.parentFile, "${outputPngFile.name}.tmp")
        try {
            FileOutputStream(tmpFile).use { out ->
                finalBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (outputPngFile.exists()) outputPngFile.delete()
            if (!tmpFile.renameTo(outputPngFile)) {
                tmpFile.copyTo(outputPngFile, overwrite = true)
                tmpFile.delete()
            }
        } finally {
            finalBmp.recycle()
        }

        val memStats = mem.snapshot()
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        report(100, "Done • ${origW}×${origH} PNG")

        return EraseOutcome(
            outputPngFile = outputPngFile,
            width = origW,
            height = origH,
            fileSizeBytes = outputPngFile.length(),
            cropInfo = cropInfo,
            elapsedMs = elapsedMs,
            memoryStats = memStats
        )
    }

    private fun resolveInputNames(session: OrtSession): Pair<String, String> {
        val entries = session.inputInfo.entries.toList()
        val imageEntry = entries.firstOrNull { (name, info) ->
            val t = info.info as? TensorInfo
            name.equals("image", ignoreCase = true) ||
                (t != null && t.shape.size == 4 && t.shape[1] == 3L)
        } ?: entries.getOrNull(0)
            ?: throw IllegalStateException("LaMa graph missing image input.")

        val maskEntry = entries.firstOrNull { (name, info) ->
            val t = info.info as? TensorInfo
            name != imageEntry.key && (
                name.equals("mask", ignoreCase = true) ||
                    (t != null && t.shape.size == 4 && t.shape[1] == 1L)
                )
        } ?: entries.firstOrNull { it.key != imageEntry.key }
            ?: throw IllegalStateException("LaMa graph missing mask input.")

        return imageEntry.key to maskEntry.key
    }

    /**
     * Computes a square context crop around all painted strokes with generous padding
     * so LaMa has enough surrounding background structure to synthesize cleanly.
     */
    private fun computeContextCropRect(origW: Int, origH: Int, strokes: List<EraserStroke>): Rect {
        val shortSide = min(origW, origH).toFloat()
        var minX = origW.toFloat()
        var minY = origH.toFloat()
        var maxX = 0f
        var maxY = 0f

        for (stroke in strokes) {
            val radius = stroke.brushFraction * shortSide * 0.5f + 4f
            for (pt in stroke.points) {
                val px = pt.nx * origW
                val py = pt.ny * origH
                if (px - radius < minX) minX = px - radius
                if (py - radius < minY) minY = py - radius
                if (px + radius > maxX) maxX = px + radius
                if (py + radius > maxY) maxY = py + radius
            }
        }

        val boxW = (maxX - minX).coerceAtLeast(16f)
        val boxH = (maxY - minY).coerceAtLeast(16f)
        // Give ~2.2× context around mask so textures/geometry propagate cleanly
        val desiredSide = max(max(boxW, boxH) * 2.2f, min(shortSide * 0.5f, 640f))
        val maxSquare = max(origW, origH).toFloat()

        // If mask spans most of the image, use the full image directly
        if (desiredSide >= shortSide * 0.92f && max(origW, origH).toFloat() / shortSide <= 1.35f) {
            return Rect(0, 0, origW, origH)
        }

        val cropSide = min(desiredSide, min(maxSquare, shortSide)).roundToInt().coerceAtLeast(64)
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val left = (cx - cropSide * 0.5f).roundToInt().coerceIn(0, (origW - cropSide).coerceAtLeast(0))
        val top = (cy - cropSide * 0.5f).roundToInt().coerceIn(0, (origH - cropSide).coerceAtLeast(0))
        val right = (left + cropSide).coerceAtMost(origW)
        val bottom = (top + cropSide).coerceAtMost(origH)
        return Rect(left, top, right, bottom)
    }

    private fun renderMaskBitmap(
        origW: Int,
        origH: Int,
        cropRect: Rect,
        outW: Int,
        outH: Int,
        strokes: List<EraserStroke>,
        featherPx: Float
    ): Bitmap {
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.BLACK)

        val sx = outW.toFloat() / cropRect.width().coerceAtLeast(1)
        val sy = outH.toFloat() / cropRect.height().coerceAtLeast(1)
        val shortOrig = min(origW, origH).toFloat()

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            if (featherPx > 0.5f) {
                maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
            }
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            if (featherPx > 0.5f) {
                maskFilter = BlurMaskFilter(featherPx, BlurMaskFilter.Blur.NORMAL)
            }
        }

        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val strokePxOrig = stroke.brushFraction * shortOrig
            val strokePxOut = (strokePxOrig * (sx + sy) * 0.5f).coerceAtLeast(2f)
            paint.strokeWidth = strokePxOut

            if (stroke.points.size == 1) {
                val p = stroke.points[0]
                val x = (p.nx * origW - cropRect.left) * sx
                val y = (p.ny * origH - cropRect.top) * sy
                canvas.drawCircle(x, y, strokePxOut * 0.5f, dotPaint)
            } else {
                val path = Path()
                stroke.points.forEachIndexed { idx, p ->
                    val x = (p.nx * origW - cropRect.left) * sx
                    val y = (p.ny * origH - cropRect.top) * sy
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                canvas.drawPath(path, paint)
            }
        }
        return bmp
    }

    private fun bitmapToRgbNchw01(bmp: Bitmap, w: Int, h: Int): FloatArray {
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val plane = w * h
        val out = FloatArray(3 * plane)
        val inv = 1f / 255f
        for (i in 0 until plane) {
            val p = pixels[i]
            out[i] = ((p shr 16) and 0xFF) * inv
            out[plane + i] = ((p shr 8) and 0xFF) * inv
            out[2 * plane + i] = (p and 0xFF) * inv
        }
        return out
    }

    private fun bitmapToBinaryMaskNchw(bmp: Bitmap, w: Int, h: Int): FloatArray {
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = FloatArray(w * h)
        for (i in pixels.indices) {
            val red = (pixels[i] shr 16) and 0xFF
            out[i] = if (red > 16) 1f else 0f
        }
        return out
    }

    private fun rgbNchwToBitmap(data: FloatArray, w: Int, h: Int): Bitmap {
        val plane = w * h
        // Auto-detect whether output is scaled [0, 255] (standard Carve/LaMa-ONNX) or [0, 1]
        var maxVal = 0f
        val step = (min(data.size, 3 * plane) / 2048).coerceAtLeast(1)
        var idx = 0
        while (idx < min(data.size, 3 * plane)) {
            if (data[idx] > maxVal) maxVal = data[idx]
            idx += step
        }
        val scale = if (maxVal <= 1.5f) 255f else 1f

        val pixels = IntArray(plane)
        for (i in 0 until plane) {
            val r = (data[i] * scale).roundToInt().coerceIn(0, 255)
            val g = (data[plane + i] * scale).roundToInt().coerceIn(0, 255)
            val b = (data[2 * plane + i] * scale).roundToInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    /**
     * Softly blends [patchBmp] onto [baseBmp] inside [cropRect] using the grayscale [maskBmp],
     * leaving unmasked areas untouched at 100% original resolution and quality.
     */
    private fun compositeSoftPatch(
        baseBmp: Bitmap,
        cropRect: Rect,
        patchBmp: Bitmap,
        maskBmp: Bitmap
    ) {
        val w = cropRect.width()
        val h = cropRect.height()
        val baseRow = IntArray(w)
        val patchRow = IntArray(w)
        val maskRow = IntArray(w)

        for (y in 0 until h) {
            baseBmp.getPixels(baseRow, 0, w, cropRect.left, cropRect.top + y, w, 1)
            patchBmp.getPixels(patchRow, 0, w, 0, y, w, 1)
            maskBmp.getPixels(maskRow, 0, w, 0, y, w, 1)
            var changed = false

            for (x in 0 until w) {
                val m = (maskRow[x] shr 16) and 0xFF
                if (m == 0) continue
                changed = true
                if (m >= 254) {
                    baseRow[x] = (0xFF shl 24) or (patchRow[x] and 0x00FFFFFF)
                } else {
                    val alpha = m / 255f
                    val inv = 1f - alpha
                    val bp = baseRow[x]
                    val pp = patchRow[x]
                    val r = (((bp shr 16) and 0xFF) * inv + ((pp shr 16) and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
                    val g = (((bp shr 8) and 0xFF) * inv + ((pp shr 8) and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
                    val b = ((bp and 0xFF) * inv + (pp and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
                    baseRow[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            if (changed) {
                baseBmp.setPixels(baseRow, 0, w, cropRect.left, cropRect.top + y, w, 1)
            }
        }
    }

    companion object {
        fun decodeImageFullResolution(context: Context, uri: Uri, isLocalFile: Boolean): Bitmap? {
            val raw = if (isLocalFile) {
                val path = uri.path ?: uri.toString().removePrefix("file://")
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                })
            } else {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        inScaled = false
                    })
                }
            } ?: return null

            val orientation = if (isLocalFile) {
                ExifInterface.ORIENTATION_NORMAL
            } else {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        ExifInterface(stream).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL
                        )
                    }
                }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
            }

            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                else -> return AndroidPlatformCompat.ensureSoftwareBitmap(raw)
            }

            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated !== raw) raw.recycle()
            return AndroidPlatformCompat.ensureSoftwareBitmap(rotated)
        }

        fun savePngToGallery(context: Context, sourcePng: File, displayName: String): Uri? {
            val safeName = if (displayName.endsWith(".png", ignoreCase = true)) displayName
            else "$displayName.png"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (AndroidPlatformCompat.supportsScopedMediaStore) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, EraserSpec.GALLERY_RELATIVE_PATH)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    sourcePng.inputStream().use { input -> input.copyTo(out) }
                }
                if (AndroidPlatformCompat.supportsScopedMediaStore) {
                    val done = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, done, null, null)
                }
                uri
            } catch (_: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                null
            }
        }
    }
}
