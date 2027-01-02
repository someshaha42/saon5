package com.example.features.remover

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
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
        if (!manifestFile.exists()) return RemoverManifest()
        val rawText = runCatching { manifestFile.readText(Charsets.UTF_8) }.getOrNull() ?: return RemoverManifest()
        val raw = runCatching {
            json.decodeFromString<RemoverManifest>(rawText)
        }.getOrElse {
            // Migrate manifests saved when SIDECAR_METADATA / VERSION_CONFIG / THIRD_PARTY_NOTICES existed
            runCatching {
                val root = json.parseToJsonElement(rawText) as? JsonObject ?: return@runCatching null
                val validRoleNames = RemoverComponentRole.entries.map { it.name }.toSet()
                val rawComponents = (root["components"] as? JsonObject).orEmpty()
                val migrated = linkedMapOf<String, ImportedComponentInfo>()
                for ((key, value) in rawComponents) {
                    if (key in validRoleNames) {
                        runCatching { json.decodeFromJsonElement<ImportedComponentInfo>(value) }
                            .getOrNull()
                            ?.let { migrated[key] = it }
                    }
                }
                RemoverManifest(
                    version = (root["version"]?.toString()?.trim('"')) ?: "",
                    sourceArchiveName = (root["sourceArchiveName"]?.toString()?.trim('"')) ?: "",
                    components = migrated
                )
            }.getOrNull()
        } ?: return RemoverManifest()

        // Verify every marked-IMPORTED file still exists on disk and keep only the 3 ONNX roles
        val validRoleNames = RemoverComponentRole.entries.map { it.name }.toSet()
        val reconciled = raw.components
            .filterKeys { it in validRoleNames }
            .mapValues { (_, info) ->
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

    fun cleanupLegacyArtifacts() {
        runCatching {
            File(context.filesDir, "remover_u2netp").deleteRecursively()
            listOf(
                "withoutbg-open-weights.onnx.json",
                "config.json",
                "THIRD_PARTY_NOTICES.md"
            ).forEach { name ->
                val f = File(modelDir, name)
                if (f.exists()) f.delete()
            }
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
     * Imports the 3 required withoutBG Open Weights v4 ONNX models from either
     * a single ZIP archive or one/more selected ONNX model files.
     */
    fun importFromUris(
        uris: List<Uri>,
        isCancelled: () -> Boolean = { false },
        onProgress: (Int, String) -> Unit
    ): RemoverManifest {
        if (uris.isEmpty()) {
            throw IOException("No files selected for import.")
        }
        if (uris.size == 1 && isValidZipStream(uris.first())) {
            return importFromZipUri(uris.first(), isCancelled, onProgress)
        }

        val tmpRoot = File(context.cacheDir, "remover_import_tmp_${UUID.randomUUID()}").apply { mkdirs() }
        val buffer = ByteArray(512 * 1024)
        val classified = linkedMapOf<RemoverComponentRole, ImportedComponentInfo>()
        val ignoredFiles = mutableListOf<String>()
        val unassignedOnnx = mutableListOf<Pair<String, Pair<File, OnnxGraphInspector.OnnxGraphSummary>>>()
        var latestManifest: RemoverManifest? = null

        try {
            uris.forEachIndexed { idx, uri ->
                if (isCancelled()) throw InterruptedException("Import cancelled")
                val displayName = queryDisplayName(uri)
                val basePct = ((idx * 80) / uris.size.coerceAtLeast(1)).coerceIn(5, 80)
                if (isValidZipStream(uri)) {
                    latestManifest = importFromZipUri(uri, isCancelled) { pct, stage ->
                        onProgress(pct, stage)
                    }
                    return@forEachIndexed
                }

                onProgress(basePct, "Reading $displayName…")
                val tempFile = File(tmpRoot, "picked_$idx.dat")
                var written = 0L
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tempFile).use { out ->
                        while (true) {
                            if (isCancelled()) throw InterruptedException("Import cancelled")
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            written += read
                        }
                    }
                } ?: throw IOException("Unable to open $displayName.")

                if (written <= 0L) {
                    tempFile.delete()
                    ignoredFiles.add(displayName)
                    return@forEachIndexed
                }

                onProgress((basePct + 10).coerceAtMost(85), "Inspecting ONNX graph in $displayName…")
                val onnxSummary = OnnxGraphInspector.inspect(tempFile)
                if (onnxSummary == null) {
                    tempFile.delete()
                    ignoredFiles.add(displayName)
                    return@forEachIndexed
                }

                when (val result = OnnxGraphInspector.classifyGraph(onnxSummary, null)) {
                    is OnnxGraphInspector.OnnxRoleClassification.Recognized -> {
                        if (result.role !in classified) {
                            val dest = moveIntoModelDir(tempFile, result.role.canonicalFileName)
                            classified[result.role] = ImportedComponentInfo(
                                role = result.role,
                                status = ComponentImportStatus.IMPORTED,
                                originalEntryPath = displayName,
                                storedFileName = dest.name,
                                storedFilePath = dest.absolutePath,
                                sizeBytes = dest.length(),
                                summary = result.reason,
                                tensorSignature = onnxSummary.shortSignature(),
                                importedAtMillis = System.currentTimeMillis()
                            )
                        } else {
                            tempFile.delete()
                            ignoredFiles.add("$displayName (duplicate ${result.role.displayTitle})")
                        }
                    }
                    is OnnxGraphInspector.OnnxRoleClassification.IgnoredOptional -> {
                        tempFile.delete()
                        ignoredFiles.add("$displayName (${result.reason})")
                    }
                    is OnnxGraphInspector.OnnxRoleClassification.Unknown -> {
                        unassignedOnnx.add(displayName to (tempFile to onnxSummary))
                    }
                }
            }

            if (classified.isEmpty() && unassignedOnnx.isEmpty()) {
                return latestManifest ?: throw IOException(
                    "Selected file is not a valid ZIP archive or ONNX model."
                )
            }

            val missingRoles = RemoverComponentRole.entries.filter { it !in classified }
            if (unassignedOnnx.isNotEmpty() && missingRoles.isNotEmpty()) {
                for ((displayName, pair) in unassignedOnnx) {
                    val (tempFile, summary) = pair
                    val fallbackRole = missingRoles.firstOrNull { role ->
                        role !in classified && when (role) {
                            RemoverComponentRole.BACKBONE -> summary.outputs.size >= 3 && summary.runtimeInputs.size == 1
                            RemoverComponentRole.MATTING -> summary.runtimeInputs.size >= 2 && summary.outputs.isNotEmpty()
                            RemoverComponentRole.BIREFNET -> summary.runtimeInputs.size == 1 && summary.outputs.isNotEmpty()
                        }
                    }
                    if (fallbackRole != null) {
                        val dest = moveIntoModelDir(tempFile, fallbackRole.canonicalFileName)
                        classified[fallbackRole] = ImportedComponentInfo(
                            role = fallbackRole,
                            status = ComponentImportStatus.IMPORTED,
                            originalEntryPath = displayName,
                            storedFileName = dest.name,
                            storedFilePath = dest.absolutePath,
                            sizeBytes = dest.length(),
                            summary = "Identified by ONNX tensor interface",
                            tensorSignature = summary.shortSignature(),
                            importedAtMillis = System.currentTimeMillis()
                        )
                    } else {
                        tempFile.delete()
                        ignoredFiles.add(displayName)
                    }
                }
            }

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
                        errorDetail = "Not yet imported"
                    )
                }
            }

            val sourceLabel = if (uris.size == 1) queryDisplayName(uris.first()) else "${uris.size} ONNX files"
            val manifest = RemoverManifest(
                version = RemoverSpec.EXPECTED_VERSION,
                sourceArchiveName = sourceLabel,
                importedAtMillis = System.currentTimeMillis(),
                ignoredFiles = ignoredFiles,
                components = merged
            )
            onProgress(96, "Saving pipeline manifest…")
            persistManifest(manifest)
            onProgress(100, "Import complete (${manifest.importedCount}/${RemoverComponentRole.entries.size} ready)")
            return manifest
        } finally {
            runCatching { tmpRoot.deleteRecursively() }
        }
    }

    /**
     * Imports the 3 required withoutBG Open Weights v4 ONNX models from a single user-selected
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
        val onnxCandidates = mutableListOf<Pair<ExtractedEntry, OnnxGraphInspector.OnnxGraphSummary>>()

        try {
            onProgress(3, "Checking ZIP archive…")
            if (!isValidZipStream(zipUri)) {
                throw IOException("Selected file is not a valid ZIP archive. Please select a ZIP or ONNX model files.")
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

            // Pass 1: Read optional sidecar hints in memory (not required) and inspect ONNX graphs
            onProgress(60, "Inspecting ONNX models…")
            var detectedVersion = RemoverSpec.EXPECTED_VERSION
            for (item in extracted) {
                if (isCancelled()) throw InterruptedException("Import cancelled")
                // Optional in-memory probe for small/medium UTF-8 JSON/text files
                if (item.sizeBytes <= 8L * 1024L * 1024L && isLikelyUtf8Text(item.tempFile)) {
                    val content = runCatching { item.tempFile.readText(Charsets.UTF_8) }.getOrNull()
                    if (!content.isNullOrBlank()) {
                        val jsonObj = WithoutBgSidecarParser.tryParseJsonObject(content)
                        if (jsonObj != null && WithoutBgSidecarParser.isSidecarMetadataJson(jsonObj)) {
                            sidecarTexts.add(item to content)
                        } else if (jsonObj != null && WithoutBgSidecarParser.isVersionConfigJson(jsonObj)) {
                            detectedVersion = WithoutBgSidecarParser.parseVersionConfig(jsonObj).version
                            ignoredFiles.add(item.entryPath)
                        } else {
                            ignoredFiles.add(item.entryPath)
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

            // Use optional sidecar JSON in-memory only to aid ONNX role detection if present
            var sidecarHints: SidecarRoleHints? = null
            if (sidecarTexts.isNotEmpty()) {
                val best = sidecarTexts.maxByOrNull { (_, text) ->
                    val obj = WithoutBgSidecarParser.tryParseJsonObject(text)
                    (if (text.contains("router", true)) 3 else 0) +
                        (if (text.contains("birefnet", true)) 2 else 0) +
                        (if (text.contains("matting", true)) 2 else 0) +
                        (if (text.contains("backbone", true)) 2 else 0) +
                        (obj?.size ?: 0)
                }!!
                val obj = WithoutBgSidecarParser.tryParseJsonObject(best.second)
                if (obj != null) {
                    val parsedSidecar = WithoutBgSidecarParser.parseSidecarObject(obj)
                    sidecarHints = parsedSidecar.toRoleHints()
                    detectedVersion = parsedSidecar.version
                }
                sidecarTexts.forEach { ignoredFiles.add(it.first.entryPath) }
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

            // Build complete manifest for the 3 required ONNX models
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

            val manifest = RemoverManifest(
                version = detectedVersion,
                sourceArchiveName = archiveDisplayName,
                importedAtMillis = System.currentTimeMillis(),
                ignoredFiles = ignoredFiles,
                components = merged
            )

            onProgress(96, "Saving pipeline manifest…")
            persistManifest(manifest)
            onProgress(100, "Import complete (${manifest.importedCount}/${RemoverComponentRole.entries.size} ready)")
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
