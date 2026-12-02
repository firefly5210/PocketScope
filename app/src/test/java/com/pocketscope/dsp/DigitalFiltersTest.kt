package com.pocketscope.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DigitalFiltersTest {

    @Test
    fun movingAverage_preservesDcDuringWarmupAndSteadyState() {
        val filter = MovingAverageFilter(windowSize = 5)
        repeat(20) {
            assertEquals(9.81, filter.process(9.81), 1e-9)
        }
    }

    @Test
    fun movingAverage_computesExactSlidingWindow() {
        val filter = MovingAverageFilter(windowSize = 3)
        val input = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0)
        val expected = doubleArrayOf(1.0, 1.5, 2.0, 3.0, 4.0, 5.0)
        val actual = filter.processAll(input)
        for (i in expected.indices) {
            assertEquals("Mismatch at index $i", expected[i], actual[i], 1e-9)
        }
    }

    @Test
    fun movingAverage_suppressesAlternatingNoiseAndResetsCleanly() {
        val filter = MovingAverageFilter(windowSize = 4)
        // Alternating +10, -10 around DC=5.0 -> exact average over 4 samples is 5.0
        val input = DoubleArray(12) { i -> 5.0 + if (i % 2 == 0) 10.0 else -10.0 }
        val out = filter.processAll(input)
        assertEquals(5.0, out.last(), 1e-9)

        filter.reset()
        assertEquals(42.0, filter.process(42.0), 1e-9)
    }

    @Test
    fun movingAverage_maintainsAccuracyAcrossPeriodicResync() {
        val filter = MovingAverageFilter(windowSize = 8)
        repeat(5000) { i ->
            filter.process((i % 10).toDouble())
        }
        repeat(16) {
            filter.process(3.5)
        }
        assertEquals(3.5, filter.process(3.5), 1e-9)
    }

    @Test(expected = IllegalArgumentException::class)
    fun movingAverage_rejectsNonPositiveWindowSize() {
        MovingAverageFilter(0)
    }

    @Test
    fun firstOrderLowPass_followsExactRecurrenceAndResets() {
        val filter = FirstOrderLowPassFilter(alpha = 0.25)
        assertEquals(10.0, filter.process(10.0), 1e-9)
        // y[1] = 0.25 * 20 + 0.75 * 10 = 12.5
        assertEquals(12.5, filter.process(20.0), 1e-9)
        // y[2] = 0.25 * 20 + 0.75 * 12.5 = 14.375
        assertEquals(14.375, filter.process(20.0), 1e-9)

        filter.reset()
        assertEquals(-5.0, filter.process(-5.0), 1e-9)
    }

    @Test
    fun firstOrderLowPass_fromCutoffAttenuatesHighFrequencyMoreThanLowFrequency() {
        val sampleRateHz = 200.0
        val cutoffHz = 5.0
        val lowPassLow = FirstOrderLowPassFilter.fromCutoff(cutoffHz, sampleRateHz)
        val lowPassHigh = FirstOrderLowPassFilter.fromCutoff(cutoffHz, sampleRateHz)

        val totalSamples = 400
        var maxLowAmp = 0.0
        var maxHighAmp = 0.0

        for (i in 0 until totalSamples) {
            val t = i / sampleRateHz
            val lowOut = lowPassLow.process(sin(2.0 * PI * 1.0 * t))
            val highOut = lowPassHigh.process(sin(2.0 * PI * 50.0 * t))
            if (i >= 200) { // steady state
                maxLowAmp = maxOf(maxLowAmp, abs(lowOut))
                maxHighAmp = maxOf(maxHighAmp, abs(highOut))
            }
        }

        assertTrue("Expected 1Hz signal to mostly pass, got $maxLowAmp", maxLowAmp > 0.90)
        assertTrue("Expected 50Hz signal to be strongly attenuated, got $maxHighAmp", maxHighAmp < 0.20)
    }

    @Test(expected = IllegalArgumentException::class)
    fun firstOrderLowPass_rejectsInvalidAlpha() {
        FirstOrderLowPassFilter(0.0)
    }

    @Test
    fun passthroughFilter_returnsInputUnchanged() {
        val filter = PassthroughFilter()
        assertEquals(-12.34, filter.process(-12.34), 1e-12)
        filter.reset()
        assertEquals(56.78, filter.process(56.78), 1e-12)
    }
}
