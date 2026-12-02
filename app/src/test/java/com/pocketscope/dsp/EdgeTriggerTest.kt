package com.pocketscope.dsp

import com.pocketscope.data.SampleRingBuffer
import com.pocketscope.data.SampleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class EdgeTriggerTest {

    private fun sineSnapshot(
        count: Int,
        freqHz: Double = 3.5,
        fsHz: Double = 100.0,
        amplitude: Double = 2.0,
        dcOffset: Double = 0.0,
        phaseRad: Double = 0.0
    ): SampleSnapshot {
        val buf = SampleRingBuffer(count)
        for (i in 0 until count) {
            val t = i / fsHz
            val v = dcOffset + amplitude * sin(2.0 * PI * freqHz * t + phaseRad)
            buf.push(i * (1000L / fsHz.toLong()), v, v)
        }
        return buf.snapshot(count)
    }

    @Test
    fun risingEdgeLocksSineWaveWithSubSamplePrecision() {
        val snap = sineSnapshot(count = 768, freqHz = 3.5, fsHz = 100.0, phaseRad = 0.37)
        val cfg = TriggerConfig(
            mode = TriggerMode.AUTO,
            slope = TriggerSlope.RISING,
            source = TriggerSource.FILTERED,
            level = 0.5,
            preTriggerRatio = 0.25f
        )

        val res = EdgeTrigger.apply(snap, cfg, displayPoints = 256)
        assertTrue(res.triggered)
        assertEquals(TriggerStatus.TRIGGERED, res.status)
        assertEquals(256, res.snapshot.size)

        // At triggerDisplayIndex and triggerDisplayIndex + 1, the waveform must bracket level = 0.5
        val idx = res.triggerDisplayIndex
        val sPrev = res.snapshot.filtered[idx]
        val sCurr = res.snapshot.filtered[idx + 1]
        assertTrue("Expected sPrev < 0.5, got $sPrev", sPrev < 0.5)
        assertTrue("Expected sCurr >= 0.5, got $sCurr", sCurr >= 0.5)

        val interp = sPrev + res.fractionalOffset * (sCurr - sPrev)
        assertEquals(0.5, interp, 1e-6)
    }

    @Test
    fun fallingEdgeLocksSineWaveAccurately() {
        val snap = sineSnapshot(count = 768, freqHz = 4.0, fsHz = 100.0, phaseRad = 1.1)
        val cfg = TriggerConfig(
            mode = TriggerMode.NORMAL,
            slope = TriggerSlope.FALLING,
            source = TriggerSource.FILTERED,
            level = -0.3,
            preTriggerRatio = 0.25f
        )

        val res = EdgeTrigger.apply(snap, cfg, displayPoints = 256)
        assertTrue(res.triggered)
        assertEquals(TriggerStatus.TRIGGERED, res.status)

        val idx = res.triggerDisplayIndex
        val sPrev = res.snapshot.filtered[idx]
        val sCurr = res.snapshot.filtered[idx + 1]
        assertTrue("Expected sPrev > -0.3, got $sPrev", sPrev > -0.3)
        assertTrue("Expected sCurr <= -0.3, got $sCurr", sCurr <= -0.3)

        val interp = sPrev + res.fractionalOffset * (sCurr - sPrev)
        assertEquals(-0.3, interp, 1e-6)
    }

    @Test
    fun hysteresisRejectsSmallChatterAroundThreshold() {
        // Construct a waveform that rises once cleanly, then chatters +/-0.02 around level=0.0
        val n = 600
        val buf = SampleRingBuffer(n)
        for (i in 0 until n) {
            val v = when {
                i < 100 -> -2.0
                i < 120 -> -2.0 + (i - 100) * 0.2 // clean rising crossing near i=110
                i < 350 -> 2.0
                else -> if (i % 2 == 0) -0.01 else 0.01 // tiny noise chatter around 0.0 (span=4.0, hyst=0.16)
            }
            buf.push(i * 10L, v, v)
        }
        val snap = buf.snapshot(n)
        val cfg = TriggerConfig(
            mode = TriggerMode.NORMAL,
            slope = TriggerSlope.RISING,
            level = 0.0,
            hysteresisRatio = 0.04,
            preTriggerRatio = 0.25f
        )

        val res = EdgeTrigger.apply(snap, cfg, displayPoints = 256)
        assertTrue(res.triggered)
        // Must lock onto the clean edge around i=110, NOT the chatter after i=350!
        val postAvg = res.snapshot.filtered.slice(100..200).average()
        assertTrue("Expected post-trigger plateau near +2.0, got $postAvg", postAvg > 1.5)
    }

    @Test
    fun autoModeFallsBackWhenLevelUnreachableWhileNormalWaits() {
        val snap = sineSnapshot(count = 512, amplitude = 1.0, dcOffset = 0.0)
        val autoCfg = TriggerConfig(mode = TriggerMode.AUTO, level = 5.0)
        val normalCfg = TriggerConfig(mode = TriggerMode.NORMAL, level = 5.0)

        val autoRes = EdgeTrigger.apply(snap, autoCfg, displayPoints = 256)
        assertFalse(autoRes.triggered)
        assertEquals(TriggerStatus.AUTO_FREE, autoRes.status)
        assertEquals(256, autoRes.snapshot.size)

        val normalRes = EdgeTrigger.apply(snap, normalCfg, displayPoints = 256)
        assertFalse(normalRes.triggered)
        assertEquals(TriggerStatus.WAITING, normalRes.status)
        assertEquals(0, normalRes.snapshot.size)
    }

    @Test
    fun singleModeIgnoresOldEdgesBeforeArmedSequence() {
        val snap = sineSnapshot(count = 600, freqHz = 2.0, fsHz = 100.0)
        val cfg = TriggerConfig(mode = TriggerMode.SINGLE, slope = TriggerSlope.RISING, level = 0.0)

        // Armed at the very end of the buffer -> no new edge has arrived yet
        val resWaiting = EdgeTrigger.apply(
            searchSnapshot = snap,
            config = cfg,
            displayPoints = 256,
            minTriggerSequence = snap.endSequence
        )
        assertFalse(resWaiting.triggered)
        assertEquals(TriggerStatus.WAITING, resWaiting.status)

        // Armed earlier (before a newer rising edge with enough post-trigger samples) -> captures!
        val resCaptured = EdgeTrigger.apply(
            searchSnapshot = snap,
            config = cfg,
            displayPoints = 256,
            minTriggerSequence = 100L
        )
        assertTrue(resCaptured.triggered)
        assertEquals(TriggerStatus.SINGLE_CAPTURED, resCaptured.status)
        assertEquals(256, resCaptured.snapshot.size)
    }
}
