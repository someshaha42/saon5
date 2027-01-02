package com.example.features.audio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.features.remover.OnnxGraphInspector
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Manages persistent offline storage and forgiving content-based importing for
 * all user-imported Audio models:
 * - Audio Separation (`htdemucs_fp16weights.onnx` or compatible HTDemucs ONNX graph)
 * - Noise Remover (`dpdfnet8_48khz_hr.onnx` or compatible DPDFNet ONNX graph)
 * - Speech Enhancement (`MossFormer2-SE-48K-ONNX` `model.onnx` or compatible 48 kHz ONNX graph)
 *
 * Accepts either a single ZIP archive (containing any/all models at any nesting depth)
 * OR individual `.onnx`/`.bin` model files picked one by one. Does NOT enforce SHA-256 hashes,
 * strict byte sizes, or exact filenames.
 */
class AudioToolModelManager(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val modelsDir = File(context.filesDir, AudioToolSpec.MODELS_DIR_NAME).apply { mkdirs() }
    private val resultsDir = File(context.filesDir, AudioToolSpec.RESULTS_DIR_NAME).apply { mkdirs() }
    private val manifestFile = File(modelsDir, AudioToolSpec.MANIFEST_FILE_NAME)
    private val resultsMetaFile = File(resultsDir, AudioToolSpec.RESULTS_META_FILE_NAME)

    private val storedSeparationFile = File(modelsDir, AudioToolSpec.SEPARATION_FILE_NAME)
    private val storedNoiseFile = File(modelsDir, AudioToolSpec.NOISE_REMOVER_FILE_NAME)
    private val storedMossformerFile = File(modelsDir, AudioToolSpec.MOSSFORMER_FILE_NAME)

    fun getResultsDir(): File = resultsDir

    fun getModelFile(role: AudioModelRole): File? {
        val target = when (role) {
            AudioModelRole.SEPARATION -> storedSeparationFile
            AudioModelRole.NOISE_REMOVER -> storedNoiseFile
            AudioModelRole.MOSSFORMER_SE -> storedMossformerFile
        }
        return if (target.exists() && target.length() > 1024L) target else null
    }

    fun loadManifest(): AudioToolManifest {
        val raw = runCatching {
            if (manifestFile.exists()) json.decodeFromString<AudioToolManifest>(manifestFile.readText())
            else AudioToolManifest()
        }.getOrElse { AudioToolManifest() }

        val sepValid = storedSeparationFile.exists() && storedSeparationFile.length() > 1024L
        val noiseValid = storedNoiseFile.exists() && storedNoiseFile.length() > 1024L
        val mossValid = storedMossformerFile.exists() && storedMossformerFile.length() > 1024L

        return raw.copy(
            separation = if (sepValid) raw.separation.copy(
                isReady = true,
                storedFilePath = storedSeparationFile.absolutePath,
                sizeBytes = storedSeparationFile.length()
            ) else AudioModelInfo(AudioModelRole.SEPARATION),
            noiseRemover = if (noiseValid) raw.noiseRemover.copy(
                isReady = true,
                storedFilePath = storedNoiseFile.absolutePath,
                sizeBytes = storedNoiseFile.length()
            ) else AudioModelInfo(AudioModelRole.NOISE_REMOVER),
            mossformerSe = if (mossValid) raw.mossformerSe.copy(
                isReady = true,
                storedFilePath = storedMossformerFile.absolutePath,
                sizeBytes = storedMossformerFile.length()
            ) else AudioModelInfo(AudioModelRole.MOSSFORMER_SE)
        )
    }

    fun saveManifest(manifest: AudioToolManifest) {
        runCatching {
            manifestFile.writeText(json.encodeToString(manifest))
        }
    }

    fun loadResults(): List<AudioOutputItem> {
        val items = runCatching {
            if (resultsMetaFile.exists()) json.decodeFromString<List<AudioOutputItem>>(resultsMetaFile.readText())
            else emptyList()
        }.getOrElse { emptyList() }
        return items.filter { File(it.wavFilePath).exists() }
    }

    fun saveResults(items: List<AudioOutputItem>) {
        runCatching {
            resultsMetaFile.writeText(json.encodeToString(items))
        }
    }

    data class ImportOutcome(
        val manifest: AudioToolManifest,
        val importedRoles: List<AudioModelRole>,
        val summaryMessage: String
    )

    /**
     * Imports either a ZIP archive or a single ONNX model file from [uri].
     */
    fun importFromUri(
        uri: Uri,
        onProgress: (percent: Int, stage: String) -> Unit
    ): ImportOutcome {
        val displayName = resolveDisplayName(uri) ?: "model_file"
        val tmpDir = File(context.cacheDir, "audio_import_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            onProgress(5, "Reading $displayName…")
            val copiedFile = File(tmpDir, "incoming_payload")
            copyUriToFile(uri, copiedFile) { readBytes, totalBytes ->
                if (totalBytes > 0L) {
                    val pct = (5 + (readBytes * 45L / totalBytes)).toInt().coerceIn(5, 50)
                    onProgress(pct, "Copying $displayName…")
                }
            }

            if (copiedFile.length() < 16L) {
                throw IllegalArgumentException("Selected file is empty or unreadable.")
            }

            val isZip = hasZipMagic(copiedFile) || displayName.lowercase(Locale.US).endsWith(".zip")
            var currentManifest = loadManifest()
            val importedRoles = mutableListOf<AudioModelRole>()

            if (isZip) {
                onProgress(55, "Scanning ZIP archive…")
                val extractedCandidates = extractZipSafely(copiedFile, File(tmpDir, "zip_out")) { entryName ->
                    onProgress(62, "Extracting ${entryName.substringAfterLast('/')}…")
                }
                if (extractedCandidates.isEmpty()) {
                    throw IllegalArgumentException("No files found inside the selected ZIP archive.")
                }

                // Prefer larger / ONNX-like candidates first so metadata files don't shadow models
                val sorted = extractedCandidates.sortedWith(
                    compareByDescending<ExtractedEntry> { isLikelyModelExtension(it.entryName) }
                        .thenByDescending { it.file.length() }
                )

                val total = sorted.size.coerceAtLeast(1)
                sorted.forEachIndexed { idx, entry ->
                    val pct = 65 + (idx * 30 / total)
                    onProgress(pct, "Inspecting ${entry.entryName.substringAfterLast('/')}…")
                    val match = classifyModelFile(entry.file, entry.entryName) ?: return@forEachIndexed
                    if (match.role !in importedRoles) {
                        val dest = installAtomically(entry.file, match.role)
                        val info = AudioModelInfo(
                            role = match.role,
                            isReady = true,
                            originalFileName = entry.entryName.substringAfterLast('/'),
                            storedFilePath = dest.absolutePath,
                            sizeBytes = dest.length(),
                            tensorSignature = match.signature,
                            importedAtMillis = System.currentTimeMillis()
                        )
                        currentManifest = when (match.role) {
                            AudioModelRole.SEPARATION -> currentManifest.copy(separation = info)
                            AudioModelRole.NOISE_REMOVER -> currentManifest.copy(noiseRemover = info)
                            AudioModelRole.MOSSFORMER_SE -> currentManifest.copy(mossformerSe = info)
                        }
                        importedRoles.add(match.role)
                    }
                }
            } else {
                onProgress(65, "Inspecting $displayName…")
                val match = classifyModelFile(copiedFile, displayName)
                    ?: throw IllegalArgumentException(
                        "Could not recognize this file as HTDemucs (Audio Separation), DPDFNet (Noise Remover), or MossFormer2-SE-48K."
                    )
                onProgress(85, "Installing ${roleDisplayName(match.role)}…")
                val dest = installAtomically(copiedFile, match.role)
                val info = AudioModelInfo(
                    role = match.role,
                    isReady = true,
                    originalFileName = displayName,
                    storedFilePath = dest.absolutePath,
                    sizeBytes = dest.length(),
                    tensorSignature = match.signature,
                    importedAtMillis = System.currentTimeMillis()
                )
                currentManifest = when (match.role) {
                    AudioModelRole.SEPARATION -> currentManifest.copy(separation = info)
                    AudioModelRole.NOISE_REMOVER -> currentManifest.copy(noiseRemover = info)
                    AudioModelRole.MOSSFORMER_SE -> currentManifest.copy(mossformerSe = info)
                }
                importedRoles.add(match.role)
            }

            if (importedRoles.isEmpty()) {
                throw IllegalArgumentException(
                    "No compatible HTDemucs, DPDFNet, or MossFormer2-SE-48K ONNX model found."
                )
            }

            saveManifest(currentManifest)
            onProgress(100, "Model import complete")
            val summary = "Imported: " + importedRoles.joinToString(" & ") { roleDisplayName(it) }
            return ImportOutcome(
                manifest = currentManifest,
                importedRoles = importedRoles,
                summaryMessage = summary
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private data class MatchResult(
        val role: AudioModelRole,
        val signature: String
    )

    /**
     * Forgiving classification: inspects the ONNX graph structure first (streaming, <2 MB RAM),
     * then combines tensor shape hints with loose name/metadata hints.
     * Never rejects a file based on hash, exact byte size, or exact filename.
     */
    private fun classifyModelFile(file: File, entryName: String): MatchResult? {
        if (!file.exists() || file.length() < 1024L) return null
        val lowerName = entryName.lowercase(Locale.US)
        if (lowerName.endsWith(".txt") || lowerName.endsWith(".md") || lowerName.endsWith(".json") ||
            lowerName.endsWith(".jpg") || lowerName.endsWith(".png")
        ) {
            return null
        }

        val summary = OnnxGraphInspector.inspect(file)
        if (summary != null) {
            val ins = summary.runtimeInputs
            val outs = summary.outputs
            val metaBlob = (
                summary.graphName + " " +
                    summary.docString + " " +
                    summary.producerName + " " +
                    summary.metadataProps.entries.joinToString(" ") { "${it.key}=${it.value}" } + " " +
                    ins.joinToString(" ") { it.name } + " " +
                    outs.joinToString(" ") { it.name } + " " +
                    lowerName
                ).lowercase(Locale.US)

            // 1. MossFormer2-SE-48K-ONNX matching (check before size fallback since model.onnx is ~94 MB)
            val hasMossformerName = metaBlob.contains("mossformer") || metaBlob.contains("clearvoice") ||
                metaBlob.contains("clearervoice") || metaBlob.contains("se_48k") || metaBlob.contains("se-48k")
            val hasMossformerShape = ins.any { inp ->
                inp.dims.any { d -> d.numericValue == 180L } ||
                    inp.name.lowercase(Locale.US).contains("fbank")
            } || outs.any { out ->
                out.dims.any { d -> d.numericValue == 961L }
            } || (ins.any { it.name.lowercase(Locale.US).contains("feature") } &&
                outs.any { it.name.lowercase(Locale.US).contains("mask") })
            if (hasMossformerName || hasMossformerShape) {
                return MatchResult(AudioModelRole.MOSSFORMER_SE, summary.shortSignature())
            }

            // 2. HTDemucs / Audio Separation matching
            val hasDemucsName = metaBlob.contains("htdemucs") || metaBlob.contains("demucs") ||
                metaBlob.contains("stem") || metaBlob.contains("separat") ||
                (ins.any { it.name.equals("mix", ignoreCase = true) } &&
                    outs.any { it.name.equals("stems", ignoreCase = true) })
            val hasDemucsShape = outs.any { out ->
                out.rank == 4 && (out.dims.getOrNull(1)?.numericValue == 4L) &&
                    (out.dims.getOrNull(2)?.numericValue == 2L)
            } || ins.any { inp ->
                inp.rank == 3 && (inp.dims.getOrNull(1)?.numericValue == 2L) &&
                    ((inp.dims.getOrNull(2)?.numericValue ?: 0L) >= 44_100L)
            }
            if (hasDemucsName || hasDemucsShape) {
                return MatchResult(AudioModelRole.SEPARATION, summary.shortSignature())
            }

            // 3. DPDFNet / Noise Remover matching
            val hasNoiseName = metaBlob.contains("dpdfnet") || metaBlob.contains("denois") ||
                metaBlob.contains("noise") || metaBlob.contains("enhanc") ||
                metaBlob.contains("dfnet") || metaBlob.contains("deepfilter") ||
                metaBlob.contains("spec_e") || metaBlob.contains("dpdf")
            val hasStateTensor = ins.any { it.name.lowercase(Locale.US).contains("state") } ||
                outs.any { it.name.lowercase(Locale.US).contains("state") } ||
                (ins.size >= 2 && outs.size >= 2)
            val has48kStftOrFrame = ins.any { inp ->
                inp.dims.any { d -> d.numericValue == 481L || d.numericValue == 480L || d.numericValue == 960L }
            } || outs.any { out ->
                out.dims.any { d -> d.numericValue == 481L || d.numericValue == 480L || d.numericValue == 960L }
            }
            if (hasNoiseName || hasStateTensor || has48kStftOrFrame) {
                return MatchResult(AudioModelRole.NOISE_REMOVER, summary.shortSignature())
            }

            // 4. Broad fallback by size if it's a valid ONNX file whose name gave no hint
            val fallbackRole = if (file.length() > 60L * 1024L * 1024L) {
                AudioModelRole.SEPARATION
            } else {
                AudioModelRole.NOISE_REMOVER
            }
            return MatchResult(fallbackRole, summary.shortSignature())
        }

        // If streaming inspector couldn't parse (rare custom protobuf), still match by loose name
        return when {
            lowerName.contains("mossformer") || lowerName.contains("clearvoice") ||
                lowerName.contains("se_48k") || lowerName.contains("se-48k") ->
                MatchResult(AudioModelRole.MOSSFORMER_SE, "ONNX (name match)")
            lowerName.contains("demucs") || lowerName.contains("stem") || lowerName.contains("sep") ->
                MatchResult(AudioModelRole.SEPARATION, "ONNX (name match)")
            lowerName.contains("dpdf") || lowerName.contains("noise") || lowerName.contains("denois") ||
                lowerName.contains("dfnet") || lowerName.contains("hr") ->
                MatchResult(AudioModelRole.NOISE_REMOVER, "ONNX (name match)")
            else -> null
        }
    }

    private fun installAtomically(source: File, role: AudioModelRole): File {
        val target = when (role) {
            AudioModelRole.SEPARATION -> storedSeparationFile
            AudioModelRole.NOISE_REMOVER -> storedNoiseFile
            AudioModelRole.MOSSFORMER_SE -> storedMossformerFile
        }
        val tmp = File(modelsDir, "${target.name}.tmp")
        if (tmp.exists()) tmp.delete()
        source.inputStream().use { input ->
            FileOutputStream(tmp).use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    private data class ExtractedEntry(
        val entryName: String,
        val file: File
    )

    private fun extractZipSafely(
        zipFile: File,
        destDir: File,
        onEntry: (String) -> Unit
    ): List<ExtractedEntry> {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath + File.separator
        val extracted = mutableListOf<ExtractedEntry>()
        val buf = ByteArray(128 * 1024)

        ZipInputStream(BufferedInputStream(zipFile.inputStream(), 128 * 1024)).use { zis ->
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
                        onEntry(name)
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

    private fun isLikelyModelExtension(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".onnx") || lower.endsWith(".bin") || lower.endsWith(".ort")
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

    private fun copyUriToFile(
        uri: Uri,
        dest: File,
        onProgress: (read: Long, total: Long) -> Unit
    ) {
        val totalBytes = queryFileSize(uri)
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Unable to open the selected file.")
        input.use { ins ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(128 * 1024)
                var copied = 0L
                var lastReport = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    copied += n
                    if (copied - lastReport >= 1024L * 1024L) {
                        lastReport = copied
                        onProgress(copied, totalBytes)
                    }
                }
                onProgress(copied, totalBytes)
            }
        }
    }

    private fun queryFileSize(uri: Uri): Long {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }

    companion object {
        fun roleDisplayName(role: AudioModelRole): String = when (role) {
            AudioModelRole.SEPARATION -> "Audio Separation"
            AudioModelRole.NOISE_REMOVER -> "Noise Remover"
            AudioModelRole.MOSSFORMER_SE -> "MossFormer2 SE 48K"
        }

        fun formatSize(bytes: Long): String {
            if (bytes <= 0L) return "0 B"
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            return when {
                mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
                kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
                else -> "$bytes B"
            }
        }

        fun formatDuration(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val m = totalSec / 60L
            val s = totalSec % 60L
            return String.format(Locale.US, "%d:%02d", m, s)
        }
    }
}
