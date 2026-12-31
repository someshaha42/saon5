package com.example.features.caption

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

/**
 * Manages manual import, streaming SHA-256 integrity validation, GGML compatibility checks,
 * persistent private app storage, and safe atomic replacement for `ggml-small.bin`.
 *
 * The model is never downloaded or bundled in the APK.
 */
class WhisperModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val modelDir: File
        get() = File(context.filesDir, WhisperModelSpec.MODEL_DIR_NAME).apply { mkdirs() }

    val modelFile: File
        get() = File(modelDir, WhisperModelSpec.MODEL_FILE_NAME)

    private val metadataFile: File
        get() = File(modelDir, WhisperModelSpec.MODEL_META_FILE_NAME)

    private val tempImportFile: File
        get() = File(modelDir, WhisperModelSpec.TEMP_IMPORT_FILE_NAME)

    fun loadPersistedState(): CaptionModelState {
        // Clean up any leftover partial import from an interrupted previous session
        if (tempImportFile.exists()) {
            tempImportFile.delete()
        }

        val file = modelFile
        if (!file.exists()) {
            return CaptionModelState.Missing
        }

        val size = file.length()
        if (size < WhisperModelSpec.MIN_VALID_MODEL_BYTES || size > WhisperModelSpec.MAX_VALID_MODEL_BYTES) {
            return CaptionModelState.Error(
                message = "Stored model file appears incomplete or incompatible.",
                details = "Found ${formatSizeMb(size)} instead of ~488 MB (${WhisperModelSpec.MODEL_FILE_NAME}). Please re-import."
            )
        }

        if (!hasValidGgmlMagic(file)) {
            return CaptionModelState.Error(
                message = "Stored model file is corrupted.",
                details = "Invalid GGML binary header. Please replace it with the official ggml-small.bin file."
            )
        }

        val meta = readMetadata()
        if (meta != null && meta.sizeBytes == size && meta.sha256.equals(WhisperModelSpec.EXPECTED_MODEL_SHA256, ignoreCase = true)) {
            return CaptionModelState.Ready(
                fileName = meta.fileName,
                filePath = file.absolutePath,
                sizeBytes = size,
                sha256 = meta.sha256,
                importedAtMillis = meta.importedAtMillis
            )
        }

        // Metadata missing or mismatched: verify SHA-256 directly on disk once
        return try {
            val actualHash = computeSha256(file)
            if (!actualHash.equals(WhisperModelSpec.EXPECTED_MODEL_SHA256, ignoreCase = true)) {
                CaptionModelState.Error(
                    message = "Stored model checksum mismatch.",
                    details = "Expected official multilingual Whisper Small SHA-256. Please replace the model file."
                )
            } else {
                val refreshed = ImportedModelMetadata(
                    fileName = WhisperModelSpec.MODEL_FILE_NAME,
                    sizeBytes = size,
                    sha256 = actualHash,
                    importedAtMillis = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                    isMultilingualVerified = true
                )
                writeMetadata(refreshed)
                CaptionModelState.Ready(
                    fileName = refreshed.fileName,
                    filePath = file.absolutePath,
                    sizeBytes = refreshed.sizeBytes,
                    sha256 = refreshed.sha256,
                    importedAtMillis = refreshed.importedAtMillis
                )
            }
        } catch (t: Throwable) {
            CaptionModelState.Error(
                message = "Unable to verify stored model.",
                details = t.message
            )
        }
    }

    /**
     * Streams a user-selected file into private persistent storage while computing SHA-256,
     * validates GGML magic bytes, exact SHA-256, and native multilingual compatibility, and
     * only atomically replaces the active model once every check succeeds.
     */
    fun importModel(
        sourceUri: Uri,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): CaptionModelState {
        val resolver = context.contentResolver
        val (displayName, reportedSize) = queryDisplayNameAndSize(sourceUri)

        // Pre-flight size check when the provider supplies an exact file size
        if (reportedSize > 0L && (reportedSize < WhisperModelSpec.MIN_VALID_MODEL_BYTES || reportedSize > WhisperModelSpec.MAX_VALID_MODEL_BYTES)) {
            return CaptionModelState.Error(
                message = "Incompatible model file selected.",
                details = "\"$displayName\" is ${formatSizeMb(reportedSize)}. Expected official multilingual ${WhisperModelSpec.MODEL_FILE_NAME} (~488 MB)."
            )
        }

        // Check available device storage (need ~520 MB headroom for safe atomic replacement)
        val requiredFreeBytes = WhisperModelSpec.EXPECTED_MODEL_BYTES + 40L * 1024L * 1024L
        if (modelDir.usableSpace in 1 until requiredFreeBytes) {
            return CaptionModelState.Error(
                message = "Not enough storage space to import model.",
                details = "Need at least ${formatSizeMb(requiredFreeBytes)} free in app storage (available: ${formatSizeMb(modelDir.usableSpace)})."
            )
        }

        val temp = tempImportFile
        if (temp.exists()) temp.delete()

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024) // 1 MB streaming buffer
        var bytesCopied = 0L
        val expectedBytes = if (reportedSize > 0L) reportedSize else WhisperModelSpec.EXPECTED_MODEL_BYTES
        var lastPct = -1

        try {
            onProgress(1, "Copying ${displayName}…")
            resolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(temp).use { output ->
                    while (true) {
                        if (isCancelled()) {
                            temp.delete()
                            return CaptionModelState.Error("Model import cancelled.")
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        bytesCopied += read

                        if (bytesCopied > WhisperModelSpec.MAX_VALID_MODEL_BYTES) {
                            output.flush()
                            temp.delete()
                            return CaptionModelState.Error(
                                message = "Selected file is too large for Whisper Small.",
                                details = "Expected official ${WhisperModelSpec.MODEL_FILE_NAME} (~488 MB)."
                            )
                        }

                        val pct = ((bytesCopied * 85L) / expectedBytes.coerceAtLeast(1L)).toInt().coerceIn(1, 85)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct, "Copying & hashing… ${formatSizeMb(bytesCopied)}")
                        }
                    }
                    output.fd.sync()
                }
            } ?: return CaptionModelState.Error(
                message = "Unable to open selected file.",
                details = "Please pick the downloaded ${WhisperModelSpec.MODEL_FILE_NAME} file again."
            )

            if (bytesCopied < WhisperModelSpec.MIN_VALID_MODEL_BYTES) {
                temp.delete()
                return CaptionModelState.Error(
                    message = "Selected model file is too small or incomplete.",
                    details = "Copied ${formatSizeMb(bytesCopied)}. Official ${WhisperModelSpec.MODEL_FILE_NAME} is ~488 MB."
                )
            }

            onProgress(88, "Checking GGML binary format…")
            if (!hasValidGgmlMagic(temp)) {
                temp.delete()
                return CaptionModelState.Error(
                    message = "Invalid GGML model file.",
                    details = "\"$displayName\" does not have a valid GGML header."
                )
            }

            onProgress(92, "Verifying SHA-256 integrity…")
            val sha256Hex = digest.digest().toHexString()
            if (!sha256Hex.equals(WhisperModelSpec.EXPECTED_MODEL_SHA256, ignoreCase = true)) {
                temp.delete()
                return CaptionModelState.Error(
                    message = "Model integrity check (SHA-256) failed.",
                    details = "File does not match official multilingual ${WhisperModelSpec.MODEL_FILE_NAME}.\nExpected: ${WhisperModelSpec.EXPECTED_MODEL_SHA256.take(16)}…\nGot: ${sha256Hex.take(16)}…"
                )
            }

            if (WhisperNativeBridge.isLibraryLoaded) {
                onProgress(95, "Verifying multilingual Whisper compatibility…")
                val ctxPtr = WhisperNativeBridge.nativeInitContext(temp.absolutePath)
                if (ctxPtr == -1L) {
                    temp.delete()
                    return CaptionModelState.Error(
                        message = "Model is not multilingual.",
                        details = "Only the official multilingual Whisper Small model (ggml-small.bin) is supported."
                    )
                }
                if (ctxPtr <= 0L) {
                    temp.delete()
                    return CaptionModelState.Error(
                        message = "Whisper engine could not load the model.",
                        details = "The file may be corrupted or incompatible with this device."
                    )
                }
                WhisperNativeBridge.nativeFreeContext(ctxPtr)
            }

            onProgress(98, "Saving model to offline storage…")
            val target = modelFile
            if (target.exists() && !target.delete()) {
                // On rare filesystem glitches fall back to renameTo overwrite
            }
            if (!temp.renameTo(target)) {
                // Cross-filesystem or rename fallback
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }

            val meta = ImportedModelMetadata(
                fileName = WhisperModelSpec.MODEL_FILE_NAME,
                sizeBytes = bytesCopied,
                sha256 = sha256Hex,
                importedAtMillis = System.currentTimeMillis(),
                isMultilingualVerified = true
            )
            writeMetadata(meta)
            onProgress(100, "Model ready")

            return CaptionModelState.Ready(
                fileName = meta.fileName,
                filePath = target.absolutePath,
                sizeBytes = meta.sizeBytes,
                sha256 = meta.sha256,
                importedAtMillis = meta.importedAtMillis
            )
        } catch (t: IOException) {
            temp.delete()
            return CaptionModelState.Error(
                message = "Failed to import model file.",
                details = t.message ?: "I/O error while reading or saving the file."
            )
        } catch (t: SecurityException) {
            temp.delete()
            return CaptionModelState.Error(
                message = "Permission denied while reading model file.",
                details = t.message
            )
        } catch (t: OutOfMemoryError) {
            temp.delete()
            return CaptionModelState.Error(
                message = "Insufficient memory to validate the model.",
                details = "Close background apps and try importing again."
            )
        }
    }

    fun removeModel() {
        tempImportFile.delete()
        modelFile.delete()
        metadataFile.delete()
    }

    fun hasValidGgmlMagic(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        val header = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(header) != 4) return false
        }
        val magic = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
        return magic == WhisperModelSpec.GGML_MAGIC_LE
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1024 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    private fun readMetadata(): ImportedModelMetadata? = runCatching {
        if (!metadataFile.exists()) return null
        json.decodeFromString<ImportedModelMetadata>(metadataFile.readText())
    }.getOrNull()

    private fun writeMetadata(meta: ImportedModelMetadata) {
        runCatching {
            metadataFile.writeText(json.encodeToString(meta))
        }
    }

    fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = WhisperModelSpec.MODEL_FILE_NAME
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        return name to size
    }

    private fun ByteArray.toHexString(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    companion object {
        fun formatSizeMb(bytes: Long): String {
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 100.0) {
                String.format(Locale.US, "%.0f MB", mb)
            } else {
                String.format(Locale.US, "%.1f MB", mb)
            }
        }
    }
}
