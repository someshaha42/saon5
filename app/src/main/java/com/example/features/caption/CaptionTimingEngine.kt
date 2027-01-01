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
    val letters: List<TimedLetter>,
    val emoji: String? = null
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
 * Converts clean symbol-free Whisper caption cues (or preview sample sentences) into
 * deterministic sentence- and word-level timestamps with optional word-attached emojis.
 */
object CaptionTimingEngine {

    private val whitespaceRegex = Regex("\\s+")

    private val sampleRawSegments = listOf(
        CaptionSegment(index = 1, startMs = 0L, endMs = 2200L, text = "Hello everyone welcome to my channel"),
        CaptionSegment(index = 2, startMs = 2600L, endMs = 4900L, text = "Today we learn something lovely"),
        CaptionSegment(index = 3, startMs = 5300L, endMs = 7300L, text = "Win $500 right now")
    )

    /**
     * Builds a complete, editable sample [CaptionJobResult] containing normalized segments,
     * pre-generated word-level emojis, and ready-to-export SRT output.
     */
    fun createSampleJobResult(): CaptionJobResult {
        val processed = CaptionTextProcessor.processRawSegments(sampleRawSegments)
        val normalized = SrtFormatter.normalizeSegments(processed)
        val srt = SrtFormatter.formatSrt(normalized, includeEmojis = false)
        val durationMs = normalized.lastOrNull()?.endMs ?: 0L
        return CaptionJobResult(
            layerId = "__sample__",
            detectedLanguageCode = "auto",
            detectedLanguageName = "Sample",
            languageProbability = 0f,
            segments = normalized,
            srtContent = srt,
            sourceName = "sample_captions",
            durationMs = durationMs,
            isSample = true
        )
    }

    fun buildTimeline(
        segments: List<CaptionSegment>,
        isSampleOverride: Boolean? = null
    ): CaptionTimeline {
        val usable = segments.filter { it.text.isNotBlank() && it.endMs > it.startMs }
        if (usable.isEmpty()) {
            val processedSample = CaptionTextProcessor.processRawSegments(sampleRawSegments)
            return buildFromProcessedSegments(processedSample, isSample = true)
        }
        return buildFromProcessedSegments(usable, isSample = isSampleOverride ?: false)
    }

    private fun buildFromProcessedSegments(
        segments: List<CaptionSegment>,
        isSample: Boolean
    ): CaptionTimeline {
        val sentences = mutableListOf<TimedSentence>()
        var sentenceId = 0

        for (segment in segments) {
            // Ensure no punctuation slips through even if segment came from an older cache
            val (cleanText, emojiMap) = if (segment.wordEmojis.isNotEmpty() &&
                segment.text == CaptionTextProcessor.stripSymbols(segment.text)
            ) {
                segment.text.trim().replace(whitespaceRegex, " ") to segment.wordEmojis
            } else {
                val (cleaned, extracted) = CaptionTextProcessor.extractCleanWordsAndEmojis(segment.text)
                val merged = if (segment.wordEmojis.isNotEmpty()) segment.wordEmojis else extracted
                cleaned to merged
            }

            if (cleanText.isEmpty()) continue
            val startMs = segment.startMs.coerceAtLeast(0L)
            val endMs = segment.endMs.coerceAtLeast(startMs + 120L)
            val words = buildWords(cleanText, startMs, endMs, emojiMap)
            if (words.isNotEmpty()) {
                sentences.add(
                    TimedSentence(
                        id = sentenceId++,
                        text = cleanText,
                        startMs = startMs,
                        endMs = endMs,
                        words = words
                    )
                )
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
        endMs: Long,
        emojiMap: Map<Int, String>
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
                    letters = letters,
                    emoji = emojiMap[wordIdx]
                )
            )
            wordCursor = wordEnd
            sentenceCharCursor += wordText.length + 1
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
