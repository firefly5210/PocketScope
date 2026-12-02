package com.pocketscope.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ScopeCursorTest {

    @Test
    fun timeCursorsMeasurePeriodAndFrequencyOfSineWave() {
        // 256 points at 100 Hz => span = 255 / 100 = 2.55 s
        val fs = 100.0
        val freq = 5.0 // period = 0.20 s
        val samples = DoubleArray(256) { i -> 2.0 * sin(2.0 * PI * freq * (i / fs)) }
        val yRange = ScopeCursorCalculator.computeYRange(samples, samples, false, true)

        // Place X1 at sample 50 and X2 at sample 70 (20 samples = 0.20 s = 1 full cycle of 5 Hz)
        val state = CursorState(
            mode = CursorMode.BOTH,
            x1Frac = 50f / 255f,
            x2Frac = 70f / 255f,
            y1Frac = 0.25f,
            y2Frac = 0.75f
        )

        val m = ScopeCursorCalculator.compute(
            trackSamples = samples,
            sampleRateHz = fs,
            yRange = yRange,
            cursorState = state,
            referenceXFrac = 0f,
            isTriggeredAligned = false
        )

        assertEquals(0.20, m.deltaTSec, 1e-4)
        assertNotNull(m.freqHz)
        assertEquals(5.0, m.freqHz!!, 1e-2)

        // Tracked values one full period apart should match
        assertNotNull(m.vAtX1)
        assertNotNull(m.vAtX2)
        assertEquals(0.0, m.deltaVTrack!!, 1e-3)

        // Y1 at 25% from top, Y2 at 75% from top => deltaY = 0.5 * ySpan
        assertEquals(yRange.ySpan * 0.5, m.deltaY, 1e-6)
    }

    @Test
    fun coincidentTimeCursorsReturnNullFrequency() {
        val samples = DoubleArray(128) { 1.0 }
        val yRange = ScopeYRange(-1.0, 3.0)
        val state = CursorState(mode = CursorMode.TIME, x1Frac = 0.4f, x2Frac = 0.4f)

        val m = ScopeCursorCalculator.compute(samples, 100.0, yRange, state)
        assertEquals(0.0, m.deltaTSec, 1e-9)
        assertNull(m.freqHz)
    }

    @Test
    fun formatTimeUsesMillisecondsUnderOneSecond() {
        assertEquals("+250.0 ms", ScopeCursorCalculator.formatTime(0.25, signed = true))
        assertEquals("-12.5 ms", ScopeCursorCalculator.formatTime(-0.0125, signed = true))
        assertEquals("1.250 s", ScopeCursorCalculator.formatTime(1.25, signed = false))
    }
}
