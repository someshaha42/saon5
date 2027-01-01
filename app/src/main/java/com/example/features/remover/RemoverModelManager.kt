package com.example.features.remover

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Manages single-ZIP import, content-based identification, persistent private storage,
 * manifest persistence, and generated PNG result persistence for the Remover tool.
 *
 * Strictly zero SHA-256 verification, zero filename/folder dependency, and Zip-Slip safe.
 */
class RemoverModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    val modelDir: File
        get() = File(context.filesDir, RemoverSpec.MODEL_DIR_NAME).apply { mkdirs() }

    val resultsDir: File
        get() = File(context.filesDir, RemoverSpec.RESULTS_DIR_NAME).apply { mkdirs() }

    private val manifestFile: File
        get() = File(modelDir, RemoverSpec.MANIFEST_FILE_NAME)

    private val resultsMetaFile: File
        get() = File(resultsDir, RemoverSpec.RESULTS_META_FILE_NAME)

    fun loadManifest(): RemoverManifest {
        val raw = runCatching {
            if (!manifestFile.exists()) return@runCatching null
            json.decodeFromString<RemoverManifest>(manifestFile.readText(Charsets.UTF_8))
        }.getOrNull() ?: return RemoverManifest()

        // Verify every marked-IMPORTED file still exists on disk
        val reconciled = raw.components.mapValues { (_, info) ->
            if (info.status == ComponentImportStatus.IMPORTED) {
                val f = info.storedFilePath?.let { File(it) }
                if (f != null && f.exists() && f.length() > 0L) info
                else info.copy(
                    status = ComponentImportStatus.MISSING,
                    errorDetail = "Stored file missing on disk"
                )
            } else {
                info
            }
        }
        return raw.copy(components = reconciled)
    }

    fun getComponentFile(role: RemoverComponentRole): File? {
        val info = loadManifest().component(role)
        if (info.status != ComponentImportStatus.IMPORTED) return null
        val file = info.storedFilePath?.let { File(it) } ?: return null
        return if (file.exists() && file.length() > 0L) file else null
    }

    fun readThirdPartyNotices(): String? {
        val file = getComponentFile(RemoverComponentRole.THIRD_PARTY_NOTICES) ?: return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    val builtInModelDir: File
        get() = File(context.filesDir, RemoverSpec.BUILTIN_U2NETP_DIR_NAME).apply { mkdirs() }

    val builtInU2NetPFile: File
        get() = File(builtInModelDir, RemoverSpec.BUILTIN_U2NETP_FILE_NAME)

    fun hasBuiltInU2NetPAsset(): Boolean {
        return runCatching {
            val entries = context.assets.list(RemoverSpec.BUILTIN_U2NETP_ASSET_DIR) ?: emptyArray()
            RemoverSpec.BUILTIN_U2NETP_FILE_NAME in entries
        }.getOrDefault(false)
    }

    /**
     * Copies the bundled U²-NetP ONNX model from APK assets to private app storage once,
     * atomically via a `.tmp` file so interrupted writes never corrupt the model.
     */
    fun ensureBuiltInU2NetPExtracted(): File? {
        val target = builtInU2NetPFile
        val expectedAssetSize = runCatching {
            context.assets.openFd(RemoverSpec.BUILTIN_U2NETP_ASSET_PATH).use { it.length }
        }.getOrDefault(-1L)

        val alreadyValid = target.exists() && target.length() > 0L &&
            (expectedAssetSize <= 0L || target.length() == expectedAssetSize)
        if (alreadyValid) return target

        if (!hasBuiltInU2NetPAsset()) return null

        val tmp = File(builtInModelDir, "${RemoverSpec.BUILTIN_U2NETP_FILE_NAME}.tmp")
        return try {
            context.assets.open(RemoverSpec.BUILTIN_U2NETP_ASSET_PATH).use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, bufferSize = 256 * 1024)
                }
            }
            if (tmp.length() <= 0L) {
                tmp.delete()
                return null
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            if (target.exists() && target.length() > 0L) target else null
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            null
        }
    }

    fun loadResults(): List<RemoverResultItem> {
        val list = runCatching {
            if (!resultsMetaFile.exists()) return@runCatching emptyList()
            json.decodeFromString<List<RemoverResultItem>>(resultsMetaFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
        return list.filter { File(it.outputPngPath).let { f -> f.exists() && f.length() > 0L } }
    }

    fun saveResults(results: List<RemoverResultItem>) {
        runCatching {
            val tmp = File(resultsDir, "${RemoverSpec.RESULTS_META_FILE_NAME}.tmp")
            tmp.writeText(json.encodeToString(results), Charsets.UTF_8)
            tmp.renameTo(resultsMetaFile)
        }
    }

    fun createOutputPngFile(id: String): File {
        return File(resultsDir, "remover_$id.png")
    }

    /**
     * Imports all 6 required withoutBG Open Weights v4 files from a single user-selected
     * ZIP archive, regardless of ZIP filename, internal folder nesting, or entry filenames
     * (including `.bin` files containing ONNX graphs).
     */
    fun importFromZipUri(
        zipUri: Uri,
        isCancelled: () -> Boolean = { false },
        onProgress: (Int, String) -> Unit
    ): RemoverManifest {
        val archiveDisplayName = queryDisplayName(zipUri)
        val tmpRoot = File(context.cacheDir, "remover_zip_tmp_${UUID.randomUUID()}").apply { mkdirs() }
        val buffer = ByteArray(512 * 1024)

        data class ExtractedEntry(
            val entryPath: String,
            val tempFile: File,
            val sizeBytes: Long
        )

        val extracted = mutableListOf<ExtractedEntry>()
        val ignoredFiles = mutableListOf<String>()
        val classified = linkedMapOf<RemoverComponentRole, ImportedComponentInfo>()
        val sidecarTexts = mutableListOf<Pair<ExtractedEntry, String>>()
        val textCandidates = mutableListOf<Pair<ExtractedEntry, String>>()
        val onnxCandidates = mutableListOf<Pair<ExtractedEntry, OnnxGraphInspector.OnnxGraphSummary>>()

        try {
            onProgress(3, "Checking ZIP archive…")
            if (!isValidZipStream(zipUri)) {
                throw IOException("Selected file is not a valid ZIP archive. Please select a single ZIP containing the 6 pipeline files.")
            }

            onProgress(8, "Extracting archive entries…")
            var entryIndex = 0
            context.contentResolver.openInputStream(zipUri)?.use { rawIn ->
                ZipInputStream(BufferedInputStream(rawIn, 256 * 1024)).use { zis ->
                    while (true) {
                        if (isCancelled()) throw InterruptedException("Import cancelled")
                        val entry = zis.nextEntry ?: break
                        val rawName = entry.name ?: continue
                        val normalizedName = rawName.replace('\\', '/')
                        if (entry.isDirectory ||
                            normalizedName.startsWith("__MACOSX/") ||
                            normalizedName.contains("/__MACOSX/") ||
                            normalizedName.substringAfterLast('/').startsWith(".")
                        ) {
                            zis.closeEntry()
                            continue
                        }

                        // Zip-Slip safe destination using a flat UUID filename inside tmpRoot
                        entryIndex++
                        val safeTemp = File(tmpRoot, "entry_$entryIndex.dat")
                        val displayEntry = normalizedName.trimStart('/')
                        var written = 0L
                        onProgress(
                            (10 + (entryIndex.coerceAtMost(10) * 4)).coerceAtMost(55),
                            "Extracting $displayEntry…"
                        )
                        FileOutputStream(safeTemp).use { out ->
                            while (true) {
                                if (isCancelled()) throw InterruptedException("Import cancelled")
                                val read = zis.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                written += read
                            }
                        }
                        zis.closeEntry()

                        if (written > 0L) {
                            extracted.add(ExtractedEntry(displayEntry, safeTemp, written))
                        } else {
                            safeTemp.delete()
                        }
                    }
                }
            } ?: throw IOException("Unable to open the selected ZIP archive.")

            if (extracted.isEmpty()) {
                throw IOException("The selected ZIP archive is empty.")
            }

            // Pass 1: Identify text/JSON files first (sidecar metadata, version config, notices)
            onProgress(60, "Inspecting metadata & notices…")
            for (item in extracted) {
                if (isCancelled()) throw InterruptedException("Import cancelled")
                // Only probe small/medium files (< 8 MB) as UTF-8 text/JSON
                if (item.sizeBytes <= 8L * 1024L * 1024L && isLikelyUtf8Text(item.tempFile)) {
                    val content = runCatching { item.tempFile.readText(Charsets.UTF_8) }.getOrNull()
                    if (!content.isNullOrBlank()) {
                        val jsonObj = WithoutBgSidecarParser.tryParseJsonObject(content)
                        when {
                            jsonObj != null && WithoutBgSidecarParser.isSidecarMetadataJson(jsonObj) -> {
                                sidecarTexts.add(item to content)
                            }
                            jsonObj != null && WithoutBgSidecarParser.isVersionConfigJson(jsonObj) -> {
                                val parsed = WithoutBgSidecarParser.parseVersionConfig(jsonObj)
                                if (RemoverComponentRole.VERSION_CONFIG !in classified) {
                                    val dest = moveIntoModelDir(item.tempFile, RemoverSpec.FILE_CONFIG)
                                    classified[RemoverComponentRole.VERSION_CONFIG] = ImportedComponentInfo(
                                        role = RemoverComponentRole.VERSION_CONFIG,
                                        status = ComponentImportStatus.IMPORTED,
                                        originalEntryPath = item.entryPath,
                                        storedFileName = dest.name,
                                        storedFilePath = dest.absolutePath,
                                        sizeBytes = dest.length(),
                                        summary = parsed.summary,
                                        importedAtMillis = System.currentTimeMillis()
                                    )
                                } else {
                                    ignoredFiles.add(item.entryPath)
                                }
                            }
                            WithoutBgSidecarParser.isThirdPartyNoticesText(content) -> {
                                textCandidates.add(item to content)
                            }
                            else -> {
                                textCandidates.add(item to content)
                            }
                        }
                        continue
                    }
                }

                // Pass 1b: Stream-inspect binary files as ONNX protobuf graphs (even if named .bin!)
                onProgress(68, "Inspecting graph structure of ${item.entryPath}…")
                val onnxSummary = OnnxGraphInspector.inspect(item.tempFile)
                if (onnxSummary != null) {
                    onnxCandidates.add(item to onnxSummary)
                } else {
                    ignoredFiles.add(item.entryPath)
                }
            }

            // Pick best sidecar metadata JSON (prefer the one with richer router/model metadata)
            var sidecarHints: SidecarRoleHints? = null
            var detectedVersion = RemoverSpec.EXPECTED_VERSION
            if (sidecarTexts.isNotEmpty()) {
                val best = sidecarTexts.maxByOrNull { (_, text) ->
                    val obj = WithoutBgSidecarParser.tryParseJsonObject(text)
                    val score = (if (text.contains("router", true)) 3 else 0) +
                        (if (text.contains("birefnet", true)) 2 else 0) +
                        (if (text.contains("matting", true)) 2 else 0) +
                        (if (text.contains("backbone", true)) 2 else 0) +
                        (obj?.size ?: 0)
                    score
                }!!
                val obj = WithoutBgSidecarParser.tryParseJsonObject(best.second)
                if (obj != null) {
                    val parsedSidecar = WithoutBgSidecarParser.parseSidecarObject(obj)
                    sidecarHints = parsedSidecar.toRoleHints()
                    detectedVersion = parsedSidecar.version
                    val dest = moveIntoModelDir(best.first.tempFile, RemoverSpec.FILE_SIDECAR)
                    classified[RemoverComponentRole.SIDECAR_METADATA] = ImportedComponentInfo(
                        role = RemoverComponentRole.SIDECAR_METADATA,
                        status = ComponentImportStatus.IMPORTED,
                        originalEntryPath = best.first.entryPath,
                        storedFileName = dest.name,
                        storedFilePath = dest.absolutePath,
                        sizeBytes = dest.length(),
                        summary = parsedSidecar.rawSummary,
                        importedAtMillis = System.currentTimeMillis()
                    )
                }
                sidecarTexts.filter { it.first != best.first }.forEach { ignoredFiles.add(it.first.entryPath) }
            }

            // Pick Third-party Notices from text candidates
            if (textCandidates.isNotEmpty()) {
                val noticesCandidate = textCandidates.firstOrNull { (_, txt) ->
                    WithoutBgSidecarParser.isThirdPartyNoticesText(txt)
                }
                if (noticesCandidate != null) {
                    val dest = moveIntoModelDir(noticesCandidate.first.tempFile, RemoverSpec.FILE_NOTICES)
                    val lineCount = noticesCandidate.second.lineSequence().count()
                    classified[RemoverComponentRole.THIRD_PARTY_NOTICES] = ImportedComponentInfo(
                        role = RemoverComponentRole.THIRD_PARTY_NOTICES,
                        status = ComponentImportStatus.IMPORTED,
                        originalEntryPath = noticesCandidate.first.entryPath,
                        storedFileName = dest.name,
                        storedFilePath = dest.absolutePath,
                        sizeBytes = dest.length(),
                        summary = "$lineCount lines • license notices retained",
                        importedAtMillis = System.currentTimeMillis()
                    )
                }
                textCandidates.filter { it != noticesCandidate }.forEach { ignoredFiles.add(it.first.entryPath) }
            }

            // Pass 2: Classify all ONNX graphs by actual internal architecture & tensor interfaces
            onProgress(82, "Assigning ONNX model roles…")
            val unassignedOnnx = mutableListOf<Pair<ExtractedEntry, OnnxGraphInspector.OnnxGraphSummary>>()
            for ((entry, summary) in onnxCandidates) {
                if (isCancelled()) throw InterruptedException("Import cancelled")
                when (val result = OnnxGraphInspector.classifyGraph(summary, sidecarHints)) {
                    is OnnxGraphInspector.OnnxRoleClassification.Recognized -> {
                        if (result.role !in classified) {
                            val dest = moveIntoModelDir(entry.tempFile, result.role.canonicalFileName)
                            classified[result.role] = ImportedComponentInfo(
                                role = result.role,
                                status = ComponentImportStatus.IMPORTED,
                                originalEntryPath = entry.entryPath,
                                storedFileName = dest.name,
                                storedFilePath = dest.absolutePath,
                                sizeBytes = dest.length(),
                                summary = result.reason,
                                tensorSignature = summary.shortSignature(),
                                importedAtMillis = System.currentTimeMillis()
                            )
                        } else {
                            ignoredFiles.add("${entry.entryPath} (duplicate ${result.role.displayTitle})")
                        }
                    }
                    is OnnxGraphInspector.OnnxRoleClassification.IgnoredOptional -> {
                        ignoredFiles.add("${entry.entryPath} (${result.reason})")
                    }
                    is OnnxGraphInspector.OnnxRoleClassification.Unknown -> {
                        unassignedOnnx.add(entry to summary)
                    }
                }
            }

            // Gentle structural tie-breaker if exactly one missing ONNX role remains
            // and we have a single valid unassigned ONNX graph matching input/output rank
            val missingOnnxRoles = listOf(
                RemoverComponentRole.BACKBONE,
                RemoverComponentRole.MATTING,
                RemoverComponentRole.BIREFNET
            ).filter { it !in classified }

            if (unassignedOnnx.isNotEmpty() && missingOnnxRoles.isNotEmpty()) {
                for ((entry, summary) in unassignedOnnx) {
                    val fallbackRole = missingOnnxRoles.firstOrNull { role ->
                        role !in classified && when (role) {
                            RemoverComponentRole.BACKBONE -> summary.outputs.size >= 3 && summary.runtimeInputs.size == 1
                            RemoverComponentRole.MATTING -> summary.runtimeInputs.size >= 2 && summary.outputs.isNotEmpty()
                            RemoverComponentRole.BIREFNET -> summary.runtimeInputs.size == 1 && summary.outputs.isNotEmpty()
                            else -> false
                        }
                    }
                    if (fallbackRole != null) {
                        val dest = moveIntoModelDir(entry.tempFile, fallbackRole.canonicalFileName)
                        classified[fallbackRole] = ImportedComponentInfo(
                            role = fallbackRole,
                            status = ComponentImportStatus.IMPORTED,
                            originalEntryPath = entry.entryPath,
                            storedFileName = dest.name,
                            storedFilePath = dest.absolutePath,
                            sizeBytes = dest.length(),
                            summary = "Identified by ONNX tensor interface",
                            tensorSignature = summary.shortSignature(),
                            importedAtMillis = System.currentTimeMillis()
                        )
                    } else {
                        ignoredFiles.add(entry.entryPath)
                    }
                }
            }

            // Build complete manifest with independent status for all 6 required components
            val existing = loadManifest()
            val merged = linkedMapOf<String, ImportedComponentInfo>()
            for (role in RemoverComponentRole.entries) {
                val newly = classified[role]
                merged[role.name] = newly ?: run {
                    val prev = existing.component(role)
                    if (prev.status == ComponentImportStatus.IMPORTED) prev
                    else ImportedComponentInfo(
                        role = role,
                        status = ComponentImportStatus.MISSING,
                        errorDetail = "Not found in imported ZIP"
                    )
                }
            }

            val configVer = classified[RemoverComponentRole.VERSION_CONFIG]
                ?.storedFilePath
                ?.let { WithoutBgSidecarParser.parseVersionConfig(File(it))?.version }
                ?: detectedVersion

            val manifest = RemoverManifest(
                version = configVer,
                sourceArchiveName = archiveDisplayName,
                importedAtMillis = System.currentTimeMillis(),
                ignoredFiles = ignoredFiles,
                components = merged
            )

            onProgress(96, "Saving pipeline manifest…")
            persistManifest(manifest)
            onProgress(100, "Import complete (${manifest.importedCount}/6 ready)")
            return manifest
        } finally {
            runCatching { tmpRoot.deleteRecursively() }
        }
    }

    private fun moveIntoModelDir(source: File, canonicalFileName: String): File {
        val dest = File(modelDir, canonicalFileName)
        val staging = File(modelDir, "$canonicalFileName.staging")
        if (staging.exists()) staging.delete()
        if (!source.renameTo(staging)) {
            source.inputStream().use { input ->
                FileOutputStream(staging).use { output ->
                    input.copyTo(output, bufferSize = 512 * 1024)
                }
            }
            source.delete()
        }
        if (dest.exists()) dest.delete()
        if (!staging.renameTo(dest)) {
            staging.copyTo(dest, overwrite = true)
            staging.delete()
        }
        return dest
    }

    private fun persistManifest(manifest: RemoverManifest) {
        val tmp = File(modelDir, "${RemoverSpec.MANIFEST_FILE_NAME}.tmp")
        tmp.writeText(json.encodeToString(manifest), Charsets.UTF_8)
        if (manifestFile.exists()) manifestFile.delete()
        if (!tmp.renameTo(manifestFile)) {
            tmp.copyTo(manifestFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun isValidZipStream(uri: Uri): Boolean {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(4)
                val read = input.read(header)
                read >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                    ((header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                        (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                        (header[2] == 0x07.toByte() && header[3] == 0x08.toByte()))
            } ?: false
        }.getOrDefault(false)
    }

    private fun isLikelyUtf8Text(file: File): Boolean {
        return runCatching {
            FileInputStream(file).use { input ->
                val buf = ByteArray(minOf(4096L, file.length()).toInt())
                val n = input.read(buf)
                if (n <= 0) return@use false
                var controlCount = 0
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xFF
                    if (b == 0) return@use false // NUL byte => binary file
                    if (b < 0x09 || (b in 0x0E..0x1F)) controlCount++
                }
                controlCount <= (n / 20)
            }
        }.getOrDefault(false)
    }

    private fun queryDisplayName(uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "archive.zip"
    }

    companion object {
        fun formatSize(bytes: Long): String {
            if (bytes <= 0L) return "0 KB"
            val gb = bytes / (1024.0 * 1024.0 * 1024.0)
            val mb = bytes / (1024.0 * 1024.0)
            return when {
                gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
                mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
                else -> "${(bytes / 1024.0).toInt().coerceAtLeast(1)} KB"
            }
        }
    }
}
