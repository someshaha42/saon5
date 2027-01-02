package com.example.features.caption

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.features.remover.OnnxGraphInspector
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

/**
 * Manages user-imported offline caption models in app-private storage:
 * - English: Parakeet TDT 0.6B v2 INT8 (`encoder.int8.onnx`, `encoder.int8.weights`,
 *   `decoder.int8.onnx`, `joiner.int8.onnx`, `tokens.txt`, optional `ort.config`)
 * - Hindi: Whisper Small Hinglish (`whisper-small-hinglish` Encoder + Decoder)
 *
 * Design guarantees:
 * - Never bundles Parakeet model files in APK assets or source code.
 * - Supports importing `.tar.bz2`, `.tbz2`, `.tar.gz`, `.tgz`, `.tar`, `.zip` archives
 *   as well as direct multi-file or single-slot file imports from the File Manager.
 * - Streams archives & large weight files with a 1 MB buffer directly into `filesDir`.
 * - Inspects ONNX graphs via streaming `OnnxGraphInspector.inspect(file)` to classify
 *   Parakeet Encoder/Decoder/Joiner, external weight filenames, and Hindi Whisper graphs.
 */
class WhisperOnnxModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    val modelsDir: File
        get() = File(context.filesDir, WhisperOnnxSpec.MODEL_DIR_NAME).apply { mkdirs() }

    val parakeetDir: File
        get() = File(modelsDir, PARAKEET_DIR_NAME).apply { mkdirs() }

    private val manifestFile: File
        get() = File(modelsDir, WhisperOnnxSpec.MANIFEST_FILE_NAME)

    private val languageFile: File
        get() = File(modelsDir, WhisperOnnxSpec.LANGUAGE_FILE_NAME)

    fun loadSelectedLanguage(): CaptionLanguage {
        return runCatching {
            val f = languageFile
            if (f.isFile) {
                val code = f.readText(Charsets.UTF_8).trim().lowercase(Locale.US)
                CaptionLanguage.entries.firstOrNull { it.code == code } ?: CaptionLanguage.ENGLISH
            } else {
                CaptionLanguage.ENGLISH
            }
        }.getOrDefault(CaptionLanguage.ENGLISH)
    }

    fun saveSelectedLanguage(language: CaptionLanguage) {
        runCatching {
            modelsDir.mkdirs()
            languageFile.writeText(language.code, Charsets.UTF_8)
        }
    }

    fun loadManifest(): WhisperOnnxManifest {
        val file = manifestFile
        if (!file.isFile) return WhisperOnnxManifest()
        val decoded = runCatching {
            json.decodeFromString<WhisperOnnxManifest>(file.readText(Charsets.UTF_8))
        }.getOrDefault(WhisperOnnxManifest())

        val validSlots = decoded.slots.filterValues { slot ->
            val f = File(slot.filePath)
            f.isFile && f.length() > 0L
        }
        val reconciled = WhisperOnnxManifest(validSlots)
        if (validSlots.size != decoded.slots.size) {
            saveManifest(reconciled)
        }
        return reconciled
    }

    private fun saveManifest(manifest: WhisperOnnxManifest) {
        modelsDir.mkdirs()
        val tmp = File(modelsDir, "${WhisperOnnxSpec.MANIFEST_FILE_NAME}.tmp")
        tmp.writeText(json.encodeToString(WhisperOnnxManifest.serializer(), manifest), Charsets.UTF_8)
        if (!tmp.renameTo(manifestFile)) {
            manifestFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun getSlotFile(manifest: WhisperOnnxManifest, language: CaptionLanguage, part: WhisperOnnxPart): File? {
        val slot = manifest.getSlot(language, part) ?: return null
        val file = File(slot.filePath)
        return if (file.isFile && file.length() > 0L) file else null
    }

    fun getParakeetOrtConfigFile(): File? {
        val f = File(parakeetDir, "ort.config")
        return if (f.isFile && f.length() > 0L) f else null
    }

    data class ImportOutcome(
        val success: Boolean,
        val manifest: WhisperOnnxManifest,
        val importedCount: Int,
        val summaryMessage: String,
        val errorMessage: String? = null,
        val errorDetails: String? = null
    )

    /**
     * Imports a single file directly into an explicit `(language, part)` slot.
     */
    fun importSingleModel(
        sourceUri: Uri,
        language: CaptionLanguage,
        part: WhisperOnnxPart,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): ImportOutcome {
        val currentManifest = loadManifest()
        val displayName = queryDisplayName(sourceUri) ?: defaultFileNameFor(language, part)
        val totalSize = queryFileSize(sourceUri)
        val targetDir = targetDirectoryFor(language)
        val tmpFile = File(targetDir, "tmp_single_${System.nanoTime()}.part")

        try {
            onProgress(3, "Importing ${language.displayName} ${part.label}…")
            val input = context.contentResolver.openInputStream(sourceUri)
                ?: return ImportOutcome(
                    success = false,
                    manifest = currentManifest,
                    importedCount = 0,
                    summaryMessage = "",
                    errorMessage = "Could not open the selected file."
                )

            val copied = copyStreamToFile(
                input = input,
                dest = tmpFile,
                totalSize = totalSize,
                isCancelled = isCancelled,
                onProgress = { pct, bytes ->
                    onProgress(pct, "Copying ${language.displayName} ${part.label} (${formatSizeMb(bytes)})…")
                }
            )

            val minSize = if (part == WhisperOnnxPart.TOKENS) MIN_TOKENS_BYTES else MIN_ONNX_BYTES
            if (copied < minSize) {
                throw IOException("Selected file is too small or empty.")
            }

            onProgress(95, "Finalizing ${language.displayName} ${part.label}…")

            val updatedSlots = currentManifest.slots.toMutableMap()
            var requiresExtWeights = true
            var storedName = storedFileName(language, part, expectedWeightsName = null)

            if (language == CaptionLanguage.ENGLISH && part == WhisperOnnxPart.ENCODER) {
                val summary = OnnxGraphInspector.inspect(tmpFile)
                val extLoc = summary?.externalDataLocations?.firstOrNull()
                requiresExtWeights = summary?.externalDataLocations?.isNotEmpty() ?: true
                if (!extLoc.isNullOrBlank()) {
                    // Align already-imported weights file if needed
                    reconcileExternalWeightsName(updatedSlots, extLoc)
                }
            } else if (language == CaptionLanguage.ENGLISH && part == WhisperOnnxPart.ENCODER_WEIGHTS) {
                val existingEnc = getSlotFile(currentManifest, CaptionLanguage.ENGLISH, WhisperOnnxPart.ENCODER)
                val extLoc = existingEnc?.let { OnnxGraphInspector.inspect(it)?.externalDataLocations?.firstOrNull() }
                storedName = storedFileName(language, part, expectedWeightsName = extLoc)
            }

            val targetFile = File(targetDir, storedName)
            moveReplace(tmpFile, targetFile)

            updatedSlots[WhisperOnnxManifest.slotKey(language, part)] = WhisperSlotInfo(
                language = language,
                part = part,
                originalFileName = displayName,
                storedFileName = storedName,
                filePath = targetFile.absolutePath,
                sizeBytes = copied,
                importedAtMillis = System.currentTimeMillis(),
                requiresExternalWeights = requiresExtWeights
            )
            val updatedManifest = WhisperOnnxManifest(updatedSlots)
            saveManifest(updatedManifest)
            onProgress(100, "Saved ${language.displayName} ${part.label}.")

            return ImportOutcome(
                success = true,
                manifest = updatedManifest,
                importedCount = 1,
                summaryMessage = "${language.displayName} ${part.label} imported (${formatSizeMb(copied)})."
            )
        } catch (_: InterruptedException) {
            tmpFile.delete()
            return ImportOutcome(
                success = false,
                manifest = currentManifest,
                importedCount = 0,
                summaryMessage = "",
                errorMessage = "Import cancelled."
            )
        } catch (t: Throwable) {
            tmpFile.delete()
            return ImportOutcome(
                success = false,
                manifest = currentManifest,
                importedCount = 0,
                summaryMessage = "",
                errorMessage = "Could not import ${language.displayName} ${part.label}.",
                errorDetails = t.message
            )
        }
    }

    /**
     * Imports either a single archive (`.tar.bz2`, `.tbz2`, `.tar.gz`, `.tgz`, `.tar`, `.zip`)
     * OR multiple/single direct model files selected from the device file manager.
     */
    fun importFromUris(
        uris: List<Uri>,
        preferredLanguage: CaptionLanguage,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): ImportOutcome {
        val currentManifest = loadManifest()
        if (uris.isEmpty()) {
            return ImportOutcome(
                success = false,
                manifest = currentManifest,
                importedCount = 0,
                summaryMessage = "",
                errorMessage = "No files selected."
            )
        }

        val workTempDir = File(modelsDir, "tmp_import_${System.nanoTime()}").apply { mkdirs() }
        val candidates = mutableListOf<ExtractedCandidate>()
        var ortConfigTempFile: File? = null

        try {
            val totalUris = uris.size
            uris.forEachIndexed { uriIdx, uri ->
                if (isCancelled()) throw InterruptedException("Import cancelled.")
                val displayName = queryDisplayName(uri) ?: "model_${uriIdx + 1}"
                val fileSize = queryFileSize(uri)
                val basePct = ((uriIdx.toDouble() / totalUris.toDouble()) * 85.0).roundToInt().coerceIn(2, 85)
                val spanPct = (85.0 / totalUris.toDouble()).coerceAtLeast(10.0)

                onProgress(basePct, "Opening $displayName…")
                val rawStream = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Could not open $displayName.")

                rawStream.use { raw ->
                    val bis = BufferedInputStream(raw, IO_BUFFER_SIZE)
                    val format = detectArchiveFormat(bis, displayName)
                    when (format) {
                        ArchiveFormat.ZIP -> {
                            extractZipStream(
                                input = bis,
                                archiveSize = fileSize,
                                workTempDir = workTempDir,
                                isCancelled = isCancelled,
                                onProgress = { frac, msg ->
                                    val p = (basePct + frac * spanPct).roundToInt().coerceIn(3, 90)
                                    onProgress(p, msg)
                                },
                                onFileExtracted = { entryPath, shortName, file, size ->
                                    if (isOrtConfigName(shortName)) {
                                        ortConfigTempFile = file
                                    } else {
                                        inspectAndAddCandidate(entryPath, shortName, file, size, candidates)
                                    }
                                }
                            )
                        }
                        ArchiveFormat.TAR_BZ2, ArchiveFormat.TAR_GZ, ArchiveFormat.TAR -> {
                            extractTarStream(
                                input = bis,
                                format = format,
                                compressedSize = fileSize,
                                workTempDir = workTempDir,
                                isCancelled = isCancelled,
                                onProgress = { frac, msg ->
                                    val p = (basePct + frac * spanPct).roundToInt().coerceIn(3, 90)
                                    onProgress(p, msg)
                                },
                                onFileExtracted = { entryPath, shortName, file, size ->
                                    if (isOrtConfigName(shortName)) {
                                        ortConfigTempFile = file
                                    } else {
                                        inspectAndAddCandidate(entryPath, shortName, file, size, candidates)
                                    }
                                }
                            )
                        }
                        ArchiveFormat.DIRECT_FILE -> {
                            val tmpFile = File(workTempDir, "direct_${uriIdx}_${sanitizeTempName(displayName)}")
                            val copied = copyStreamToFile(
                                input = bis,
                                dest = tmpFile,
                                totalSize = fileSize,
                                isCancelled = isCancelled,
                                onProgress = { localPct, bytes ->
                                    val p = (basePct + (localPct / 100.0) * spanPct).roundToInt().coerceIn(3, 90)
                                    onProgress(p, "Copying $displayName (${formatSizeMb(bytes)})…")
                                }
                            )
                            if (isOrtConfigName(displayName)) {
                                ortConfigTempFile = tmpFile
                            } else {
                                inspectAndAddCandidate(displayName, displayName, tmpFile, copied, candidates)
                            }
                        }
                    }
                }
            }

            if (candidates.isEmpty() && ortConfigTempFile == null) {
                return ImportOutcome(
                    success = false,
                    manifest = currentManifest,
                    importedCount = 0,
                    summaryMessage = "",
                    errorMessage = "No valid ONNX or Parakeet model files were found.",
                    errorDetails = "Select the Parakeet .tar.bz2 / .zip archive or its model files (encoder, weights, decoder, joiner, tokens.txt), or a Hindi Whisper archive."
                )
            }

            onProgress(93, "Matching model files…")
            val assignments = assignCandidates(candidates, preferredLanguage)

            if (assignments.isEmpty() && ortConfigTempFile == null) {
                return ImportOutcome(
                    success = false,
                    manifest = currentManifest,
                    importedCount = 0,
                    summaryMessage = "",
                    errorMessage = "Could not identify the selected model files.",
                    errorDetails = "You can tap individual slots (Enc, Wts, Dec, Join, Tok) to import files one by one."
                )
            }

            val updatedSlots = currentManifest.slots.toMutableMap()
            var importedCount = 0

            // Determine expected external weights filename from assigned or existing English Encoder
            val assignedEnEnc = assignments[CaptionLanguage.ENGLISH to WhisperOnnxPart.ENCODER]
            val expectedEnWeightsName = assignedEnEnc?.summary?.externalDataLocations?.firstOrNull()
                ?: getSlotFile(currentManifest, CaptionLanguage.ENGLISH, WhisperOnnxPart.ENCODER)
                    ?.let { OnnxGraphInspector.inspect(it)?.externalDataLocations?.firstOrNull() }

            if (!expectedEnWeightsName.isNullOrBlank() &&
                !assignments.containsKey(CaptionLanguage.ENGLISH to WhisperOnnxPart.ENCODER_WEIGHTS)
            ) {
                reconcileExternalWeightsName(updatedSlots, expectedEnWeightsName)
            }

            for ((slotPair, candidate) in assignments) {
                val (lang, part) = slotPair
                val targetDir = targetDirectoryFor(lang)
                val storedName = storedFileName(lang, part, expectedEnWeightsName)
                val targetFile = File(targetDir, storedName)
                moveReplace(candidate.tempFile, targetFile)

                val reqWeights = if (lang == CaptionLanguage.ENGLISH && part == WhisperOnnxPart.ENCODER) {
                    candidate.summary?.externalDataLocations?.isNotEmpty() ?: true
                } else {
                    true
                }

                updatedSlots[WhisperOnnxManifest.slotKey(lang, part)] = WhisperSlotInfo(
                    language = lang,
                    part = part,
                    originalFileName = candidate.fileName,
                    storedFileName = storedName,
                    filePath = targetFile.absolutePath,
                    sizeBytes = candidate.sizeBytes,
                    importedAtMillis = System.currentTimeMillis(),
                    requiresExternalWeights = reqWeights
                )
                importedCount++
            }

            val ortCfg = ortConfigTempFile
            if (ortCfg != null && ortCfg.isFile) {
                moveReplace(ortCfg, File(parakeetDir, "ort.config"))
                if (importedCount == 0) importedCount = 1
            }

            val updatedManifest = WhisperOnnxManifest(updatedSlots)
            saveManifest(updatedManifest)
            onProgress(100, "Import complete.")

            val summaryParts = mutableListOf<String>()
            val enCount = assignments.keys.count { it.first == CaptionLanguage.ENGLISH }
            val hiCount = assignments.keys.count { it.first == CaptionLanguage.HINDI }
            if (enCount > 0) {
                summaryParts.add(
                    if (updatedManifest.isLanguageReady(CaptionLanguage.ENGLISH)) {
                        "English Parakeet TDT ready"
                    } else {
                        "English ($enCount/${updatedManifest.requiredParts(CaptionLanguage.ENGLISH).size} files)"
                    }
                )
            }
            if (hiCount > 0) {
                summaryParts.add(
                    if (updatedManifest.isLanguageReady(CaptionLanguage.HINDI)) {
                        "Hindi Whisper ready"
                    } else {
                        "Hindi ($hiCount/2 files)"
                    }
                )
            }

            val summaryText = if (summaryParts.isNotEmpty()) {
                "Imported $importedCount file${if (importedCount == 1) "" else "s"}: ${summaryParts.joinToString(", ")}."
            } else {
                "Imported ort.config for Parakeet TDT."
            }

            return ImportOutcome(
                success = true,
                manifest = updatedManifest,
                importedCount = importedCount,
                summaryMessage = summaryText
            )
        } catch (_: InterruptedException) {
            return ImportOutcome(
                success = false,
                manifest = currentManifest,
                importedCount = 0,
                summaryMessage = "",
                errorMessage = "Model import cancelled."
            )
        } catch (t: Throwable) {
            return ImportOutcome(
                success = false,
                manifest = currentManifest,
                importedCount = 0,
                summaryMessage = "",
                errorMessage = "Failed to import models.",
                errorDetails = t.message
            )
        } finally {
            runCatching { workTempDir.deleteRecursively() }
        }
    }

    private fun reconcileExternalWeightsName(
        slots: MutableMap<String, WhisperSlotInfo>,
        expectedWeightsName: String
    ) {
        val key = WhisperOnnxManifest.slotKey(CaptionLanguage.ENGLISH, WhisperOnnxPart.ENCODER_WEIGHTS)
        val existingSlot = slots[key] ?: return
        val existingFile = File(existingSlot.filePath)
        if (!existingFile.isFile || existingSlot.storedFileName == expectedWeightsName) return
        val cleanName = File(expectedWeightsName).name
        val destFile = File(parakeetDir, cleanName)
        moveReplace(existingFile, destFile)
        slots[key] = existingSlot.copy(
            storedFileName = cleanName,
            filePath = destFile.absolutePath
        )
    }

    private enum class ArchiveFormat {
        ZIP,
        TAR_BZ2,
        TAR_GZ,
        TAR,
        DIRECT_FILE
    }

    private fun detectArchiveFormat(bis: BufferedInputStream, displayName: String): ArchiveFormat {
        val lower = displayName.lowercase(Locale.US)
        bis.mark(512)
        val header = ByteArray(512)
        val read = bis.read(header)
        bis.reset()

        if (read >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte())
        ) {
            return ArchiveFormat.ZIP
        }
        if (read >= 3 && header[0] == 0x42.toByte() && header[1] == 0x5A.toByte() && header[2] == 0x68.toByte()) {
            return ArchiveFormat.TAR_BZ2
        }
        if (read >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) {
            return ArchiveFormat.TAR_GZ
        }
        // POSIX tar "ustar" magic at offset 257
        if (read >= 263 && header[257] == 'u'.code.toByte() && header[258] == 's'.code.toByte() &&
            header[259] == 't'.code.toByte() && header[260] == 'a'.code.toByte() && header[261] == 'r'.code.toByte()
        ) {
            return ArchiveFormat.TAR
        }
        return when {
            lower.endsWith(".zip") -> ArchiveFormat.ZIP
            lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz") -> ArchiveFormat.TAR_BZ2
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            lower.endsWith(".tar") -> ArchiveFormat.TAR
            else -> ArchiveFormat.DIRECT_FILE
        }
    }

    private fun extractZipStream(
        input: InputStream,
        archiveSize: Long,
        workTempDir: File,
        isCancelled: () -> Boolean,
        onProgress: (Double, String) -> Unit,
        onFileExtracted: (String, String, File, Long) -> Unit
    ) {
        val counting = CountingInputStream(input)
        ZipInputStream(counting).use { zis ->
            val buf = ByteArray(IO_BUFFER_SIZE)
            var entryIndex = 0
            while (true) {
                if (isCancelled()) throw InterruptedException("Import cancelled.")
                val entry = zis.nextEntry ?: break
                val entryName = entry.name.replace('\\', '/')
                if (entry.isDirectory || shouldSkipArchiveEntry(entryName)) {
                    zis.closeEntry()
                    continue
                }
                entryIndex++
                val shortName = entryName.substringAfterLast('/')
                val tmpFile = File(workTempDir, "zip_${entryIndex}_${sanitizeTempName(shortName)}")
                var written = 0L
                FileOutputStream(tmpFile).use { fos ->
                    while (true) {
                        if (isCancelled()) throw InterruptedException("Import cancelled.")
                        val r = zis.read(buf)
                        if (r <= 0) break
                        fos.write(buf, 0, r)
                        written += r
                        val frac = if (archiveSize > 0L) {
                            (counting.bytesRead.toDouble() / archiveSize.toDouble()).coerceIn(0.02, 0.96)
                        } else {
                            (0.08 * entryIndex).coerceAtMost(0.92)
                        }
                        onProgress(frac, "Extracting $shortName (${formatSizeMb(written)})…")
                    }
                    fos.fd.sync()
                }
                zis.closeEntry()
                onFileExtracted(entryName, shortName, tmpFile, written)
            }
        }
    }

    private fun extractTarStream(
        input: InputStream,
        format: ArchiveFormat,
        compressedSize: Long,
        workTempDir: File,
        isCancelled: () -> Boolean,
        onProgress: (Double, String) -> Unit,
        onFileExtracted: (String, String, File, Long) -> Unit
    ) {
        val counting = CountingInputStream(input)
        val decompressedStream: InputStream = when (format) {
            ArchiveFormat.TAR_BZ2 -> BZip2CompressorInputStream(counting, true)
            ArchiveFormat.TAR_GZ -> GzipCompressorInputStream(counting, true)
            else -> counting
        }
        TarArchiveInputStream(decompressedStream).use { tis ->
            val buf = ByteArray(IO_BUFFER_SIZE)
            var entryIndex = 0
            while (true) {
                if (isCancelled()) throw InterruptedException("Import cancelled.")
                val entry = tis.nextEntry ?: break
                val entryName = entry.name.replace('\\', '/')
                if (entry.isDirectory || !entry.isFile || shouldSkipArchiveEntry(entryName)) {
                    continue
                }
                entryIndex++
                val shortName = entryName.substringAfterLast('/')
                val tmpFile = File(workTempDir, "tar_${entryIndex}_${sanitizeTempName(shortName)}")
                var written = 0L
                FileOutputStream(tmpFile).use { fos ->
                    while (true) {
                        if (isCancelled()) throw InterruptedException("Import cancelled.")
                        val r = tis.read(buf)
                        if (r <= 0) break
                        fos.write(buf, 0, r)
                        written += r
                        val frac = if (compressedSize > 0L) {
                            (counting.bytesRead.toDouble() / compressedSize.toDouble()).coerceIn(0.02, 0.96)
                        } else {
                            (0.08 * entryIndex).coerceAtMost(0.92)
                        }
                        onProgress(frac, "Extracting $shortName (${formatSizeMb(written)})…")
                    }
                    fos.fd.sync()
                }
                onFileExtracted(entryName, shortName, tmpFile, written)
            }
        }
    }

    private fun inspectAndAddCandidate(
        entryPath: String,
        shortName: String,
        file: File,
        sizeBytes: Long,
        out: MutableList<ExtractedCandidate>
    ) {
        if (sizeBytes <= 0L) {
            file.delete()
            return
        }

        val lowerName = shortName.lowercase(Locale.US)
        val lowerPath = entryPath.lowercase(Locale.US)

        // Check tokens.txt / vocab text
        if (sizeBytes in MIN_TOKENS_BYTES..MAX_TOKENS_BYTES &&
            (lowerName == "tokens.txt" || lowerName.endsWith("tokens.txt") ||
                (lowerName.endsWith(".txt") && lowerName.contains("token")))
        ) {
            val isTokensValid = runCatching {
                val lines = file.readLines(Charsets.UTF_8).take(40)
                lines.any { l ->
                    val trimmed = l.trim()
                    val sp = trimmed.lastIndexOf(' ')
                    sp > 0 && trimmed.substring(sp + 1).trim().toIntOrNull() != null
                }
            }.getOrDefault(false)
            if (isTokensValid) {
                out.add(
                    ExtractedCandidate(
                        entryPath = entryPath,
                        fileName = shortName,
                        folderKey = entryPath.substringBeforeLast('/', ""),
                        tempFile = file,
                        sizeBytes = sizeBytes,
                        summary = null,
                        fixedLanguage = CaptionLanguage.ENGLISH,
                        part = WhisperOnnxPart.TOKENS,
                        vocabSize = null,
                        isQuantized = false,
                        hasKvCache = false,
                        isParakeetGraph = true
                    )
                )
                return
            }
        }

        // Check external ONNX weights file (e.g. encoder.int8.weights)
        val isWeightsByExt = lowerName.endsWith(".weights") ||
            lowerName.endsWith(".onnx.data") ||
            lowerName.endsWith(".onnx_data") ||
            (lowerName.contains("weight") && sizeBytes > 5L * 1024L * 1024L)
        if (isWeightsByExt && sizeBytes >= MIN_ONNX_BYTES) {
            out.add(
                ExtractedCandidate(
                    entryPath = entryPath,
                    fileName = shortName,
                    folderKey = entryPath.substringBeforeLast('/', ""),
                    tempFile = file,
                    sizeBytes = sizeBytes,
                    summary = null,
                    fixedLanguage = CaptionLanguage.ENGLISH,
                    part = WhisperOnnxPart.ENCODER_WEIGHTS,
                    vocabSize = null,
                    isQuantized = true,
                    hasKvCache = false,
                    isParakeetGraph = true
                )
            )
            return
        }

        if (sizeBytes < MIN_ONNX_BYTES) {
            file.delete()
            return
        }

        val summary = OnnxGraphInspector.inspect(file)
        if (summary != null) {
            val detection = detectOnnxRole(summary, lowerPath)
            out.add(
                ExtractedCandidate(
                    entryPath = entryPath,
                    fileName = shortName,
                    folderKey = entryPath.substringBeforeLast('/', ""),
                    tempFile = file,
                    sizeBytes = sizeBytes,
                    summary = summary,
                    fixedLanguage = detection.fixedLanguage,
                    part = detection.part,
                    vocabSize = detection.vocabSize,
                    isQuantized = detectQuantized(summary),
                    hasKvCache = detectKvCache(summary),
                    isParakeetGraph = detection.isParakeet
                )
            )
            return
        }

        // Large non-protobuf binary blob could be a renamed external weights file
        if (sizeBytes >= 50L * 1024L * 1024L) {
            out.add(
                ExtractedCandidate(
                    entryPath = entryPath,
                    fileName = shortName,
                    folderKey = entryPath.substringBeforeLast('/', ""),
                    tempFile = file,
                    sizeBytes = sizeBytes,
                    summary = null,
                    fixedLanguage = CaptionLanguage.ENGLISH,
                    part = WhisperOnnxPart.ENCODER_WEIGHTS,
                    vocabSize = null,
                    isQuantized = true,
                    hasKvCache = false,
                    isParakeetGraph = true
                )
            )
            return
        }

        file.delete()
    }

    private data class ExtractedCandidate(
        val entryPath: String,
        val fileName: String,
        val folderKey: String,
        val tempFile: File,
        val sizeBytes: Long,
        val summary: OnnxGraphInspector.OnnxGraphSummary?,
        val fixedLanguage: CaptionLanguage?,
        val part: WhisperOnnxPart?,
        val vocabSize: Long?,
        val isQuantized: Boolean,
        val hasKvCache: Boolean,
        val isParakeetGraph: Boolean
    )

    private data class OnnxRoleDetection(
        val part: WhisperOnnxPart?,
        val fixedLanguage: CaptionLanguage?,
        val isParakeet: Boolean,
        val vocabSize: Long?
    )

    private fun detectOnnxRole(
        summary: OnnxGraphInspector.OnnxGraphSummary,
        lowerPath: String
    ): OnnxRoleDetection {
        val inNames = summary.runtimeInputs.map { it.name.lowercase(Locale.US) }
        val outNames = summary.outputs.map { it.name.lowercase(Locale.US) }

        // 1. Parakeet Joiner: inputs are encoder_outputs + decoder_outputs (no targets / input_ids / past_key_values)
        val isJoiner = (inNames.any { it.contains("encoder_output") } && inNames.any { it.contains("decoder_output") }) ||
            lowerPath.contains("joiner")
        if (isJoiner) {
            return OnnxRoleDetection(
                part = WhisperOnnxPart.JOINER,
                fixedLanguage = CaptionLanguage.ENGLISH,
                isParakeet = true,
                vocabSize = summary.outputs.firstOrNull()?.dims?.lastOrNull()?.numericValue
            )
        }

        // 2. Parakeet TDT LSTM Decoder: inputs have targets / target_length / states.*
        val isParakeetDecoder = inNames.any { it == "targets" || it.contains("target_length") } ||
            inNames.any { it.startsWith("states.") } ||
            outNames.any { it.contains("prednet_lengths") }
        if (isParakeetDecoder) {
            return OnnxRoleDetection(
                part = WhisperOnnxPart.DECODER,
                fixedLanguage = CaptionLanguage.ENGLISH,
                isParakeet = true,
                vocabSize = null
            )
        }

        // 3. Parakeet FastConformer Encoder: audio_signal [1, 128, T] + length, or encoded_lengths, or external .weights
        val has128MelInput = summary.runtimeInputs.any { inp ->
            inp.rank == 3 && inp.dims.any { it.numericValue == 128L }
        }
        val isParakeetEncoder = inNames.any { it.contains("audio_signal") } ||
            outNames.any { it.contains("encoded_lengths") } ||
            has128MelInput ||
            summary.externalDataLocations.any { it.contains("weight", ignoreCase = true) } ||
            (lowerPath.contains("parakeet") && lowerPath.contains("enc"))
        if (isParakeetEncoder) {
            return OnnxRoleDetection(
                part = WhisperOnnxPart.ENCODER,
                fixedLanguage = CaptionLanguage.ENGLISH,
                isParakeet = true,
                vocabSize = null
            )
        }

        // 4. Whisper Decoder (Hindi Hinglish)
        val isWhisperDecoder = inNames.any {
            it.contains("input_ids") || it.contains("encoder_hidden") || it.contains("past_key_values")
        } || outNames.any {
            it.contains("logits") || it.contains("present.")
        } || summary.outputs.any { out ->
            val lastDim = out.dims.lastOrNull()?.numericValue ?: 0L
            lastDim in 50_000L..53_000L
        }
        if (isWhisperDecoder) {
            val vocab = extractWhisperDecoderVocabSize(summary)
            return OnnxRoleDetection(
                part = WhisperOnnxPart.DECODER,
                fixedLanguage = CaptionLanguage.HINDI,
                isParakeet = false,
                vocabSize = vocab
            )
        }

        // 5. Whisper Encoder (80 mel bins / input_features / last_hidden_state)
        val isWhisperEncoder = inNames.any {
            it.contains("input_features") || it == "mel"
        } || summary.runtimeInputs.any { inp ->
            inp.rank == 3 && inp.dims.any { it.numericValue == 80L }
        } || outNames.any {
            it.contains("last_hidden_state")
        }
        if (isWhisperEncoder) {
            return OnnxRoleDetection(
                part = WhisperOnnxPart.ENCODER,
                fixedLanguage = CaptionLanguage.HINDI,
                isParakeet = false,
                vocabSize = null
            )
        }

        // Filename fallback
        val fallbackPart = when {
            lowerPath.contains("joiner") -> WhisperOnnxPart.JOINER
            lowerPath.contains("decoder") || Regex("(^|[_\\-/])dec([_\\-.]|$)").containsMatchIn(lowerPath) ->
                WhisperOnnxPart.DECODER
            lowerPath.contains("encoder") || Regex("(^|[_\\-/])enc([_\\-.]|$)").containsMatchIn(lowerPath) ->
                WhisperOnnxPart.ENCODER
            else -> null
        }
        val pathHint = detectPathLanguageHint(lowerPath)
        return OnnxRoleDetection(
            part = fallbackPart,
            fixedLanguage = pathHint,
            isParakeet = pathHint == CaptionLanguage.ENGLISH,
            vocabSize = null
        )
    }

    private fun extractWhisperDecoderVocabSize(summary: OnnxGraphInspector.OnnxGraphSummary): Long? {
        val logitsOut = summary.outputs.firstOrNull {
            it.name.lowercase(Locale.US).contains("logits")
        } ?: summary.outputs.firstOrNull { out ->
            val last = out.dims.lastOrNull()?.numericValue ?: 0L
            last in 50_000L..53_000L
        }
        return logitsOut?.dims?.lastOrNull()?.numericValue
    }

    private fun detectQuantized(summary: OnnxGraphInspector.OnnxGraphSummary): Boolean {
        return summary.opTypes.keys.any { op ->
            op.contains("Quant", ignoreCase = true) ||
                op.contains("Integer", ignoreCase = true) ||
                op.contains("QLinear", ignoreCase = true) ||
                op.contains("MatMulNBits", ignoreCase = true)
        }
    }

    private fun detectKvCache(summary: OnnxGraphInspector.OnnxGraphSummary): Boolean {
        return summary.runtimeInputs.any { inp ->
            val n = inp.name.lowercase(Locale.US)
            n.contains("use_cache_branch") || n.contains("past_key_values")
        } || summary.outputs.any { out ->
            out.name.lowercase(Locale.US).contains("present.")
        }
    }

    private fun detectPathLanguageHint(entryPath: String): CaptionLanguage? {
        val norm = entryPath.lowercase(Locale.US)
        val hasHindi = HINDI_PATH_REGEX.containsMatchIn(norm)
        val hasEnglish = ENGLISH_PATH_REGEX.containsMatchIn(norm) || norm.contains("parakeet")
        val matchCount = listOf(hasHindi, hasEnglish).count { it }
        if (matchCount != 1) return null
        return if (hasHindi) CaptionLanguage.HINDI else CaptionLanguage.ENGLISH
    }

    private fun assignCandidates(
        rawCandidates: List<ExtractedCandidate>,
        preferredLanguage: CaptionLanguage
    ): Map<Pair<CaptionLanguage, WhisperOnnxPart>, ExtractedCandidate> {
        val usable = rawCandidates.filter { it.part != null }
        val assigned = linkedMapOf<Pair<CaptionLanguage, WhisperOnnxPart>, ExtractedCandidate>()
        val used = hashSetOf<ExtractedCandidate>()

        // Pass 1: Assign unambiguous Parakeet English & Whisper Hindi files first
        for (c in usable) {
            val part = c.part ?: continue
            val fixed = c.fixedLanguage
            if (fixed != null) {
                val key = fixed to part
                if (key !in assigned) {
                    assigned[key] = c
                    used.add(c)
                }
            }
        }

        // Pass 2: Assign remaining candidates using path hints or preferredLanguage
        for (c in usable) {
            if (c in used) continue
            val part = c.part ?: continue
            val langHint = detectPathLanguageHint(c.entryPath)
                ?: if (part in setOf(WhisperOnnxPart.ENCODER_WEIGHTS, WhisperOnnxPart.JOINER, WhisperOnnxPart.TOKENS)) {
                    CaptionLanguage.ENGLISH
                } else {
                    preferredLanguage
                }
            val key = langHint to part
            if (key !in assigned) {
                assigned[key] = c
                used.add(c)
            } else {
                val other = if (langHint == CaptionLanguage.ENGLISH) CaptionLanguage.HINDI else CaptionLanguage.ENGLISH
                if (part in WhisperOnnxPart.requiredPartsFor(other) && (other to part) !in assigned) {
                    assigned[other to part] = c
                    used.add(c)
                }
            }
        }

        return assigned
    }

    private fun shouldSkipArchiveEntry(entryPath: String): Boolean {
        val lower = entryPath.lowercase(Locale.US)
        val fileName = lower.substringAfterLast('/')
        if (lower.contains("__macosx/") || fileName.startsWith("._") || fileName == ".ds_store") {
            return true
        }
        if (isOrtConfigName(fileName) || fileName == "tokens.txt" ||
            fileName.endsWith(".weights") || fileName.endsWith(".onnx") ||
            fileName.endsWith(".onnx.data") || fileName.endsWith(".onnx_data")
        ) {
            return false
        }
        val ext = fileName.substringAfterLast('.', missingDelimiterValue = "")
        return ext in SKIPPED_METADATA_EXTENSIONS
    }

    private fun isOrtConfigName(fileName: String): Boolean {
        return fileName.equals("ort.config", ignoreCase = true)
    }

    private fun targetDirectoryFor(language: CaptionLanguage): File {
        return when (language) {
            CaptionLanguage.ENGLISH -> parakeetDir
            CaptionLanguage.HINDI -> modelsDir
        }
    }

    private fun storedFileName(
        language: CaptionLanguage,
        part: WhisperOnnxPart,
        expectedWeightsName: String?
    ): String {
        if (language == CaptionLanguage.HINDI) {
            return "whisper_${language.code}_${part.name.lowercase(Locale.US)}.onnx"
        }
        return when (part) {
            WhisperOnnxPart.ENCODER -> "encoder.int8.onnx"
            WhisperOnnxPart.ENCODER_WEIGHTS -> expectedWeightsName?.let { File(it).name } ?: "encoder.int8.weights"
            WhisperOnnxPart.DECODER -> "decoder.int8.onnx"
            WhisperOnnxPart.JOINER -> "joiner.int8.onnx"
            WhisperOnnxPart.TOKENS -> "tokens.txt"
        }
    }

    private fun defaultFileNameFor(language: CaptionLanguage, part: WhisperOnnxPart): String {
        return if (language == CaptionLanguage.ENGLISH) {
            storedFileName(language, part, null)
        } else {
            "${language.code}_${part.name.lowercase(Locale.US)}.onnx"
        }
    }

    private fun sanitizeTempName(name: String): String {
        return name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { "file" }
    }

    private fun copyStreamToFile(
        input: InputStream,
        dest: File,
        totalSize: Long,
        isCancelled: () -> Boolean,
        onProgress: (Int, Long) -> Unit
    ): Long {
        var copied = 0L
        var lastPct = -1
        BufferedInputStream(input, IO_BUFFER_SIZE).use { bis ->
            FileOutputStream(dest).use { fos ->
                val buf = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    if (isCancelled()) throw InterruptedException("Import cancelled.")
                    val read = bis.read(buf)
                    if (read <= 0) break
                    fos.write(buf, 0, read)
                    copied += read
                    val pct = if (totalSize > 0L) {
                        ((copied.toDouble() / totalSize.toDouble()) * 90.0).roundToInt().coerceIn(5, 92)
                    } else {
                        (10 + (copied / (10L * 1024L * 1024L)).toInt() * 4).coerceAtMost(90)
                    }
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct, copied)
                    }
                }
                fos.fd.sync()
            }
        }
        return copied
    }

    private fun moveReplace(src: File, dst: File) {
        if (src.absolutePath == dst.absolutePath) return
        dst.parentFile?.mkdirs()
        if (dst.exists()) {
            dst.delete()
        }
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else null
            } else null
        }
    }.getOrNull()

    private fun queryFileSize(uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else -1L
            } else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
    }

    companion object {
        private const val PARAKEET_DIR_NAME = "parakeet_en"
        private const val IO_BUFFER_SIZE = 1024 * 1024 // 1 MB streaming buffer
        private const val MIN_ONNX_BYTES = 64L * 1024L
        private const val MIN_TOKENS_BYTES = 256L
        private const val MAX_TOKENS_BYTES = 4L * 1024L * 1024L

        private val SKIPPED_METADATA_EXTENSIONS = setOf(
            "json", "md", "yaml", "yml", "xml", "csv",
            "py", "sh", "jpg", "jpeg", "png", "webp", "pdf", "srt", "gitattributes", "gitignore"
        )

        private val HINDI_PATH_REGEX = Regex("(^|[/_.\\-\\s])(hindi|hinglish|altslate|merged|hin|vasista|devanagari|hi)([/_.\\-\\s]|$)")
        private val ENGLISH_PATH_REGEX = Regex("(^|[/_.\\-\\s])(english|eng|small[._\\-]?en|parakeet|tdt|nemo|en)([/_.\\-\\s]|$)")

        fun formatSizeMb(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val mb = bytes.toDouble() / (1024.0 * 1024.0)
            return if (mb >= 1024.0) {
                String.format(Locale.US, "%.2f GB", mb / 1024.0)
            } else {
                String.format(Locale.US, "%.1f MB", mb)
            }
        }
    }
}
