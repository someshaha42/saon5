package com.example.features.caption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParakeetTokensTest {

    private fun sampleTokens(): ParakeetTokens {
        return ParakeetTokens.parseLines(
            listOf(
                "<unk> 0",
                "▁Hello 1",
                ", 2",
                "▁world 3",
                "! 4",
                "▁How 5",
                "▁are 6",
                "▁you 7",
                "? 8",
                "▁I 9",
                "' 10",
                "m 11",
                "▁fine 12",
                ". 13",
                "<blk> 14"
            )
        )
    }

    @Test
    fun parseLines_identifiesBlankAndVocabSize() {
        val tokens = sampleTokens()
        assertEquals(14, tokens.blankId)
        assertEquals(15, tokens.vocabSize)
        assertEquals("▁Hello", tokens.pieceAt(1))
    }

    @Test
    fun decodeToSegments_preservesPunctuationCapitalizationAndWordTimings() {
        val tokens = sampleTokens()
        val emitted = listOf(
            ParakeetTokens.EmittedToken(tokenId = 1, frameIdx = 2, durationFrames = 2),  // ▁Hello
            ParakeetTokens.EmittedToken(tokenId = 2, frameIdx = 4, durationFrames = 1),  // ,
            ParakeetTokens.EmittedToken(tokenId = 3, frameIdx = 6, durationFrames = 2),  // ▁world
            ParakeetTokens.EmittedToken(tokenId = 4, frameIdx = 8, durationFrames = 1),  // !
            // Pause > 320ms before next sentence
            ParakeetTokens.EmittedToken(tokenId = 9, frameIdx = 20, durationFrames = 1), // ▁I
            ParakeetTokens.EmittedToken(tokenId = 10, frameIdx = 20, durationFrames = 1),// '
            ParakeetTokens.EmittedToken(tokenId = 11, frameIdx = 21, durationFrames = 1),// m
            ParakeetTokens.EmittedToken(tokenId = 12, frameIdx = 23, durationFrames = 2),// ▁fine
            ParakeetTokens.EmittedToken(tokenId = 13, frameIdx = 25, durationFrames = 1) // .
        )

        val rawSegments = tokens.decodeToSegments(
            emitted = emitted,
            chunkStartMs = 0L,
            chunkEndMs = 3_000L,
            frameStrideMs = 80L
        )
        val processed = CaptionTextProcessor.processRawSegments(rawSegments, preservePunctuation = true)

        assertEquals(2, processed.size)
        assertEquals("Hello, world!", processed[0].text)
        assertEquals("I'm fine.", processed[1].text)

        // Ensure word timings preserve punctuation and stay monotonically ordered
        assertEquals(listOf("Hello,", "world!"), processed[0].wordTimings.map { it.text })
        assertEquals(listOf("I'm", "fine."), processed[1].wordTimings.map { it.text })
        assertTrue(processed[0].wordTimings[0].startMs < processed[0].wordTimings[0].endMs)
        assertTrue(processed[0].wordTimings[0].endMs <= processed[0].wordTimings[1].startMs)
        assertTrue(processed[0].endMs <= processed[1].startMs)

        // Verify Hindi default path still strips punctuation
        val hindiStripped = CaptionTextProcessor.processRawSegments(rawSegments, preservePunctuation = false)
        assertFalse(hindiStripped[0].text.contains("!"))
        assertFalse(hindiStripped[0].text.contains(","))
    }
}
