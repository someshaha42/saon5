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
 * Converts clean symbol-free Whisper caption cues (or preview sample sentences) into
 * deterministic sentence- and word-level timestamps with zero emojis.
 */
object CaptionTimingEngine {

    const val MAX_WORDS_PER_SENTENCE = SpeechActivityDetector.MAX_WORDS_PER_SENTENCE

    private val whitespaceRegex = Regex("\\s+")

    private val sampleRawSegments = listOf(
        CaptionSegment(index = 1, startMs = 0L, endMs = 1350L, text = "Hello everyone welcome"),
        CaptionSegment(index = 2, startMs = 1700L, endMs = 2650L, text = "To my channel"),
        CaptionSegment(index = 3, startMs = 3100L, endMs = 4900L, text = "Today we learn something new"),
        CaptionSegment(index = 4, startMs = 5350L, endMs = 6650L, text = "Watch closely right now")
    )

    /**
     * Builds a complete, editable sample [CaptionJobResult] containing normalized segments
     * and ready-to-export SRT output.
     */
    fun createSampleJobResult(): CaptionJobResult {
        val processed = CaptionTextProcessor.processRawSegments(sampleRawSegments)
        val normalized = SrtFormatter.normalizeSegments(processed)
        val srt = SrtFormatter.formatSrt(normalized)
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
            val cleanText = segment.text.trim().replace(whitespaceRegex, " ")
            if (cleanText.isEmpty()) continue
            val startMs = segment.startMs.coerceAtLeast(0L)
            val endMs = segment.endMs.coerceAtLeast(startMs + 80L)

            val allWords = if (segment.wordTimings.isNotEmpty()) {
                buildWordsFromTimings(segment.wordTimings, startMs, endMs)
            } else {
                buildWords(cleanText, startMs, endMs)
            }
            if (allWords.isEmpty()) continue

            // Strictly cap every displayed Sentence row to at most MAX_WORDS_PER_SENTENCE (5) words.
            val chunks = allWords.chunked(MAX_WORDS_PER_SENTENCE)
            for (chunk in chunks) {
                var charCursor = 0
                val reindexed = chunk.mapIndexed { localIdx, tw ->
                    val letters = buildLetters(
                        wordText = tw.text,
                        startMs = tw.startMs,
                        endMs = tw.endMs,
                        sentenceCharStart = charCursor
                    )
                    charCursor += tw.text.length + 1
                    tw.copy(wordIndex = localIdx, letters = letters)
                }
                val sStart = reindexed.first().startMs
                val sEnd = reindexed.last().endMs.coerceAtLeast(sStart + 60L)
                sentences.add(
                    TimedSentence(
                        id = sentenceId++,
                        text = reindexed.joinToString(" ") { it.text },
                        startMs = sStart,
                        endMs = sEnd,
                        words = reindexed
                    )
                )
            }
        }

        val totalEnd = sentences.lastOrNull()?.endMs ?: 0L
        return CaptionTimeline(
            sentences = sentences,
            totalDurationMs = max(totalEnd + if (isSample) 450L else 0L, 1000L),
            isSample = isSample
        )
    }

    private fun buildWordsFromTimings(
        timings: List<CaptionWordTiming>,
        segStartMs: Long,
        segEndMs: Long
    ): List<TimedWord> {
        val result = mutableListOf<TimedWord>()
        var cursor = segStartMs
        var sentenceCharCursor = 0

        timings.forEachIndexed { idx, wt ->
            val cleanW = wt.text.trim()
            if (cleanW.isEmpty()) return@forEachIndexed
            val wStart = wt.startMs.coerceIn(cursor, max(cursor, segEndMs - 1L))
            val wEnd = wt.endMs.coerceIn(wStart + 1L, max(wStart + 1L, segEndMs))
            result.add(
                TimedWord(
                    text = cleanW,
                    startMs = wStart,
                    endMs = wEnd,
                    wordIndex = idx,
                    letters = buildLetters(
                        wordText = cleanW,
                        startMs = wStart,
                        endMs = wEnd,
                        sentenceCharStart = sentenceCharCursor
                    )
                )
            )
            cursor = wEnd
            sentenceCharCursor += cleanW.length + 1
        }
        return result
    }

    private fun buildWords(
        sentenceText: String,
        startMs: Long,
        endMs: Long
    ): List<TimedWord> {
        val rawWords = sentenceText.split(whitespaceRegex).filter { it.isNotEmpty() }
        if (rawWords.isEmpty()) return emptyList()

        val duration = max(60L, endMs - startMs)
        val weights = rawWords.map { SpeechActivityDetector.spokenWeight(it) }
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

        // Match strictly against the active spoken word; if inside a pause gap between words,
        // return word = null so Word mode clears cleanly during silence/breaths!
        val activeWord = activeSentence.words.firstOrNull { clamped in it.startMs until it.endMs }

        if (activeWord == null) {
            return ActiveCaptionFrame(
                sentence = activeSentence,
                word = null,
                activeWordIndex = -1,
                activeLetterInWordIndex = -1,
                activeLetterInSentenceIndex = -1,
                isInPauseGap = true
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
