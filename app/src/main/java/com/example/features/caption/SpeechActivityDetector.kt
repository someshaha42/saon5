package com.example.features.caption

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Lightweight, zero-allocation-friendly energy/RMS Voice Activity Detector (VAD) for
 * 16 kHz mono float32 PCM audio decoded from the selected timeline layer.
 *
 * Detects true spoken segments vs. pauses/breaths/silence so that:
 * - Words appear strictly when spoken (faster speech -> faster switching, slower -> longer hold).
 * - Whenever the speaker pauses or takes a breath (>= [MIN_SILENCE_GAP_MS]), the caption clears.
 * - Sentence rows hold at most [MAX_WORDS_PER_SENTENCE] words and break naturally at pauses
 *   or sentence-ending punctuation.
 */
object SpeechActivityDetector {

    const val SAMPLE_RATE = WhisperLogMelExtractor.SAMPLE_RATE
    const val MAX_WORDS_PER_SENTENCE = 5

    private const val FRAME_MS = 20
    private const val HOP_MS = 10
    private const val MIN_SILENCE_GAP_MS = 220L
    private const val MIN_SPEECH_ISLAND_MS = 80L
    private const val PRE_PAD_MS = 55L
    private const val POST_PAD_MS = 70L
    private const val MIN_WORD_MS = 65L
    private const val ABSOLUTE_MIN_RMS = 0.0085f

    data class SpeechIsland(
        val startMs: Long,
        val endMs: Long
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
    }

    /**
     * Quick check to skip pure-silence chunks before running expensive Whisper decoding.
     */
    fun hasSpeech(
        samples: FloatArray,
        startSample: Int,
        endSample: Int
    ): Boolean {
        val s = startSample.coerceIn(0, samples.size)
        val e = endSample.coerceIn(s, samples.size)
        if (e - s < SAMPLE_RATE / 20) return false
        return detectSpeechIslands(samples, s, e).isNotEmpty()
    }

    /**
     * Detects speech islands inside `samples[startSample until endSample]` using adaptive
     * noise-floor & peak RMS thresholding with silence hysteresis so breaths/pauses become gaps.
     */
    fun detectSpeechIslands(
        samples: FloatArray,
        startSample: Int = 0,
        endSample: Int = samples.size
    ): List<SpeechIsland> {
        val safeStart = startSample.coerceIn(0, samples.size)
        val safeEnd = endSample.coerceIn(safeStart, samples.size)
        val length = safeEnd - safeStart
        val frameSize = (SAMPLE_RATE * FRAME_MS) / 1000 // 320 samples
        val hopSize = (SAMPLE_RATE * HOP_MS) / 1000     // 160 samples
        if (length < frameSize) return emptyList()

        val numFrames = ((length - frameSize) / hopSize) + 1
        if (numFrames <= 0) return emptyList()

        val rms = FloatArray(numFrames)
        var offset = safeStart
        for (i in 0 until numFrames) {
            var sumSq = 0.0
            for (j in 0 until frameSize) {
                val v = samples[offset + j].toDouble()
                sumSq += v * v
            }
            rms[i] = sqrt(sumSq / frameSize).toFloat()
            offset += hopSize
        }

        // Compute adaptive noise floor (20th percentile) & speech level (92nd percentile)
        val sorted = rms.copyOf().also { it.sort() }
        val noiseFloor = sorted[((numFrames - 1) * 0.20f).toInt().coerceIn(0, numFrames - 1)]
        val peakRms = sorted[((numFrames - 1) * 0.92f).toInt().coerceIn(0, numFrames - 1)]

        // If the entire window is virtually silent, return empty
        if (peakRms < ABSOLUTE_MIN_RMS) return emptyList()

        val speechThreshold = max(
            ABSOLUTE_MIN_RMS,
            max(noiseFloor * 2.5f, peakRms * 0.14f)
        )
        val sustainThreshold = speechThreshold * 0.72f

        val active = BooleanArray(numFrames)
        var inVoice = false
        for (i in 0 until numFrames) {
            val e = rms[i]
            inVoice = if (inVoice) {
                e >= sustainThreshold
            } else {
                e >= speechThreshold
            }
            active[i] = inVoice
        }

        val baseMs = (safeStart.toLong() * 1000L) / SAMPLE_RATE.toLong()
        val endLimitMs = (safeEnd.toLong() * 1000L) / SAMPLE_RATE.toLong()

        // Extract raw contiguous active runs
        val rawIslands = mutableListOf<SpeechIsland>()
        var runStart = -1
        for (i in 0 until numFrames) {
            if (active[i]) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                val sMs = (baseMs + runStart.toLong() * HOP_MS - PRE_PAD_MS).coerceAtLeast(baseMs)
                val eMs = (baseMs + i.toLong() * HOP_MS + POST_PAD_MS).coerceAtMost(endLimitMs)
                if (eMs - sMs >= MIN_SPEECH_ISLAND_MS) {
                    rawIslands.add(SpeechIsland(sMs, eMs))
                }
                runStart = -1
            }
        }
        if (runStart >= 0) {
            val sMs = (baseMs + runStart.toLong() * HOP_MS - PRE_PAD_MS).coerceAtLeast(baseMs)
            val eMs = (baseMs + numFrames.toLong() * HOP_MS + POST_PAD_MS).coerceAtMost(endLimitMs)
            if (eMs - sMs >= MIN_SPEECH_ISLAND_MS) {
                rawIslands.add(SpeechIsland(sMs, eMs))
            }
        }

        if (rawIslands.isEmpty()) return emptyList()

        // Merge tiny micro-closures shorter than MIN_SILENCE_GAP_MS (e.g. plosive stops like /p/, /t/, /k/)
        // while preserving real breath/pause gaps >= MIN_SILENCE_GAP_MS!
        val merged = mutableListOf<SpeechIsland>()
        var cur = rawIslands[0]
        for (i in 1 until rawIslands.size) {
            val next = rawIslands[i]
            if (next.startMs - cur.endMs < MIN_SILENCE_GAP_MS) {
                cur = SpeechIsland(cur.startMs, max(cur.endMs, next.endMs))
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        return merged
    }

    /**
     * Aligns Whisper's decoded text for a chunk directly onto the chunk's real spoken islands,
     * producing pause-aware [CaptionSegment]s capped at [MAX_WORDS_PER_SENTENCE] words each,
     * with exact speech-paced [CaptionWordTiming]s inside each segment.
     */
    fun buildSpeechAlignedSegments(
        rawText: String,
        samples: FloatArray,
        chunkStartSample: Int,
        chunkEndSample: Int,
        chunkStartMs: Long,
        chunkEndMs: Long
    ): List<CaptionSegment> {
        val safeEndMs = chunkEndMs.coerceAtLeast(chunkStartMs + 120L)
        val parsedWords = extractCleanWordsWithBreaks(rawText)
        if (parsedWords.isEmpty()) return emptyList()

        val islands = detectSpeechIslands(samples, chunkStartSample, chunkEndSample)
            .ifEmpty { listOf(SpeechIsland(chunkStartMs, safeEndMs)) }

        val totalActiveMs = islands.sumOf { it.durationMs }.coerceAtLeast(1L)
        val weights = parsedWords.map { spokenWeight(it.word) }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        // Distribute words proportionally across active speech time ONLY (skipping silence gaps!)
        // Map each word's cumulative speech midpoint onto its owning SpeechIsland.
        data class AlignedWord(
            val text: String,
            val startMs: Long,
            val endMs: Long,
            val islandIndex: Int,
            val isSentenceBreakAfter: Boolean
        )

        val islandWords = Array(islands.size) { mutableListOf<Int>() }
        var cumWeight = 0.0
        for (i in parsedWords.indices) {
            val midWeight = cumWeight + weights[i] * 0.5
            val targetActiveMs = (midWeight / totalWeight) * totalActiveMs.toDouble()
            cumWeight += weights[i]

            var acc = 0.0
            var chosenIdx = islands.lastIndex
            for (k in islands.indices) {
                acc += islands[k].durationMs.toDouble()
                if (targetActiveMs <= acc) {
                    chosenIdx = k
                    break
                }
            }
            islandWords[chosenIdx].add(i)
        }

        // Ensure no island is skipped awkwardly only if there are enough words, while keeping order
        val aligned = mutableListOf<AlignedWord>()
        for (k in islands.indices) {
            val idxs = islandWords[k]
            if (idxs.isEmpty()) continue
            val island = islands[k]
            val localWeights = idxs.map { weights[it] }
            val localSum = localWeights.sum().coerceAtLeast(1.0)
            var cursorMs = island.startMs

            idxs.forEachIndexed { localPos, wordIdx ->
                val rawDur = if (localPos == idxs.lastIndex) {
                    island.endMs - cursorMs
                } else {
                    ((localWeights[localPos] / localSum) * island.durationMs.toDouble()).roundToLong()
                }
                val wordDur = rawDur.coerceAtLeast(MIN_WORD_MS)
                val wordEnd = if (localPos == idxs.lastIndex) {
                    max(cursorMs + MIN_WORD_MS, island.endMs).coerceAtMost(safeEndMs)
                } else {
                    (cursorMs + wordDur).coerceAtMost(island.endMs)
                }.coerceAtLeast(cursorMs + 1L)

                val pw = parsedWords[wordIdx]
                aligned.add(
                    AlignedWord(
                        text = pw.word,
                        startMs = cursorMs,
                        endMs = wordEnd,
                        islandIndex = k,
                        isSentenceBreakAfter = pw.sentenceBreakAfter
                    )
                )
                cursorMs = wordEnd
            }
        }

        if (aligned.isEmpty()) return emptyList()

        // Group aligned words into CaptionSegments:
        // - Break whenever the speaker paused/breathed (different SpeechIsland!)
        // - Break after sentence-ending punctuation (. ! ? । ॥)
        // - Strictly cap at MAX_WORDS_PER_SENTENCE (5 words) per caption row!
        val segments = mutableListOf<CaptionSegment>()
        val bucket = mutableListOf<AlignedWord>()

        fun flushBucket() {
            if (bucket.isEmpty()) return
            val segStart = bucket.first().startMs
            val segEnd = max(segStart + MIN_WORD_MS, bucket.last().endMs)
            val text = bucket.joinToString(" ") { it.text }
            val timings = bucket.map {
                CaptionWordTiming(
                    text = it.text,
                    startMs = it.startMs,
                    endMs = it.endMs
                )
            }
            segments.add(
                CaptionSegment(
                    startMs = segStart,
                    endMs = segEnd,
                    text = text,
                    wordTimings = timings
                )
            )
            bucket.clear()
        }

        for (i in aligned.indices) {
            val w = aligned[i]
            if (bucket.isNotEmpty()) {
                val prev = bucket.last()
                val crossedPause = w.islandIndex != prev.islandIndex
                val reachedMax = bucket.size >= MAX_WORDS_PER_SENTENCE
                if (crossedPause || reachedMax || prev.isSentenceBreakAfter) {
                    flushBucket()
                }
            }
            bucket.add(w)
        }
        flushBucket()

        return segments
    }

    private data class ParsedWord(
        val word: String,
        val sentenceBreakAfter: Boolean
    )

    private val whitespaceRegex = Regex("\\s+")
    private val sentenceEndCharSet = charArrayOf('.', '!', '?', '।', '॥')

    private fun extractCleanWordsWithBreaks(rawText: String): List<ParsedWord> {
        val tokens = rawText.trim().split(whitespaceRegex).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        val result = mutableListOf<ParsedWord>()
        for (rawTok in tokens) {
            val endsSentence = rawTok.any { it in sentenceEndCharSet }
            val clean = CaptionTextProcessor.stripSymbols(rawTok)
            if (clean.isEmpty()) {
                if (endsSentence && result.isNotEmpty()) {
                    val last = result.removeAt(result.lastIndex)
                    result.add(last.copy(sentenceBreakAfter = true))
                }
                continue
            }
            val subWords = clean.split(whitespaceRegex).filter { it.isNotEmpty() }
            subWords.forEachIndexed { idx, sw ->
                result.add(
                    ParsedWord(
                        word = sw,
                        sentenceBreakAfter = endsSentence && idx == subWords.lastIndex
                    )
                )
            }
        }
        return result
    }

    /**
     * Estimates relative spoken duration for a word across English, Hindi, and Bengali.
     * Grapheme/character count + small base onset gives natural speech pacing where short words
     * switch rapidly and longer words remain visible slightly longer.
     */
    fun spokenWeight(word: String): Double {
        if (word.isEmpty()) return 1.0
        var baseChars = 0
        var marks = 0
        for (ch in word) {
            when (Character.getType(ch)) {
                Character.NON_SPACING_MARK.toInt(),
                Character.COMBINING_SPACING_MARK.toInt() -> marks++
                else -> baseChars++
            }
        }
        val effectiveLen = baseChars + marks * 0.45
        return max(1.3, 0.9 + effectiveLen)
    }
}
