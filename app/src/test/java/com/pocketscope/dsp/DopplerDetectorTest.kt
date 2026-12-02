package com.pocketscope.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        staticSpurShiftHz: Double? = null,
        staticSpurAmp: Double = 0.04,
        noiseAmp: Double = 0.002,
        seed: Int = 7
    ): DoubleArray {
        val rng = Random(seed)
        return DoubleArray(n) { i ->
            val t = i / fs
            val carrier = 0.85 * sin(2.0 * PI * carrierHz * t)
            val spur = if (staticSpurShiftHz != null) {
                staticSpurAmp * sin(2.0 * PI * (carrierHz + staticSpurShiftHz) * t)
            } else {
                0.0
            }
            val echo = if (echoShiftHz != null) {
                echoAmplitude * sin(2.0 * PI * (carrierHz + echoShiftHz) * t)
            } else {
                0.0
            }
            val noise = (rng.nextDouble() - 0.5) * noiseAmp
            carrier + spur + echo + noise
        }
    }

    private fun calibrate(
        detector: DopplerDetector,
        staticSpurShiftHz: Double? = null,
        staticSpurAmp: Double = 0.04
    ) {
        for (i in 0 until DopplerDetector.CALIBRATION_FRAME_COUNT) {
            val frame = synthFrame(
                echoShiftHz = null,
                staticSpurShiftHz = staticSpurShiftHz,
                staticSpurAmp = staticSpurAmp,
                seed = 100 + i
            )
            val res = detector.processFrame(frame, timestampMs = i * 25L)
            assertTrue(res.isCalibrating)
        }
    }

    @Test
    fun baselineSubtractionSuppressesStaticAsymmetricSpur() {
        val detector = DopplerDetector()
        // Simulate a strong asymmetric static speaker-to-mic skirt at +47 Hz (4 bins)
        calibrate(detector, staticSpurShiftHz = +47.0, staticSpurAmp = 0.05)

        // Stationary frames after calibration must produce ZERO false triggers
        for (i in 0 until 10) {
            val res = detector.processFrame(
                synthFrame(staticSpurShiftHz = +47.0, staticSpurAmp = 0.05, seed = 200 + i),
                timestampMs = 500L + i * 25L
            )
            assertFalse(res.isCalibrating)
            assertEquals(MotionDirection.NONE, res.direction)
            assertEquals(DopplerGesture.IDLE, res.detectedGesture)
        }

        // Now add a real hand echo at +70 Hz => immediately detected!
        val activeRes = detector.processFrame(
            synthFrame(echoShiftHz = +70.0, echoAmplitude = 0.06, staticSpurShiftHz = +47.0, staticSpurAmp = 0.05),
            timestampMs = 900L
        )
        assertEquals(MotionDirection.APPROACHING, activeRes.direction)
        assertTrue(activeRes.shiftHz > 40.0)
    }

    @Test
    fun singleLongPushEmitsExactlyOnceWithoutFalseDoubleTap() {
        val detector = DopplerDetector()
        calibrate(detector)

        val pushFrame = synthFrame(echoShiftHz = +65.0)
        val idleFrame = synthFrame(echoShiftHz = null)

        val emitted = mutableListOf<DopplerGesture>()
        // 16 consecutive push frames (~400 ms long push), then 6 idle frames
        var t = 1000L
        for (i in 0 until 16) {
            val res = detector.processFrame(pushFrame, timestampMs = t)
            if (res.detectedGesture != DopplerGesture.IDLE) emitted += res.detectedGesture
            t += 25L
        }
        for (i in 0 until 6) {
            val res = detector.processFrame(idleFrame, timestampMs = t)
            if (res.detectedGesture != DopplerGesture.IDLE) emitted += res.detectedGesture
            t += 25L
        }

        assertEquals(listOf(DopplerGesture.PUSH), emitted)
    }

    @Test
    fun singleFrameMultipathDropoutDoesNotBreakStroke() {
        val detector = DopplerDetector()
        calibrate(detector)

        val pullFrame = synthFrame(echoShiftHz = -70.0)
        val idleFrame = synthFrame(echoShiftHz = null)

        val emitted = mutableListOf<DopplerGesture>()
        var t = 2000L
        // 1 pull frame, 1 multipath dip frame, then 3 pull frames -> should cleanly emit 1 PULL
        val sequence = listOf(pullFrame, idleFrame, pullFrame, pullFrame, pullFrame, idleFrame, idleFrame, idleFrame)
        for (frame in sequence) {
            val res = detector.processFrame(frame, timestampMs = t)
            if (res.detectedGesture != DopplerGesture.IDLE) emitted += res.detectedGesture
            t += 25L
        }

        assertEquals(listOf(DopplerGesture.PULL), emitted)
    }

    @Test
    fun pushFollowedQuicklyByPullTriggersWaveGesture() {
        val detector = DopplerDetector()
        calibrate(detector)

        val pushFrame = synthFrame(echoShiftHz = +65.0)
        val pullFrame = synthFrame(echoShiftHz = -65.0)

        detector.processFrame(pushFrame, timestampMs = 3000L)
        detector.processFrame(pushFrame, timestampMs = 3025L)
        val waveRes = detector.processFrame(pullFrame, timestampMs = 3050L)

        assertEquals(DopplerGesture.WAVE, waveRes.detectedGesture)
    }
}
