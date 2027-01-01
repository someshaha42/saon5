package com.example.features.eraser

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.features.remover.OnnxGraphInspector
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * Manages offline import, structural ONNX inspection, and persistent private storage
 * for the user-supplied `lama_fp32.onnx` model.
 *
 * The model is never bundled in source code and no SHA-256 or filename restrictions
 * are applied — files are validated strictly by streaming ONNX graph inspection.
 */
class EraserModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    val modelDir: File
        get() = File(context.filesDir, EraserSpec.MODEL_DIR_NAME).apply { mkdirs() }

    private val storedModelFile: File
        get() = File(modelDir, EraserSpec.MODEL_FILE_NAME)

    private val metaFile: File
        get() = File(modelDir, EraserSpec.MODEL_META_FILE_NAME)

    val resultsDir: File
        get() = File(context.filesDir, EraserSpec.RESULTS_DIR_NAME).apply { mkdirs() }

    private val resultsMetaFile: File
        get() = File(resultsDir, EraserSpec.RESULTS_META_FILE_NAME)

    fun loadModelInfo(): EraserModelInfo {
        val file = storedModelFile
        if (!file.exists() || file.length() <= 0L) {
            return EraserModelInfo(isReady = false)
        }
        val persisted = runCatching {
            if (!metaFile.exists()) return@runCatching null
            json.decodeFromString<EraserModelInfo>(metaFile.readText(Charsets.UTF_8))
        }.getOrNull()

        return if (persisted != null) {
            persisted.copy(
                isReady = true,
                storedFilePath = file.absolutePath,
                sizeBytes = file.length()
            )
        } else {
            EraserModelInfo(
                isReady = true,
                originalFileName = EraserSpec.MODEL_FILE_NAME,
                storedFilePath = file.absolutePath,
                sizeBytes = file.length(),
                importedAtMillis = file.lastModified()
            )
        }
    }

    fun getModelFile(): File? {
        val f = storedModelFile
        return if (f.exists() && f.length() > 0L) f else null
    }

    fun createOutputPngFile(id: String): File = File(resultsDir, "eraser_$id.png")

    fun loadResults(): List<EraserResultItem> {
        val list = runCatching {
            if (!resultsMetaFile.exists()) return@runCatching emptyList()
            json.decodeFromString<List<EraserResultItem>>(resultsMetaFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
        return list.filter { File(it.outputPngPath).let { f -> f.exists() && f.length() > 0L } }
    }

    fun saveResults(results: List<EraserResultItem>) {
        runCatching {
            val tmp = File(resultsDir, "${EraserSpec.RESULTS_META_FILE_NAME}.tmp")
            tmp.writeText(json.encodeToString(results), Charsets.UTF_8)
            if (resultsMetaFile.exists()) resultsMetaFile.delete()
            if (!tmp.renameTo(resultsMetaFile)) {
                tmp.copyTo(resultsMetaFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    /**
     * Streams the user-selected LaMa ONNX file into private app storage, verifies it
     * structurally as a 2-input (image + mask) inpainting ONNX graph using
     * [OnnxGraphInspector], and commits it atomically.
     */
    fun importModelFromUri(
        sourceUri: Uri,
        onProgress: (Int, String) -> Unit
    ): EraserModelInfo {
        val (displayName, reportedSize) = queryDisplayNameAndSize(sourceUri)
        if (reportedSize > 0L && modelDir.usableSpace in 1 until (reportedSize + 16L * 1024L * 1024L)) {
            throw IOException(
                "Not enough storage space to import model (need ${formatSize(reportedSize + 16L * 1024L * 1024L)} free)."
            )
        }

        val tempFile = File(modelDir, "${EraserSpec.MODEL_FILE_NAME}.importing")
        if (tempFile.exists()) tempFile.delete()

        val buffer = ByteArray(1024 * 1024) // 1 MB streaming buffer
        var bytesCopied = 0L
        var lastPct = -1

        try {
            onProgress(2, "Copying $displayName…")
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        bytesCopied += read
                        if (reportedSize > 0L) {
                            val pct = ((bytesCopied * 80L) / reportedSize).toInt().coerceIn(2, 80)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, "Copying $displayName (${formatSize(bytesCopied)})…")
                            }
                        }
                    }
                }
            } ?: throw IOException("Could not open selected model file.")

            if (bytesCopied <= 0L) {
                throw IOException("Selected model file is empty.")
            }

            onProgress(86, "Inspecting ONNX graph structure…")
            val summary = OnnxGraphInspector.inspect(tempFile)
                ?: throw IOException("Selected file is not a valid ONNX model graph.")

            val inputs = summary.runtimeInputs
            val outputs = summary.outputs
            val hasImageAndMask = inputs.size >= 2 &&
                inputs.any { it.rank == 4 && (it.channels == 3L || it.channels == null) } &&
                inputs.any { it.rank == 4 && (it.channels == 1L || it.name.lowercase(Locale.US).contains("mask")) }

            if (!hasImageAndMask || outputs.isEmpty()) {
                throw IOException(
                    "ONNX graph does not match LaMa inpainting interface (expected RGB image + 1-channel mask inputs). Found: ${summary.shortSignature()}"
                )
            }

            onProgress(95, "Finalizing offline model…")
            val dest = storedModelFile
            if (dest.exists()) dest.delete()
            if (!tempFile.renameTo(dest)) {
                tempFile.copyTo(dest, overwrite = true)
                tempFile.delete()
            }

            val info = EraserModelInfo(
                isReady = true,
                originalFileName = displayName,
                storedFilePath = dest.absolutePath,
                sizeBytes = dest.length(),
                tensorSignature = summary.shortSignature(),
                importedAtMillis = System.currentTimeMillis()
            )
            persistMeta(info)
            onProgress(100, "Model ready (${formatSize(dest.length())})")
            return info
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun persistMeta(info: EraserModelInfo) {
        val tmp = File(modelDir, "${EraserSpec.MODEL_META_FILE_NAME}.tmp")
        tmp.writeText(json.encodeToString(info), Charsets.UTF_8)
        if (metaFile.exists()) metaFile.delete()
        if (!tmp.renameTo(metaFile)) {
            tmp.copyTo(metaFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = EraserSpec.MODEL_FILE_NAME
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        return name to size
    }

    companion object {
        fun formatSize(bytes: Long): String {
            if (bytes <= 0L) return "0 KB"
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb)
            else "${(bytes / 1024.0).toInt().coerceAtLeast(1)} KB"
        }
    }
}
