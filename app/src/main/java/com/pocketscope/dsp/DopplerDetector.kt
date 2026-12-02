package com.pocketscope.dsp

import kotlin.math.abs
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
    val bandNormalized: FloatArray
)

/**
 * Pure Kotlin acoustic Doppler shift analyzer & gesture recognizer inspired by SoundWave.
 *
 * Uses a 4096-point Hann-windowed Radix-2 FFT at 48 kHz (11.72 Hz/bin) around an ultrasonic
 * carrier (default 18.5 kHz). Direct speaker-to-mic leakage forms the center peak; a moving
 * hand reflects shifted sidebands (+Δf when approaching, -Δf when receding).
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
            field = value.coerceIn(15_000.0, sampleRateHz * 0.45)
        }

    /**
     * Higher sensitivity lowers the sideband SNR threshold (0.4 .. 2.5, default 1.0).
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

    // Gesture state machine fields
    private var lastMotionDir = MotionDirection.NONE
    private var motionStartMs = 0L
    private var lastPushEndMs = -10_000L
    private var lastPullEndMs = -10_000L
    private var lastWaveMs = -10_000L
    private var lastGestureEmitMs = -10_000L
    private var lastActiveGesture = DopplerGesture.IDLE
    private var activeGestureHoldUntilMs = 0L
    private var consecutiveFrames = 0

    fun reset() {
        lastMotionDir = MotionDirection.NONE
        motionStartMs = 0L
        lastPushEndMs = -10_000L
        lastPullEndMs = -10_000L
        lastWaveMs = -10_000L
        lastGestureEmitMs = -10_000L
        lastActiveGesture = DopplerGesture.IDLE
        activeGestureHoldUntilMs = 0L
        consecutiveFrames = 0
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

        // Estimate local noise floor from outer quiet bins (offset 26..34 on both sides)
        var noiseSum = 0.0
        var noiseCount = 0
        for (offset in 26..34) {
            val leftK = peakBin - offset
            val rightK = peakBin + offset
            if (leftK >= 1) {
                noiseSum += hypot(real[leftK], imag[leftK])
                noiseCount++
            }
            if (rightK <= maxBin) {
                noiseSum += hypot(real[rightK], imag[rightK])
                noiseCount++
            }
        }
        val noiseFloor = max(if (noiseCount > 0) noiseSum / noiseCount else 1e-6, 1e-6)

        // Threshold combines noise-floor SNR and carrier-relative Hann sidelobe suppression
        val snrFactor = (4.5 / sensitivity.toDouble()).coerceIn(1.8, 10.0)
        val relFactor = (0.018 / sensitivity.toDouble()).coerceIn(0.006, 0.05)
        val binThreshold = max(noiseFloor * snrFactor, peakMag * relFactor)

        // Guard +/-2 bins around carrier peak to ignore Hann mainlobe of direct speaker->mic path
        val guardBins = 3
        val sidebandMaxOffset = 22 // ~258 Hz (~2.4 m/s max hand speed)

        var posEnergy = 0.0
        var negEnergy = 0.0
        var weightedShiftSum = 0.0
        var totalExcess = 0.0

        for (offset in guardBins..sidebandMaxOffset) {
            val pK = peakBin + offset
            if (pK <= maxBin) {
                val m = hypot(real[pK], imag[pK])
                if (m > binThreshold) {
                    val excess = m - binThreshold
                    posEnergy += excess
                    weightedShiftSum += excess * (offset * binResolutionHz)
                    totalExcess += excess
                }
            }
            val nK = peakBin - offset
            if (nK >= 1) {
                val m = hypot(real[nK], imag[nK])
                if (m > binThreshold) {
                    val excess = m - binThreshold
                    negEnergy += excess
                    weightedShiftSum -= excess * (offset * binResolutionHz)
                    totalExcess += excess
                }
            }
        }

        val rawShiftHz = if (totalExcess > 0.0) weightedShiftSum / totalExcess else 0.0

        // Determine instantaneous frame motion direction
        val minDirEnergy = binThreshold * 0.75
        val frameDir = when {
            posEnergy > minDirEnergy && posEnergy > negEnergy * 1.45 -> MotionDirection.APPROACHING
            negEnergy > minDirEnergy && negEnergy > posEnergy * 1.45 -> MotionDirection.RECEDING
            else -> MotionDirection.NONE
        }
        val shiftHz = if (frameDir == MotionDirection.NONE) 0.0 else rawShiftHz
        val velocityMps = shiftHz * SPEED_OF_SOUND_MPS / (2.0 * carrierHz)

        val emittedGesture = updateGestureStateMachine(frameDir, timestampMs)
        if (emittedGesture != DopplerGesture.IDLE) {
            lastActiveGesture = emittedGesture
            activeGestureHoldUntilMs = timestampMs + GESTURE_DISPLAY_HOLD_MS
        } else if (timestampMs > activeGestureHoldUntilMs) {
            lastActiveGesture = DopplerGesture.IDLE
        }

        // Build normalized dB waterfall slice centered on peakBin [-halfBandBins .. +halfBandBins]
        val bandSize = halfBandBins * 2 + 1
        val bandNormalized = FloatArray(bandSize)
        val refPeak = max(peakMag, noiseFloor * 10.0)
        val dbFloor = -58.0
        for (i in 0 until bandSize) {
            val k = (peakBin - halfBandBins + i).coerceIn(1, maxBin)
            val mag = max(hypot(real[k], imag[k]), 1e-9)
            val db = 20.0 * (ln(mag / refPeak) / LN10)
            bandNormalized[i] = ((db - dbFloor) / (-dbFloor)).coerceIn(0.0, 1.0).toFloat()
        }

        return DopplerFrameResult(
            carrierPeakHz = peakBin * binResolutionHz,
            carrierPeakMag = peakMag,
            noiseFloorMag = noiseFloor,
            positiveEnergy = posEnergy,
            negativeEnergy = negEnergy,
            shiftHz = shiftHz,
            velocityMps = velocityMps,
            direction = frameDir,
            detectedGesture = emittedGesture,
            activeGesture = lastActiveGesture,
            bandNormalized = bandNormalized
        )
    }

    private fun updateGestureStateMachine(dir: MotionDirection, nowMs: Long): DopplerGesture {
        var emitted = DopplerGesture.IDLE

        if (dir != MotionDirection.NONE) {
            if (dir == lastMotionDir) {
                consecutiveFrames++
            } else {
                // Transition directly from one direction to the opposite => classic Wave!
                if (lastMotionDir != MotionDirection.NONE && consecutiveFrames >= MIN_MOTION_FRAMES) {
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
                }
                lastMotionDir = dir
                motionStartMs = nowMs
                consecutiveFrames = 1
            }
        } else {
            // Motion just ended: classify the completed stroke
            if (lastMotionDir != MotionDirection.NONE && consecutiveFrames >= MIN_MOTION_FRAMES) {
                val strokeDuration = nowMs - motionStartMs
                if (strokeDuration <= MAX_STROKE_MS) {
                    when (lastMotionDir) {
                        MotionDirection.APPROACHING -> {
                            val pairedWithPull = (nowMs - lastPullEndMs) <= WAVE_PAIR_WINDOW_MS
                            val doublePush = (nowMs - lastPushEndMs) <= DOUBLE_TAP_WINDOW_MS
                            lastPushEndMs = nowMs
                            if (nowMs - lastGestureEmitMs >= GESTURE_COOLDOWN_MS) {
                                emitted = when {
                                    pairedWithPull -> {
                                        lastWaveMs = nowMs
                                        DopplerGesture.WAVE
                                    }
                                    doublePush -> DopplerGesture.DOUBLE_TAP
                                    else -> DopplerGesture.PUSH
                                }
                                lastGestureEmitMs = nowMs
                            }
                        }

                        MotionDirection.RECEDING -> {
                            val pairedWithPush = (nowMs - lastPushEndMs) <= WAVE_PAIR_WINDOW_MS
                            lastPullEndMs = nowMs
                            if (nowMs - lastGestureEmitMs >= GESTURE_COOLDOWN_MS) {
                                emitted = if (pairedWithPush) {
                                    lastWaveMs = nowMs
                                    DopplerGesture.WAVE
                                } else {
                                    DopplerGesture.PULL
                                }
                                lastGestureEmitMs = nowMs
                            }
                        }

                        MotionDirection.NONE -> Unit
                    }
                }
            }
            lastMotionDir = MotionDirection.NONE
            consecutiveFrames = 0
        }

        // Also emit sustained push/pull immediately once held for 3 consecutive frames
        if (emitted == DopplerGesture.IDLE &&
            dir != MotionDirection.NONE &&
            consecutiveFrames == SUSTAINED_TRIGGER_FRAMES &&
            nowMs - lastGestureEmitMs >= GESTURE_COOLDOWN_MS
        ) {
            emitted = when (dir) {
                MotionDirection.APPROACHING -> {
                    if (nowMs - lastPullEndMs <= WAVE_PAIR_WINDOW_MS) DopplerGesture.WAVE
                    else if (nowMs - lastPushEndMs <= DOUBLE_TAP_WINDOW_MS) DopplerGesture.DOUBLE_TAP
                    else DopplerGesture.PUSH
                }
                MotionDirection.RECEDING -> {
                    if (nowMs - lastPushEndMs <= WAVE_PAIR_WINDOW_MS) DopplerGesture.WAVE
                    else DopplerGesture.PULL
                }
                MotionDirection.NONE -> DopplerGesture.IDLE
            }
            if (emitted != DopplerGesture.IDLE) {
                lastGestureEmitMs = nowMs
                if (dir == MotionDirection.APPROACHING) lastPushEndMs = nowMs
                if (dir == MotionDirection.RECEDING) lastPullEndMs = nowMs
            }
        }

        return emitted
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 48_000.0
        const val DEFAULT_FFT_SIZE = 4096
        const val DEFAULT_CARRIER_HZ = 18_500.0
        const val WATERFALL_HALF_BINS = 32
        private const val SPEED_OF_SOUND_MPS = 343.0
        private val LN10 = ln(10.0)

        private const val MIN_MOTION_FRAMES = 2
        private const val SUSTAINED_TRIGGER_FRAMES = 3
        private const val MAX_STROKE_MS = 1200L
        private const val WAVE_PAIR_WINDOW_MS = 500L
        private const val DOUBLE_TAP_WINDOW_MS = 850L
        private const val GESTURE_COOLDOWN_MS = 260L
        private const val WAVE_COOLDOWN_MS = 220L
        private const val GESTURE_DISPLAY_HOLD_MS = 1200L
    }
}
