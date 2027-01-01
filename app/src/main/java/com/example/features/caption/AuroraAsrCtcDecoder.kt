package com.example.features.caption

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Pure Kotlin vocabulary loader, greedy CTC decoder, SentencePiece piece joiner,
 * and frame-aligned timestamp generator for AuroraASR-1M (257-class Conformer-CTC).
 *
 * Per official `vocab.json`:
 * - `blank_id = 0` (`<blank>`)
 * - class `1` is `<unk>` (omitted from caption output to prevent ` ⁇ ` glyphs)
 * - classes `2..256` are SentencePiece pieces; `\u2581` marks a word-leading space.
 *
 * Native output is lowercase English with no punctuation (aside from apostrophes present
 * inside the vocabulary). This decoder preserves the model's exact wording without
 * fabricating punctuation or capitalization.
 */
class AuroraAsrCtcDecoder(
    val blankId: Int,
    val tokens: List<String>
) {
    val numClasses: Int get() = tokens.size

    data class TimedTokenWord(
        val text: String,
        val startMs: Long,
        val endMs: Long
    )

    data class DecodedChunkResult(
        val text: String,
        val words: List<TimedTokenWord>
    )

    /**
     * Decodes a flat `[outFrames, numClasses]` CTC logits buffer using greedy decoding:
     * 1. Argmax per frame (no softmax needed since exp is monotonic).
     * 2. Collapse consecutive duplicate class IDs.
     * 3. Remove blank tokens (and `<unk>`).
     * 4. Join SentencePiece pieces and align word start/end times to CTC output frames.
     */
    fun decodeLogits(
        logits: FloatArray,
        outFrames: Int,
        classes: Int,
        chunkOffsetMs: Long,
        chunkDurationMs: Long
    ): DecodedChunkResult {
        if (outFrames <= 0 || classes <= 0 || logits.size < outFrames * classes) {
            return DecodedChunkResult("", emptyList())
        }

        val effectiveClasses = minOf(classes, tokens.size)
        val msPerFrame = if (chunkDurationMs > 0L) {
            chunkDurationMs.toDouble() / outFrames.toDouble()
        } else {
            // 4x Conv stride subsampling * 160-sample hop / 16 kHz = 40 ms per CTC frame
            40.0
        }

        data class EmittedPiece(
            val piece: String,
            val startFrame: Int,
            val endFrame: Int
        )

        val emitted = ArrayList<EmittedPiece>(outFrames / 3 + 1)
        var prevId = -1
        var activeRunIdx = -1

        for (t in 0 until outFrames) {
            val base = t * classes
            var bestId = 0
            var bestVal = logits[base]
            for (c in 1 until effectiveClasses) {
                val v = logits[base + c]
                if (v > bestVal) {
                    bestVal = v
                    bestId = c
                }
            }

            if (bestId == prevId) {
                // Extend frame span of repeated non-blank token
                if (activeRunIdx >= 0 && bestId != blankId) {
                    val prev = emitted[activeRunIdx]
                    emitted[activeRunIdx] = prev.copy(endFrame = t)
                }
                continue
            }

            prevId = bestId
            if (bestId == blankId) {
                activeRunIdx = -1
                continue
            }

            val piece = tokens[bestId]
            if (piece == "<blank>" || piece == "<unk>") {
                activeRunIdx = -1
                continue
            }

            emitted.add(EmittedPiece(piece = piece, startFrame = t, endFrame = t))
            activeRunIdx = emitted.lastIndex
        }

        if (emitted.isEmpty()) {
            return DecodedChunkResult("", emptyList())
        }

        // Reconstruct words using SentencePiece `▁` (U+2581) word boundary markers
        val words = mutableListOf<TimedTokenWord>()
        val wordBuf = StringBuilder()
        var wordStartFrame = -1
        var wordEndFrame = -1

        fun flushWord() {
            val cleaned = wordBuf.toString().trim()
            if (cleaned.isNotEmpty() && wordStartFrame >= 0) {
                val startMs = chunkOffsetMs + (wordStartFrame * msPerFrame).toLong().coerceAtLeast(0L)
                val rawEndMs = chunkOffsetMs + ((wordEndFrame + 1) * msPerFrame).toLong()
                val endMs = maxOf(rawEndMs, startMs + 60L)
                    .coerceAtMost(chunkOffsetMs + maxOf(chunkDurationMs, (endMsFallback(startMs, chunkOffsetMs))))
                words.add(TimedTokenWord(text = cleaned, startMs = startMs, endMs = endMs))
            }
            wordBuf.setLength(0)
            wordStartFrame = -1
            wordEndFrame = -1
        }

        for (item in emitted) {
            val rawPiece = item.piece
            // Split if a piece contains U+2581 in the middle or starts with U+2581
            if (rawPiece.indexOf('\u2581') >= 0) {
                val parts = rawPiece.split('\u2581')
                parts.forEachIndexed { idx, part ->
                    if (idx > 0) {
                        flushWord()
                    }
                    if (part.isNotEmpty()) {
                        if (wordStartFrame < 0) wordStartFrame = item.startFrame
                        wordEndFrame = item.endFrame
                        wordBuf.append(part)
                    }
                }
            } else {
                if (wordStartFrame < 0) wordStartFrame = item.startFrame
                wordEndFrame = item.endFrame
                wordBuf.append(rawPiece)
            }
        }
        flushWord()

        // Normalize apostrophe-only edge tokens (e.g. attach standalone "'s" if needed)
        val mergedWords = mutableListOf<TimedTokenWord>()
        for (w in words) {
            if (mergedWords.isNotEmpty() && w.text.startsWith("'") && w.text.length <= 3) {
                val prev = mergedWords.removeAt(mergedWords.lastIndex)
                mergedWords.add(
                    TimedTokenWord(
                        text = prev.text + w.text,
                        startMs = prev.startMs,
                        endMs = maxOf(prev.endMs, w.endMs)
                    )
                )
            } else {
                mergedWords.add(w)
            }
        }

        val fullText = mergedWords.joinToString(" ") { it.text }.trim()
        return DecodedChunkResult(text = fullText, words = mergedWords)
    }

    private fun endMsFallback(startMs: Long, chunkOffsetMs: Long): Long {
        return (startMs - chunkOffsetMs) + 120L
    }

    companion object {
        private const val PAUSE_SPLIT_MS = 550L
        private const val MAX_CUE_WORDS = 9
        private const val MAX_CUE_CHARS = 48
        private const val MAX_CUE_DURATION_MS = 4500L

        fun fromVocabFile(file: File): AuroraAsrCtcDecoder {
            return fromVocabJson(file.readText(Charsets.UTF_8))
        }

        fun fromVocabJson(jsonText: String): AuroraAsrCtcDecoder {
            val root = Json.parseToJsonElement(jsonText) as? JsonObject
                ?: throw IllegalStateException("Invalid AuroraASR vocab.json format.")
            val blankId = root["blank_id"]?.jsonPrimitive?.intOrNull ?: 0
            val tokensArray = root["tokens"] as? JsonArray
                ?: throw IllegalStateException("AuroraASR vocab.json is missing 'tokens'.")
            val tokens = tokensArray.map { el ->
                el.jsonPrimitive.contentOrNull ?: ""
            }
            if (tokens.size < 257) {
                throw IllegalStateException("Unexpected AuroraASR vocab size: ${tokens.size}")
            }
            return AuroraAsrCtcDecoder(blankId = blankId, tokens = tokens)
        }

        /**
         * Groups word-level CTC timestamps into balanced caption segments suitable for
         * the existing Caption preview and SRT exporter.
         */
        fun groupWordsIntoSegments(
            words: List<TimedTokenWord>,
            totalDurationMs: Long
        ): List<CaptionSegment> {
            if (words.isEmpty()) return emptyList()

            val segments = mutableListOf<CaptionSegment>()
            val bucket = mutableListOf<TimedTokenWord>()
            var bucketChars = 0

            fun flushBucket() {
                if (bucket.isEmpty()) return
                val startMs = bucket.first().startMs.coerceAtLeast(0L)
                val rawEndMs = bucket.last().endMs
                val endMs = rawEndMs.coerceAtLeast(startMs + 200L)
                    .let { if (totalDurationMs > 0L) minOf(it, maxOf(totalDurationMs, startMs + 200L)) else it }
                val text = bucket.joinToString(" ") { it.text }
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (text.isNotEmpty()) {
                    segments.add(
                        CaptionSegment(
                            index = segments.size + 1,
                            startMs = startMs,
                            endMs = endMs,
                            text = text
                        )
                    )
                }
                bucket.clear()
                bucketChars = 0
            }

            for (word in words) {
                if (bucket.isNotEmpty()) {
                    val prev = bucket.last()
                    val pauseMs = word.startMs - prev.endMs
                    val projectedChars = bucketChars + 1 + word.text.length
                    val projectedDuration = word.endMs - bucket.first().startMs
                    val shouldSplit = pauseMs >= PAUSE_SPLIT_MS ||
                        bucket.size >= MAX_CUE_WORDS ||
                        projectedChars > MAX_CUE_CHARS ||
                        projectedDuration > MAX_CUE_DURATION_MS
                    if (shouldSplit) {
                        flushBucket()
                    }
                }
                bucket.add(word)
                bucketChars += if (bucket.size == 1) word.text.length else word.text.length + 1
            }
            flushBucket()
            return SrtFormatter.normalizeSegments(segments)
        }
    }
}
