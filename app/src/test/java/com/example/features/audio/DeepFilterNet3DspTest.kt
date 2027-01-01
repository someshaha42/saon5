package com.example.features.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DeepFilterNet3DspTest {

    @Test
    fun configParsesBundledIniValues() {
        val iniFile = File("src/main/assets/deepfilternet3/config.ini")
        val iniText = if (iniFile.exists()) {
            iniFile.readText()
        } else {
            File("app/src/main/assets/deepfilternet3/config.ini").readText()
        }

        val cfg = DeepFilterNet3Config.parse(iniText)
        assertEquals(48_000, cfg.sampleRate)
        assertEquals(960, cfg.fftSize)
        assertEquals(480, cfg.hopSize)
        assertEquals(32, cfg.nbErb)
        assertEquals(96, cfg.nbDf)
        assertEquals(1.0f, cfg.normTau, 1e-6f)
        assertEquals(2, cfg.minNbErbFreqs)
        assertEquals(5, cfg.dfOrder)
        assertEquals(2, cfg.dfLookahead)
        assertEquals(2, cfg.convLookahead)
        assertEquals(481, cfg.freqBins)
    }

    @Test
    fun erbFilterbankMatchesLibDfReference() {
        val widths = DeepFilterNet3Dsp.buildErbFilterbank(
            sampleRate = 48_000,
            fftSize = 960,
            nbBands = 32,
            minNbFreqs = 2
        )
        val expected = intArrayOf(
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            5, 5, 7, 7, 8, 10, 12, 13, 15, 18, 20,
            24, 28, 31, 37, 42, 50, 56, 67
        )
        assertArrayEquals(expected, widths)
        assertEquals(481, widths.sum())
    }

    @Test
    fun vorbisWindowSatisfiesColaProperty() {
        val window = DeepFilterNet3Dsp.createVorbisWindow(960)
        for (i in 0 until 480) {
            val energy = window[i] * window[i] + window[i + 480] * window[i + 480]
            assertEquals("COLA failed at i=$i", 1.0f, energy, 1e-5f)
        }
    }

    @Test
    fun stftIstftRoundTripMatchesInputWithIdentityFilter() {
        val dsp = DeepFilterNet3Dsp()
        val numSamples = 480 * 12 // 120 ms @ 48 kHz
        val input = FloatArray(numSamples) { i ->
            val t = i / 48_000.0
            (0.45 * sin(2.0 * PI * 440.0 * t) + 0.25 * sin(2.0 * PI * 6200.0 * t)).toFloat()
        }

        val stft = dsp.analyze(input)
        val outRe = FloatArray(stft.real.size)
        val outIm = FloatArray(stft.imag.size)

        // Unit ERB mask and identity DF kernel (tap index 2 = 1.0 + 0.0j)
        val unitMask = FloatArray(dsp.nbErb) { 1.0f }
        val identityCoefs = FloatArray(dsp.nbDf * dsp.config.dfOrder * 2)
        for (k in 0 until dsp.nbDf) {
            val tap2ReIdx = k * dsp.config.dfOrder * 2 + 2 * 2
            identityCoefs[tap2ReIdx] = 1.0f
        }

        for (t in 0 until stft.numFrames) {
            dsp.applyErbMaskAndDeepFilterForFrame(
                origStft = stft,
                frameIndex = t,
                erbMask = unitMask,
                erbMaskOffset = 0,
                dfCoefs = identityCoefs,
                dfCoefsOffset = 0,
                outRe = outRe,
                outIm = outIm
            )
        }

        val reconstructed = dsp.synthesize(outRe, outIm, stft.numFrames, numSamples)
        var maxErr = 0f
        // Ignore the first and last hop boundary where overlap window ramps in/out
        for (i in 480 until numSamples - 480) {
            val err = abs(input[i] - reconstructed[i])
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected STFT/ISTFT max error < 1e-3, got $maxErr", maxErr < 1e-3f)
    }

    @Test
    fun featureExtractionProducesFiniteValuesForSignalAndSilence() {
        val dsp = DeepFilterNet3Dsp()
        val silence = FloatArray(480 * 6)
        val featSilence = dsp.extractFeatures(dsp.analyze(silence))
        assertTrue(featSilence.featErb.all { it.isFinite() })
        assertTrue(featSilence.featSpecRe.all { it.isFinite() })
        assertTrue(featSilence.featSpecIm.all { it.isFinite() })

        val tone = FloatArray(480 * 6) { i -> (0.5 * sin(2.0 * PI * 1000.0 * i / 48_000.0)).toFloat() }
        val featTone = dsp.extractFeatures(dsp.analyze(tone))
        assertTrue(featTone.featErb.all { it.isFinite() })
        assertTrue(featTone.featSpecRe.all { it.isFinite() })
        assertTrue(featTone.featSpecIm.all { it.isFinite() })
    }
}
