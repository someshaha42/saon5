package com.example.features.upscale

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.Debug
import android.provider.MediaStore
import com.example.core.platform.AndroidPlatformCompat
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Low-memory tiled ONNX Runtime engine for `othytenk/realesrgan-x4plus` (`realesrgan_x4plus.onnx`).
 *
 * - Loads model weights from disk path with arena & memory pattern optimizations disabled.
 * - Uses overlapping context tiles (`160×160` inner tile + `12 px` context pad = `184×184` input,
 *   or exact fixed model dimensions if the ONNX graph specifies static H×W) so high-resolution
 *   images upscale 4× cleanly with zero tile seams and safe mobile RAM usage.
 * - Auto-detects RGB `[0, 1]` vs `[0, 255]` output scale and preserves source alpha if present.
 */
class RealEsrganEngine(private val context: Context) {

    data class UpscaleOutcome(
        val outputPngFile: File,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val width: Int,
        val height: Int,
        val fileSizeBytes: Long,
        val tileSummary: String,
        val elapsedMs: Long,
        val memoryStats: UpscaleMemoryStats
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

        fun snapshot(): UpscaleMemoryStats {
            sample()
            return UpscaleMemoryStats(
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

    fun runUpscale(
        sourceBitmap: Bitmap,
        modelFile: File,
        outputPngFile: File,
        onProgress: (percent: Int, stage: String, curPssMb: Float, peakPssMb: Float) -> Unit
    ): UpscaleOutcome {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker(context)
        val srcW = sourceBitmap.width.coerceAtLeast(1)
        val srcH = sourceBitmap.height.coerceAtLeast(1)

        fun report(pct: Int, stage: String) {
            val cur = mem.sample()
            onProgress(pct, stage, cur, mem.peakPssMb)
        }

        report(12, "Loading Real-ESRGAN x4plus model…")
        val env = OrtEnvironment.getEnvironment()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

        val scale = UpscaleSpec.SCALE_FACTOR
        val outW = srcW * scale
        val outH = srcH * scale
        val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        var tilesTotal = 1
        var usedTileW = UpscaleSpec.DEFAULT_TILE_SIZE
        var usedTileH = UpscaleSpec.DEFAULT_TILE_SIZE

        try {
            OrtSession.SessionOptions().apply {
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
            }.use { opts ->
                env.createSession(modelFile.absolutePath, opts).use { session ->
                    val inputName = session.inputNames.firstOrNull { it.equals("input", ignoreCase = true) }
                        ?: session.inputNames.first()
                    val tensorInfo = session.inputInfo[inputName]?.info as? TensorInfo
                    val inShape = tensorInfo?.shape ?: longArrayOf(1L, 3L, -1L, -1L)

                    val fixedH = inShape.getOrNull(2)?.toInt()?.takeIf { it > 16 }
                    val fixedW = inShape.getOrNull(3)?.toInt()?.takeIf { it > 16 }

                    val pad = UpscaleSpec.DEFAULT_TILE_PAD
                    val stepW = if (fixedW != null) (fixedW - 2 * pad).coerceAtLeast(32) else UpscaleSpec.DEFAULT_TILE_SIZE
                    val stepH = if (fixedH != null) (fixedH - 2 * pad).coerceAtLeast(32) else UpscaleSpec.DEFAULT_TILE_SIZE
                    usedTileW = stepW
                    usedTileH = stepH

                    val cols = ceil(srcW.toDouble() / stepW.toDouble()).toInt().coerceAtLeast(1)
                    val rows = ceil(srcH.toDouble() / stepH.toDouble()).toInt().coerceAtLeast(1)
                    tilesTotal = cols * rows

                    var tileIndex = 0
                    for (ry in 0 until rows) {
                        for (cx in 0 until cols) {
                            tileIndex++
                            val x0 = cx * stepW
                            val y0 = ry * stepH
                            val x1 = min(x0 + stepW, srcW)
                            val y1 = min(y0 + stepH, srcH)

                            val ctxLeft = max(0, x0 - pad)
                            val ctxTop = max(0, y0 - pad)
                            val ctxRight = min(srcW, x1 + pad)
                            val ctxBottom = min(srcH, y1 + pad)

                            val rawCtxW = (ctxRight - ctxLeft).coerceAtLeast(1)
                            val rawCtxH = (ctxBottom - ctxTop).coerceAtLeast(1)
                            val feedW = fixedW ?: rawCtxW
                            val feedH = fixedH ?: rawCtxH

                            val pct = 18 + ((tileIndex - 1) * 72 / tilesTotal.coerceAtLeast(1))
                            report(pct, "Upscaling tile $tileIndex/$tilesTotal (${outW}×${outH})…")

                            val nchw = extractTileNchw(
                                bmp = sourceBitmap,
                                ctxLeft = ctxLeft,
                                ctxTop = ctxTop,
                                rawW = rawCtxW,
                                rawH = rawCtxH,
                                feedW = feedW,
                                feedH = feedH
                            )
                            val shape = longArrayOf(1L, 3L, feedH.toLong(), feedW.toLong())

                            OnnxTensor.createTensor(env, FloatBuffer.wrap(nchw), shape).use { inTensor ->
                                session.run(mapOf(inputName to inTensor)).use { outputs ->
                                    val outTensor = outputs.firstOrNull { it.value is OnnxTensor }?.value as? OnnxTensor
                                        ?: throw IllegalStateException("Real-ESRGAN did not produce a tensor output.")
                                    val outShape = outTensor.info.shape
                                    val oH = outShape.getOrNull(outShape.size - 2)?.toInt()?.coerceAtLeast(scale)
                                        ?: (feedH * scale)
                                    val oW = outShape.getOrNull(outShape.size - 1)?.toInt()?.coerceAtLeast(scale)
                                        ?: (feedW * scale)
                                    val fb = outTensor.floatBuffer?.duplicate()
                                        ?: throw IllegalStateException("Unsupported output tensor format.")
                                    fb.rewind()
                                    val outData = FloatArray(fb.remaining())
                                    fb.get(outData)

                                    val detectedScale = max(1, (oW / feedW.coerceAtLeast(1)))
                                    val offsetX = (x0 - ctxLeft) * detectedScale
                                    val offsetY = (y0 - ctxTop) * detectedScale
                                    val copyW = (x1 - x0) * detectedScale
                                    val copyH = (y1 - y0) * detectedScale

                                    writeTileRegionToOutput(
                                        outData = outData,
                                        tensorW = oW,
                                        tensorH = oH,
                                        offsetX = offsetX,
                                        offsetY = offsetY,
                                        dstX = x0 * detectedScale,
                                        dstY = y0 * detectedScale,
                                        copyW = copyW,
                                        copyH = copyH,
                                        outBmp = outBmp
                                    )
                                }
                            }
                            mem.sample()
                        }
                    }
                }
            }

            if (sourceBitmap.hasAlpha()) {
                report(92, "Preserving alpha channel…")
                applyUpscaledAlpha(sourceBitmap, outBmp)
            }

            report(95, "Encoding lossless PNG…")
            val tmpFile = File(outputPngFile.parentFile, "${outputPngFile.name}.tmp")
            FileOutputStream(tmpFile).use { out ->
                outBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (outputPngFile.exists()) outputPngFile.delete()
            if (!tmpFile.renameTo(outputPngFile)) {
                tmpFile.copyTo(outputPngFile, overwrite = true)
                tmpFile.delete()
            }
        } finally {
            outBmp.recycle()
            System.gc()
        }

        val stats = mem.snapshot()
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        report(100, "Done • ${outW}×${outH} PNG")

        return UpscaleOutcome(
            outputPngFile = outputPngFile,
            sourceWidth = srcW,
            sourceHeight = srcH,
            width = outW,
            height = outH,
            fileSizeBytes = outputPngFile.length(),
            tileSummary = "$tilesTotal tiles (${usedTileW}×${usedTileH})",
            elapsedMs = elapsedMs,
            memoryStats = stats
        )
    }

    private fun extractTileNchw(
        bmp: Bitmap,
        ctxLeft: Int,
        ctxTop: Int,
        rawW: Int,
        rawH: Int,
        feedW: Int,
        feedH: Int
    ): FloatArray {
        val pixels = IntArray(rawW * rawH)
        bmp.getPixels(pixels, 0, rawW, ctxLeft, ctxTop, rawW, rawH)
        val plane = feedW * feedH
        val out = FloatArray(3 * plane)
        val inv = 1f / 255f

        for (y in 0 until feedH) {
            val sy = min(y, rawH - 1)
            val srcRow = sy * rawW
            val dstRow = y * feedW
            for (x in 0 until feedW) {
                val sx = min(x, rawW - 1)
                val p = pixels[srcRow + sx]
                val idx = dstRow + x
                out[idx] = ((p shr 16) and 0xFF) * inv
                out[plane + idx] = ((p shr 8) and 0xFF) * inv
                out[2 * plane + idx] = (p and 0xFF) * inv
            }
        }
        return out
    }

    private fun writeTileRegionToOutput(
        outData: FloatArray,
        tensorW: Int,
        tensorH: Int,
        offsetX: Int,
        offsetY: Int,
        dstX: Int,
        dstY: Int,
        copyW: Int,
        copyH: Int,
        outBmp: Bitmap
    ) {
        val plane = tensorW * tensorH
        if (outData.size < 3 * plane) return

        // Auto-detect whether model emitted [0, 1] or [0, 255]
        var maxSample = 0f
        val stride = (min(outData.size, 3 * plane) / 1024).coerceAtLeast(1)
        var i = 0
        while (i < min(outData.size, 3 * plane)) {
            if (outData[i] > maxSample) maxSample = outData[i]
            i += stride
        }
        val scale = if (maxSample <= 1.8f) 255f else 1f

        val clampedW = min(copyW, outBmp.width - dstX).coerceAtLeast(0)
        val clampedH = min(copyH, outBmp.height - dstY).coerceAtLeast(0)
        if (clampedW == 0 || clampedH == 0) return

        val rowPixels = IntArray(clampedW)
        for (y in 0 until clampedH) {
            val ty = (offsetY + y).coerceIn(0, tensorH - 1)
            val rowBase = ty * tensorW
            for (x in 0 until clampedW) {
                val tx = (offsetX + x).coerceIn(0, tensorW - 1)
                val idx = rowBase + tx
                val r = (outData[idx] * scale).roundToInt().coerceIn(0, 255)
                val g = (outData[plane + idx] * scale).roundToInt().coerceIn(0, 255)
                val b = (outData[2 * plane + idx] * scale).roundToInt().coerceIn(0, 255)
                rowPixels[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            outBmp.setPixels(rowPixels, 0, clampedW, dstX, dstY + y, clampedW, 1)
        }
    }

    private fun applyUpscaledAlpha(srcBmp: Bitmap, outBmp: Bitmap) {
        val alphaMask = srcBmp.extractAlpha()
        val scaledAlpha = Bitmap.createBitmap(outBmp.width, outBmp.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(scaledAlpha)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(
            alphaMask,
            null,
            android.graphics.Rect(0, 0, outBmp.width, outBmp.height),
            paint
        )
        alphaMask.recycle()

        val w = outBmp.width
        val h = outBmp.height
        val rgbRow = IntArray(w)
        val alphaRow = IntArray(w)
        for (y in 0 until h) {
            outBmp.getPixels(rgbRow, 0, w, 0, y, w, 1)
            scaledAlpha.getPixels(alphaRow, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val a = (alphaRow[x] ushr 24) and 0xFF
                rgbRow[x] = (a shl 24) or (rgbRow[x] and 0x00FFFFFF)
            }
            outBmp.setPixels(rgbRow, 0, w, 0, y, w, 1)
        }
        scaledAlpha.recycle()
    }

    companion object {
        fun decodeImageFullResolution(context: Context, uri: Uri): Bitmap? {
            val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                })
            } ?: return null

            val orientation = runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                }
            }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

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
                    put(MediaStore.Images.Media.RELATIVE_PATH, UpscaleSpec.GALLERY_RELATIVE_PATH)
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
