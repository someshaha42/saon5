package com.example.features.caption

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.features.remover.OnnxGraphInspector
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

/**
 * Manages the 2 user-imported ONNX Whisper Small models (4 files total:
 * English `whisper-small.en` and Hindi `whisper-small-hinglish` — each with Encoder + Decoder)
 * in app-private storage.
 *
 * Design guarantees:
 * - Zero SHA-256, exact filename, exact byte-size, or extension rejections.
 * - Streams directly into `filesDir/whisper_onnx/` (never `cacheDir`) with a 1 MB buffer
 *   so large combined ZIP archives import reliably on Android.
 * - Uses streaming `OnnxGraphInspector.inspect(file)` (<2 MB RAM even on large decoders)
 *   to detect Encoder vs Decoder, English (`vocab=51864`) vs Multilingual Hinglish (`vocab=51865`),
 *   merged KV-cache decoders (`use_cache_branch` / `past_key_values`), and quantized vs fp32 weights,
 *   combined with folder/path hints and sibling pairing.
 */
class WhisperOnnxModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    val modelsDir: File
        get() = File(context.filesDir, WhisperOnnxSpec.MODEL_DIR_NAME).apply { mkdirs() }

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
     * Accepts any filename/extension/size without strict verification.
     */
    fun importSingleModel(
        sourceUri: Uri,
        language: CaptionLanguage,
        part: WhisperOnnxPart,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): ImportOutcome {
        val dir = modelsDir
        val currentManifest = loadManifest()
        val displayName = queryDisplayName(sourceUri) ?: "${language.code}_${part.name.lowercase(Locale.US)}.onnx"
        val totalSize = queryFileSize(sourceUri)
        val storedName = storedFileName(language, part)
        val tmpFile = File(dir, "tmp_single_${System.nanoTime()}.part")
        val targetFile = File(dir, storedName)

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

            var copied = 0L
            var lastPct = -1
            input.use { raw ->
                BufferedInputStream(raw, IO_BUFFER_SIZE).use { bis ->
                    FileOutputStream(tmpFile).use { fos ->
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
                                onProgress(pct, "Copying ${language.displayName} ${part.label} (${formatSizeMb(copied)})…")
                            }
                        }
                        fos.fd.sync()
                    }
                }
            }

            if (copied < 64L) {
                throw IOException("Selected file is empty.")
            }

            onProgress(95, "Finalizing ${language.displayName} ${part.label}…")
            moveReplace(tmpFile, targetFile)

            val slotInfo = WhisperSlotInfo(
                language = language,
                part = part,
                originalFileName = displayName,
                storedFileName = storedName,
                filePath = targetFile.absolutePath,
                sizeBytes = copied,
                importedAtMillis = System.currentTimeMillis()
            )
            val updatedSlots = currentManifest.slots.toMutableMap()
            updatedSlots[WhisperOnnxManifest.slotKey(language, part)] = slotInfo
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
     * Streams a combined ZIP archive containing any subset or both Whisper ONNX models
     * (English & Hindi/Hinglish — Encoder + Decoder), auto-classifying each ONNX graph
     * regardless of filename, extension, or nested folder layout.
     */
    fun importFromZipUri(
        sourceUri: Uri,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): ImportOutcome {
        val dir = modelsDir
        val currentManifest = loadManifest()
        val archiveSize = queryFileSize(sourceUri)
        val candidates = mutableListOf<ExtractedCandidate>()
        val tempFilesToCleanup = mutableListOf<File>()

        try {
            onProgress(2, "Opening archive…")
            val rawStream = context.contentResolver.openInputStream(sourceUri)
                ?: return ImportOutcome(
                    success = false,
                    manifest = currentManifest,
                    importedCount = 0,
                    summaryMessage = "",
                    errorMessage = "Could not open the selected ZIP file."
                )

            val counting = CountingInputStream(BufferedInputStream(rawStream, IO_BUFFER_SIZE))
            ZipInputStream(counting).use { zis ->
                val buf = ByteArray(IO_BUFFER_SIZE)
                var entryIndex = 0
                var lastPct = -1

                while (true) {
                    if (isCancelled()) throw InterruptedException("Import cancelled.")
                    val entry = zis.nextEntry ?: break
                    val entryName = entry.name.replace('\\', '/')
                    if (entry.isDirectory || shouldSkipZipEntry(entryName)) {
                        zis.closeEntry()
                        continue
                    }

                    entryIndex++
                    val shortName = entryName.substringAfterLast('/')
                    val tmpFile = File(dir, "tmp_zip_${System.nanoTime()}_$entryIndex.part")
                    tempFilesToCleanup.add(tmpFile)

                    var written = 0L
                    FileOutputStream(tmpFile).use { fos ->
                        while (true) {
                            if (isCancelled()) throw InterruptedException("Import cancelled.")
                            val read = zis.read(buf)
                            if (read <= 0) break
                            fos.write(buf, 0, read)
                            written += read

                            val pct = if (archiveSize > 0L) {
                                ((counting.bytesRead.toDouble() / archiveSize.toDouble()) * 88.0)
                                    .roundToInt().coerceIn(3, 90)
                            } else {
                                (5 + entryIndex * 12).coerceAtMost(88)
                            }
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, "Extracting $shortName (${formatSizeMb(written)})…")
                            }
                        }
                        fos.fd.sync()
                    }
                    zis.closeEntry()

                    if (written < MIN_MODEL_BYTES) {
                        tmpFile.delete()
                        tempFilesToCleanup.remove(tmpFile)
                        continue
                    }

                    onProgress(
                        (lastPct.coerceAtLeast(10)).coerceAtMost(92),
                        "Inspecting $shortName…"
                    )
                    val summary = OnnxGraphInspector.inspect(tmpFile)
                    if (summary != null) {
                        candidates.add(
                            ExtractedCandidate(
                                entryPath = entryName,
                                fileName = shortName,
                                folderKey = entryName.substringBeforeLast('/', ""),
                                tempFile = tmpFile,
                                sizeBytes = written,
                                summary = summary,
                                part = detectPart(summary, entryName),
                                vocabSize = extractDecoderVocabSize(summary),
                                isQuantized = detectQuantized(summary),
                                hasKvCache = detectKvCache(summary)
                            )
                        )
                    } else {
                        tmpFile.delete()
                        tempFilesToCleanup.remove(tmpFile)
                    }
                }
            }

            if (candidates.isEmpty()) {
                return ImportOutcome(
                    success = false,
                    manifest = currentManifest,
                    importedCount = 0,
                    summaryMessage = "",
                    errorMessage = "No ONNX models found inside the archive.",
                    errorDetails = "Make sure the ZIP contains Whisper Encoder and Decoder ONNX files (any filename/folder is accepted)."
                )
            }

            onProgress(94, "Matching models to English & Hindi (Hinglish)…")
            val assignments = assignCandidates(candidates)

            if (assignments.isEmpty()) {
                return ImportOutcome(
                    success = false,
                    manifest = currentManifest,
                    importedCount = 0,
                    summaryMessage = "",
                    errorMessage = "Could not match ONNX encoder/decoder slots.",
                    errorDetails = "You can also tap any slot directly to import Encoder or Decoder files one by one."
                )
            }

            val updatedSlots = currentManifest.slots.toMutableMap()
            var importedCount = 0
            val importedLabels = mutableListOf<String>()

            for ((slotPair, candidate) in assignments) {
                val (lang, part) = slotPair
                val storedName = storedFileName(lang, part)
                val targetFile = File(dir, storedName)
                moveReplace(candidate.tempFile, targetFile)
                tempFilesToCleanup.remove(candidate.tempFile)

                updatedSlots[WhisperOnnxManifest.slotKey(lang, part)] = WhisperSlotInfo(
                    language = lang,
                    part = part,
                    originalFileName = candidate.fileName,
                    storedFileName = storedName,
                    filePath = targetFile.absolutePath,
                    sizeBytes = candidate.sizeBytes,
                    importedAtMillis = System.currentTimeMillis()
                )
                importedCount++
            }

            val updatedManifest = WhisperOnnxManifest(updatedSlots)
            saveManifest(updatedManifest)

            for (lang in CaptionLanguage.entries) {
                val gotEnc = assignments.containsKey(lang to WhisperOnnxPart.ENCODER)
                val gotDec = assignments.containsKey(lang to WhisperOnnxPart.DECODER)
                when {
                    gotEnc && gotDec -> importedLabels.add("${lang.displayName} (Enc+Dec)")
                    gotEnc -> importedLabels.add("${lang.displayName} (Enc)")
                    gotDec -> importedLabels.add("${lang.displayName} (Dec)")
                }
            }

            onProgress(100, "Import complete.")
            val summaryText = if (importedLabels.isNotEmpty()) {
                "Imported $importedCount model file${if (importedCount == 1) "" else "s"}: ${importedLabels.joinToString(", ")}."
            } else {
                "Imported $importedCount model files offline."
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
                errorMessage = "Failed to import models ZIP.",
                errorDetails = t.message
            )
        } finally {
            for (f in tempFilesToCleanup) {
                runCatching { if (f.exists()) f.delete() }
            }
        }
    }

    private data class ExtractedCandidate(
        val entryPath: String,
        val fileName: String,
        val folderKey: String,
        val tempFile: File,
        val sizeBytes: Long,
        val summary: OnnxGraphInspector.OnnxGraphSummary,
        val part: WhisperOnnxPart?,
        val vocabSize: Long?,
        val isQuantized: Boolean,
        val hasKvCache: Boolean
    )

    private fun detectPart(summary: OnnxGraphInspector.OnnxGraphSummary, entryPath: String): WhisperOnnxPart? {
        val inNames = summary.runtimeInputs.map { it.name.lowercase(Locale.US) }
        val outNames = summary.outputs.map { it.name.lowercase(Locale.US) }

        val isDecoderByGraph = inNames.any {
            it.contains("input_ids") || it.contains("encoder_hidden") || it.contains("past_key_values")
        } || outNames.any {
            it.contains("logits") || it.contains("present.")
        } || summary.outputs.any { out ->
            val lastDim = out.dims.lastOrNull()?.numericValue ?: 0L
            lastDim in 50_000L..53_000L
        }
        if (isDecoderByGraph) return WhisperOnnxPart.DECODER

        val isEncoderByGraph = inNames.any {
            it.contains("input_features") || it.contains("mel")
        } || summary.runtimeInputs.any { inp ->
            inp.rank == 3 && inp.dims.any { it.numericValue == 80L || it.numericValue == 128L }
        } || outNames.any {
            it.contains("last_hidden_state")
        }
        if (isEncoderByGraph) return WhisperOnnxPart.ENCODER

        val lower = entryPath.lowercase(Locale.US)
        return when {
            lower.contains("decoder") || Regex("(^|[_\\-/])dec([_\\-.]|$)").containsMatchIn(lower) ->
                WhisperOnnxPart.DECODER
            lower.contains("encoder") || Regex("(^|[_\\-/])enc([_\\-.]|$)").containsMatchIn(lower) ->
                WhisperOnnxPart.ENCODER
            else -> null
        }
    }

    private fun extractDecoderVocabSize(summary: OnnxGraphInspector.OnnxGraphSummary): Long? {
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
        val hasEnglish = ENGLISH_PATH_REGEX.containsMatchIn(norm)

        val matchCount = listOf(hasHindi, hasEnglish).count { it }
        if (matchCount != 1) return null
        return when {
            hasHindi -> CaptionLanguage.HINDI
            hasEnglish -> CaptionLanguage.ENGLISH
            else -> null
        }
    }

    /**
     * Multi-pass assignment of inspected ONNX graphs into `(CaptionLanguage, WhisperOnnxPart)` slots.
     * Supports standard folder layouts, completely renamed files, and partial ZIP updates.
     */
    private fun assignCandidates(
        rawCandidates: List<ExtractedCandidate>
    ): Map<Pair<CaptionLanguage, WhisperOnnxPart>, ExtractedCandidate> {
        val usable = rawCandidates.filter { it.part != null }
        val assigned = linkedMapOf<Pair<CaptionLanguage, WhisperOnnxPart>, ExtractedCandidate>()
        val usedCandidates = hashSetOf<ExtractedCandidate>()

        // Pass 1: Infer strong folder -> language associations from path hints and decoder vocab sizes
        val folderLangHint = hashMapOf<String, CaptionLanguage>()
        for (c in usable) {
            val pathLang = detectPathLanguageHint(c.entryPath)
            if (pathLang != null && c.folderKey.isNotEmpty()) {
                folderLangHint.putIfAbsent(c.folderKey, pathLang)
            }
        }
        // Decoder vocab 51864 unambiguously indicates English (whisper-small.en)
        for (c in usable) {
            if (c.part == WhisperOnnxPart.DECODER && c.vocabSize == 51_864L && c.folderKey.isNotEmpty()) {
                folderLangHint[c.folderKey] = CaptionLanguage.ENGLISH
            }
        }

        // Score every (candidate, language) pair
        data class ScoredMatch(
            val candidate: ExtractedCandidate,
            val language: CaptionLanguage,
            val part: WhisperOnnxPart,
            val score: Int
        )

        val scored = mutableListOf<ScoredMatch>()
        for (c in usable) {
            val part = c.part ?: continue
            val pathHint = detectPathLanguageHint(c.entryPath)
            val fHint = if (c.folderKey.isNotEmpty()) folderLangHint[c.folderKey] else null

            for (lang in CaptionLanguage.entries) {
                var score = 0
                if (pathHint == lang) score += 120
                else if (pathHint != null) score -= 60

                if (fHint == lang) score += 45

                if (part == WhisperOnnxPart.DECODER && c.vocabSize != null) {
                    when (c.vocabSize) {
                        51_864L -> {
                            score += if (lang == CaptionLanguage.ENGLISH) 110 else -120
                        }
                        51_865L -> {
                            score += if (lang == CaptionLanguage.ENGLISH) -120 else 40
                        }
                    }
                }

                // Architecture/quantization tie-breakers matching English (whisper-small.en)
                // and Hindi (altslate/whisper-small-hinglish merged KV-cache decoder)
                val isMergedKvDecoder = c.hasKvCache && part == WhisperOnnxPart.DECODER
                val isMediumQuantizedDecoder = c.isQuantized &&
                    part == WhisperOnnxPart.DECODER &&
                    c.sizeBytes > 215L * 1024L * 1024L
                val isSmallQuantizedDecoder = c.isQuantized &&
                    part == WhisperOnnxPart.DECODER &&
                    c.sizeBytes in 60L * 1024L * 1024L..215L * 1024L * 1024L

                if (isMergedKvDecoder && lang == CaptionLanguage.HINDI) score += 35
                if (isMediumQuantizedDecoder && lang == CaptionLanguage.HINDI) score += 20
                if (isSmallQuantizedDecoder && lang == CaptionLanguage.ENGLISH) score += 20

                scored.add(ScoredMatch(c, lang, part, score))
            }
        }

        // Greedy best-first assignment
        scored.sortByDescending { it.score }
        for (m in scored) {
            if (m.score <= 0) continue
            val key = m.language to m.part
            if (m.candidate in usedCandidates || key in assigned) continue
            assigned[key] = m.candidate
            usedCandidates.add(m.candidate)
        }

        // Pass 2: Pair any remaining encoder/decoder sharing a folder with an already-assigned sibling
        for (c in usable) {
            if (c in usedCandidates) continue
            val part = c.part ?: continue
            val siblingEntry = assigned.entries.firstOrNull { (k, v) ->
                c.folderKey.isNotEmpty() && v.folderKey == c.folderKey && k.second != part
            }
            if (siblingEntry != null) {
                val targetKey = siblingEntry.key.first to part
                if (targetKey !in assigned) {
                    assigned[targetKey] = c
                    usedCandidates.add(c)
                }
            }
        }

        // Pass 3: Place any leftover completely-renamed files into empty slots of the matching part
        for (c in usable) {
            if (c in usedCandidates) continue
            val part = c.part ?: continue
            val fallbackLang = when {
                c.vocabSize == 51_864L -> listOf(CaptionLanguage.ENGLISH, CaptionLanguage.HINDI)
                c.vocabSize == 51_865L || c.hasKvCache -> listOf(CaptionLanguage.HINDI, CaptionLanguage.ENGLISH)
                else -> listOf(CaptionLanguage.ENGLISH, CaptionLanguage.HINDI)
            }.firstOrNull { (it to part) !in assigned }
            if (fallbackLang != null) {
                assigned[fallbackLang to part] = c
                usedCandidates.add(c)
            }
        }

        return assigned
    }

    private fun shouldSkipZipEntry(entryPath: String): Boolean {
        val lower = entryPath.lowercase(Locale.US)
        val fileName = lower.substringAfterLast('/')
        if (lower.contains("__macosx/") || fileName.startsWith("._") || fileName == ".ds_store") {
            return true
        }
        val ext = fileName.substringAfterLast('.', missingDelimiterValue = "")
        return ext in SKIPPED_METADATA_EXTENSIONS
    }

    private fun moveReplace(src: File, dst: File) {
        if (dst.exists()) {
            dst.delete()
        }
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun storedFileName(language: CaptionLanguage, part: WhisperOnnxPart): String {
        return "whisper_${language.code}_${part.name.lowercase(Locale.US)}.onnx"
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
        private const val IO_BUFFER_SIZE = 1024 * 1024 // 1 MB streaming buffer
        private const val MIN_MODEL_BYTES = 64L * 1024L

        private val SKIPPED_METADATA_EXTENSIONS = setOf(
            "json", "txt", "md", "ini", "yaml", "yml", "xml", "csv",
            "py", "sh", "jpg", "jpeg", "png", "webp", "pdf", "srt", "gitattributes", "gitignore"
        )

        private val HINDI_PATH_REGEX = Regex("(^|[/_.\\-\\s])(hindi|hinglish|altslate|merged|hin|vasista|devanagari|hi)([/_.\\-\\s]|$)")
        private val ENGLISH_PATH_REGEX = Regex("(^|[/_.\\-\\s])(english|eng|small[._\\-]?en|en)([/_.\\-\\s]|$)")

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
