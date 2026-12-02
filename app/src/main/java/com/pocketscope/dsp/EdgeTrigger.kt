package com.pocketscope.dsp

import com.pocketscope.data.SampleSnapshot
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

enum class TriggerMode(val label: String) {
    OFF("关闭"),
    AUTO("自动"),
    NORMAL("常规"),
    SINGLE("单次")
}

enum class TriggerSlope(val label: String) {
    RISING("↗ 上升沿"),
    FALLING("↘ 下降沿")
}

enum class TriggerSource(val label: String) {
    FILTERED("滤波"),
    RAW("原始")
}

enum class TriggerStatus(val badge: String) {
    OFF("FREE"),
    TRIGGERED("TRIG'D"),
    AUTO_FREE("AUTO"),
    WAITING("WAIT"),
    SINGLE_CAPTURED("HOLD")
}

data class TriggerConfig(
    val mode: TriggerMode = TriggerMode.OFF,
    val slope: TriggerSlope = TriggerSlope.RISING,
    val source: TriggerSource = TriggerSource.FILTERED,
    val level: Double = 0.0,
    val hysteresisRatio: Double = 0.04,
    val preTriggerRatio: Float = 0.25f
)

data class TriggerResult(
    val snapshot: SampleSnapshot,
    val status: TriggerStatus,
    val triggered: Boolean,
    val triggerDisplayIndex: Int,
    val fractionalOffset: Double
)

/**
 * Pure software digital oscilloscope edge trigger engine with Schmitt-trigger hysteresis
 * and sub-sample linear interpolation for jitter-free waveform alignment.
 */
object EdgeTrigger {

    /**
     * Searches [searchSnapshot] for the most recent valid edge crossing matching [config]
     * and returns an aligned [displayPoints]-sample window.
     *
     * @param searchSnapshot Deeper ring-buffer snapshot (typically 2x-4x [displayPoints]).
     * @param config Trigger mode, slope, source, level, hysteresis, and pre-trigger ratio.
     * @param displayPoints Desired output window size.
     * @param minTriggerSequence Optional minimum sample sequence number (used by [TriggerMode.SINGLE]
     *                           so historical samples in the ring buffer never false-trigger).
     */
    fun apply(
        searchSnapshot: SampleSnapshot,
        config: TriggerConfig,
        displayPoints: Int,
        minTriggerSequence: Long = 0L
    ): TriggerResult {
        val total = searchSnapshot.size
        if (total == 0 || displayPoints <= 0) {
            return TriggerResult(
                snapshot = SampleSnapshot.EMPTY,
                status = if (config.mode == TriggerMode.OFF) TriggerStatus.OFF else TriggerStatus.WAITING,
                triggered = false,
                triggerDisplayIndex = 0,
                fractionalOffset = 0.0
            )
        }

        if (config.mode == TriggerMode.OFF) {
            val tail = sliceTail(searchSnapshot, displayPoints)
            return TriggerResult(
                snapshot = tail,
                status = TriggerStatus.OFF,
                triggered = false,
                triggerDisplayIndex = 0,
                fractionalOffset = 0.0
            )
        }

        val outCount = minOf(displayPoints, total)
        val preCount = (outCount * config.preTriggerRatio).roundToInt().coerceIn(1, max(1, outCount - 2))
        val postCount = outCount - preCount

        // Not enough samples to form a full triggered window yet
        if (total < displayPoints) {
            return fallbackResult(searchSnapshot, config, displayPoints, preCount)
        }

        val signal = when (config.source) {
            TriggerSource.FILTERED -> searchSnapshot.filtered
            TriggerSource.RAW -> searchSnapshot.raw
        }

        var minVal = Double.POSITIVE_INFINITY
        var maxVal = Double.NEGATIVE_INFINITY
        for (v in signal) {
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        val span = if (minVal.isFinite() && maxVal.isFinite()) maxVal - minVal else 0.0
        val hysteresis = max(span * config.hysteresisRatio, 1e-4)

        val minIdx = preCount
        val maxIdx = total - postCount

        val level = config.level
        var armed = false
        var bestIdx = -1

        when (config.slope) {
            TriggerSlope.RISING -> {
                val armThreshold = level - hysteresis
                if (signal[0] <= armThreshold) {
                    armed = true
                }
                for (i in 1..maxIdx) {
                    val prev = signal[i - 1]
                    val curr = signal[i]
                    if (prev <= armThreshold) {
                        armed = true
                    }
                    if (armed && prev < level && curr >= level) {
                        if (i >= minIdx && searchSnapshot.sequenceAt(i) > minTriggerSequence) {
                            bestIdx = i
                        }
                        armed = false
                    }
                }
            }

            TriggerSlope.FALLING -> {
                val armThreshold = level + hysteresis
                if (signal[0] >= armThreshold) {
                    armed = true
                }
                for (i in 1..maxIdx) {
                    val prev = signal[i - 1]
                    val curr = signal[i]
                    if (prev >= armThreshold) {
                        armed = true
                    }
                    if (armed && prev > level && curr <= level) {
                        if (i >= minIdx && searchSnapshot.sequenceAt(i) > minTriggerSequence) {
                            bestIdx = i
                        }
                        armed = false
                    }
                }
            }
        }

        if (bestIdx < 0) {
            return fallbackResult(searchSnapshot, config, displayPoints, preCount)
        }

        val startIdx = bestIdx - preCount
        val endIdx = startIdx + displayPoints
        val aligned = sliceRange(searchSnapshot, startIdx, endIdx)

        val sPrev = signal[bestIdx - 1]
        val sCurr = signal[bestIdx]
        val denom = sCurr - sPrev
        val frac = if (abs(denom) > 1e-12) {
            ((level - sPrev) / denom).coerceIn(0.0, 1.0)
        } else {
            0.0
        }

        val status = if (config.mode == TriggerMode.SINGLE) {
            TriggerStatus.SINGLE_CAPTURED
        } else {
            TriggerStatus.TRIGGERED
        }

        return TriggerResult(
            snapshot = aligned,
            status = status,
            triggered = true,
            triggerDisplayIndex = preCount - 1,
            fractionalOffset = frac
        )
    }

    /**
     * Computes a convenient midpoint trigger level (50% auto-level) for [samples].
     */
    fun computeAutoLevel(samples: DoubleArray): Double {
        if (samples.isEmpty()) return 0.0
        var minVal = Double.POSITIVE_INFINITY
        var maxVal = Double.NEGATIVE_INFINITY
        for (v in samples) {
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        return if (minVal.isFinite() && maxVal.isFinite()) {
            (minVal + maxVal) * 0.5
        } else {
            0.0
        }
    }

    private fun fallbackResult(
        searchSnapshot: SampleSnapshot,
        config: TriggerConfig,
        displayPoints: Int,
        preCount: Int
    ): TriggerResult {
        return when (config.mode) {
            TriggerMode.AUTO -> TriggerResult(
                snapshot = sliceTail(searchSnapshot, displayPoints),
                status = TriggerStatus.AUTO_FREE,
                triggered = false,
                triggerDisplayIndex = preCount - 1,
                fractionalOffset = 0.0
            )
            TriggerMode.NORMAL, TriggerMode.SINGLE -> TriggerResult(
                snapshot = SampleSnapshot.EMPTY,
                status = TriggerStatus.WAITING,
                triggered = false,
                triggerDisplayIndex = preCount - 1,
                fractionalOffset = 0.0
            )
            TriggerMode.OFF -> TriggerResult(
                snapshot = sliceTail(searchSnapshot, displayPoints),
                status = TriggerStatus.OFF,
                triggered = false,
                triggerDisplayIndex = 0,
                fractionalOffset = 0.0
            )
        }
    }

    private fun sliceTail(snapshot: SampleSnapshot, maxCount: Int): SampleSnapshot {
        val n = minOf(maxCount, snapshot.size)
        return sliceRange(snapshot, snapshot.size - n, snapshot.size)
    }

    private fun sliceRange(snapshot: SampleSnapshot, startInclusive: Int, endExclusive: Int): SampleSnapshot {
        val safeStart = startInclusive.coerceIn(0, snapshot.size)
        val safeEnd = endExclusive.coerceIn(safeStart, snapshot.size)
        if (safeStart == 0 && safeEnd == snapshot.size) return snapshot
        val endSeq = if (safeEnd > 0) snapshot.sequenceAt(safeEnd - 1) else 0L
        return SampleSnapshot(
            timestampsMs = snapshot.timestampsMs.copyOfRange(safeStart, safeEnd),
            raw = snapshot.raw.copyOfRange(safeStart, safeEnd),
            filtered = snapshot.filtered.copyOfRange(safeStart, safeEnd),
            endSequence = endSeq
        )
    }
}
