package com.example.features.tts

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
 * Manages the user-imported Kokoro-82M ONNX models (`model.onnx` Standard FP32 and/or
 * `model_quantized.onnx` Quantized INT8) in app-private storage (`filesDir/kokoro_tts/`).
 *
 * Guarantees:
 * - Works seamlessly when ONLY ONE model is imported (either Standard OR Quantized) OR when BOTH are imported.
 * - Accepts `.onnx` files directly OR `.zip` archives containing one or both models.
 * - Auto-classifies Standard vs Quantized via `OnnxGraphInspector.inspect(file)` + filename/size hints,
 *   with zero strict SHA-256 or exact filename rejections.
 * - Streams directly into `filesDir/kokoro_tts/` with a 1 MB buffer so ~325 MB models import reliably.
 */
class TtsModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    val modelsDir: File
        get() = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private val manifestFile: File
        get() = File(modelsDir, MANIFEST_NAME)

    fun isBuiltInVoiceReady(): Boolean = runCatching {
        context.assets.open(BUILT_IN_VOICE_ASSET).use { it.read() >= 0 }
    }.getOrDefault(false)

    fun loadManifest(): KokoroModelManifest {
        val f = manifestFile
        if (!f.isFile) return KokoroModelManifest()
        val decoded = runCatching {
            json.decodeFromString<KokoroModelManifest>(f.readText(Charsets.UTF_8))
        }.getOrDefault(KokoroModelManifest())

        val validSlots = decoded.slots.filterValues { slot ->
            val file = File(slot.filePath)
            file.isFile && file.length() > MIN_MODEL_BYTES
        }
        val activeId = when {
            decoded.activeVariantId != null && validSlots.containsKey(decoded.activeVariantId) -> decoded.activeVariantId
            validSlots.isNotEmpty() -> validSlots.keys.first()
            else -> null
        }
        val reconciled = KokoroModelManifest(slots = validSlots, activeVariantId = activeId)
        if (reconciled != decoded) {
            saveManifest(reconciled)
        }
        return reconciled
    }

    private fun saveManifest(manifest: KokoroModelManifest) {
        modelsDir.mkdirs()
        val tmp = File(modelsDir, "$MANIFEST_NAME.tmp")
        tmp.writeText(json.encodeToString(KokoroModelManifest.serializer(), manifest), Charsets.UTF_8)
        if (!tmp.renameTo(manifestFile)) {
            manifestFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun selectActiveVariant(variant: KokoroModelVariant): KokoroModelManifest {
        val current = loadManifest()
        if (!current.isReady(variant)) return current
        val updated = current.copy(activeVariantId = variant.id)
        saveManifest(updated)
        return updated
    }

    fun removeVariant(variant: KokoroModelVariant): KokoroModelManifest {
        val current = loadManifest()
        val slot = current.getSlot(variant)
        if (slot != null) {
            runCatching { File(slot.filePath).delete() }
        }
        val remaining = current.slots.toMutableMap().apply { remove(variant.id) }
        val nextActive = when {
            current.activeVariantId != variant.id && current.activeVariantId in remaining -> current.activeVariantId
            else -> remaining.keys.firstOrNull()
        }
        val updated = KokoroModelManifest(slots = remaining, activeVariantId = nextActive)
        saveManifest(updated)
        return updated
    }

    fun getActiveModelFile(manifest: KokoroModelManifest): Pair<KokoroModelVariant, File>? {
        val active = manifest.resolveActiveVariant() ?: return null
        val slot = manifest.getSlot(active) ?: return null
        val f = File(slot.filePath)
        return if (f.isFile && f.length() > MIN_MODEL_BYTES) active to f else null
    }

    data class ImportOutcome(
        val success: Boolean,
        val manifest: KokoroModelManifest,
        val importedVariants: List<KokoroModelVariant>,
        val summaryMessage: String,
        val errorMessage: String? = null,
        val errorDetails: String? = null
    )

    /**
     * Smart importer: handles a single `.onnx` file (auto-detected OR forced into [explicitVariant])
     * or a `.zip` archive containing one or both Kokoro-82M ONNX models.
     */
    fun importFromUri(
        sourceUri: Uri,
        explicitVariant: KokoroModelVariant?,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): ImportOutcome {
        val displayName = queryDisplayName(sourceUri) ?: "kokoro_model.onnx"
        val isZipByName = displayName.lowercase(Locale.US).endsWith(".zip")
        val looksZip = isZipByName || sniffIsZip(sourceUri)

        return if (looksZip && explicitVariant == null) {
            importFromZip(sourceUri, isCancelled, onProgress)
        } else if (looksZip) {
            importFromZip(sourceUri, isCancelled, onProgress)
        } else {
            importSingleFile(sourceUri, displayName, explicitVariant, isCancelled, onProgress)
        }
    }

    private fun importSingleFile(
        sourceUri: Uri,
        displayName: String,
        explicitVariant: KokoroModelVariant?,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): ImportOutcome {
        val dir = modelsDir
        val current = loadManifest()
        val totalSize = queryFileSize(sourceUri)
        val tmpFile = File(dir, "tmp_tts_${System.nanoTime()}.part")

        try {
            onProgress(3, "Opening $displayName…")
            val input = context.contentResolver.openInputStream(sourceUri)
                ?: return ImportOutcome(
                    success = false,
                    manifest = current,
                    importedVariants = emptyList(),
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
                                ((copied.toDouble() / totalSize.toDouble()) * 88.0).roundToInt().coerceIn(5, 88)
                            } else {
                                (10 + (copied / (12L * 1024L * 1024L)).toInt() * 5).coerceAtMost(88)
                            }
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, "Importing $displayName (${formatSizeMb(copied)})…")
                            }
                        }
                        fos.fd.sync()
                    }
                }
            }

            if (copied < MIN_MODEL_BYTES) {
                throw IOException("Selected file is too small to be a Kokoro-82M ONNX model.")
            }

            onProgress(92, "Inspecting ONNX graph…")
            val summary = OnnxGraphInspector.inspect(tmpFile)
            val resolvedVariant = explicitVariant ?: classifyVariant(summary, displayName, copied)

            val targetFile = File(dir, resolvedVariant.storedFileName)
            moveReplace(tmpFile, targetFile)

            val slots = current.slots.toMutableMap()
            slots[resolvedVariant.id] = KokoroModelSlot(
                variant = resolvedVariant,
                originalFileName = displayName,
                filePath = targetFile.absolutePath,
                sizeBytes = copied,
                importedAtMillis = System.currentTimeMillis()
            )
            val updated = KokoroModelManifest(
                slots = slots,
                activeVariantId = resolvedVariant.id
            )
            saveManifest(updated)
            onProgress(100, "${resolvedVariant.shortName} model ready.")

            return ImportOutcome(
                success = true,
                manifest = updated,
                importedVariants = listOf(resolvedVariant),
                summaryMessage = "${resolvedVariant.displayName} imported (${formatSizeMb(copied)})."
            )
        } catch (_: InterruptedException) {
            tmpFile.delete()
            return ImportOutcome(
                success = false,
                manifest = current,
                importedVariants = emptyList(),
                summaryMessage = "",
                errorMessage = "Model import cancelled."
            )
        } catch (t: Throwable) {
            tmpFile.delete()
            return ImportOutcome(
                success = false,
                manifest = current,
                importedVariants = emptyList(),
                summaryMessage = "",
                errorMessage = "Could not import model.",
                errorDetails = t.message
            )
        }
    }

    private fun importFromZip(
        sourceUri: Uri,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): ImportOutcome {
        val dir = modelsDir
        val current = loadManifest()
        val archiveSize = queryFileSize(sourceUri)
        val tempFiles = mutableListOf<File>()
        val importedMap = linkedMapOf<KokoroModelVariant, KokoroModelSlot>()

        try {
            onProgress(2, "Opening ZIP archive…")
            val raw = context.contentResolver.openInputStream(sourceUri)
                ?: return ImportOutcome(
                    success = false,
                    manifest = current,
                    importedVariants = emptyList(),
                    summaryMessage = "",
                    errorMessage = "Could not open the selected ZIP file."
                )

            val counting = CountingInputStream(BufferedInputStream(raw, IO_BUFFER_SIZE))
            ZipInputStream(counting).use { zis ->
                val buf = ByteArray(IO_BUFFER_SIZE)
                var idx = 0
                var lastPct = -1

                while (true) {
                    if (isCancelled()) throw InterruptedException("Import cancelled.")
                    val entry = zis.nextEntry ?: break
                    val entryPath = entry.name.replace('\\', '/')
                    val shortName = entryPath.substringAfterLast('/')
                    val lower = shortName.lowercase(Locale.US)
                    if (entry.isDirectory || lower.startsWith("._") || entryPath.lowercase(Locale.US).contains("__macosx/")) {
                        zis.closeEntry()
                        continue
                    }
                    val ext = lower.substringAfterLast('.', "")
                    if (ext in SKIPPED_EXTENSIONS) {
                        zis.closeEntry()
                        continue
                    }

                    idx++
                    val tmpFile = File(dir, "tmp_tts_zip_${System.nanoTime()}_$idx.part")
                    tempFiles.add(tmpFile)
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
                                    .roundToInt().coerceIn(4, 88)
                            } else {
                                (10 + idx * 25).coerceAtMost(88)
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
                        tempFiles.remove(tmpFile)
                        continue
                    }

                    onProgress(lastPct.coerceIn(15, 92), "Inspecting $shortName…")
                    val summary = OnnxGraphInspector.inspect(tmpFile)
                    if (summary == null && !lower.endsWith(".onnx")) {
                        tmpFile.delete()
                        tempFiles.remove(tmpFile)
                        continue
                    }

                    val variant = classifyVariant(summary, entryPath, written)
                    val target = File(dir, variant.storedFileName)
                    moveReplace(tmpFile, target)
                    tempFiles.remove(tmpFile)

                    importedMap[variant] = KokoroModelSlot(
                        variant = variant,
                        originalFileName = shortName,
                        filePath = target.absolutePath,
                        sizeBytes = written,
                        importedAtMillis = System.currentTimeMillis()
                    )
                }
            }

            if (importedMap.isEmpty()) {
                return ImportOutcome(
                    success = false,
                    manifest = current,
                    importedVariants = emptyList(),
                    summaryMessage = "",
                    errorMessage = "No Kokoro ONNX model found in the ZIP archive.",
                    errorDetails = "Select model.onnx, model_quantized.onnx, or a ZIP containing one or both."
                )
            }

            val mergedSlots = current.slots.toMutableMap()
            importedMap.forEach { (variant, slot) -> mergedSlots[variant.id] = slot }
            val nextActive = current.activeVariantId?.takeIf { it in mergedSlots }
                ?: importedMap.keys.first().id

            val updated = KokoroModelManifest(slots = mergedSlots, activeVariantId = nextActive)
            saveManifest(updated)
            val labels = importedMap.keys.joinToString(" & ") { it.shortName }
            onProgress(100, "Imported $labels.")

            return ImportOutcome(
                success = true,
                manifest = updated,
                importedVariants = importedMap.keys.toList(),
                summaryMessage = "Imported $labels model${if (importedMap.size > 1) "s" else ""}."
            )
        } catch (_: InterruptedException) {
            return ImportOutcome(
                success = false,
                manifest = current,
                importedVariants = emptyList(),
                summaryMessage = "",
                errorMessage = "Model import cancelled."
            )
        } catch (t: Throwable) {
            return ImportOutcome(
                success = false,
                manifest = current,
                importedVariants = emptyList(),
                summaryMessage = "",
                errorMessage = "Failed to import ZIP archive.",
                errorDetails = t.message
            )
        } finally {
            for (f in tempFiles) {
                runCatching { if (f.exists()) f.delete() }
            }
        }
    }

    private fun classifyVariant(
        summary: OnnxGraphInspector.OnnxGraphSummary?,
        nameOrPath: String,
        sizeBytes: Long
    ): KokoroModelVariant {
        val lower = nameOrPath.lowercase(Locale.US)
        if (lower.contains("quant") || lower.contains("int8") || lower.contains("uint8") || lower.contains("_q8") || lower.contains("_q4")) {
            return KokoroModelVariant.QUANTIZED
        }
        val hasQuantOps = summary?.opTypes?.keys?.any { op ->
            op.contains("Quant", ignoreCase = true) ||
                op.contains("Integer", ignoreCase = true) ||
                op.contains("QLinear", ignoreCase = true) ||
                op.contains("MatMulNBits", ignoreCase = true)
        } == true
        if (hasQuantOps) return KokoroModelVariant.QUANTIZED

        // Size heuristic: Kokoro-82M quantized is ~92 MB, full FP32 is ~325 MB
        return if (sizeBytes in 1L..(185L * 1024L * 1024L)) {
            KokoroModelVariant.QUANTIZED
        } else {
            KokoroModelVariant.STANDARD
        }
    }

    private fun sniffIsZip(uri: Uri): Boolean = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val hdr = ByteArray(4)
            val n = stream.read(hdr)
            n == 4 && hdr[0] == 0x50.toByte() && hdr[1] == 0x4B.toByte() &&
                (hdr[2] == 0x03.toByte() || hdr[2] == 0x05.toByte() || hdr[2] == 0x07.toByte())
        } ?: false
    }.getOrDefault(false)

    private fun moveReplace(src: File, dst: File) {
        if (dst.exists()) dst.delete()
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
        const val DIR_NAME = "kokoro_tts"
        const val MANIFEST_NAME = "kokoro_manifest.json"
        const val BUILT_IN_VOICE_ASSET = "kokoro_tts/af_sarah.bin"

        private const val IO_BUFFER_SIZE = 1024 * 1024
        private const val MIN_MODEL_BYTES = 1024L * 1024L // 1 MB minimum

        private val SKIPPED_EXTENSIONS = setOf(
            "json", "txt", "md", "bin", "jpg", "jpeg", "png", "webp", "wav", "mp3", "py", "sh", "yaml", "yml"
        )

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
