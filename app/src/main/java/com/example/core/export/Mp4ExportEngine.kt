package com.example.core.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.example.core.model.EditorProject
import com.example.core.platform.AndroidPlatformCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Dual-track MP4 exporter implementing the exact locked pipeline:
 * - Container: MP4 (`MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4`)
 * - Video Track: `c2.mtk.hevc.encoder` (Hardware preferred), HEVC (H.265),
 *                Profile Main, Level High Tier 5, `COLOR_FormatSurface`, 30/60 FPS, 720p/1080p, 7.5–25 Mbps
 * - Audio Track: `c2.android.aac.encoder` (Software), AAC (`audio/mp4a-latm`), 48 kHz, Stereo, 192 kbps
 */
object Mp4ExportEngine {

    private const val TIMEOUT_US = 10_000L

    private class MuxerCoordinator(
        private val muxer: MediaMuxer,
        private val expectedTrackCount: Int = 2
    ) {
        private val lock = Object()
        private var addedTracks = 0
        @Volatile
        private var started = false
        private val startLatch = CountDownLatch(1)

        fun addTrackAndWaitStart(format: MediaFormat): Int {
            val trackIndex: Int
            synchronized(lock) {
                trackIndex = muxer.addTrack(format)
                addedTracks++
                if (addedTracks >= expectedTrackCount && !started) {
                    muxer.start()
                    started = true
                    startLatch.countDown()
                }
            }
            // Wait until the peer track format also arrives before writing samples
            startLatch.await(10, TimeUnit.SECONDS)
            return trackIndex
        }

        fun writeSample(trackIndex: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (!started || trackIndex < 0) return
            synchronized(lock) {
                if (started) {
                    muxer.writeSampleData(trackIndex, buffer, info)
                }
            }
        }

        fun stopSafely() {
            synchronized(lock) {
                if (started) {
                    runCatching { muxer.stop() }
                    started = false
                }
                startLatch.countDown()
            }
        }
    }

    suspend fun export(
        context: Context,
        project: EditorProject,
        config: ExportConfig,
        onProgress: (ExportState.Running) -> Unit
    ): ExportState = withContext(Dispatchers.IO) {
        val (outWidth, outHeight) = config.resolution.resolveDimensions(project.resolvedAspectRatio())
        val fps = config.frameRate.fps
        val durationUs = project.endingPointUs.coerceAtLeast(1_000_000L)
        val totalFrames = ((durationUs.toDouble() / 1_000_000.0) * fps.toDouble())
            .toInt()
            .coerceAtLeast(1)

        val tempDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeName = project.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "S5_Video" }
        val displayName = "${safeName}_$stamp.mp4"
        val tempFile = File(tempDir, displayName)

        var videoEncoder: MediaCodec? = null
        var audioEncoder: MediaCodec? = null
        var eglRenderer: EglSurfaceRenderer? = null
        var frameRenderer: ProjectFrameRenderer? = null
        var muxer: MediaMuxer? = null
        var coordinator: MuxerCoordinator? = null
        val cancelled = AtomicBoolean(false)

        try {
            onProgress(ExportState.Running(0.02f, "Initializing HEVC & AAC encoders", 0, totalFrames))

            // 1. Configure Video Encoder (c2.mtk.hevc.encoder preferred, HEVC Main / High Tier L5, COLOR_FormatSurface)
            val createdVideo = createVideoEncoder(outWidth, outHeight, fps, config.videoBitrateBps)
            videoEncoder = createdVideo.codec
            val actualVideoName = createdVideo.encoderName
            val inputSurface = videoEncoder.createInputSurface()

            // 2. Configure Audio Encoder (c2.android.aac.encoder preferred, AAC 48 kHz Stereo 192 kbps)
            val createdAudio = Mp4AudioTrackEncoder.createAndConfigure()
            audioEncoder = createdAudio.codec
            val actualAudioName = createdAudio.encoderName

            // 3. Prepare MP4 MediaMuxer (separate HEVC video + AAC audio tracks)
            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            coordinator = MuxerCoordinator(muxer, expectedTrackCount = 2)

            // 4. Launch Audio Encoder & Muxer Track in parallel
            var audioError: Throwable? = null
            val audioJob = launch(Dispatchers.IO) {
                try {
                    Mp4AudioTrackEncoder.encodeProjectAudio(
                        context = context,
                        project = project,
                        durationUs = durationUs,
                        encoder = audioEncoder,
                        isCancelled = { cancelled.get() },
                        onOutputFormat = { fmt -> coordinator.addTrackAndWaitStart(fmt) },
                        onWriteSample = { trackIdx, buf, info -> coordinator.writeSample(trackIdx, buf, info) }
                    )
                } catch (t: Throwable) {
                    audioError = t
                    cancelled.set(true)
                }
            }

            // 5. Render frames through EGL -> COLOR_FormatSurface -> HEVC Encoder
            eglRenderer = EglSurfaceRenderer(inputSurface, outWidth, outHeight)
            frameRenderer = ProjectFrameRenderer(context, project, outWidth, outHeight)
            videoEncoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var videoTrackIndex = -1

            fun drainVideoEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    videoEncoder.signalEndOfInputStream()
                }
                while (true) {
                    val outIdx = videoEncoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            videoTrackIndex = coordinator.addTrackAndWaitStart(videoEncoder.outputFormat)
                        }
                        outIdx >= 0 -> {
                            val outBuf = videoEncoder.getOutputBuffer(outIdx)
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (outBuf != null && bufferInfo.size > 0 && !isConfig && videoTrackIndex >= 0) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                coordinator.writeSample(videoTrackIndex, outBuf, bufferInfo)
                            }
                            videoEncoder.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            for (frameIdx in 0 until totalFrames) {
                coroutineContext.ensureActive()
                if (cancelled.get()) throw CancellationException("Export cancelled")

                val ptsUs = (frameIdx.toLong() * 1_000_000L) / fps.toLong()
                val frameBitmap = frameRenderer.renderFrame(ptsUs)
                eglRenderer.drawFrame(frameBitmap, ptsUs)
                drainVideoEncoder(endOfStream = false)

                val progress = 0.05f + 0.85f * ((frameIdx + 1).toFloat() / totalFrames.toFloat())
                onProgress(
                    ExportState.Running(
                        progress = progress,
                        stage = "Encoding frame ${frameIdx + 1} / $totalFrames",
                        currentFrame = frameIdx + 1,
                        totalFrames = totalFrames,
                        videoEncoderUsed = actualVideoName,
                        audioEncoderUsed = actualAudioName
                    )
                )
            }

            drainVideoEncoder(endOfStream = true)
            onProgress(
                ExportState.Running(
                    progress = 0.94f,
                    stage = "Muxing HEVC video & AAC audio",
                    currentFrame = totalFrames,
                    totalFrames = totalFrames,
                    videoEncoderUsed = actualVideoName,
                    audioEncoderUsed = actualAudioName
                )
            )
            audioJob.join()
            audioError?.let { throw it }

            coordinator.stopSafely()
            runCatching { muxer.release() }
            muxer = null

            onProgress(
                ExportState.Running(
                    progress = 0.98f,
                    stage = "Saving MP4 to Gallery",
                    currentFrame = totalFrames,
                    totalFrames = totalFrames,
                    videoEncoderUsed = actualVideoName,
                    audioEncoderUsed = actualAudioName
                )
            )

            val savedUri = publishToGallery(context, tempFile, displayName)
            val fileSize = tempFile.length()

            ExportState.Success(
                uri = savedUri,
                displayName = displayName,
                widthPx = outWidth,
                heightPx = outHeight,
                fps = fps,
                fileSizeBytes = fileSize,
                videoEncoderUsed = actualVideoName,
                audioEncoderUsed = actualAudioName
            )
        } catch (ce: CancellationException) {
            cancelled.set(true)
            throw ce
        } catch (t: Throwable) {
            cancelled.set(true)
            ExportState.Error(t.message ?: "Export failed")
        } finally {
            cancelled.set(true)
            coordinator?.stopSafely()
            runCatching { frameRenderer?.close() }
            runCatching { eglRenderer?.close() }
            runCatching { videoEncoder?.stop() }
            runCatching { videoEncoder?.release() }
            runCatching { audioEncoder?.stop() }
            runCatching { audioEncoder?.release() }
            runCatching { muxer?.release() }
            runCatching { tempFile.delete() }
        }
    }

    private data class CreatedVideoEncoder(
        val codec: MediaCodec,
        val encoderName: String
    )

    private fun createVideoEncoder(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int
    ): CreatedVideoEncoder {
        val preferredName = CodecCapabilityProbe.selectVideoEncoderName()
        val strictFormat = MediaFormat.createVideoFormat(ExportSpec.VIDEO_MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, ExportSpec.VIDEO_COLOR_FORMAT)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, ExportSpec.VIDEO_IFRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_PROFILE, ExportSpec.VIDEO_PROFILE)
            setInteger(MediaFormat.KEY_LEVEL, ExportSpec.VIDEO_LEVEL)
        }

        val relaxedFormat = MediaFormat.createVideoFormat(ExportSpec.VIDEO_MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, ExportSpec.VIDEO_COLOR_FORMAT)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, ExportSpec.VIDEO_IFRAME_INTERVAL_SEC)
        }

        // 1. Try exact requested MediaTek c2.mtk.hevc.encoder with HEVC Main / High Tier Level 5
        if (preferredName != null) {
            runCatching {
                val codec = MediaCodec.createByCodecName(preferredName)
                codec.configure(strictFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return CreatedVideoEncoder(codec, codec.name)
            }
            // 2. Same encoder with relaxed profile/level (e.g., non-MediaTek emulator HEVC codec)
            runCatching {
                val codec = MediaCodec.createByCodecName(preferredName)
                codec.configure(relaxedFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return CreatedVideoEncoder(codec, codec.name)
            }
        }

        // 3. Fallback to system default HEVC encoder
        runCatching {
            val codec = MediaCodec.createEncoderByType(ExportSpec.VIDEO_MIME_TYPE)
            codec.configure(strictFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return CreatedVideoEncoder(codec, codec.name)
        }
        val codec = MediaCodec.createEncoderByType(ExportSpec.VIDEO_MIME_TYPE)
        codec.configure(relaxedFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return CreatedVideoEncoder(codec, codec.name)
    }

    private fun publishToGallery(context: Context, sourceFile: File, displayName: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, ExportSpec.OUTPUT_MIME_TYPE)
            if (AndroidPlatformCompat.supportsScopedMediaStore) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/S5 Editor")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }
            if (AndroidPlatformCompat.supportsScopedMediaStore) {
                val ready = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                resolver.update(uri, ready, null, null)
            }
            uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    suspend fun copyExportToSafUri(
        context: Context,
        sourceUri: Uri,
        targetUri: Uri
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                context.contentResolver.openOutputStream(targetUri)?.use { output ->
                    input.copyTo(output)
                }
            } != null
        }.getOrDefault(false)
    }

    fun openExportedVideo(context: Context, uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, ExportSpec.OUTPUT_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun shareExportedVideo(context: Context, uri: Uri) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = ExportSpec.OUTPUT_MIME_TYPE
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(share, "Share MP4").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
    }

    fun formatFileSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) "%.1f MB".format(Locale.US, mb)
        else "${(bytes / 1024.0).toInt().coerceAtLeast(1)} KB"
    }
}
