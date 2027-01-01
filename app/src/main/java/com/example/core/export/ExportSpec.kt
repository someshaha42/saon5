package com.example.core.export

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import com.example.core.platform.AndroidPlatformCompat
import java.util.Locale
import kotlin.math.roundToInt

enum class ExportResolution(val shortLabel: String, val longSidePx: Int, val shortSidePx: Int) {
    RES_720P("720p", 1280, 720),
    RES_1080P("1080p", 1920, 1080);

    fun resolveDimensions(aspectRatio: Float): Pair<Int, Int> {
        val safeRatio = aspectRatio.coerceIn(0.3f, 3.0f)
        val (rawW, rawH) = if (safeRatio >= 1f) {
            val h = shortSidePx.toFloat()
            val w = h * safeRatio
            if (w > longSidePx) {
                longSidePx.toFloat() to (longSidePx / safeRatio)
            } else {
                w to h
            }
        } else {
            val w = shortSidePx.toFloat()
            val h = w / safeRatio
            if (h > longSidePx) {
                (longSidePx * safeRatio) to longSidePx.toFloat()
            } else {
                w to h
            }
        }
        return alignEven(rawW) to alignEven(rawH)
    }

    private fun alignEven(value: Float): Int {
        val rounded = value.roundToInt().coerceAtLeast(16)
        return if (rounded % 2 == 0) rounded else rounded + 1
    }
}

enum class ExportFrameRate(val fps: Int) {
    FPS_30(30),
    FPS_60(60);

    val label: String get() = "$fps FPS"
    val frameIntervalMs: String get() = "%.1f ms".format(Locale.US, 1000f / fps)
}

data class ExportConfig(
    val resolution: ExportResolution = ExportResolution.RES_1080P,
    val frameRate: ExportFrameRate = ExportFrameRate.FPS_30,
    val videoBitrateMbps: Float = DEFAULT_VIDEO_BITRATE_MBPS,
    val iFrameIntervalSeconds: Int = com.example.core.export.recording.EncodingSpec.DEFAULT_I_FRAME_INTERVAL_SECONDS,
    val keyframeIntervalSeconds: Int = com.example.core.export.recording.EncodingSpec.DEFAULT_KEYFRAME_INTERVAL_SECONDS,
    val idrIntervalSeconds: Int = com.example.core.export.recording.EncodingSpec.DEFAULT_IDR_INTERVAL_SECONDS,
    val bFrames: Int = com.example.core.export.recording.EncodingSpec.DEFAULT_B_FRAMES
) {
    val clampedBitrateMbps: Float
        get() = videoBitrateMbps.coerceIn(MIN_VIDEO_BITRATE_MBPS, MAX_VIDEO_BITRATE_MBPS)

    val videoBitrateBps: Int
        get() = (clampedBitrateMbps * 1_000_000f).roundToInt()

    val videoBitrateLabel: String
        get() {
            val mbps = clampedBitrateMbps
            return if (mbps % 1f == 0f) {
                "${mbps.toInt()} Mbps"
            } else {
                "%.1f Mbps".format(Locale.US, mbps)
            }
        }

    fun estimateFileSizeBytes(durationUs: Long): Long {
        val durationSec = (durationUs / 1_000_000.0).coerceAtLeast(0.5)
        val totalBps = videoBitrateBps.toDouble() + ExportSpec.AUDIO_BITRATE_BPS.toDouble()
        return ((totalBps / 8.0) * durationSec * 1.03).toLong()
    }

    companion object {
        const val MIN_VIDEO_BITRATE_MBPS = 7.5f
        const val MAX_VIDEO_BITRATE_MBPS = 25.0f
        const val DEFAULT_VIDEO_BITRATE_MBPS = 12.0f
    }
}

/**
 * Exact locked specification for the S5 Editor MP4 export pipeline:
 * - Container: MP4 (separate HEVC video + AAC audio tracks muxed via MediaMuxer)
 * - Video: MediaTek c2.mtk.hevc.encoder (Hardware), HEVC Main / High Tier Level 5,
 *          COLOR_FormatSurface, Max 4K capability, 720p/1080p, 30/60 FPS, 7.5–25 Mbps
 * - Audio: c2.android.aac.encoder (Software), audio/mp4a-latm, 48 kHz, Stereo, 192 kbps
 */
object ExportSpec {
    const val CONTAINER_NAME = "MP4"
    const val OUTPUT_MIME_TYPE = "video/mp4"

    // Video encoder spec
    const val VIDEO_MIME_TYPE = "video/hevc"
    const val VIDEO_CODEC_LABEL = "HEVC (H.265)"
    const val PREFERRED_VIDEO_ENCODER = "c2.mtk.hevc.encoder"
    const val VIDEO_PROFILE = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
    const val VIDEO_PROFILE_LABEL = "HEVC Main"
    const val VIDEO_LEVEL = MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel5
    const val VIDEO_LEVEL_LABEL = "HEVC High Tier Level 5"
    const val VIDEO_COLOR_FORMAT = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
    const val VIDEO_COLOR_FORMAT_LABEL = "COLOR_FormatSurface"
    const val VIDEO_MAX_RESOLUTION_LABEL = "4K (3840 × 2160)"
    const val VIDEO_IFRAME_INTERVAL_SEC = 1

    // Audio encoder spec
    const val AUDIO_MIME_TYPE = "audio/mp4a-latm"
    const val AUDIO_CODEC_LABEL = "AAC"
    const val PREFERRED_AUDIO_ENCODER = "c2.android.aac.encoder"
    const val AUDIO_SAMPLE_RATE_HZ = 48_000
    const val AUDIO_SAMPLE_RATE_LABEL = "48 kHz"
    const val AUDIO_CHANNEL_COUNT = 2
    const val AUDIO_CHANNELS_LABEL = "Stereo"
    const val AUDIO_BITRATE_BPS = 192_000
    const val AUDIO_BITRATE_LABEL = "192 kbps"
    const val AUDIO_AAC_PROFILE = MediaCodecInfo.CodecProfileLevel.AACObjectLC
}

data class CodecProbeStatus(
    val videoEncoderName: String,
    val isPreferredVideoEncoder: Boolean,
    val isVideoHardware: Boolean,
    val supports4kVideo: Boolean,
    val supportsMainProfile: Boolean,
    val supportsHighTierLevel5: Boolean,
    val supportsSurfaceColorFormat: Boolean,
    val audioEncoderName: String,
    val isPreferredAudioEncoder: Boolean,
    val isAudioSoftware: Boolean
)

object CodecCapabilityProbe {

    fun probe(): CodecProbeStatus {
        val codecs = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        }.getOrDefault(emptyArray())

        val videoEncoders = codecs.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(ExportSpec.VIDEO_MIME_TYPE, ignoreCase = true) }
        }
        val selectedVideo = videoEncoders.firstOrNull {
            it.name.equals(ExportSpec.PREFERRED_VIDEO_ENCODER, ignoreCase = true)
        } ?: videoEncoders.firstOrNull {
            AndroidPlatformCompat.codecIsHardwareAccelerated(it) == true
        } ?: videoEncoders.firstOrNull()

        val videoCaps = selectedVideo?.let {
            runCatching { it.getCapabilitiesForType(ExportSpec.VIDEO_MIME_TYPE) }.getOrNull()
        }
        val maxW = videoCaps?.videoCapabilities?.supportedWidths?.upper ?: 0
        val maxH = videoCaps?.videoCapabilities?.supportedHeights?.upper ?: 0
        val supports4k = maxW >= 3840 || maxH >= 3840
        val profileLevels = videoCaps?.profileLevels ?: emptyArray()
        val supportsMain = profileLevels.any { it.profile == ExportSpec.VIDEO_PROFILE }
        val supportsHighTierL5 = profileLevels.any {
            it.profile == ExportSpec.VIDEO_PROFILE && it.level >= ExportSpec.VIDEO_LEVEL
        }
        val supportsSurface = videoCaps?.colorFormats?.any { it == ExportSpec.VIDEO_COLOR_FORMAT } == true
        val isVideoHw = selectedVideo?.let {
            AndroidPlatformCompat.codecIsHardwareAccelerated(it)
                ?: !it.name.startsWith("c2.android.", ignoreCase = true)
        } ?: false

        val audioEncoders = codecs.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(ExportSpec.AUDIO_MIME_TYPE, ignoreCase = true) }
        }
        val selectedAudio = audioEncoders.firstOrNull {
            it.name.equals(ExportSpec.PREFERRED_AUDIO_ENCODER, ignoreCase = true)
        } ?: audioEncoders.firstOrNull {
            AndroidPlatformCompat.codecIsSoftwareOnly(it) == true
        } ?: audioEncoders.firstOrNull()
        val isAudioSw = selectedAudio?.let {
            AndroidPlatformCompat.codecIsSoftwareOnly(it)
                ?: it.name.startsWith("c2.android.", ignoreCase = true)
        } ?: true

        return CodecProbeStatus(
            videoEncoderName = selectedVideo?.name ?: "Unavailable",
            isPreferredVideoEncoder = selectedVideo?.name.equals(ExportSpec.PREFERRED_VIDEO_ENCODER, ignoreCase = true),
            isVideoHardware = isVideoHw,
            supports4kVideo = supports4k,
            supportsMainProfile = supportsMain,
            supportsHighTierLevel5 = supportsHighTierL5,
            supportsSurfaceColorFormat = supportsSurface,
            audioEncoderName = selectedAudio?.name ?: "Unavailable",
            isPreferredAudioEncoder = selectedAudio?.name.equals(ExportSpec.PREFERRED_AUDIO_ENCODER, ignoreCase = true),
            isAudioSoftware = isAudioSw
        )
    }

    fun selectVideoEncoderName(): String? {
        val codecs = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        }.getOrDefault(emptyArray())
        val hevcEncoders = codecs.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(ExportSpec.VIDEO_MIME_TYPE, ignoreCase = true) }
        }
        return hevcEncoders.firstOrNull {
            it.name.equals(ExportSpec.PREFERRED_VIDEO_ENCODER, ignoreCase = true)
        }?.name
            ?: hevcEncoders.firstOrNull {
                AndroidPlatformCompat.codecIsHardwareAccelerated(it) == true
            }?.name
            ?: hevcEncoders.firstOrNull()?.name
    }

    fun selectAudioEncoderName(): String? {
        val codecs = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        }.getOrDefault(emptyArray())
        val aacEncoders = codecs.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(ExportSpec.AUDIO_MIME_TYPE, ignoreCase = true) }
        }
        return aacEncoders.firstOrNull {
            it.name.equals(ExportSpec.PREFERRED_AUDIO_ENCODER, ignoreCase = true)
        }?.name
            ?: aacEncoders.firstOrNull {
                AndroidPlatformCompat.codecIsSoftwareOnly(it) == true
            }?.name
            ?: aacEncoders.firstOrNull()?.name
    }
}

sealed interface ExportState {
    data object Idle : ExportState

    data class Running(
        val progress: Float,
        val stage: String,
        val currentFrame: Int = 0,
        val totalFrames: Int = 0,
        val videoEncoderUsed: String = ExportSpec.PREFERRED_VIDEO_ENCODER,
        val audioEncoderUsed: String = ExportSpec.PREFERRED_AUDIO_ENCODER,
        val elapsedSeconds: Long = 0L,
        val totalDurationSeconds: Long = 0L,
        val isPaused: Boolean = false
    ) : ExportState

    data class Success(
        val uri: Uri?,
        val displayName: String,
        val widthPx: Int,
        val heightPx: Int,
        val fps: Int,
        val fileSizeBytes: Long,
        val videoEncoderUsed: String,
        val audioEncoderUsed: String,
        val mimeType: String = ExportSpec.OUTPUT_MIME_TYPE
    ) : ExportState

    data class Error(
        val message: String
    ) : ExportState
}
