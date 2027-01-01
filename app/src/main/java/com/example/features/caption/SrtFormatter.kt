package com.example.features.caption

import java.util.Locale

/**
 * Formats Whisper timestamped caption segments into standard SubRip (.srt) subtitles.
 * Pure Kotlin so it is fully unit-testable on the JVM.
 */
object SrtFormatter {
    private const val MAX_CHARS_PER_LINE = 42

    /**
     * Formats milliseconds into standard SRT timestamp format `HH:MM:SS,mmm`.
     */
    fun formatTimestampMs(timestampMs: Long): String {
        val safeMs = timestampMs.coerceAtLeast(0L)
        val hours = safeMs / 3_600_000L
        val minutes = (safeMs % 3_600_000L) / 60_000L
        val seconds = (safeMs % 60_000L) / 1_000L
        val millis = safeMs % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }

    /**
     * Cleans segment whitespace, preserves exact spoken wording, ensures strictly monotonic
     * non-overlapping timestamps, and assigns sequential 1-based SRT indices.
     */
    fun normalizeSegments(rawSegments: List<CaptionSegment>): List<CaptionSegment> {
        val normalized = ArrayList<CaptionSegment>(rawSegments.size)
        var lastEndMs = 0L

        for (seg in rawSegments) {
            val cleanedText = seg.text
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleanedText.isEmpty()) continue

            val rawStart = seg.startMs.coerceAtLeast(0L)
            val startMs = if (rawStart < lastEndMs) lastEndMs else rawStart
            val deltaMs = startMs - rawStart
            val endMs = (seg.endMs + deltaMs).coerceAtLeast(startMs + 80L)
            lastEndMs = endMs

            val preservedTimings = if (seg.wordTimings.isNotEmpty()) {
                seg.wordTimings.mapNotNull { wt ->
                    val wClean = wt.text.trim()
                    if (wClean.isEmpty()) {
                        null
                    } else {
                        val wStart = (wt.startMs + deltaMs).coerceIn(startMs, endMs - 1L)
                        val wEnd = (wt.endMs + deltaMs).coerceIn(wStart + 1L, endMs)
                        CaptionWordTiming(text = wClean, startMs = wStart, endMs = wEnd)
                    }
                }
            } else {
                emptyList()
            }

            normalized += CaptionSegment(
                index = normalized.size + 1,
                startMs = startMs,
                endMs = endMs,
                text = cleanedText,
                noSpeechProb = seg.noSpeechProb,
                wordTimings = preservedTimings
            )
        }
        return normalized
    }

    /**
     * Soft-wraps long single-line subtitles into balanced lines (up to ~42 chars per line)
     * without altering any words.
     */
    fun wrapCaptionText(text: String, maxCharsPerLine: Int = MAX_CHARS_PER_LINE): String {
        val cleaned = text.replace(Regex("\\s+"), " ").trim()
        if (cleaned.length <= maxCharsPerLine) return cleaned

        val words = cleaned.split(' ')
        val lines = mutableListOf<String>()
        val current = StringBuilder()

        for (word in words) {
            if (current.isEmpty()) {
                current.append(word)
            } else if (current.length + 1 + word.length <= maxCharsPerLine) {
                current.append(' ').append(word)
            } else {
                lines += current.toString()
                current.setLength(0)
                current.append(word)
            }
        }
        if (current.isNotEmpty()) {
            lines += current.toString()
        }
        return lines.joinToString("\n")
    }

    /**
     * Generates a complete UTF-8 SubRip (.srt) document from timestamped segments.
     */
    fun formatSrt(segments: List<CaptionSegment>): String {
        val normalized = normalizeSegments(segments)
        if (normalized.isEmpty()) return ""

        val sb = StringBuilder(normalized.size * 96)
        for (seg in normalized) {
            sb.append(seg.index).append('\n')
            sb.append(formatTimestampMs(seg.startMs))
                .append(" --> ")
                .append(formatTimestampMs(seg.endMs))
                .append('\n')
            sb.append(wrapCaptionText(seg.text))
                .append("\n\n")
        }
        return sb.toString()
    }

    /**
     * Builds a safe default filename for downloading the generated SRT file.
     */
    fun suggestedSrtFileName(audioFileName: String?, languageCode: String? = null): String {
        val base = audioFileName
            ?.substringBeforeLast('.')
            ?.replace(Regex("[^a-zA-Z0-9._-]+"), "_")
            ?.trim('_', '-', '.')
            ?.takeIf { it.isNotBlank() }
            ?: "captions"
        val lang = languageCode
            ?.replace(Regex("[^a-zA-Z0-9-]+"), "")
            ?.trim('-')
            ?.takeIf { it.isNotBlank() && it.lowercase(Locale.US) != "auto" }
        return if (lang != null) "$base.$lang.srt" else "$base.srt"
    }
}
