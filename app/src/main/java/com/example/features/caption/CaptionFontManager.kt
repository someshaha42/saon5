package com.example.features.caption

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ResolvedCaptionFont(
    val typeface: Typeface,
    val fontFamily: FontFamily,
    val fontWeight: FontWeight,
    val fontStyle: FontStyle,
    val isFallbackToSystem: Boolean
)

/**
 * Manages locally imported caption fonts (.ttf / .otf / .ttc) and performs automatic
 * script/glyph compatibility checks so that if a selected font does not support the
 * caption's spoken language (e.g. an English font used on Hindi or Bengali captions),
 * the app cleanly falls back to the System Font while preserving the selected font's
 * weight (thin/regular/bold/black) and italic slant.
 */
class CaptionFontManager(private val context: Context) {

    private val fontsDir: File
        get() = File(File(context.filesDir, WhisperOnnxSpec.FONTS_PARENT_DIR_NAME), "fonts").apply {
            mkdirs()
        }

    private val metaFile: File
        get() = File(fontsDir, "fonts_meta.json")

    private val json = Json { ignoreUnknownKeys = true }

    fun loadFonts(): List<ImportedCaptionFont> {
        val file = metaFile
        if (!file.isFile) return emptyList()
        return runCatching {
            val raw = json.decodeFromString<List<ImportedCaptionFont>>(file.readText(Charsets.UTF_8))
            raw.filter { File(it.filePath).isFile }
        }.getOrDefault(emptyList())
    }

    fun importFont(sourceUri: Uri): Result<ImportedCaptionFont> = runCatching {
        val originalName = queryDisplayName(sourceUri) ?: "Custom Font.ttf"
        val ext = originalName.substringAfterLast('.', missingDelimiterValue = "")
            .lowercase()
            .takeIf { it in setOf("ttf", "otf", "ttc") }
            ?: "ttf"
        val cleanDisplayName = originalName
            .substringBeforeLast('.')
            .replace(Regex("[_]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { "Custom Font" }

        val id = UUID.randomUUID().toString()
        val targetFileName = "$id.$ext"
        val tempFile = File(fontsDir, "$targetFileName.tmp")
        val targetFile = File(fontsDir, targetFileName)

        try {
            val input = context.contentResolver.openInputStream(sourceUri)
                ?: throw IOException("Could not open selected font file.")
            var totalBytes = 0L
            input.use { stream ->
                tempFile.outputStream().use { out ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > MAX_FONT_BYTES) {
                            throw IOException("Font file is too large (max 50 MB).")
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }

            if (totalBytes < 12L) {
                throw IOException("Selected file is empty or not a valid font.")
            }

            if (!hasValidFontHeader(tempFile)) {
                throw IOException("Please select a valid .ttf, .otf, or .ttc font file.")
            }

            // Validate Android can parse the font cleanly
            val parsed = try {
                Typeface.createFromFile(tempFile)
            } catch (t: Throwable) {
                throw IOException("Unable to load font: ${t.message}")
            } ?: throw IOException("Unable to load selected font file.")

            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }

            // Prime cache with the validated file path
            typefaceCache[targetFile.absolutePath] = parsed

            val imported = ImportedCaptionFont(
                id = id,
                displayName = cleanDisplayName,
                fileName = targetFileName,
                filePath = targetFile.absolutePath,
                addedAtMillis = System.currentTimeMillis()
            )
            val updated = loadFonts() + imported
            saveFontsAtomically(updated)
            imported
        } catch (t: Throwable) {
            tempFile.delete()
            targetFile.delete()
            throw t
        }
    }

    fun deleteFont(fontId: String): List<ImportedCaptionFont> {
        val current = loadFonts()
        val target = current.firstOrNull { it.id == fontId }
        if (target != null) {
            typefaceCache.remove(target.filePath)
            runCatching { File(target.filePath).delete() }
        }
        val remaining = current.filterNot { it.id == fontId }
        saveFontsAtomically(remaining)
        return remaining
    }

    private fun saveFontsAtomically(fonts: List<ImportedCaptionFont>) {
        val target = metaFile
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(json.encodeToString(fonts), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else {
                null
            }
        }
    }.getOrNull()

    private fun hasValidFontHeader(file: File): Boolean = runCatching {
        val header = ByteArray(4)
        file.inputStream().use { input ->
            if (input.read(header) != 4) return@runCatching false
        }
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        val isTtf = (b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00)
        val tag = String(header, Charsets.US_ASCII)
        isTtf || tag == "OTTO" || tag == "ttcf" || tag == "true" || tag == "typ1"
    }.getOrDefault(false)

    companion object {
        private const val MAX_FONT_BYTES = 50L * 1024L * 1024L
        private val typefaceCache = ConcurrentHashMap<String, Typeface>()

        fun getCachedTypeface(font: ImportedCaptionFont): Typeface? {
            typefaceCache[font.filePath]?.let { return it }
            val file = File(font.filePath)
            if (!file.isFile) return null
            return runCatching {
                Typeface.createFromFile(file)?.also { tf ->
                    typefaceCache[font.filePath] = tf
                }
            }.getOrNull()
        }

        fun describeWeight(font: ImportedCaptionFont): String {
            val tf = getCachedTypeface(font) ?: return "Regular"
            val w = tf.weight
            val weightLabel = when {
                w <= 250 -> "Thin"
                w <= 350 -> "Light"
                w <= 450 -> "Regular"
                w <= 550 -> "Medium"
                w <= 650 -> "SemiBold"
                w <= 750 -> "Bold"
                w <= 850 -> "ExtraBold"
                else -> "Black"
            }
            return if (tf.isItalic) "$weightLabel Italic" else weightLabel
        }

        /**
         * Resolves the effective typeface for [sampleText].
         *
         * - If [selectedFont] is null: returns bold System Sans-Serif font.
         * - If [selectedFont] covers all letters/digits in [sampleText]: returns the custom font.
         * - If [selectedFont] lacks glyphs for any letter/digit in [sampleText] (script mismatch):
         *   falls back to the System Sans-Serif font while preserving the custom font's exact
         *   weight (thickness) and italic slant.
         */
        fun resolveCaptionFont(
            selectedFont: ImportedCaptionFont?,
            sampleText: String
        ): ResolvedCaptionFont {
            if (selectedFont == null) {
                val systemBold = Typeface.create(Typeface.SANS_SERIF, 700, false)
                return ResolvedCaptionFont(
                    typeface = systemBold,
                    fontFamily = FontFamily.SansSerif,
                    fontWeight = FontWeight.Bold,
                    fontStyle = FontStyle.Normal,
                    isFallbackToSystem = false
                )
            }

            val customTf = getCachedTypeface(selectedFont)
            if (customTf == null) {
                val systemBold = Typeface.create(Typeface.SANS_SERIF, 700, false)
                return ResolvedCaptionFont(
                    typeface = systemBold,
                    fontFamily = FontFamily.SansSerif,
                    fontWeight = FontWeight.Bold,
                    fontStyle = FontStyle.Normal,
                    isFallbackToSystem = true
                )
            }

            val weightInt = customTf.weight.coerceIn(100, 900)
            val italic = customTf.isItalic
            val supportsAllGlyphs = supportsTextScript(customTf, sampleText)

            return if (supportsAllGlyphs) {
                ResolvedCaptionFont(
                    typeface = customTf,
                    fontFamily = FontFamily(customTf),
                    fontWeight = FontWeight(weightInt),
                    fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
                    isFallbackToSystem = false
                )
            } else {
                val weightedSystem = Typeface.create(Typeface.SANS_SERIF, weightInt, italic)
                ResolvedCaptionFont(
                    typeface = weightedSystem,
                    fontFamily = FontFamily.SansSerif,
                    fontWeight = FontWeight(weightInt),
                    fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
                    isFallbackToSystem = true
                )
            }
        }

        /**
         * Returns true when [typeface] contains actual glyphs for every letter and digit
         * code point in [text]. Whitespace and combining marks are skipped safely.
         */
        fun supportsTextScript(typeface: Typeface, text: String): Boolean {
            if (text.isBlank()) return true
            val paint = Paint().apply { this.typeface = typeface }
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charCount = Character.charCount(cp)
                if (Character.isLetterOrDigit(cp)) {
                    val chStr = String(Character.toChars(cp))
                    if (!paint.hasGlyph(chStr)) {
                        return false
                    }
                }
                i += charCount
            }
            return true
        }
    }
}
