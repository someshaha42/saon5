package com.example.features.caption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ParakeetLogMelExtractorTest {

    @Test
    fun extract_produces128MelBinsPaddedTo16AndPerFeatureNormalized() {
        val sampleRate = ParakeetLogMelExtractor.SAMPLE_RATE
        val durationSec = 1.0
        val totalSamples = (sampleRate * durationSec).toInt()
        val audio = FloatArray(totalSamples) { i ->
            (0.25 * sin(2.0 * PI * 440.0 * i / sampleRate)).toFloat()
        }

        val result = ParakeetLogMelExtractor.extract(audio)

        assertEquals(128, result.nMels)
        // validFrames = 16000 / 160 + 1 = 101 -> padded to multiple of 16 = 112
        assertEquals(101, result.validFrames)
        assertEquals(112, result.paddedFrames)
        assertEquals(128 * 112, result.features.size)
        assertTrue(result.features.all { it.isFinite() })

        // Right padding region [validFrames until paddedFrames] must be exact zeros
        for (m in 0 until result.nMels) {
            for (t in result.validFrames until result.paddedFrames) {
                assertEquals(0f, result.features[m * result.paddedFrames + t], 0f)
            }
        }

        // Per-feature normalization: mean across validFrames should be ~0.0
        for (m in 0 until result.nMels) {
            var sum = 0.0
            for (t in 0 until result.validFrames) {
                sum += result.features[m * result.paddedFrames + t].toDouble()
            }
            val mean = sum / result.validFrames.toDouble()
            assertTrue("Expected near-zero mean for mel bin $m, got $mean", abs(mean) < 1e-4)
        }
    }
}
