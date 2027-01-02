package com.example.features.caption

import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Offline caption post-processor that:
 * 1. Splits raw Whisper segments on sentence boundaries before stripping punctuation.
 * 2. Strips ALL punctuation and symbols (`,`, `.`, `।`, `-`, `?`, `!`, quotes, brackets, etc.)
 *    while preserving all Unicode letters, digits, and non-Latin combining marks/matras (`\p{M}`)
 *    for scripts such as Bengali, Hindi, Arabic, Tamil, and others.
 * 3. Produces clean text with zero emojis and zero translation or rewriting.
 */
object CaptionTextProcessor {

    private val sentenceSplitRegex = Regex("(?<=[.!?।॥])\\s+")
    private val whitespaceRegex = Regex("\\s+")
    private val wordSeparatorSymbols = Regex("[-–—_/\\\\|]+")
    private val nonWordSymbolRegex = Regex("[^\\p{L}\\p{M}\\p{N}\\s]")

    /**
     * Strips all punctuation and symbols from [rawText] while preserving letters,
     * combining marks/vowel signs/matras, digits, and word spaces.
     */
    fun stripSymbols(rawText: String): String {
        return rawText
            .replace(wordSeparatorSymbols, " ")
            .replace(nonWordSymbolRegex, "")
            .replace(whitespaceRegex, " ")
            .trim()
    }

    /**
     * Normalizes caption segments. When [preservePunctuation] is true (e.g., Parakeet TDT),
     * capitalization and punctuation are preserved; otherwise symbols are stripped for Whisper.
     */
    fun processRawSegments(
        rawSegments: List<CaptionSegment>,
        preservePunctuation: Boolean = false
    ): List<CaptionSegment> {
        val output = mutableListOf<CaptionSegment>()
        var nextIndex = 1

        fun formatText(input: String): String {
            return if (preservePunctuation) {
                input.replace(whitespaceRegex, " ").trim()
            } else {
                stripSymbols(input)
            }
        }

        for (seg in rawSegments) {
            if (seg.wordTimings.isNotEmpty()) {
                val cleanText = formatText(seg.text)
                if (cleanText.isNotEmpty()) {
                    val cleanTimings = seg.wordTimings.mapNotNull { wt ->
                        val cleanW = formatText(wt.text)
                        if (cleanW.isEmpty()) null else wt.copy(text = cleanW)
                    }
                    output += CaptionSegment(
                        index = nextIndex++,
                        startMs = seg.startMs.coerceAtLeast(0L),
                        endMs = seg.endMs.coerceAtLeast(seg.startMs.coerceAtLeast(0L) + 60L),
                        text = cleanText,
                        noSpeechProb = seg.noSpeechProb,
                        wordTimings = cleanTimings
                    )
                }
                continue
            }

            val trimmed = seg.text.trim().replace(whitespaceRegex, " ")
            if (trimmed.isEmpty()) continue

            val parts = trimmed.split(sentenceSplitRegex)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue

            val segDuration = max(120L, seg.endMs - seg.startMs)
            val totalWeight = parts.sumOf { it.length.toDouble() }.coerceAtLeast(1.0)
            val gapMs = if (parts.size > 1 && segDuration > parts.size * 350L) 140L else 0L
            val usableDuration = (segDuration - gapMs * (parts.size - 1)).coerceAtLeast(parts.size * 80L)

            var cursorMs = seg.startMs.coerceAtLeast(0L)
            parts.forEachIndexed { idx, partText ->
                val partDuration = if (idx == parts.lastIndex) {
                    (seg.endMs - cursorMs).coerceAtLeast(80L)
                } else {
                    ((partText.length.toDouble() / totalWeight) * usableDuration).roundToLong().coerceAtLeast(80L)
                }
                val partEnd = (cursorMs + partDuration).coerceAtLeast(cursorMs + 80L)

                val cleanText = formatText(partText)
                if (cleanText.isNotEmpty()) {
                    output += CaptionSegment(
                        index = nextIndex++,
                        startMs = cursorMs,
                        endMs = partEnd,
                        text = cleanText,
                        noSpeechProb = seg.noSpeechProb
                    )
                }
                cursorMs = partEnd + gapMs
            }
        }

        return output
    }
}
