package com.pocketscope.dsp

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

enum class CursorMode(val label: String) {
    OFF("关闭"),
    TIME("时间 X"),
    AMPLITUDE("幅值 Y"),
    BOTH("双轴 X+Y")
}

data class CursorState(
    val mode: CursorMode = CursorMode.OFF,
    val x1Frac: Float = 0.25f,
    val x2Frac: Float = 0.65f,
    val y1Frac: Float = 0.25f,
    val y2Frac: Float = 0.75f
) {
    val showTimeCursors: Boolean
        get() = mode == CursorMode.TIME || mode == CursorMode.BOTH

    val showAmplitudeCursors: Boolean
        get() = mode == CursorMode.AMPLITUDE || mode == CursorMode.BOTH
}

data class ScopeYRange(
    val yMin: Double,
    val yMax: Double
) {
    val yMid: Double get() = (yMin + yMax) * 0.5
    val ySpan: Double get() = yMax - yMin
}

data class CursorMeasurement(
    val t1Sec: Double,
    val t2Sec: Double,
    val deltaTSec: Double,
    val freqHz: Double?,
    val vAtX1: Double?,
    val vAtX2: Double?,
    val deltaVTrack: Double?,
    val y1Val: Double,
    val y2Val: Double,
    val deltaY: Double
)

/**
 * Shared Y-axis auto-range and interactive cursor measurement math so the canvas and HUD
 * always display identical calibrated values.
 */
object ScopeCursorCalculator {

    fun computeYRange(
        rawSamples: DoubleArray,
        filteredSamples: DoubleArray,
        showRawTrace: Boolean,
        showFilteredTrace: Boolean
    ): ScopeYRange {
        val count = minOf(rawSamples.size, filteredSamples.size)
        var minVal = Double.POSITIVE_INFINITY
        var maxVal = Double.NEGATIVE_INFINITY
        if (count > 0) {
            for (i in 0 until count) {
                if (showRawTrace) {
                    val r = rawSamples[i]
                    if (r < minVal) minVal = r
                    if (r > maxVal) maxVal = r
                }
                if (showFilteredTrace) {
                    val f = filteredSamples[i]
                    if (f < minVal) minVal = f
                    if (f > maxVal) maxVal = f
                }
            }
        }
        if (!minVal.isFinite() || !maxVal.isFinite()) {
            minVal = -1.0
            maxVal = 1.0
        }
        val rawSpan = max(maxVal - minVal, 0.4)
        val padding = rawSpan * 0.14
        return ScopeYRange(
            yMin = minVal - padding,
            yMax = maxVal + padding
        )
    }

    /**
     * Computes time, frequency, waveform-tracked amplitude, and Y-cursor delta readouts.
     *
     * @param trackSamples The waveform array tracked by X1/X2 (typically filtered samples).
     * @param sampleRateHz Current effective sampling rate in Hz.
     * @param yRange Current calibrated Y-axis bounds.
     * @param cursorState Normalized cursor positions (`0f..1f`).
     * @param referenceXFrac Horizontal reference origin (`0f` for left edge, or trigger x fraction).
     * @param subSampleShift Fractional sample shift when edge trigger interpolation is active.
     * @param isTriggeredAligned Whether sub-sample trigger alignment is active on the canvas.
     */
    fun compute(
        trackSamples: DoubleArray,
        sampleRateHz: Double,
        yRange: ScopeYRange,
        cursorState: CursorState,
        referenceXFrac: Float = 0f,
        subSampleShift: Double = 0.0,
        isTriggeredAligned: Boolean = false
    ): CursorMeasurement {
        val count = trackSamples.size
        val effectiveSteps = when {
            count >= 3 && isTriggeredAligned -> (count - 2).toDouble()
            count >= 2 -> (count - 1).toDouble()
            else -> 0.0
        }
        val spanSec = if (sampleRateHz > 0.0 && effectiveSteps > 0.0) {
            effectiveSteps / sampleRateHz
        } else {
            0.0
        }

        val x1 = cursorState.x1Frac.coerceIn(0f, 1f).toDouble()
        val x2 = cursorState.x2Frac.coerceIn(0f, 1f).toDouble()
        val ref = referenceXFrac.coerceIn(0f, 1f).toDouble()

        val t1Sec = (x1 - ref) * spanSec
        val t2Sec = (x2 - ref) * spanSec
        val deltaTSec = abs(t2Sec - t1Sec)
        val freqHz = if (deltaTSec > 1e-9) 1.0 / deltaTSec else null

        val v1 = sampleAtFrac(trackSamples, x1, subSampleShift, isTriggeredAligned)
        val v2 = sampleAtFrac(trackSamples, x2, subSampleShift, isTriggeredAligned)
        val deltaV = if (v1 != null && v2 != null) v2 - v1 else null

        val y1 = yRange.yMax - cursorState.y1Frac.coerceIn(0f, 1f).toDouble() * yRange.ySpan
        val y2 = yRange.yMax - cursorState.y2Frac.coerceIn(0f, 1f).toDouble() * yRange.ySpan
        val deltaY = y1 - y2

        return CursorMeasurement(
            t1Sec = t1Sec,
            t2Sec = t2Sec,
            deltaTSec = deltaTSec,
            freqHz = freqHz,
            vAtX1 = v1,
            vAtX2 = v2,
            deltaVTrack = deltaV,
            y1Val = y1,
            y2Val = y2,
            deltaY = deltaY
        )
    }

    /**
     * Linearly interpolates [samples] at normalized horizontal position [xFrac] (`0.0..1.0`).
     */
    fun sampleAtFrac(
        samples: DoubleArray,
        xFrac: Double,
        subSampleShift: Double = 0.0,
        isTriggeredAligned: Boolean = false
    ): Double? {
        val count = samples.size
        if (count == 0) return null
        if (count == 1) return samples[0]

        val continuousIdx = if (count >= 3 && isTriggeredAligned) {
            (xFrac * (count - 2) + subSampleShift).coerceIn(0.0, (count - 1).toDouble())
        } else {
            (xFrac * (count - 1)).coerceIn(0.0, (count - 1).toDouble())
        }

        val i0 = floor(continuousIdx).toInt().coerceIn(0, count - 1)
        val i1 = (i0 + 1).coerceAtMost(count - 1)
        val alpha = continuousIdx - i0
        return samples[i0] * (1.0 - alpha) + samples[i1] * alpha
    }

    fun formatTime(seconds: Double, signed: Boolean = false): String {
        val absSec = abs(seconds)
        val sign = if (signed) {
            if (seconds >= 0.0) "+" else "-"
        } else {
            if (seconds < 0.0) "-" else ""
        }
        return when {
            absSec < 1.0 -> String.format(Locale.US, "%s%.1f ms", sign, absSec * 1000.0)
            else -> String.format(Locale.US, "%s%.3f s", sign, absSec)
        }
    }
}
