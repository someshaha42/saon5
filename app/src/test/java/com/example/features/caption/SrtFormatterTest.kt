package com.example.features.caption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SrtFormatterTest {

    @Test
    fun formatTimestampMs_handlesHoursMinutesSecondsAndMillis() {
        assertEquals("00:00:00,000", SrtFormatter.formatTimestampMs(-50L))
        assertEquals("00:00:01,250", SrtFormatter.formatTimestampMs(1_250L))
        assertEquals("01:02:03,045", SrtFormatter.formatTimestampMs(3_723_045L))
    }

    @Test
    fun formatSrt_outputsSequentialNonOverlappingStandardSubRip() {
        val raw = listOf(
            CaptionSegment(startMs = 0L, endMs = 2_400L, text = "  Hello   everyone! "),
            CaptionSegment(startMs = 1_500L, endMs = 4_100L, text = "Welcome back to the channel."),
            CaptionSegment(startMs = 4_500L, endMs = 5_000L, text = "   ")
        )

        val srt = SrtFormatter.formatSrt(raw)
        val expected = """
            1
            00:00:00,000 --> 00:00:02,400
            Hello everyone!

            2
            00:00:02,400 --> 00:00:04,100
            Welcome back to the channel.

        """.trimIndent()

        assertEquals(expected, srt)
    }

    @Test
    fun wrapCaptionText_breaksLongSentencesWithoutLosingWords() {
        val text = "This is a realistic spoken sentence that should wrap cleanly onto two lines for readability."
        val wrapped = SrtFormatter.wrapCaptionText(text, maxCharsPerLine = 42)
        val lines = wrapped.lines()
        assertTrue(lines.size >= 2)
        assertTrue(lines.all { it.length <= 42 })
        assertEquals(text, lines.joinToString(" "))
    }

    @Test
    fun suggestedSrtFileName_sanitizesAndUsesDetectedLanguage() {
        assertEquals("my_interview_clip.srt", SrtFormatter.suggestedSrtFileName("my interview clip.mp4"))
        assertEquals("my_interview_clip.bn.srt", SrtFormatter.suggestedSrtFileName("my interview clip.mp4", "bn"))
        assertEquals("captions.srt", SrtFormatter.suggestedSrtFileName(null, "auto"))
    }
}
