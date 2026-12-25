package com.example.core.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Sequential forward video frame decoder backed by [MediaExtractor] + [MediaCodec] (YUV_420_888).
 *
 * Guarantees zero redundant GOP backward scanning during normal forward export:
 * - Each source frame is decoded at most once as timestamps advance forward.
 * - Intermediate frames skipped during fast-forward/speed-ramp are released without YUV->RGB conversion.
 * - Slow-mo, freeze-frame, paused tails, and lower-FPS sources reuse the already-decoded frame Bitmap
 *   and keep the same [DecodedFrame.token] so downstream canvas rendering and GPU upload can be skipped.
 * - Only real backward jumps (e.g., Reverse / Boomerang / Ping-Pong) trigger a keyframe seek.
 * - Cleanly falls back to bucket-cached [MediaMetadataRetriever] if a device codec rejects ByteBuffer YUV.
 */
internal class SequentialVideoFrameDecoder(
    private val context: Context,
    private val uriStr: String
) {
    data class DecodedFrame(
        val bitmap: Bitmap,
        val token: Long,
        val ptsUs: Long
    )

    private var pfd: ParcelFileDescriptor? = null
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var fallbackRetriever: MediaMetadataRetriever? = null
    private var useFallback = false
    private var initialized = false
    private var inputEos = false
    private var outputEos = false
    private var videoTrackIndex = -1
    private var rotationDeg = 0
    private var estFrameDurationUs = 33_333L
    private var sourceDurationUs = Long.MAX_VALUE

    private var currentBitmap: Bitmap? = null
    private var currentPtsUs = Long.MIN_VALUE
    private var currentToken = 0L
    private var lastQueriedUs = Long.MIN_VALUE
    private var lastFallbackBucket = Long.MIN_VALUE

    private var pixelBuffer = IntArray(0)
    private val bufferInfo = MediaCodec.BufferInfo()

    fun getFrameAt(targetTimeUs: Long): DecodedFrame? {
        val safeTargetUs = targetTimeUs.coerceAtLeast(0L).coerceAtMost(sourceDurationUs)
        ensureInitialized()

        if (useFallback) {
            return getFallbackFrameAt(safeTargetUs)
        }

        // Fast path 1: already decoded frame covers this timestamp (zero decode, zero scan).
        val cached = currentBitmap
        if (cached != null && !cached.isRecycled && currentPtsUs != Long.MIN_VALUE) {
            if (outputEos && safeTargetUs >= currentPtsUs) {
                lastQueriedUs = safeTargetUs
                return DecodedFrame(cached, currentToken, currentPtsUs)
            }
            val holdThresholdUs = (estFrameDurationUs * 0.65).toLong().coerceAtLeast(8_000L)
            // Forward slight step or slight lead where current decoded frame is still the right frame
            if (safeTargetUs >= currentPtsUs - holdThresholdUs &&
                safeTargetUs < currentPtsUs + holdThresholdUs
            ) {
                lastQueriedUs = safeTargetUs
                return DecodedFrame(cached, currentToken, currentPtsUs)
            }
            // If current decoded frame is already slightly ahead of a forward-moving query, hold it
            if (safeTargetUs >= lastQueriedUs && safeTargetUs < currentPtsUs) {
                lastQueriedUs = safeTargetUs
                return DecodedFrame(cached, currentToken, currentPtsUs)
            }
        }

        // Backward jump detection (e.g., Reverse / Boomerang / Ping-Pong)
        val backwardToleranceUs = max(estFrameDurationUs * 2L, 80_000L)
        if (currentPtsUs != Long.MIN_VALUE && safeTargetUs < currentPtsUs - backwardToleranceUs) {
            seekToTarget(safeTargetUs)
        }

        // Advance sequentially without resetting the decoder
        val decoded = advanceToTarget(safeTargetUs)
        lastQueriedUs = safeTargetUs
        return decoded ?: currentBitmap?.takeIf { !it.isRecycled }?.let {
            DecodedFrame(it, currentToken, currentPtsUs.coerceAtLeast(0L))
        }
    }

    private fun ensureInitialized() {
        if (initialized) return
        initialized = true
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: run {
            useFallback = true
            return
        }

        // Read accurate display rotation & duration once
        val probe = MediaMetadataRetriever()
        runCatching {
            probe.setDataSource(context, uri)
            rotationDeg = normalizeRotation(
                probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            )
            probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.takeIf { it > 0L }?.let { sourceDurationUs = it * 1_000L }
        }
        runCatching { probe.release() }

        val started = runCatching {
            val ext = MediaExtractor()
            val openedPfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (openedPfd != null) {
                val ok = runCatching { ext.setDataSource(openedPfd.fileDescriptor) }.isSuccess
                if (ok) {
                    pfd = openedPfd
                } else {
                    runCatching { openedPfd.close() }
                    ext.setDataSource(context, uri, null)
                }
            } else {
                ext.setDataSource(context, uri, null)
            }

            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    trackIdx = i
                    format = fmt
                    break
                }
            }
            check(trackIdx >= 0 && format != null) { "No video track found." }

            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                rotationDeg = normalizeRotation(format.getInteger(MediaFormat.KEY_ROTATION))
            }
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                val d = format.getLong(MediaFormat.KEY_DURATION)
                if (d > 0L) sourceDurationUs = d
            }
            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                val fps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                    .getOrElse { runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0f) }
                if (fps in 1f..120f) {
                    estFrameDurationUs = (1_000_000f / fps).roundToInt().toLong().coerceIn(8_000L, 200_000L)
                }
            }

            ext.selectTrack(trackIdx)
            videoTrackIndex = trackIdx

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            // Request flexible YUV420 so getOutputImage() works reliably across hardware/software codecs.
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            // Keep source rotation un-rotated so we handle it cleanly during conversion.
            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                format.setInteger(MediaFormat.KEY_ROTATION, 0)
            }

            val dec = MediaCodec.createDecoderByType(mime)
            dec.configure(format, null, null, 0)
            dec.start()

            extractor = ext
            codec = dec
        }

        if (started.isFailure) {
            releaseCodecOnly()
            useFallback = true
        }
    }

    private fun seekToTarget(targetUs: Long) {
        val ext = extractor ?: return
        val dec = codec ?: return
        runCatching {
            ext.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            dec.flush()
            inputEos = false
            outputEos = false
            currentPtsUs = Long.MIN_VALUE
        }.onFailure {
            releaseCodecOnly()
            useFallback = true
        }
    }

    private fun advanceToTarget(targetUs: Long): DecodedFrame? {
        val ext = extractor ?: return null
        val dec = codec ?: return null
        val halfFrameUs = (estFrameDurationUs / 2L).coerceAtLeast(8_000L)
        var idleSpins = 0
        var lastSkippedPts = Long.MIN_VALUE
        var maxSteps = 600

        while (!outputEos && maxSteps-- > 0) {
            if (!inputEos) {
                val inIdx = try {
                    dec.dequeueInputBuffer(10_000L)
                } catch (_: Throwable) {
                    releaseCodecOnly()
                    useFallback = true
                    return getFallbackFrameAt(targetUs)
                }
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val sampleSize = ext.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val pts = ext.sampleTime.coerceAtLeast(0L)
                            dec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            ext.advance()
                        }
                    }
                }
            }

            val outIdx = try {
                dec.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (_: Throwable) {
                releaseCodecOnly()
                useFallback = true
                return getFallbackFrameAt(targetUs)
            }

            when {
                outIdx >= 0 -> {
                    idleSpins = 0
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val ptsUs = bufferInfo.presentationTimeUs.coerceAtLeast(0L)

                    if (lastSkippedPts != Long.MIN_VALUE && ptsUs > lastSkippedPts) {
                        val delta = ptsUs - lastSkippedPts
                        if (delta in 8_000L..200_000L) {
                            estFrameDurationUs = ((estFrameDurationUs * 3L) + delta) / 4L
                        }
                    } else if (currentPtsUs != Long.MIN_VALUE && ptsUs > currentPtsUs) {
                        val delta = ptsUs - currentPtsUs
                        if (delta in 8_000L..200_000L) {
                            estFrameDurationUs = ((estFrameDurationUs * 3L) + delta) / 4L
                        }
                    }
                    lastSkippedPts = ptsUs

                    val shouldConvert = bufferInfo.size > 0 && (isEos || ptsUs + halfFrameUs >= targetUs)
                    if (shouldConvert) {
                        val converted = runCatching {
                            val img = dec.getOutputImage(outIdx)
                            if (img != null && img.format == ImageFormat.YUV_420_888) {
                                try {
                                    yuvImageToBitmap(img, rotationDeg)
                                } finally {
                                    img.close()
                                }
                            } else {
                                img?.close()
                                null
                            }
                        }.getOrNull()

                        dec.releaseOutputBuffer(outIdx, false)
                        if (isEos) outputEos = true

                        if (converted != null) {
                            currentBitmap = converted
                            currentPtsUs = ptsUs
                            currentToken++
                            return DecodedFrame(converted, currentToken, ptsUs)
                        } else if (bufferInfo.size > 0) {
                            // Device decoder did not expose a YUV_420_888 Image; switch cleanly to cached retriever.
                            releaseCodecOnly()
                            useFallback = true
                            return getFallbackFrameAt(targetUs)
                        }
                    } else {
                        // Fast-forward skip: release immediately without touching pixels.
                        dec.releaseOutputBuffer(outIdx, false)
                        if (isEos) outputEos = true
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    runCatching {
                        val outFmt = dec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                            rotationDeg = normalizeRotation(outFmt.getInteger(MediaFormat.KEY_ROTATION))
                        }
                    }
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    idleSpins++
                    if (inputEos && idleSpins > 80) {
                        outputEos = true
                        break
                    }
                }
            }
        }
        return null
    }

    private fun getFallbackFrameAt(targetUs: Long): DecodedFrame? {
        val bucket = (targetUs / estFrameDurationUs.coerceAtLeast(16_666L)).coerceAtLeast(0L)
        val cached = currentBitmap
        if (cached != null && !cached.isRecycled && bucket == lastFallbackBucket) {
            return DecodedFrame(cached, currentToken, currentPtsUs.coerceAtLeast(0L))
        }
        val mmr = fallbackRetriever ?: MediaMetadataRetriever().also {
            runCatching { it.setDataSource(context, Uri.parse(uriStr)) }
            fallbackRetriever = it
        }
        val bmp = runCatching {
            mmr.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: mmr.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull() ?: return cached?.takeIf { !it.isRecycled }?.let {
            DecodedFrame(it, currentToken, currentPtsUs.coerceAtLeast(0L))
        }

        if (cached != null && cached !== bmp && !cached.isRecycled) {
            cached.recycle()
        }
        currentBitmap = bmp
        currentPtsUs = targetUs
        lastFallbackBucket = bucket
        currentToken++
        return DecodedFrame(bmp, currentToken, targetUs)
    }

    private fun yuvImageToBitmap(image: Image, rotation: Int): Bitmap {
        val crop = image.cropRect
        val srcW = crop.width().coerceAtLeast(1)
        val srcH = crop.height().coerceAtLeast(1)
        val cropLeft = crop.left
        val cropTop = crop.top

        val swap = rotation == 90 || rotation == 270
        val dstW = if (swap) srcH else srcW
        val dstH = if (swap) srcW else srcH

        val totalPixels = dstW * dstH
        if (pixelBuffer.size != totalPixels) {
            pixelBuffer = IntArray(totalPixels)
        }
        val out = pixelBuffer

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        for (sy in 0 until srcH) {
            val imgY = cropTop + sy
            val yRowOffset = imgY * yRowStride
            val uvRow = imgY shr 1
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride

            for (sx in 0 until srcW) {
                val imgX = cropLeft + sx
                val yIdx = yRowOffset + imgX * yPixStride
                val uvCol = imgX shr 1
                val uIdx = uRowOffset + uvCol * uPixStride
                val vIdx = vRowOffset + uvCol * vPixStride

                val yVal = if (yIdx in 0 until yLimit) (yBuf.get(yIdx).toInt() and 0xFF) else 0
                val uVal = if (uIdx in 0 until uLimit) (uBuf.get(uIdx).toInt() and 0xFF) - 128 else 0
                val vVal = if (vIdx in 0 until vLimit) (vBuf.get(vIdx).toInt() and 0xFF) - 128 else 0

                // Standard BT.601 full-range clamped integer YUV -> RGB
                val y1192 = 1192 * (yVal - 16).coerceAtLeast(0)
                var r = (y1192 + 1634 * vVal) shr 10
                var g = (y1192 - 833 * vVal - 400 * uVal) shr 10
                var b = (y1192 + 2066 * uVal) shr 10

                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                val argb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                val dstIdx = when (rotation) {
                    90 -> sx * dstW + (dstW - 1 - sy)
                    180 -> (dstH - 1 - sy) * dstW + (dstW - 1 - sx)
                    270 -> (dstH - 1 - sx) * dstW + sy
                    else -> sy * dstW + sx
                }
                out[dstIdx] = argb
            }
        }

        val existing = currentBitmap
        val bmp = if (existing != null && !existing.isRecycled &&
            existing.isMutable && existing.width == dstW && existing.height == dstH
        ) {
            existing
        } else {
            if (existing != null && !existing.isRecycled) existing.recycle()
            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        }
        bmp.setPixels(out, 0, dstW, 0, 0, dstW, dstH)
        return bmp
    }

    private fun normalizeRotation(deg: Int): Int {
        val norm = ((deg % 360) + 360) % 360
        return when {
            abs(norm - 90) < 45 -> 90
            abs(norm - 180) < 45 -> 180
            abs(norm - 270) < 45 -> 270
            else -> 0
        }
    }

    private fun releaseCodecOnly() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { extractor?.release() }
        extractor = null
        runCatching { pfd?.close() }
        pfd = null
    }

    fun release() {
        releaseCodecOnly()
        runCatching { fallbackRetriever?.release() }
        fallbackRetriever = null
        currentBitmap?.takeIf { !it.isRecycled }?.recycle()
        currentBitmap = null
        pixelBuffer = IntArray(0)
    }
}
