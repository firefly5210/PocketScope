package com.pocketscope.dsp

import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * High-level hand gestures inferred from ultrasonic Doppler frequency shifts.
 */
enum class DopplerGesture(val label: String, val symbol: String) {
    IDLE("等待手势", "—"),
    PUSH("手掌靠近 (Push)", "⬆️"),
    PULL("手掌远离 (Pull)", "⬇️"),
    WAVE("隔空挥手 (Wave)", "👋"),
    DOUBLE_TAP("隔空双击 (Double Tap)", "✌️")
}

/**
 * Instantaneous motion direction detected on a single STFT frame.
 */
enum class MotionDirection(val label: String) {
    NONE("静止"),
    APPROACHING("靠近 (+)"),
    RECEDING("远离 (-)")
}

/**
 * Result of analyzing one STFT audio frame around the ultrasonic carrier frequency.
 */
data class DopplerFrameResult(
    val carrierPeakHz: Double,
    val carrierPeakMag: Double,
    val noiseFloorMag: Double,
    val positiveEnergy: Double,
    val negativeEnergy: Double,
    val shiftHz: Double,
    val velocityMps: Double,
    val direction: MotionDirection,
    val detectedGesture: DopplerGesture,
    val activeGesture: DopplerGesture,
    val bandNormalized: FloatArray,
    val isCalibrating: Boolean = false
)

/**
 * Pure Kotlin acoustic Doppler shift analyzer & gesture recognizer inspired by SoundWave.
 *
 * Uses a 4096-point Hann-windowed Radix-2 FFT at 48 kHz (11.71875 Hz/bin) around an exact-bin
 * ultrasonic carrier (default 18515.625 Hz = bin 1580). Includes per-bin adaptive background
 * baseline subtraction, temporal EMA smoothing, Schmitt enter/exit hysteresis, and stroke
 * deduplication for reliable, low-false-trigger gesture recognition.
 */
class DopplerDetector(
    val sampleRateHz: Double = DEFAULT_SAMPLE_RATE_HZ,
    val fftSize: Int = DEFAULT_FFT_SIZE,
    carrierHz: Double = DEFAULT_CARRIER_HZ,
    sensitivity: Float = 1.0f
) {
    init {
        require(Radix2Fft.isPowerOfTwo(fftSize) && fftSize >= 512) {
            "fftSize must be power of 2 >= 512, was $fftSize"
        }
        require(sampleRateHz > 0.0) { "sampleRateHz must be > 0" }
    }

    var carrierHz: Double = carrierHz
        set(value) {
            val clamped = value.coerceIn(15_000.0, sampleRateHz * 0.45)
            if (field != clamped) {
                field = clamped
                recalibrateBaseline()
            }
        }

    /**
     * Higher sensitivity lowers the sideband excess threshold (0.4 .. 2.5, default 1.0).
     */
    var sensitivity: Float = sensitivity
        set(value) {
            field = value.coerceIn(0.4f, 2.5f)
        }

    private val hannWindow = Radix2Fft.windowCoefficients(fftSize, WindowType.HANN)
    private val real = DoubleArray(fftSize)
    private val imag = DoubleArray(fftSize)

    private val binResolutionHz = sampleRateHz / fftSize
    private val halfBandBins = WATERFALL_HALF_BINS
    private val bandSize = halfBandBins * 2 + 1

    // Adaptive per-bin static background baseline (cancels phone speaker->mic skirt & static room echoes)
    private val baselineMag = DoubleArray(bandSize)
    private var calibrationFrames = 0
    private var smoothedPosEnergy = 0.0
    private var smoothedNegEnergy = 0.0
    private var prevFrameDir = MotionDirection.NONE

    // Gesture state machine fields
    private var currentStrokeDir = MotionDirection.NONE
    private var strokeStartMs = 0L
    private var strokeFrames = 0
    private var dropoutFrames = 0
    private var strokeAlreadyEmitted = false

    private var lastPushMs = -10_000L
    private var lastPullMs = -10_000L
    private var lastWaveMs = -10_000L
    private var lastGestureEmitMs = -10_000L
    private var lastActiveGesture = DopplerGesture.IDLE
    private var activeGestureHoldUntilMs = 0L

    fun recalibrateBaseline() {
        baselineMag.fill(0.0)
        calibrationFrames = 0
        smoothedPosEnergy = 0.0
        smoothedNegEnergy = 0.0
        prevFrameDir = MotionDirection.NONE
        currentStrokeDir = MotionDirection.NONE
        strokeFrames = 0
        dropoutFrames = 0
        strokeAlreadyEmitted = false
    }

    fun reset() {
        recalibrateBaseline()
        strokeStartMs = 0L
        lastPushMs = -10_000L
        lastPullMs = -10_000L
        lastWaveMs = -10_000L
        lastGestureEmitMs = -10_000L
        lastActiveGesture = DopplerGesture.IDLE
        activeGestureHoldUntilMs = 0L
    }

    /**
     * Processes one [fftSize]-sample audio frame (normalized roughly to `-1.0 .. +1.0`).
     */
    fun processFrame(samples: DoubleArray, timestampMs: Long): DopplerFrameResult {
        require(samples.size == fftSize) {
            "Expected $fftSize samples, got ${samples.size}"
        }

        for (i in 0 until fftSize) {
            real[i] = samples[i] * hannWindow[i]
            imag[i] = 0.0
        }
        Radix2Fft.fft(real, imag)

        val maxBin = (fftSize ushr 1) - 1
        val nominalBin = (carrierHz / binResolutionHz).roundToInt()
            .coerceIn(halfBandBins + 4, maxBin - halfBandBins - 4)

        // Track actual carrier peak within +/-2 bins (handles minor DAC/ADC clock drift)
        var peakBin = nominalBin
        var peakMag = 0.0
        for (k in (nominalBin - 2)..(nominalBin + 2)) {
            val mag = hypot(real[k], imag[k])
            if (mag > peakMag) {
                peakMag = mag
                peakBin = k
            }
        }

        // Extract local spectrum magnitudes around peakBin [-halfBandBins .. +halfBandBins]
        val localMag = DoubleArray(bandSize)
        for (i in 0 until bandSize) {
            val k = (peakBin - halfBandBins + i).coerceIn(1, maxBin)
            localMag[i] = hypot(real[k], imag[k])
        }

        // Estimate outer noise floor from quiet outer bins (offset 25..32)
        var noiseSum = 0.0
        var noiseCount = 0
        for (offset in 25..halfBandBins) {
            noiseSum += localMag[halfBandBins - offset]
            noiseSum += localMag[halfBandBins + offset]
            noiseCount += 2
        }
        val noiseFloor = max(if (noiseCount > 0) noiseSum / noiseCount else 1e-6, 1e-6)

        // Build normalized dB waterfall slice centered on peakBin
        val bandNormalized = FloatArray(bandSize)
        val refPeak = max(peakMag, noiseFloor * 10.0)
        val dbFloor = -58.0
        for (i in 0 until bandSize) {
            val mag = max(localMag[i], 1e-9)
            val db = 20.0 * (ln(mag / refPeak) / LN10)
            bandNormalized[i] = ((db - dbFloor) / (-dbFloor)).coerceIn(0.0, 1.0).toFloat()
        }

        // Fast initial calibration phase (~12 frames ≈ 250 ms) to learn static speaker->mic skirt
        if (calibrationFrames < CALIBRATION_FRAME_COUNT) {
            val n = calibrationFrames + 1
            for (i in 0 until bandSize) {
                baselineMag[i] = baselineMag[i] + (localMag[i] - baselineMag[i]) / n
            }
            calibrationFrames = n
            return DopplerFrameResult(
                carrierPeakHz = peakBin * binResolutionHz,
                carrierPeakMag = peakMag,
                noiseFloorMag = noiseFloor,
                positiveEnergy = 0.0,
                negativeEnergy = 0.0,
                shiftHz = 0.0,
                velocityMps = 0.0,
                direction = MotionDirection.NONE,
                detectedGesture = DopplerGesture.IDLE,
                activeGesture = DopplerGesture.IDLE,
                bandNormalized = bandNormalized,
                isCalibrating = true
            )
        }

        // Per-bin adaptive threshold: cancels asymmetric static skirt while staying sensitive to hand echoes
        val sens = sensitivity.toDouble()
        val baselineMult = (2.6 / sens).coerceIn(1.35, 5.5)
        val snrMult = (3.4 / sens).coerceIn(1.6, 8.0)
        val minGlobalFloor = noiseFloor * snrMult

        // Exact-bin carrier + baseline subtraction allows a tighter 2-bin guard (~23.4 Hz => ~0.21 m/s!)
        val guardBins = 2
        val sidebandMaxOffset = 22

        var rawPosEnergy = 0.0
        var rawNegEnergy = 0.0
        var weightedShiftSum = 0.0
        var totalExcess = 0.0

        for (offset in guardBins..sidebandMaxOffset) {
            val pIdx = halfBandBins + offset
            val pThresh = max(baselineMag[pIdx] * baselineMult, minGlobalFloor)
            val pMag = localMag[pIdx]
            if (pMag > pThresh) {
                val excess = pMag - pThresh
                rawPosEnergy += excess
                weightedShiftSum += excess * (offset * binResolutionHz)
                totalExcess += excess
            }

            val nIdx = halfBandBins - offset
            val nThresh = max(baselineMag[nIdx] * baselineMult, minGlobalFloor)
            val nMag = localMag[nIdx]
            if (nMag > nThresh) {
                val excess = nMag - nThresh
                rawNegEnergy += excess
                weightedShiftSum -= excess * (offset * binResolutionHz)
                totalExcess += excess
            }
        }

        // Temporal EMA smoothing suppresses 1-frame multipath dips (lambda/2 ≈ 9.2 mm)
        smoothedPosEnergy = ENERGY_EMA_ALPHA * rawPosEnergy + (1.0 - ENERGY_EMA_ALPHA) * smoothedPosEnergy
        smoothedNegEnergy = ENERGY_EMA_ALPHA * rawNegEnergy + (1.0 - ENERGY_EMA_ALPHA) * smoothedNegEnergy

        // Schmitt enter/exit hysteresis for instantaneous motion direction
        val enterMinEnergy = max(minGlobalFloor * 0.9, peakMag * (0.004 / sens))
        val exitMinEnergy = enterMinEnergy * 0.55

        val posFloor = if (prevFrameDir == MotionDirection.APPROACHING) exitMinEnergy else enterMinEnergy
        val negFloor = if (prevFrameDir == MotionDirection.RECEDING) exitMinEnergy else enterMinEnergy
        val ratioReq = if (prevFrameDir == MotionDirection.NONE) 1.55 else 1.25

        val frameDir = when {
            smoothedPosEnergy > posFloor && smoothedPosEnergy > smoothedNegEnergy * ratioReq -> MotionDirection.APPROACHING
            smoothedNegEnergy > negFloor && smoothedNegEnergy > smoothedPosEnergy * ratioReq -> MotionDirection.RECEDING
            else -> MotionDirection.NONE
        }
        prevFrameDir = frameDir

        // Slowly adapt static baseline ONLY when scene is idle (no hand moving)
        if (frameDir == MotionDirection.NONE) {
            for (i in 0 until bandSize) {
                baselineMag[i] = (1.0 - IDLE_BASELINE_ALPHA) * baselineMag[i] + IDLE_BASELINE_ALPHA * localMag[i]
            }
        }

        val rawShiftHz = if (totalExcess > 0.0) weightedShiftSum / totalExcess else 0.0
        val shiftHz = if (frameDir == MotionDirection.NONE) 0.0 else rawShiftHz
        val velocityMps = shiftHz * SPEED_OF_SOUND_MPS / (2.0 * carrierHz)

        val emittedGesture = updateGestureStateMachine(frameDir, timestampMs)
        if (emittedGesture != DopplerGesture.IDLE) {
            lastActiveGesture = emittedGesture
            activeGestureHoldUntilMs = timestampMs + GESTURE_DISPLAY_HOLD_MS
        } else if (timestampMs > activeGestureHoldUntilMs) {
            lastActiveGesture = DopplerGesture.IDLE
        }

        return DopplerFrameResult(
            carrierPeakHz = peakBin * binResolutionHz,
            carrierPeakMag = peakMag,
            noiseFloorMag = noiseFloor,
            positiveEnergy = smoothedPosEnergy,
            negativeEnergy = smoothedNegEnergy,
            shiftHz = shiftHz,
            velocityMps = velocityMps,
            direction = frameDir,
            detectedGesture = emittedGesture,
            activeGesture = lastActiveGesture,
            bandNormalized = bandNormalized,
            isCalibrating = false
        )
    }

    private fun updateGestureStateMachine(dir: MotionDirection, nowMs: Long): DopplerGesture {
        var emitted = DopplerGesture.IDLE

        if (dir != MotionDirection.NONE) {
            dropoutFrames = 0
            if (dir == currentStrokeDir) {
                strokeFrames++
            } else {
                // Direct reversal from one valid stroke into the opposite direction => WAVE!
                if (currentStrokeDir != MotionDirection.NONE && strokeFrames >= MIN_STROKE_FRAMES) {
                    if (nowMs - lastGestureEmitMs >= WAVE_COOLDOWN_MS) {
                        emitted = if (nowMs - lastWaveMs <= DOUBLE_TAP_WINDOW_MS) {
                            lastWaveMs = -10_000L
                            DopplerGesture.DOUBLE_TAP
                        } else {
                            lastWaveMs = nowMs
                            DopplerGesture.WAVE
                        }
                        lastGestureEmitMs = nowMs
                    }
                    // Mark the new reversed stroke as already part of this wave so it won't re-fire PULL/PUSH
                    currentStrokeDir = dir
                    strokeStartMs = nowMs
                    strokeFrames = 1
                    strokeAlreadyEmitted = true
                    return emitted
                }

                currentStrokeDir = dir
                strokeStartMs = nowMs
                strokeFrames = 1
                strokeAlreadyEmitted = false
            }

            // Emit sustained PUSH / PULL once held cleanly, and mark strokeAlreadyEmitted so end-of-stroke won't duplicate!
            if (!strokeAlreadyEmitted &&
                strokeFrames >= SUSTAINED_TRIGGER_FRAMES &&
                nowMs - lastGestureEmitMs >= GESTURE_COOLDOWN_MS
            ) {
                emitted = classifyStroke(dir, nowMs)
                if (emitted != DopplerGesture.IDLE) {
                    strokeAlreadyEmitted = true
                    lastGestureEmitMs = nowMs
                }
            }
        } else {
            // Allow 1-frame multipath dropout without prematurely ending the stroke
            if (currentStrokeDir != MotionDirection.NONE && dropoutFrames < MAX_DROPOUT_FRAMES) {
                dropoutFrames++
                return DopplerGesture.IDLE
            }

            // Stroke genuinely ended: emit only if it was long enough AND hasn't already emitted
            if (currentStrokeDir != MotionDirection.NONE &&
                !strokeAlreadyEmitted &&
                strokeFrames >= MIN_STROKE_FRAMES &&
                (nowMs - strokeStartMs) <= MAX_STROKE_MS &&
                nowMs - lastGestureEmitMs >= GESTURE_COOLDOWN_MS
            ) {
                emitted = classifyStroke(currentStrokeDir, nowMs)
                if (emitted != DopplerGesture.IDLE) {
                    lastGestureEmitMs = nowMs
                }
            }

            currentStrokeDir = MotionDirection.NONE
            strokeFrames = 0
            dropoutFrames = 0
            strokeAlreadyEmitted = false
        }

        return emitted
    }

    private fun classifyStroke(dir: MotionDirection, nowMs: Long): DopplerGesture {
        return when (dir) {
            MotionDirection.APPROACHING -> {
                val pairedWithPull = (nowMs - lastPullMs) <= WAVE_PAIR_WINDOW_MS
                val doublePush = (nowMs - lastPushMs) in MIN_DOUBLE_TAP_GAP_MS..DOUBLE_TAP_WINDOW_MS
                lastPushMs = nowMs
                when {
                    pairedWithPull -> {
                        lastWaveMs = nowMs
                        DopplerGesture.WAVE
                    }
                    doublePush -> DopplerGesture.DOUBLE_TAP
                    else -> DopplerGesture.PUSH
                }
            }

            MotionDirection.RECEDING -> {
                val pairedWithPush = (nowMs - lastPushMs) <= WAVE_PAIR_WINDOW_MS
                lastPullMs = nowMs
                if (pairedWithPush) {
                    lastWaveMs = nowMs
                    DopplerGesture.WAVE
                } else {
                    DopplerGesture.PULL
                }
            }

            MotionDirection.NONE -> DopplerGesture.IDLE
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 48_000.0
        const val DEFAULT_FFT_SIZE = 4096

        // Exact integer FFT bin frequencies at 48000 / 4096 = 11.71875 Hz/bin (zero Hann off-bin leakage)
        const val CARRIER_18_0_KHZ = 18_000.0      // bin 1536
        const val CARRIER_18_5_KHZ = 18_515.625    // bin 1580
        const val CARRIER_19_0_KHZ = 19_031.25     // bin 1624
        const val DEFAULT_CARRIER_HZ = CARRIER_18_5_KHZ

        const val WATERFALL_HALF_BINS = 32
        const val CALIBRATION_FRAME_COUNT = 12

        private const val SPEED_OF_SOUND_MPS = 343.0
        private val LN10 = ln(10.0)

        private const val ENERGY_EMA_ALPHA = 0.65
        private const val IDLE_BASELINE_ALPHA = 0.025

        private const val MIN_STROKE_FRAMES = 2
        private const val SUSTAINED_TRIGGER_FRAMES = 3
        private const val MAX_DROPOUT_FRAMES = 1
        private const val MAX_STROKE_MS = 1200L
        private const val WAVE_PAIR_WINDOW_MS = 520L
        private const val MIN_DOUBLE_TAP_GAP_MS = 280L
        private const val DOUBLE_TAP_WINDOW_MS = 950L
        private const val GESTURE_COOLDOWN_MS = 380L
        private const val WAVE_COOLDOWN_MS = 300L
        private const val GESTURE_DISPLAY_HOLD_MS = 1200L
    }
}
