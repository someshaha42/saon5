package com.example.features.caption

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * Manages manual import, persistent private storage, and atomic replacement of the
 * user-selected Whisper model file (`ggml-small.bin`).
 *
 * No SHA-256 verification or blocking import-time model loading is performed —
 * the file is copied directly into persistent offline storage and loaded when generating captions.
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
        if (tempImportFile.exists()) {
            tempImportFile.delete()
        }

        val file = modelFile
        if (!file.exists() || file.length() <= 0L) {
            return CaptionModelState.Missing
        }

        val size = file.length()
        val meta = readMetadata()
        val displayName = meta?.fileName?.takeIf { it.isNotBlank() } ?: WhisperModelSpec.MODEL_FILE_NAME
        val importedAt = meta?.importedAtMillis ?: file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()

        return CaptionModelState.Ready(
            fileName = displayName,
            filePath = file.absolutePath,
            sizeBytes = size,
            importedAtMillis = importedAt
        )
    }

    /**
     * Copies the user-selected model file directly into private persistent app storage.
     * Replaces any existing model atomically after copying finishes cleanly.
     */
    fun importModel(
        sourceUri: Uri,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): CaptionModelState {
        val resolver = context.contentResolver
        val (displayName, reportedSize) = queryDisplayNameAndSize(sourceUri)

        if (reportedSize > 0L && modelDir.usableSpace in 1 until (reportedSize + 16L * 1024L * 1024L)) {
            return CaptionModelState.Error(
                message = "Not enough storage space to import model.",
                details = "Need ${formatSizeMb(reportedSize + 16L * 1024L * 1024L)} free (available: ${formatSizeMb(modelDir.usableSpace)})."
            )
        }

        val temp = tempImportFile
        if (temp.exists()) temp.delete()

        val buffer = ByteArray(1024 * 1024) // 1 MB buffer for fast import
        var bytesCopied = 0L
        var lastPct = -1

        try {
            onProgress(1, "Importing $displayName…")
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
                        bytesCopied += read

                        if (reportedSize > 0L) {
                            val pct = ((bytesCopied * 96L) / reportedSize).toInt().coerceIn(1, 96)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, "Copying… ${formatSizeMb(bytesCopied)}")
                            }
                        } else {
                            onProgress(50, "Copying… ${formatSizeMb(bytesCopied)}")
                        }
                    }
                    output.fd.sync()
                }
            } ?: return CaptionModelState.Error(
                message = "Unable to open selected file.",
                details = "Please pick the model file again."
            )

            if (bytesCopied <= 0L) {
                temp.delete()
                return CaptionModelState.Error(
                    message = "Selected file is empty.",
                    details = "Please choose your downloaded ggml-small.bin model file."
                )
            }

            onProgress(98, "Saving model offline…")
            val target = modelFile
            if (target.exists()) {
                target.delete()
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }

            val meta = ImportedModelMetadata(
                fileName = displayName.ifBlank { WhisperModelSpec.MODEL_FILE_NAME },
                sizeBytes = bytesCopied,
                importedAtMillis = System.currentTimeMillis()
            )
            writeMetadata(meta)
            onProgress(100, "Model ready")

            return CaptionModelState.Ready(
                fileName = meta.fileName,
                filePath = target.absolutePath,
                sizeBytes = meta.sizeBytes,
                importedAtMillis = meta.importedAtMillis
            )
        } catch (t: IOException) {
            temp.delete()
            return CaptionModelState.Error(
                message = "Failed to copy model file.",
                details = t.message ?: "I/O error while saving the file."
            )
        } catch (t: SecurityException) {
            temp.delete()
            return CaptionModelState.Error(
                message = "Permission denied while reading model file.",
                details = t.message
            )
        }
    }

    fun removeModel() {
        tempImportFile.delete()
        modelFile.delete()
        metadataFile.delete()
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
