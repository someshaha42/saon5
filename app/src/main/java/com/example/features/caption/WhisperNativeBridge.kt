package com.example.features.caption

import android.util.Log

interface WhisperProgressListener {
    fun onProgress(progress: Int, stage: String)
}

/**
 * JNI bridge to the locally compiled official whisper.cpp + static GGML CPU engine (`libwhisper_jni.so`).
 * All inference runs completely offline on device with zero cloud or network dependencies.
 */
object WhisperNativeBridge {
    private const val TAG = "WhisperNativeBridge"

    val isLibraryLoaded: Boolean
    val loadError: String?

    init {
        var loaded = false
        var err: String? = null
        try {
            System.loadLibrary("whisper_jni")
            loaded = true
        } catch (t: UnsatisfiedLinkError) {
            err = t.message ?: "Unable to load native whisper_jni library."
            Log.e(TAG, "Failed to load libwhisper_jni.so", t)
        } catch (t: SecurityException) {
            err = t.message ?: "Security error loading native whisper_jni library."
            Log.e(TAG, "Security error loading libwhisper_jni.so", t)
        }
        isLibraryLoaded = loaded
        loadError = err
    }

    external fun nativeSetLoggingEnabled(enabled: Boolean)

    /**
     * Loads a Whisper GGML model from local storage.
     * Returns >= 1 handle ID on success, 0 on load failure (inspect [nativeGetLastError]),
     * or -1 if the model loaded but is NOT multilingual.
     */
    external fun nativeInitContext(modelPath: String): Long

    external fun nativeGetLastError(): String

    external fun nativeFreeContext(handle: Long)

    external fun nativeIsMultilingual(handle: Long): Boolean

    external fun nativeGetSystemInfo(): String

    external fun nativeRequestCancel()

    external fun nativeClearCancel()

    /**
     * Detects spoken language automatically and transcribes speech verbatim in the
     * detected language with no translation. Returns a JSON payload string containing
     * status, detected language metadata, and timestamped segments.
     */
    external fun nativeProcessAudio(
        ctxPtr: Long,
        samples: FloatArray,
        numThreads: Int,
        callback: WhisperProgressListener
    ): String
}
