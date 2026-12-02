package com.pocketscope.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class Radix2FftTest {

    @Test
    fun isPowerOfTwo_validatesCorrectly() {
        assertFalse(Radix2Fft.isPowerOfTwo(-4))
        assertFalse(Radix2Fft.isPowerOfTwo(0))
        assertFalse(Radix2Fft.isPowerOfTwo(3))
        assertFalse(Radix2Fft.isPowerOfTwo(100))
        assertTrue(Radix2Fft.isPowerOfTwo(1))
        assertTrue(Radix2Fft.isPowerOfTwo(2))
        assertTrue(Radix2Fft.isPowerOfTwo(256))
        assertTrue(Radix2Fft.isPowerOfTwo(1024))
    }

    @Test
    fun fftAndIfft_roundTripReconstructsOriginalComplexSignal() {
        val n = 64
        val origReal = DoubleArray(n) { i -> sin(2.0 * PI * 3 * i / n) + 0.5 * cos(2.0 * PI * 11 * i / n) }
        val origImag = DoubleArray(n) { i -> 0.25 * sin(2.0 * PI * 7 * i / n) }

        val real = origReal.copyOf()
        val imag = origImag.copyOf()

        Radix2Fft.fft(real, imag)
        Radix2Fft.ifft(real, imag)

        for (i in 0 until n) {
            assertEquals("Real mismatch at $i", origReal[i], real[i], 1e-9)
            assertEquals("Imag mismatch at $i", origImag[i], imag[i], 1e-9)
        }
    }

    @Test
    fun computeSpectrum_identifiesExactBinAlignedSineWaveAmplitudeAndFrequency() {
        val n = 256
        val sampleRateHz = 256.0
        val targetFreqHz = 20.0
        val amplitude = 3.5

        val samples = DoubleArray(n) { i ->
            amplitude * sin(2.0 * PI * targetFreqHz * i / sampleRateHz)
        }

        val rectSpectrum = Radix2Fft.computeSpectrum(
            samples = samples,
            sampleRateHz = sampleRateHz,
            window = WindowType.RECTANGULAR,
            removeDcOffset = true
        )
        assertEquals(n / 2 + 1, rectSpectrum.frequenciesHz.size)
        assertEquals(20, rectSpectrum.dominantBinIndex)
        assertEquals(targetFreqHz, rectSpectrum.dominantFrequencyHz, 1e-9)
        assertEquals(amplitude, rectSpectrum.dominantMagnitude, 1e-6)

        val hannSpectrum = Radix2Fft.computeSpectrum(
            samples = samples,
            sampleRateHz = sampleRateHz,
            window = WindowType.HANN,
            removeDcOffset = true
        )
        assertEquals(20, hannSpectrum.dominantBinIndex)
        assertEquals(targetFreqHz, hannSpectrum.dominantFrequencyHz, 1e-9)
        assertEquals(amplitude, hannSpectrum.dominantMagnitude, 1e-6)
    }

    @Test
    fun computeSpectrum_removesGravityDcOffsetAndDetectsMultiToneDominantFrequency() {
        val n = 256
        val sampleRateHz = 100.0
        val samples = DoubleArray(n) { i ->
            val t = i / sampleRateHz
            9.81 + 2.0 * sin(2.0 * PI * 5.0 * t) + 0.8 * sin(2.0 * PI * 25.0 * t)
        }

        val spectrum = Radix2Fft.computeSpectrum(
            samples = samples,
            sampleRateHz = sampleRateHz,
            window = WindowType.HANN,
            removeDcOffset = true
        )

        // Bin resolution = 100 / 256 = 0.390625 Hz -> 5 Hz is around bin 13 (5.078125 Hz)
        assertEquals(5.0, spectrum.dominantFrequencyHz, 0.5)
        assertEquals(5.0, spectrum.interpolatedPeakFrequencyHz, 0.15)
        assertTrue("DC bin should be suppressed", spectrum.magnitudes[0] < 0.05)

        // Verify secondary tone at 25 Hz (bin 64) is also clearly visible
        assertTrue("25Hz component should be detected", spectrum.magnitudes[64] > 0.65)
    }

    @Test
    fun computeSpectrum_handlesZeroSignalGracefully() {
        val spectrum = Radix2Fft.computeSpectrum(DoubleArray(64), sampleRateHz = 100.0)
        assertEquals(0.0, spectrum.dominantFrequencyHz, 1e-9)
        assertEquals(0.0, spectrum.dominantMagnitude, 1e-9)
        assertEquals(0, spectrum.dominantBinIndex)
    }

    @Test(expected = IllegalArgumentException::class)
    fun computeSpectrum_rejectsNonPowerOfTwoLength() {
        Radix2Fft.computeSpectrum(DoubleArray(100), sampleRateHz = 100.0)
    }
}
