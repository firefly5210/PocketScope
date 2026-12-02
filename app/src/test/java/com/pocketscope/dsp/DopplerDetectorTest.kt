package com.pocketscope.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class DopplerDetectorTest {

    private val fs = DopplerDetector.DEFAULT_SAMPLE_RATE_HZ
    private val n = DopplerDetector.DEFAULT_FFT_SIZE
    private val carrierHz = DopplerDetector.DEFAULT_CARRIER_HZ

    private fun synthFrame(
        echoShiftHz: Double? = null,
        echoAmplitude: Double = 0.08,
        noiseAmp: Double = 0.002,
        seed: Int = 7
    ): DoubleArray {
        val rng = Random(seed)
        return DoubleArray(n) { i ->
            val t = i / fs
            val carrier = 0.85 * sin(2.0 * PI * carrierHz * t)
            val echo = if (echoShiftHz != null) {
                echoAmplitude * sin(2.0 * PI * (carrierHz + echoShiftHz) * t)
            } else {
                0.0
            }
            val noise = (rng.nextDouble() - 0.5) * noiseAmp
            carrier + echo + noise
        }
    }

    @Test
    fun pureCarrierReportsIdleAndZeroShift() {
        val detector = DopplerDetector()
        val frame = synthFrame(echoShiftHz = null)
        val res = detector.processFrame(frame, timestampMs = 100L)

        assertEquals(MotionDirection.NONE, res.direction)
        assertEquals(DopplerGesture.IDLE, res.detectedGesture)
        assertEquals(0.0, res.shiftHz, 1e-6)
        assertEquals(DopplerDetector.WATERFALL_HALF_BINS * 2 + 1, res.bandNormalized.size)
        // Center bin (carrier) should be near 1.0 in normalized waterfall slice
        assertTrue(res.bandNormalized[DopplerDetector.WATERFALL_HALF_BINS] > 0.9f)
    }

    @Test
    fun positiveShiftDetectsApproachingAndPushGesture() {
        val detector = DopplerDetector()
        val pushFrame = synthFrame(echoShiftHz = +70.0) // ~0.65 m/s approaching

        var lastRes = detector.processFrame(pushFrame, timestampMs = 1000L)
        assertEquals(MotionDirection.APPROACHING, lastRes.direction)
        assertTrue("Expected positive shiftHz > 40, got ${lastRes.shiftHz}", lastRes.shiftHz > 40.0)
        assertTrue("Expected positive velocityMps > 0.3", lastRes.velocityMps > 0.3)

        // Feed 3 consecutive frames => triggers PUSH gesture
        detector.processFrame(pushFrame, timestampMs = 1025L)
        lastRes = detector.processFrame(pushFrame, timestampMs = 1050L)
        assertEquals(DopplerGesture.PUSH, lastRes.detectedGesture)
    }

    @Test
    fun negativeShiftDetectsRecedingAndPullGesture() {
        val detector = DopplerDetector()
        val pullFrame = synthFrame(echoShiftHz = -75.0) // ~0.70 m/s receding

        detector.processFrame(pullFrame, timestampMs = 2000L)
        detector.processFrame(pullFrame, timestampMs = 2025L)
        val res = detector.processFrame(pullFrame, timestampMs = 2050L)

        assertEquals(MotionDirection.RECEDING, res.direction)
        assertTrue("Expected negative shiftHz < -40, got ${res.shiftHz}", res.shiftHz < -40.0)
        assertEquals(DopplerGesture.PULL, res.detectedGesture)
    }

    @Test
    fun pushFollowedQuicklyByPullTriggersWaveGesture() {
        val detector = DopplerDetector()
        val pushFrame = synthFrame(echoShiftHz = +65.0)
        val pullFrame = synthFrame(echoShiftHz = -65.0)

        // Short push (2 frames)
        detector.processFrame(pushFrame, timestampMs = 3000L)
        detector.processFrame(pushFrame, timestampMs = 3025L)
        // Immediately reverses into pull => WAVE
        val waveRes = detector.processFrame(pullFrame, timestampMs = 3050L)
        assertEquals(DopplerGesture.WAVE, waveRes.detectedGesture)
    }
}
