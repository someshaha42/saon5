package com.example.features.caption

import kotlin.math.max
import kotlin.math.roundToLong

data class TimedLetter(
    val char: Char,
    val startMs: Long,
    val endMs: Long,
    val indexInWord: Int,
    val indexInSentence: Int
)

data class TimedWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val wordIndex: Int,
    val letters: List<TimedLetter>
)

data class TimedSentence(
    val id: Int,
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val words: List<TimedWord>
)

data class CaptionTimeline(
    val sentences: List<TimedSentence>,
    val totalDurationMs: Long,
    val isSample: Boolean
)

data class ActiveCaptionFrame(
    val sentence: TimedSentence?,
    val word: TimedWord?,
    val activeWordIndex: Int,
    val activeLetterInWordIndex: Int,
    val activeLetterInSentenceIndex: Int,
    val isInPauseGap: Boolean
)

/**
 * Converts segment-level Whisper cues (or preview sample sentences) into deterministic
 * sentence-, word-, and letter-level timestamps for strict single-row sequential highlighting.
 */
object CaptionTimingEngine {

    private val sentenceSplitRegex = Regex("(?<=[.!?])\\s+")
    private val whitespaceRegex = Regex("\\s+")

    private val sampleSegments = listOf(
        CaptionSegment(index = 1, startMs = 0L, endMs = 2300L, text = "Capture every word clearly."),
        CaptionSegment(index = 2, startMs = 2650L, endMs = 4950L, text = "Highlight moves one step.")
    )

    fun buildTimeline(segments: List<CaptionSegment>): CaptionTimeline {
        val usable = segments.filter { it.text.isNotBlank() && it.endMs > it.startMs }
        if (usable.isEmpty()) {
            return buildFromSegments(sampleSegments, isSample = true)
        }
        return buildFromSegments(usable, isSample = false)
    }

    private fun buildFromSegments(
        segments: List<CaptionSegment>,
        isSample: Boolean
    ): CaptionTimeline {
        val sentences = mutableListOf<TimedSentence>()
        var sentenceId = 0

        for (segment in segments) {
            val cleaned = segment.text.trim().replace(whitespaceRegex, " ")
            if (cleaned.isEmpty()) continue

            val parts = cleaned.split(sentenceSplitRegex).map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue

            val segDuration = max(120L, segment.endMs - segment.startMs)
            val totalWeight = parts.sumOf { it.length.toDouble() }.coerceAtLeast(1.0)
            // Insert a tiny clear gap between multiple sentences extracted from the same segment
            val gapMs = if (parts.size > 1 && segDuration > parts.size * 350L) 140L else 0L
            val usableDuration = (segDuration - gapMs * (parts.size - 1)).coerceAtLeast(parts.size * 80L)

            var cursorMs = segment.startMs
            parts.forEachIndexed { partIdx, partText ->
                val partDuration = if (partIdx == parts.lastIndex) {
                    (segment.endMs - cursorMs).coerceAtLeast(80L)
                } else {
                    ((partText.length.toDouble() / totalWeight) * usableDuration).roundToLong().coerceAtLeast(80L)
                }
                val partEnd = (cursorMs + partDuration).coerceAtMost(segment.endMs.coerceAtLeast(cursorMs + 80L))
                val words = buildWords(partText, cursorMs, partEnd)
                if (words.isNotEmpty()) {
                    sentences.add(
                        TimedSentence(
                            id = sentenceId++,
                            text = partText,
                            startMs = cursorMs,
                            endMs = partEnd,
                            words = words
                        )
                    )
                }
                cursorMs = partEnd + gapMs
            }
        }

        val totalEnd = sentences.lastOrNull()?.endMs ?: 0L
        return CaptionTimeline(
            sentences = sentences,
            totalDurationMs = max(totalEnd + if (isSample) 400L else 0L, 1000L),
            isSample = isSample
        )
    }

    private fun buildWords(
        sentenceText: String,
        startMs: Long,
        endMs: Long
    ): List<TimedWord> {
        val rawWords = sentenceText.split(whitespaceRegex).filter { it.isNotEmpty() }
        if (rawWords.isEmpty()) return emptyList()

        val duration = max(80L, endMs - startMs)
        val weights = rawWords.map { it.length.toDouble() + 1.5 }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        var wordCursor = startMs
        var sentenceCharCursor = 0
        val result = mutableListOf<TimedWord>()

        rawWords.forEachIndexed { wordIdx, wordText ->
            val wordDuration = if (wordIdx == rawWords.lastIndex) {
                (endMs - wordCursor).coerceAtLeast(1L)
            } else {
                ((weights[wordIdx] / totalWeight) * duration).roundToLong().coerceAtLeast(1L)
            }
            val wordEnd = (wordCursor + wordDuration).coerceAtMost(endMs.coerceAtLeast(wordCursor + 1L))
            val letters = buildLetters(
                wordText = wordText,
                startMs = wordCursor,
                endMs = wordEnd,
                sentenceCharStart = sentenceCharCursor
            )
            result.add(
                TimedWord(
                    text = wordText,
                    startMs = wordCursor,
                    endMs = wordEnd,
                    wordIndex = wordIdx,
                    letters = letters
                )
            )
            wordCursor = wordEnd
            sentenceCharCursor += wordText.length + 1 // +1 accounts for the separating space
        }

        return result
    }

    private fun buildLetters(
        wordText: String,
        startMs: Long,
        endMs: Long,
        sentenceCharStart: Int
    ): List<TimedLetter> {
        if (wordText.isEmpty()) return emptyList()
        val duration = max(1L, endMs - startMs)
        val count = wordText.length
        return List(count) { idx ->
            val lStart = startMs + (duration * idx) / count
            val lEnd = if (idx == count - 1) {
                endMs
            } else {
                startMs + (duration * (idx + 1)) / count
            }
            TimedLetter(
                char = wordText[idx],
                startMs = lStart,
                endMs = lEnd.coerceAtLeast(lStart + 1L),
                indexInWord = idx,
                indexInSentence = sentenceCharStart + idx
            )
        }
    }

    fun resolveFrame(timeline: CaptionTimeline, timeMs: Long): ActiveCaptionFrame {
        if (timeline.sentences.isEmpty()) {
            return ActiveCaptionFrame(
                sentence = null,
                word = null,
                activeWordIndex = -1,
                activeLetterInWordIndex = -1,
                activeLetterInSentenceIndex = -1,
                isInPauseGap = true
            )
        }

        val clamped = timeMs.coerceIn(0L, timeline.totalDurationMs)
        val activeSentence = timeline.sentences.firstOrNull { clamped in it.startMs until it.endMs }
            ?: return ActiveCaptionFrame(
                sentence = null,
                word = null,
                activeWordIndex = -1,
                activeLetterInWordIndex = -1,
                activeLetterInSentenceIndex = -1,
                isInPauseGap = true
            )

        val activeWord = activeSentence.words.firstOrNull { clamped in it.startMs until it.endMs }
            ?: activeSentence.words.lastOrNull()

        if (activeWord == null) {
            return ActiveCaptionFrame(
                sentence = activeSentence,
                word = null,
                activeWordIndex = -1,
                activeLetterInWordIndex = -1,
                activeLetterInSentenceIndex = -1,
                isInPauseGap = false
            )
        }

        val activeLetter = activeWord.letters.firstOrNull { clamped in it.startMs until it.endMs }
            ?: activeWord.letters.lastOrNull()

        return ActiveCaptionFrame(
            sentence = activeSentence,
            word = activeWord,
            activeWordIndex = activeWord.wordIndex,
            activeLetterInWordIndex = activeLetter?.indexInWord ?: -1,
            activeLetterInSentenceIndex = activeLetter?.indexInSentence ?: -1,
            isInPauseGap = false
        )
    }
}
