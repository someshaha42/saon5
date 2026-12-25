package com.example.core.platform

import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.os.Build

/**
 * Single centralized Android OS compatibility layer for S5 Editor.
 *
 * When a new Android version is released, update SDK targets in `gradle/libs.versions.toml`
 * and adjust OS-specific guards in THIS file only—no need to hunt across feature modules.
 */
object AndroidPlatformCompat {

    /** API 26+ (Android 8.0): Hardware Bitmap & Hardware Canvas support. */
    val supportsHardwareBitmaps: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    /** API 27+ (Android 8.1): MediaMetadataRetriever.getScaledFrameAtTime(). */
    val supportsScaledFrameRetrieval: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1

    /** API 28+ (Android 9.0): Reliable MediaExtractor.sampleSize probe. */
    val supportsMediaExtractorSampleSize: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    /** API 29+ (Android 10): Scoped storage MediaStore IS_PENDING / RELATIVE_PATH. */
    val supportsScopedMediaStore: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** API 29+ (Android 10): MediaCodecInfo hardware/software flags. */
    val supportsCodecHardwareFlags: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** API 30+ (Android 11): MediaStore QUERY_ARG_MATCH_TRASHED & IS_TRASHED. */
    val supportsMediaStoreTrashQuery: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** API 33+ (Android 13): AGSL RuntimeShader / RenderEffect shader support. */
    val supportsRuntimeShader: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    /**
     * Returns true when [bitmap] uses a hardware-backed configuration that cannot
     * be read directly on CPU or uploaded as an OpenGL texture without copying.
     */
    fun isHardwareBitmap(bitmap: Bitmap): Boolean {
        return supportsHardwareBitmaps && bitmap.config == Bitmap.Config.HARDWARE
    }

    /**
     * Returns a CPU-readable bitmap copy if [bitmap] is hardware-backed,
     * otherwise returns [bitmap] directly with zero allocation.
     */
    fun ensureSoftwareBitmap(bitmap: Bitmap): Bitmap {
        return if (isHardwareBitmap(bitmap)) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
    }

    /**
     * Safely checks whether [MediaExtractor] has a non-empty sample on the active track.
     */
    fun hasValidSampleSize(extractor: MediaExtractor): Boolean {
        return !supportsMediaExtractorSampleSize || extractor.sampleSize > 0L
    }

    /**
     * Returns `info.isSoftwareOnly` on API 29+ or `null` on older versions.
     */
    fun codecIsSoftwareOnly(info: MediaCodecInfo): Boolean? {
        return if (supportsCodecHardwareFlags) info.isSoftwareOnly else null
    }

    /**
     * Returns `info.isHardwareAccelerated` on API 29+ or `null` on older versions.
     */
    fun codecIsHardwareAccelerated(info: MediaCodecInfo): Boolean? {
        return if (supportsCodecHardwareFlags) info.isHardwareAccelerated else null
    }

    /**
     * Fetches a scaled video frame when supported (API 27+), falling back to a full frame.
     */
    fun getScaledFrameAtZero(
        retriever: MediaMetadataRetriever,
        maxWidth: Int,
        maxHeight: Int
    ): Bitmap? {
        return if (supportsScaledFrameRetrieval) {
            retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxWidth,
                maxHeight
            )
        } else {
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
    }
}
