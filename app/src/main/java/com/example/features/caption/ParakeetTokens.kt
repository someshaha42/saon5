package com.example.features.caption

import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Loads `tokens.txt` for NeMo Parakeet TDT 0.6B v2 INT8 and reconstructs
 * properly punctuated, capitalized words, exact word-level timings, and
 * SRT-ready [CaptionSegment]s from TDT emitted `(tokenId, frameIdx)` pairs.
 */
class ParakeetTokens private constructor(
    private val pieces: Array<String>,
    val blankId: Int
) {
    val vocabSize: Int get() = pieces.size

    data class EmittedToken(
        val tokenId: Int,
        val frameIdx: Int,
        val durationFrames: Int = 1
    )

    fun pieceAt(tokenId: Int): String {
        return if (tokenId in pieces.indices) pieces[tokenId] else ""
    }

    /**
     * Converts TDT emitted tokens from a single chunk into pause-aware [CaptionSegment]s
     * capped at [SpeechActivityDetector.MAX_WORDS_PER_SENTENCE] (5) words per row,
     * preserving native punctuation, capitalization, and word-level timestamps.
     */
    fun decodeToSegments(
        emitted: List<EmittedToken>,
        chunkStartMs: Long,
        chunkEndMs: Long,
        frameStrideMs: Long = 80L
    ): List<CaptionSegment> {
        if (emitted.isEmpty()) return emptyList()
        val safeEndMs = chunkEndMs.coerceAtLeast(chunkStartMs + 120L)

        data class MutableWord(
            val text: StringBuilder = StringBuilder(),
            var startFrame: Int = -1,
            var endFrame: Int = -1
        )

        val rawWords = mutableListOf<MutableWord>()
        var current: MutableWord? = null

        for (tok in emitted) {
            if (tok.tokenId == blankId) continue
            val rawPiece = pieceAt(tok.tokenId)
            if (rawPiece.isEmpty() || isControlToken(rawPiece)) continue

            val startsNewWord = rawPiece.startsWith(SENTENCEPIECE_SPACE)
            val cleanPiece = if (startsNewWord) rawPiece.substring(1) else rawPiece

            if (startsNewWord) {
                if (current != null && current.text.isNotEmpty()) {
                    rawWords.add(current)
                }
                current = MutableWord(
                    text = StringBuilder(cleanPiece),
                    startFrame = tok.frameIdx,
                    endFrame = tok.frameIdx + max(1, tok.durationFrames)
                )
            } else {
                val active = current
                if (active == null) {
                    if (cleanPiece.isNotBlank()) {
                        current = MutableWord(
                            text = StringBuilder(cleanPiece),
                            startFrame = tok.frameIdx,
                            endFrame = tok.frameIdx + max(1, tok.durationFrames)
                        )
                    }
                } else {
                    active.text.append(cleanPiece)
                    if (active.startFrame < 0) active.startFrame = tok.frameIdx
                    active.endFrame = max(active.endFrame, tok.frameIdx + max(1, tok.durationFrames))
                }
            }
        }
        if (current != null && current.text.isNotEmpty()) {
            rawWords.add(current)
        }

        val nonEmptyWords = rawWords.mapNotNull { w ->
            val t = w.text.toString().trim()
            if (t.isEmpty()) null else Triple(t, w.startFrame.coerceAtLeast(0), w.endFrame.coerceAtLeast(w.startFrame + 1))
        }
        if (nonEmptyWords.isEmpty()) return emptyList()

        // Resolve exact per-word [startMs, endMs], cleanly spreading TDT duration=0 bursts
        // while preserving true silence gaps between words.
        val timedWords = resolveWordTimings(
            rawWords = nonEmptyWords,
            chunkStartMs = chunkStartMs,
            chunkEndMs = safeEndMs,
            frameStrideMs = frameStrideMs
        )
        if (timedWords.isEmpty()) return emptyList()

        // Group into CaptionSegments: break at pauses >= PAUSE_BREAK_MS, sentence-ending punctuation,
        // or MAX_WORDS_PER_SENTENCE (5) words per row.
        val segments = mutableListOf<CaptionSegment>()
        val bucket = mutableListOf<CaptionWordTiming>()

        fun flushBucket() {
            if (bucket.isEmpty()) return
            val segStart = bucket.first().startMs
            val segEnd = max(segStart + MIN_WORD_MS, bucket.last().endMs)
            segments.add(
                CaptionSegment(
                    startMs = segStart,
                    endMs = segEnd,
                    text = bucket.joinToString(" ") { it.text },
                    wordTimings = bucket.toList()
                )
            )
            bucket.clear()
        }

        for (w in timedWords) {
            if (bucket.isNotEmpty()) {
                val prev = bucket.last()
                val pauseGap = w.startMs - prev.endMs
                val sentenceEnded = endsSentence(prev.text)
                val reachedMax = bucket.size >= SpeechActivityDetector.MAX_WORDS_PER_SENTENCE
                if (pauseGap >= PAUSE_BREAK_MS || sentenceEnded || reachedMax) {
                    flushBucket()
                }
            }
            bucket.add(w)
        }
        flushBucket()
        return segments
    }

    private fun resolveWordTimings(
        rawWords: List<Triple<String, Int, Int>>,
        chunkStartMs: Long,
        chunkEndMs: Long,
        frameStrideMs: Long
    ): List<CaptionWordTiming> {
        val count = rawWords.size
        val result = ArrayList<CaptionWordTiming>(count)

        var idx = 0
        var cursorMs = chunkStartMs
        while (idx < count) {
            val (wordText, startFrame, endFrame) = rawWords[idx]
            val baseStartMs = (chunkStartMs + startFrame.toLong() * frameStrideMs)
                .coerceIn(cursorMs, max(cursorMs, chunkEndMs - MIN_WORD_MS))

            // Detect bursts where multiple consecutive words landed on the exact same start frame
            var burstEnd = idx + 1
            while (burstEnd < count && rawWords[burstEnd].second <= startFrame) {
                burstEnd++
            }

            if (burstEnd - idx > 1) {
                val nextAdvancingMs = if (burstEnd < count) {
                    (chunkStartMs + rawWords[burstEnd].second.toLong() * frameStrideMs)
                        .coerceAtMost(chunkEndMs)
                } else {
                    chunkEndMs
                }
                val burstCount = burstEnd - idx
                val defaultBurstSpan = burstCount.toLong() * max(frameStrideMs * 2L, 180L)
                val spanEnd = min(
                    chunkEndMs,
                    max(baseStartMs + burstCount.toLong() * MIN_WORD_MS, min(nextAdvancingMs, baseStartMs + defaultBurstSpan))
                ).coerceAtLeast(baseStartMs + burstCount.toLong() * MIN_WORD_MS)

                val totalSpan = (spanEnd - baseStartMs).coerceAtLeast(burstCount.toLong() * MIN_WORD_MS)
                val weights = (idx until burstEnd).map { SpeechActivityDetector.spokenWeight(rawWords[it].first) }
                val totalWeight = weights.sum().coerceAtLeast(1.0)

                var subCursor = baseStartMs
                for (b in 0 until burstCount) {
                    val bText = rawWords[idx + b].first
                    val bDur = if (b == burstCount - 1) {
                        (spanEnd - subCursor).coerceAtLeast(MIN_WORD_MS)
                    } else {
                        ((weights[b] / totalWeight) * totalSpan.toDouble()).roundToLong().coerceAtLeast(MIN_WORD_MS)
                    }
                    val bEnd = (subCursor + bDur).coerceAtMost(chunkEndMs).coerceAtLeast(subCursor + 1L)
                    result.add(CaptionWordTiming(text = bText, startMs = subCursor, endMs = bEnd))
                    subCursor = bEnd
                }
                cursorMs = result.last().endMs
                idx = burstEnd
            } else {
                val frameSpanMs = max(
                    MIN_WORD_MS,
                    (endFrame - startFrame).toLong() * frameStrideMs
                )
                val estimatedMaxHoldMs = max(
                    frameSpanMs,
                    (SpeechActivityDetector.spokenWeight(wordText) * 95.0).roundToLong().coerceIn(180L, 620L)
                )
                val nextStartMs = if (idx + 1 < count) {
                    (chunkStartMs + rawWords[idx + 1].second.toLong() * frameStrideMs)
                        .coerceAtMost(chunkEndMs)
                } else {
                    chunkEndMs
                }

                // If next word follows closely (< SHORT_JOIN_GAP_MS), bridge smoothly; otherwise stop after natural hold
                // so real pauses appear as silence gaps.
                val rawEnd = if (nextStartMs > baseStartMs && nextStartMs - baseStartMs <= frameSpanMs + SHORT_JOIN_GAP_MS) {
                    nextStartMs
                } else {
                    min(nextStartMs, baseStartMs + estimatedMaxHoldMs)
                }
                val wordEndMs = rawEnd
                    .coerceIn(baseStartMs + MIN_WORD_MS, max(baseStartMs + MIN_WORD_MS, chunkEndMs))
                    .coerceAtMost(chunkEndMs.coerceAtLeast(baseStartMs + 1L))

                result.add(
                    CaptionWordTiming(
                        text = wordText,
                        startMs = baseStartMs,
                        endMs = wordEndMs.coerceAtLeast(baseStartMs + 1L)
                    )
                )
                cursorMs = result.last().endMs
                idx++
            }
        }
        return result
    }

    private fun endsSentence(word: String): Boolean {
        val trimmed = word.trimEnd('"', '\'', ')', ']', '”', '’')
        if (trimmed.isEmpty()) return false
        return when (trimmed.last()) {
            '.', '!', '?' -> true
            else -> false
        }
    }

    private fun isControlToken(piece: String): Boolean {
        return piece == "<blk>" ||
            piece == "<blank>" ||
            piece == "<unk>" ||
            piece == "<pad>" ||
            piece == "<s>" ||
            piece == "</s>" ||
            (piece.startsWith("<|") && piece.endsWith("|>"))
    }

    companion object {
        private const val SENTENCEPIECE_SPACE = '\u2581'
        private const val MIN_WORD_MS = 65L
        private const val SHORT_JOIN_GAP_MS = 180L
        private const val PAUSE_BREAK_MS = 320L

        fun loadFromFile(file: File): ParakeetTokens {
            require(file.isFile) { "Parakeet tokens.txt file not found: ${file.absolutePath}" }
            return parseLines(file.readLines(Charsets.UTF_8))
        }

        fun parseLines(lines: List<String>): ParakeetTokens {
            val entries = mutableListOf<Pair<Int, String>>()
            var maxId = -1
            var explicitBlankId = -1

            for (rawLine in lines) {
                val line = rawLine.trimEnd('\r', '\n')
                if (line.isBlank()) continue
                val splitIdx = line.lastIndexOf(' ').let { spaceIdx ->
                    if (spaceIdx > 0) spaceIdx else line.lastIndexOf('\t')
                }
                if (splitIdx <= 0) continue

                val piece = line.substring(0, splitIdx)
                val id = line.substring(splitIdx + 1).trim().toIntOrNull() ?: continue
                if (id < 0) continue

                entries.add(id to piece)
                if (id > maxId) maxId = id
                if (piece == "<blk>" || piece == "<blank>") {
                    explicitBlankId = id
                }
            }

            require(entries.isNotEmpty() && maxId >= 0) {
                "Invalid tokens.txt file: no valid `<token> <id>` entries found."
            }

            val table = Array(maxId + 1) { "" }
            for ((id, piece) in entries) {
                table[id] = piece
            }
            val resolvedBlankId = if (explicitBlankId >= 0) explicitBlankId else maxId
            return ParakeetTokens(pieces = table, blankId = resolvedBlankId)
        }
    }
}
