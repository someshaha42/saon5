package com.example.features.upscale

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.features.remover.OnnxGraphInspector
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Manages offline import from the user's File Manager, structural ONNX inspection,
 * and persistent private storage for `realesrgan_x4plus.onnx`.
 *
 * Never bundles the model in source code, enforces no SHA-256 or strict filename checks,
 * and accepts either a direct `.onnx` file or a `.zip` archive containing it.
 */
class UpscaleModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    val modelDir: File
        get() = File(context.filesDir, UpscaleSpec.MODEL_DIR_NAME).apply { mkdirs() }

    private val storedModelFile: File
        get() = File(modelDir, UpscaleSpec.MODEL_FILE_NAME)

    private val builtInOnnxFile: File
        get() = File(modelDir, UpscaleSpec.BUILTIN_ONNX_NAME)

    private val builtInDataFile: File
        get() = File(modelDir, UpscaleSpec.BUILTIN_DATA_NAME)

    private val metaFile: File
        get() = File(modelDir, UpscaleSpec.MODEL_META_FILE_NAME)

    val resultsDir: File
        get() = File(context.filesDir, UpscaleSpec.RESULTS_DIR_NAME).apply { mkdirs() }

    private val resultsMetaFile: File
        get() = File(resultsDir, UpscaleSpec.RESULTS_META_FILE_NAME)

    /**
     * Extracts the bundled Real-ESRGAN General x4v3 graph (`real_esrgan_general_x4v3.onnx`),
     * external weights sidecar (`real_esrgan_general_x4v3.data`), and `metadata.json`
     * into `filesDir/upscale_realesrgan/` so ONNX Runtime can load them side-by-side offline.
     */
    fun ensureBuiltInModelExtracted(): File? {
        return runCatching {
            val names = listOf(
                UpscaleSpec.BUILTIN_ONNX_NAME,
                UpscaleSpec.BUILTIN_DATA_NAME,
                UpscaleSpec.BUILTIN_META_NAME
            )
            names.forEach { name ->
                val assetPath = "${UpscaleSpec.BUILTIN_ASSET_DIR}/$name"
                val dest = File(modelDir, name)
                val expectedSize = runCatching {
                    context.assets.openFd(assetPath).use { it.length }
                }.getOrDefault(-1L)
                val needsCopy = !dest.exists() || dest.length() == 0L ||
                    (expectedSize > 0L && dest.length() != expectedSize)
                if (needsCopy) {
                    val tmp = File(modelDir, "$name.tmp")
                    if (tmp.exists()) tmp.delete()
                    context.assets.open(assetPath).use { input ->
                        FileOutputStream(tmp).use { output ->
                            input.copyTo(output, bufferSize = 256 * 1024)
                        }
                    }
                    if (dest.exists()) dest.delete()
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                }
            }
            if (builtInOnnxFile.exists() && builtInOnnxFile.length() > 0L &&
                builtInDataFile.exists() && builtInDataFile.length() > 0L
            ) {
                builtInOnnxFile
            } else {
                null
            }
        }.getOrNull()
    }

    fun loadModelInfo(): UpscaleModelInfo {
        val file = storedModelFile
        if (file.exists() && file.length() > 0L) {
            val persisted = runCatching {
                if (!metaFile.exists()) return@runCatching null
                json.decodeFromString<UpscaleModelInfo>(metaFile.readText(Charsets.UTF_8))
            }.getOrNull()

            return if (persisted != null) {
                persisted.copy(
                    isReady = true,
                    isBuiltIn = false,
                    storedFilePath = file.absolutePath,
                    sizeBytes = file.length()
                )
            } else {
                UpscaleModelInfo(
                    isReady = true,
                    isBuiltIn = false,
                    originalFileName = UpscaleSpec.MODEL_FILE_NAME,
                    storedFilePath = file.absolutePath,
                    sizeBytes = file.length(),
                    importedAtMillis = file.lastModified()
                )
            }
        }

        val builtIn = ensureBuiltInModelExtracted() ?: return UpscaleModelInfo(isReady = false)
        val totalBytes = builtIn.length() + builtInDataFile.length()
        return UpscaleModelInfo(
            isReady = true,
            isBuiltIn = true,
            originalFileName = UpscaleSpec.BUILTIN_DISPLAY_NAME,
            storedFilePath = builtIn.absolutePath,
            sizeBytes = totalBytes,
            tensorSignature = UpscaleSpec.BUILTIN_TENSOR_SIGNATURE,
            importedAtMillis = builtIn.lastModified()
        )
    }

    fun getModelFile(): File? {
        val f = storedModelFile
        if (f.exists() && f.length() > 0L) return f
        return ensureBuiltInModelExtracted()
    }

    fun createOutputPngFile(id: String): File = File(resultsDir, "upscale_$id.png")

    fun loadResults(): List<UpscaleResultItem> {
        val list = runCatching {
            if (!resultsMetaFile.exists()) return@runCatching emptyList()
            json.decodeFromString<List<UpscaleResultItem>>(resultsMetaFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
        return list.filter { File(it.outputPngPath).let { f -> f.exists() && f.length() > 0L } }
    }

    fun saveResults(results: List<UpscaleResultItem>) {
        runCatching {
            val tmp = File(resultsDir, "${UpscaleSpec.RESULTS_META_FILE_NAME}.tmp")
            tmp.writeText(json.encodeToString(results), Charsets.UTF_8)
            if (resultsMetaFile.exists()) resultsMetaFile.delete()
            if (!tmp.renameTo(resultsMetaFile)) {
                tmp.copyTo(resultsMetaFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun importModelFromUri(
        sourceUri: Uri,
        onProgress: (Int, String) -> Unit
    ): UpscaleModelInfo {
        val (displayName, reportedSize) = queryDisplayNameAndSize(sourceUri)
        if (reportedSize > 0L && modelDir.usableSpace in 1 until (reportedSize + 16L * 1024L * 1024L)) {
            throw IOException(
                "Not enough storage space to import model (need ${formatSize(reportedSize + 16L * 1024L * 1024L)} free)."
            )
        }

        val workDir = File(context.cacheDir, "upscale_import_${UUID.randomUUID()}").apply { mkdirs() }
        val copiedFile = File(workDir, "incoming_model")

        try {
            onProgress(3, "Copying $displayName…")
            copyUriToFile(sourceUri, copiedFile, reportedSize) { copied ->
                if (reportedSize > 0L) {
                    val pct = (3 + (copied * 72L / reportedSize)).toInt().coerceIn(3, 75)
                    onProgress(pct, "Copying $displayName (${formatSize(copied)})…")
                }
            }

            if (copiedFile.length() < 1024L) {
                throw IOException("Selected file is empty or too small to be a Real-ESRGAN ONNX model.")
            }

            val isZip = hasZipMagic(copiedFile) || displayName.lowercase(Locale.US).endsWith(".zip")
            var resolvedCandidate: File? = null
            var resolvedName = displayName
            var resolvedSummary: OnnxGraphInspector.OnnxGraphSummary? = null

            if (isZip) {
                onProgress(78, "Scanning ZIP archive…")
                val entries = extractZipSafely(copiedFile, File(workDir, "zip_out"))
                val sorted = entries.sortedWith(
                    compareByDescending<ExtractedEntry> {
                        val lower = it.entryName.lowercase(Locale.US)
                        lower.endsWith(".onnx") || lower.endsWith(".bin")
                    }.thenByDescending { it.file.length() }
                )
                for (entry in sorted) {
                    val summary = OnnxGraphInspector.inspect(entry.file)
                    if (summary != null && isUpscaleCompatible(summary, entry.entryName)) {
                        resolvedCandidate = entry.file
                        resolvedName = entry.entryName.substringAfterLast('/')
                        resolvedSummary = summary
                        break
                    }
                }
                if (resolvedCandidate == null) {
                    // Fallback: pick largest valid ONNX inside the ZIP
                    val fallback = sorted.firstOrNull { OnnxGraphInspector.inspect(it.file) != null }
                    if (fallback != null) {
                        resolvedCandidate = fallback.file
                        resolvedName = fallback.entryName.substringAfterLast('/')
                        resolvedSummary = OnnxGraphInspector.inspect(fallback.file)
                    }
                }
            } else {
                onProgress(82, "Inspecting ONNX graph structure…")
                val summary = OnnxGraphInspector.inspect(copiedFile)
                    ?: throw IOException("Selected file is not a valid ONNX model graph.")
                if (!isUpscaleCompatible(summary, displayName)) {
                    throw IOException(
                        "ONNX graph does not match an RGB image upscaler interface. Found: ${summary.shortSignature()}"
                    )
                }
                resolvedCandidate = copiedFile
                resolvedName = displayName
                resolvedSummary = summary
            }

            val finalSource = resolvedCandidate
                ?: throw IOException("No compatible Real-ESRGAN ONNX model found in the selected file.")
            val summary = resolvedSummary
                ?: throw IOException("Unable to read ONNX model metadata.")

            onProgress(92, "Installing offline model…")
            val dest = storedModelFile
            val tmpDest = File(modelDir, "${UpscaleSpec.MODEL_FILE_NAME}.tmp")
            if (tmpDest.exists()) tmpDest.delete()
            finalSource.inputStream().use { input ->
                FileOutputStream(tmpDest).use { output ->
                    input.copyTo(output, bufferSize = 512 * 1024)
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmpDest.renameTo(dest)) {
                tmpDest.copyTo(dest, overwrite = true)
                tmpDest.delete()
            }

            val info = UpscaleModelInfo(
                isReady = true,
                originalFileName = resolvedName,
                storedFilePath = dest.absolutePath,
                sizeBytes = dest.length(),
                tensorSignature = summary.shortSignature(),
                importedAtMillis = System.currentTimeMillis()
            )
            persistMeta(info)
            onProgress(100, "Model ready (${formatSize(dest.length())})")
            return info
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun isUpscaleCompatible(
        summary: OnnxGraphInspector.OnnxGraphSummary,
        nameHint: String
    ): Boolean {
        val ins = summary.runtimeInputs
        val outs = summary.outputs
        if (ins.isEmpty() || outs.isEmpty()) return false

        val hasRgb4dInput = ins.any { it.rank == 4 && (it.channels == 3L || it.channels == null) }
        val hasRgb4dOutput = outs.any { it.rank == 4 && (it.channels == 3L || it.channels == null) }
        if (hasRgb4dInput && hasRgb4dOutput) return true

        val lower = (nameHint + " " + summary.graphName + " " + summary.docString).lowercase(Locale.US)
        return lower.contains("esrgan") || lower.contains("upscal") || lower.contains("x4") ||
            lower.contains("super") || lower.contains("rrdb")
    }

    private fun copyUriToFile(
        uri: Uri,
        dest: File,
        reportedSize: Long,
        onCopied: (Long) -> Unit
    ) {
        val buffer = ByteArray(1024 * 1024)
        var bytesCopied = 0L
        var lastReport = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    bytesCopied += read
                    if (reportedSize > 0L && bytesCopied - lastReport >= 1024L * 1024L) {
                        lastReport = bytesCopied
                        onCopied(bytesCopied)
                    }
                }
            }
        } ?: throw IOException("Could not open selected model file.")
    }

    private fun hasZipMagic(file: File): Boolean {
        return runCatching {
            file.inputStream().use { ins ->
                val header = ByteArray(4)
                val n = ins.read(header)
                n >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
            }
        }.getOrDefault(false)
    }

    private data class ExtractedEntry(val entryName: String, val file: File)

    private fun extractZipSafely(zipFile: File, destDir: File): List<ExtractedEntry> {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath + File.separator
        val extracted = mutableListOf<ExtractedEntry>()
        val buf = ByteArray(256 * 1024)

        ZipInputStream(BufferedInputStream(zipFile.inputStream(), 256 * 1024)).use { zis ->
            var idx = 0
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory &&
                    !name.contains("__MACOSX") &&
                    !name.substringAfterLast('/').startsWith(".")
                ) {
                    val safeName = "entry_${idx++}_${name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")}"
                    val outFile = File(destDir, safeName)
                    if (outFile.canonicalPath.startsWith(destCanonical)) {
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val read = zis.read(buf)
                                if (read <= 0) break
                                fos.write(buf, 0, read)
                            }
                        }
                        if (outFile.length() > 0L) {
                            extracted.add(ExtractedEntry(name, outFile))
                        }
                    }
                }
                zis.closeEntry()
            }
        }
        return extracted
    }

    private fun persistMeta(info: UpscaleModelInfo) {
        val tmp = File(modelDir, "${UpscaleSpec.MODEL_META_FILE_NAME}.tmp")
        tmp.writeText(json.encodeToString(info), Charsets.UTF_8)
        if (metaFile.exists()) metaFile.delete()
        if (!tmp.renameTo(metaFile)) {
            tmp.copyTo(metaFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = UpscaleSpec.MODEL_FILE_NAME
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
