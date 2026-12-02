package com.pocketscope.dsp

import kotlin.math.PI

/**
 * Selectable real-time digital filter modes for PocketScope Phase 1.
 */
enum class FilterType {
    NONE,
    MOVING_AVERAGE,
    LOW_PASS_IIR
}

/**
 * Common interface for streaming single-channel digital filters.
 */
interface SignalFilter {
    fun process(sample: Double): Double

    fun processAll(samples: DoubleArray): DoubleArray =
        DoubleArray(samples.size) { index -> process(samples[index]) }

    fun reset()
}

/**
 * Identity filter that outputs samples unchanged.
 */
class PassthroughFilter : SignalFilter {
    override fun process(sample: Double): Double = sample
    override fun reset() = Unit
}

/**
 * O(1) sliding-window moving average FIR filter.
 *
 * During warm-up (fewer than [windowSize] samples received), averages over the samples
 * received so far so DC/step signals do not exhibit zero-padding ramp artifacts.
 */
class MovingAverageFilter(val windowSize: Int) : SignalFilter {
    init {
        require(windowSize >= 1) { "windowSize must be >= 1, was $windowSize" }
    }

    private val buffer = DoubleArray(windowSize)
    private var head = 0
    private var count = 0
    private var runningSum = 0.0
    private var processedSinceResync = 0

    override fun process(sample: Double): Double {
        if (count == windowSize) {
            runningSum -= buffer[head]
        } else {
            count++
        }

        buffer[head] = sample
        runningSum += sample
        head = (head + 1) % windowSize

        processedSinceResync++
        if (processedSinceResync >= RESYNC_INTERVAL) {
            var exactSum = 0.0
            for (i in 0 until count) {
                exactSum += buffer[i]
            }
            runningSum = exactSum
            processedSinceResync = 0
        }

        return runningSum / count
    }

    override fun reset() {
        buffer.fill(0.0)
        head = 0
        count = 0
        runningSum = 0.0
        processedSinceResync = 0
    }

    companion object {
        private const val RESYNC_INTERVAL = 4096
    }
}

/**
 * First-order exponential low-pass IIR filter:
 * `y[n] = alpha * x[n] + (1 - alpha) * y[n - 1]`.
 *
 * Initializes `y[0] = x[0]` on the first sample after construction or [reset]
 * to avoid cold-start transient bias on signals with a DC offset.
 */
class FirstOrderLowPassFilter(val alpha: Double) : SignalFilter {
    init {
        require(alpha > 0.0 && alpha <= 1.0) {
            "alpha must be in (0.0, 1.0], was $alpha"
        }
    }

    private var initialized = false
    private var lastOutput = 0.0

    override fun process(sample: Double): Double {
        lastOutput = if (!initialized) {
            initialized = true
            sample
        } else {
            alpha * sample + (1.0 - alpha) * lastOutput
        }
        return lastOutput
    }

    override fun reset() {
        initialized = false
        lastOutput = 0.0
    }

    companion object {
        /**
         * Creates a first-order RC low-pass filter from [cutoffHz] and [sampleRateHz]
         * using `alpha = dt / (RC + dt)` where `RC = 1 / (2 * pi * cutoffHz)`.
         */
        fun fromCutoff(cutoffHz: Double, sampleRateHz: Double): FirstOrderLowPassFilter {
            require(cutoffHz > 0.0) { "cutoffHz must be > 0, was $cutoffHz" }
            require(sampleRateHz > 0.0) { "sampleRateHz must be > 0, was $sampleRateHz" }

            val dt = 1.0 / sampleRateHz
            val rc = 1.0 / (2.0 * PI * cutoffHz)
            val alpha = dt / (rc + dt)
            return FirstOrderLowPassFilter(alpha)
        }
    }
}
