package com.example.core.export

import android.content.Context
import android.media.MediaCodecInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.example.core.model.CanvasExportBackground
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.FilterSettings
import com.example.core.model.LayerType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Outcome returned by [Media3TransformerExporter].
 */
internal sealed interface Media3ExportOutcome {
    data class Success(val usedAudioTrack: Boolean) : Media3ExportOutcome
    data class Fallback(val reason: String) : Media3ExportOutcome
}

/**
 * Video export powered strictly by Android Jetpack **Media3 Transformer** system defaults.
 *
 * No custom encoder/decoder selectors or vendor-specific codec filtering are used:
 * Android and Media3 automatically pick the best supported hardware or software codec
 * for every device.
 */
internal object Media3TransformerExporter {

    private const val PROGRESS_POLL_INTERVAL_MS = 120L

    fun findEligibleVideoLayer(project: EditorProject): EditorLayer? {
        val visibleVisuals = project.layers.filter { !it.isHidden && it.type != LayerType.AUDIO }
        if (visibleVisuals.size != 1) return null
        val videoLayer = visibleVisuals.first()
        if (videoLayer.type != LayerType.VIDEO || videoLayer.mediaUri.isNullOrBlank()) return null

        if (videoLayer.startTimeUs > 60_000L) return null
        if (abs(videoLayer.endTimeUs - project.endingPointUs) > 200_000L) return null
        if (videoLayer.mask.hasActiveMasks()) return null
        if (videoLayer.eraserMask.strokes.isNotEmpty()) return null
        if (videoLayer.shadowEffects.shadow.enabled) return null

        val track = project.keyframeTracks[videoLayer.id]
        if (track != null && track.keyframes.isNotEmpty()) return null
        val hasSpeedEdit = videoLayer.speedCurve.isTimeRemap ||
            abs(videoLayer.speedCurve.durationFactor - 1f) > 0.01f ||
            videoLayer.speedCurve.points.any { abs(it.speed - 1f) > 0.01f }
        if (hasSpeedEdit) return null

        val resolvedBg = project.canvasBackground.resolveForExport("MP4")
        if (resolvedBg != CanvasExportBackground.SOLID_BLACK &&
            resolvedBg != CanvasExportBackground.TRANSPARENT &&
            !(resolvedBg == CanvasExportBackground.SOLID_COLOR && (project.canvasBackground.colorArgb.toInt() and 0x00FFFFFF) == 0)
        ) {
            return null
        }

        val t = videoLayer.baseTransform
        if (abs(t.positionX) > 1f || abs(t.positionY) > 1f || abs(t.positionZ) > 1f || t.opacity < 0.995f) {
            return null
        }

        if (abs(videoLayer.filter.blur) > 0.01f || abs(videoLayer.filter.sharpen) > 0.01f) {
            return null
        }

        return videoLayer
    }

    fun canHandleAudioInline(
        videoLayer: EditorLayer,
        hasExternalAudioLayers: Boolean,
        videoLayerHasAudioTrack: Boolean
    ): Boolean {
        if (!videoLayerHasAudioTrack) return false
        if (hasExternalAudioLayers) return false
        if (videoLayer.audio.isMuted || videoLayer.audio.volume <= 0.001f) return false
        if (abs(videoLayer.audio.volume - 1f) > 0.02f) return false
        if (videoLayer.audio.fadeInSec > 0.01f || videoLayer.audio.fadeOutSec > 0.01f) return false
        return true
    }

    @OptIn(UnstableApi::class)
    suspend fun exportVideo(
        context: Context,
        videoLayer: EditorLayer,
        handleAudioInline: Boolean,
        removeAudio: Boolean,
        outputFile: File,
        outW: Int,
        outH: Int,
        fps: Int,
        bitrateBps: Int,
        keyframeIntervalSec: Int,
        totalFrames: Int,
        progressWeight: Float,
        specSummary: String,
        onProgress: (ExportProgressUpdate) -> Unit
    ): Media3ExportOutcome {
        val uriStr = videoLayer.mediaUri ?: return Media3ExportOutcome.Fallback("Missing source URI")
        val uri = Uri.parse(uriStr)

        if (outputFile.exists()) {
            outputFile.delete()
        }

        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val handler = Handler(Looper.getMainLooper())
                var progressRunnable: Runnable? = null
                var finished = false

                fun stopPolling() {
                    progressRunnable?.let { handler.removeCallbacks(it) }
                    progressRunnable = null
                }

                // Pure Android / Jetpack Media3 defaults — no custom vendor selectors.
                val videoEncoderSettings = VideoEncoderSettings.Builder()
                    .setBitrate(bitrateBps)
                    .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    .setiFrameIntervalSeconds(keyframeIntervalSec.coerceAtLeast(1).toFloat())
                    .build()

                val encoderFactory = DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(videoEncoderSettings)
                    .setEnableFallback(true)
                    .build()

                val decoderFactory = DefaultDecoderFactory.Builder(context)
                    .setEnableDecoderFallback(true)
                    .build()

                val assetLoaderFactory = DefaultAssetLoaderFactory(
                    context,
                    decoderFactory,
                    Clock.DEFAULT,
                    null
                )

                val videoEffects = buildVideoEffects(
                    videoLayer = videoLayer,
                    outW = outW,
                    outH = outH,
                    fps = fps
                )

                val mediaItem = MediaItem.fromUri(uri)
                val editedItem = EditedMediaItem.Builder(mediaItem)
                    .setEffects(Effects(emptyList<AudioProcessor>(), videoEffects))
                    .setRemoveAudio(removeAudio || !handleAudioInline)
                    .build()

                val sequence = EditedMediaItemSequence.Builder(editedItem).build()
                val composition = Composition.Builder(sequence)
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()

                val transformer = Transformer.Builder(context)
                    .setAssetLoaderFactory(assetLoaderFactory)
                    .setEncoderFactory(encoderFactory)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (finished) return
                            finished = true
                            stopPolling()
                            if (outputFile.exists() && outputFile.length() > 0L) {
                                if (continuation.isActive) {
                                    continuation.resume(
                                        Media3ExportOutcome.Success(usedAudioTrack = handleAudioInline && !removeAudio)
                                    )
                                }
                            } else {
                                outputFile.delete()
                                if (continuation.isActive) {
                                    continuation.resume(
                                        Media3ExportOutcome.Fallback("Media3 produced empty output file.")
                                    )
                                }
                            }
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            if (finished) return
                            finished = true
                            stopPolling()
                            outputFile.delete()
                            if (continuation.isActive) {
                                continuation.resume(
                                    Media3ExportOutcome.Fallback(
                                        exportException.message ?: "Media3 error ${exportException.errorCode}"
                                    )
                                )
                            }
                        }
                    })
                    .build()

                continuation.invokeOnCancellation {
                    finished = true
                    stopPolling()
                    handler.post {
                        runCatching { transformer.cancel() }
                        outputFile.delete()
                    }
                }

                try {
                    onProgress(
                        ExportProgressUpdate(
                            progress = 0.04f,
                            stageLabel = "Exporting with Media3...",
                            detailLabel = specSummary,
                            currentFrame = 0,
                            totalFrames = totalFrames
                        )
                    )

                    transformer.start(composition, outputFile.absolutePath)

                    val progressHolder = ProgressHolder()
                    progressRunnable = object : Runnable {
                        override fun run() {
                            if (finished || !continuation.isActive) return
                            val state = transformer.getProgress(progressHolder)
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                val raw = (progressHolder.progress / 100f).coerceIn(0f, 1f)
                                val maxP = progressWeight.coerceAtLeast(0.04f)
                                val mapped = (0.04f + raw * (maxP - 0.04f)).coerceIn(0.04f, maxP)
                                onProgress(
                                    ExportProgressUpdate(
                                        progress = mapped,
                                        stageLabel = "Exporting with Media3...",
                                        detailLabel = "${(raw * 100f).roundToInt()}% · $specSummary",
                                        currentFrame = (raw * totalFrames).roundToInt(),
                                        totalFrames = totalFrames
                                    )
                                )
                            }
                            handler.postDelayed(this, PROGRESS_POLL_INTERVAL_MS)
                        }
                    }
                    progressRunnable?.let { handler.postDelayed(it, PROGRESS_POLL_INTERVAL_MS) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    finished = true
                    stopPolling()
                    outputFile.delete()
                    if (continuation.isActive) {
                        continuation.resume(
                            Media3ExportOutcome.Fallback(e.message ?: "Media3 failed to start.")
                        )
                    }
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun buildVideoEffects(
        videoLayer: EditorLayer,
        outW: Int,
        outH: Int,
        fps: Int
    ): List<Effect> {
        val effects = mutableListOf<Effect>()
        effects.add(FrameDropEffect.createDefaultFrameDropEffect(fps.toFloat()))

        val t = videoLayer.baseTransform
        val scaleX = t.scaleX * (if (t.flipX) -1f else 1f)
        val scaleY = t.scaleY * (if (t.flipY) -1f else 1f)
        if (abs(scaleX - 1f) > 0.005f || abs(scaleY - 1f) > 0.005f || abs(t.rotationDeg) > 0.2f) {
            effects.add(
                ScaleAndRotateTransformation.Builder()
                    .setScale(scaleX, scaleY)
                    .setRotationDegrees(-t.rotationDeg)
                    .build()
            )
        }

        appendColorFilterEffects(videoLayer.filter, effects)

        effects.add(
            Presentation.createForWidthAndHeight(
                outW,
                outH,
                Presentation.LAYOUT_SCALE_TO_FIT
            )
        )
        return effects
    }

    @OptIn(UnstableApi::class)
    private fun appendColorFilterEffects(filter: FilterSettings, out: MutableList<Effect>) {
        if (abs(filter.brightness) >= 0.005f) {
            out.add(Brightness((filter.brightness * 0.47f).coerceIn(-1f, 1f)))
        }
        if (abs(filter.contrast - 1f) >= 0.005f) {
            out.add(Contrast((filter.contrast - 1f).coerceIn(-1f, 1f)))
        }
        if (abs(filter.warmth) >= 0.005f || abs(filter.coolness) >= 0.005f) {
            val warm = filter.warmth * 0.12f - filter.coolness * 0.10f
            val cool = filter.coolness * 0.12f - filter.warmth * 0.06f
            out.add(
                RgbAdjustment.Builder()
                    .setRedScale((1f + warm).coerceIn(0.2f, 2.0f))
                    .setBlueScale((1f + cool).coerceIn(0.2f, 2.0f))
                    .build()
            )
        }
        if (filter.blackAndWhite) {
            out.add(HslAdjustment.Builder().adjustSaturation(-100f).build())
        } else if (abs(filter.saturation - 1f) >= 0.005f) {
            val satDelta = ((filter.saturation - 1f) * 100f).coerceIn(-100f, 100f)
            out.add(HslAdjustment.Builder().adjustSaturation(satDelta).build())
        }
    }
}
