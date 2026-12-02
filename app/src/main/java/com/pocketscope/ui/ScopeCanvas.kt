package com.pocketscope.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pocketscope.dsp.CursorState
import com.pocketscope.dsp.ScopeCursorCalculator
import com.pocketscope.dsp.ScopeYRange
import com.pocketscope.dsp.TriggerConfig
import com.pocketscope.dsp.TriggerMode
import com.pocketscope.dsp.TriggerStatus
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

val ScopeBg = Color(0xFF0A101D)
val ScopeBorder = Color(0xFF1E293B)
val ScopeGrid = Color(0xFF1B263B)
val ScopeCenterGrid = Color(0xFF334155)
val RawTraceColor = Color(0xFF38BDF8)
val FilteredTraceColor = Color(0xFF10B981)
val AxisTextColor = Color(0xFF94A3B8)

val TriggerLineColor = Color(0xFFF59E0B)
val CursorX1Color = Color(0xFF22D3EE)
val CursorX2Color = Color(0xFFF472B6)
val CursorY1Color = Color(0xFFFACC15)
val CursorY2Color = Color(0xFFC084FC)

private enum class DragTarget {
    NONE,
    CURSOR_X1,
    CURSOR_X2,
    CURSOR_Y1,
    CURSOR_Y2,
    TRIGGER_LEVEL
}

/**
 * Real-time dual-trace oscilloscope canvas rendering raw vs. digitally filtered waveforms,
 * optional software edge trigger level/markers, and interactive X/Y measurement cursors.
 */
@Composable
fun ScopeCanvas(
    rawSamples: DoubleArray,
    filteredSamples: DoubleArray,
    unit: String,
    sampleRateHz: Double,
    showRawTrace: Boolean,
    showFilteredTrace: Boolean,
    yRange: ScopeYRange = ScopeCursorCalculator.computeYRange(
        rawSamples,
        filteredSamples,
        showRawTrace,
        showFilteredTrace
    ),
    triggerConfig: TriggerConfig = TriggerConfig(),
    triggerStatus: TriggerStatus = TriggerStatus.OFF,
    triggerDisplayIndex: Int = 0,
    triggerFractionalOffset: Double = 0.0,
    isTriggeredAligned: Boolean = false,
    onTriggerLevelChange: (Double) -> Unit = {},
    cursorState: CursorState = CursorState(),
    onCursorStateChange: (CursorState) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val count = minOf(rawSamples.size, filteredSamples.size)
    val yMin = yRange.yMin
    val yMax = yRange.yMax
    val yMid = yRange.yMid
    val ySpan = yRange.ySpan

    val effectiveSteps = when {
        count >= 3 && isTriggeredAligned -> (count - 2).toDouble()
        count >= 2 -> (count - 1).toDouble()
        else -> 0.0
    }
    val spanSeconds = if (sampleRateHz > 0.0 && effectiveSteps > 0.0) {
        effectiveSteps / sampleRateHz
    } else {
        0.0
    }

    val triggerActive = triggerConfig.mode != TriggerMode.OFF
    val triggerXFrac = if (isTriggeredAligned && count >= 3) {
        (triggerDisplayIndex.toFloat() / (count - 2).toFloat()).coerceIn(0f, 1f)
    } else {
        triggerConfig.preTriggerRatio.coerceIn(0f, 1f)
    }

    // Track samples for X1/X2 waveform intersection dots
    val trackSamples = if (showFilteredTrace) filteredSamples else rawSamples
    val vAtX1 = if (cursorState.showTimeCursors && count >= 2) {
        ScopeCursorCalculator.sampleAtFrac(
            trackSamples,
            cursorState.x1Frac.toDouble(),
            triggerFractionalOffset,
            isTriggeredAligned
        )
    } else null
    val vAtX2 = if (cursorState.showTimeCursors && count >= 2) {
        ScopeCursorCalculator.sampleAtFrac(
            trackSamples,
            cursorState.x2Frac.toDouble(),
            triggerFractionalOffset,
            isTriggeredAligned
        )
    } else null

    val latestCursorState by rememberUpdatedState(cursorState)
    val latestTriggerConfig by rememberUpdatedState(triggerConfig)
    val latestYRange by rememberUpdatedState(yRange)
    val latestOnCursorChange by rememberUpdatedState(onCursorStateChange)
    val latestOnTriggerLevelChange by rememberUpdatedState(onTriggerLevelChange)

    val density = LocalDensity.current
    val padH = 8.dp
    val padV = 10.dp
    val padHPx = with(density) { padH.toPx() }
    val padVPx = with(density) { padV.toPx() }
    val hitRadiusPx = with(density) { 26.dp.toPx() }

    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(ScopeBg)
            .border(1.dp, ScopeBorder, RoundedCornerShape(14.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val plotLeft = padHPx
                    val plotTop = padVPx
                    val plotW = (size.width - padHPx * 2f).coerceAtLeast(1f)
                    val plotH = (size.height - padVPx * 2f).coerceAtLeast(1f)

                    val cState = latestCursorState
                    val tCfg = latestTriggerConfig
                    val yr = latestYRange

                    var bestTarget = DragTarget.NONE
                    var bestDist = hitRadiusPx

                    fun checkCandidate(target: DragTarget, dist: Float) {
                        if (dist < bestDist) {
                            bestDist = dist
                            bestTarget = target
                        }
                    }

                    if (cState.showTimeCursors) {
                        val x1Px = plotLeft + cState.x1Frac.coerceIn(0f, 1f) * plotW
                        val x2Px = plotLeft + cState.x2Frac.coerceIn(0f, 1f) * plotW
                        checkCandidate(DragTarget.CURSOR_X1, abs(down.position.x - x1Px))
                        checkCandidate(DragTarget.CURSOR_X2, abs(down.position.x - x2Px))
                    }

                    if (cState.showAmplitudeCursors) {
                        val y1Px = plotTop + cState.y1Frac.coerceIn(0f, 1f) * plotH
                        val y2Px = plotTop + cState.y2Frac.coerceIn(0f, 1f) * plotH
                        checkCandidate(DragTarget.CURSOR_Y1, abs(down.position.y - y1Px))
                        checkCandidate(DragTarget.CURSOR_Y2, abs(down.position.y - y2Px))
                    }

                    if (tCfg.mode != TriggerMode.OFF) {
                        val normTrig = ((yr.yMax - tCfg.level) / yr.ySpan).coerceIn(0.0, 1.0).toFloat()
                        val trigYPx = plotTop + normTrig * plotH
                        val distY = abs(down.position.y - trigYPx)
                        // Allow grabbing the right-side T badge easily or anywhere along the trigger line
                        val isNearRightEdge = down.position.x >= plotLeft + plotW * 0.72f
                        val effectiveDist = if (isNearRightEdge) distY * 0.85f else distY
                        checkCandidate(DragTarget.TRIGGER_LEVEL, effectiveDist)
                    }

                    if (bestTarget == DragTarget.NONE) {
                        return@awaitEachGesture
                    }

                    down.consume()
                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        change.consume()

                        val curXFrac = ((change.position.x - plotLeft) / plotW).coerceIn(0f, 1f)
                        val curYFrac = ((change.position.y - plotTop) / plotH).coerceIn(0f, 1f)

                        when (bestTarget) {
                            DragTarget.CURSOR_X1 -> latestOnCursorChange(
                                latestCursorState.copy(x1Frac = curXFrac)
                            )
                            DragTarget.CURSOR_X2 -> latestOnCursorChange(
                                latestCursorState.copy(x2Frac = curXFrac)
                            )
                            DragTarget.CURSOR_Y1 -> latestOnCursorChange(
                                latestCursorState.copy(y1Frac = curYFrac)
                            )
                            DragTarget.CURSOR_Y2 -> latestOnCursorChange(
                                latestCursorState.copy(y2Frac = curYFrac)
                            )
                            DragTarget.TRIGGER_LEVEL -> {
                                val r = latestYRange
                                val newLevel = r.yMax - curYFrac.toDouble() * r.ySpan
                                latestOnTriggerLevelChange(newLevel)
                            }
                            DragTarget.NONE -> Unit
                        }
                    }
                }
            }
    ) {
        val plotWpx = with(density) { (maxWidth - padH * 2).toPx().coerceAtLeast(1f) }
        val plotHpx = with(density) { (maxHeight - padV * 2).toPx().coerceAtLeast(1f) }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = padH, vertical = padV)
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)
            val cursorDash = PathEffect.dashPathEffect(floatArrayOf(8f, 5f), 0f)
            val triggerDash = PathEffect.dashPathEffect(floatArrayOf(10f, 6f), 0f)

            // Vertical graticule (8 divisions)
            val vDivs = 8
            for (i in 1 until vDivs) {
                val x = w * i / vDivs
                drawLine(
                    color = ScopeGrid,
                    start = Offset(x, 0f),
                    end = Offset(x, h),
                    strokeWidth = 1f,
                    pathEffect = dash
                )
            }

            // Horizontal graticule (4 divisions)
            val hDivs = 4
            for (i in 1 until hDivs) {
                val y = h * i / hDivs
                val isCenter = i == hDivs / 2
                drawLine(
                    color = if (isCenter) ScopeCenterGrid else ScopeGrid,
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = if (isCenter) 1.5f else 1f,
                    pathEffect = if (isCenter) null else dash
                )
            }

            fun mapY(value: Double): Float {
                val norm = ((value - yMin) / ySpan).coerceIn(0.0, 1.0)
                return (h * (1.0 - norm)).toFloat()
            }

            // Waveforms (clipped so sub-sample shifted endpoints stay clean inside plot)
            if (count >= 2) {
                val useSubSample = isTriggeredAligned && count >= 3
                val xStep = if (useSubSample) w / (count - 2).toFloat() else w / (count - 1).toFloat()
                val xShift = if (useSubSample) -triggerFractionalOffset.toFloat() * xStep else 0f

                clipRect(0f, 0f, w, h) {
                    if (showRawTrace) {
                        val rawPath = Path()
                        rawPath.moveTo(xShift, mapY(rawSamples[0]))
                        for (i in 1 until count) {
                            rawPath.lineTo(i * xStep + xShift, mapY(rawSamples[i]))
                        }
                        drawPath(
                            path = rawPath,
                            color = RawTraceColor.copy(alpha = 0.68f),
                            style = Stroke(
                                width = 1.6.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }

                    if (showFilteredTrace) {
                        val filteredPath = Path()
                        filteredPath.moveTo(xShift, mapY(filteredSamples[0]))
                        for (i in 1 until count) {
                            filteredPath.lineTo(i * xStep + xShift, mapY(filteredSamples[i]))
                        }
                        drawPath(
                            path = filteredPath,
                            color = FilteredTraceColor,
                            style = Stroke(
                                width = 2.4.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }
                }
            }

            // Trigger overlays: horizontal level line + top vertical trigger marker triangle
            if (triggerActive) {
                val trigX = w * triggerXFrac
                val trigY = mapY(triggerConfig.level)

                // Subtle vertical reference line at trigger point
                drawLine(
                    color = TriggerLineColor.copy(alpha = 0.30f),
                    start = Offset(trigX, 0f),
                    end = Offset(trigX, h),
                    strokeWidth = 1.2f,
                    pathEffect = dash
                )

                // Top inverted triangle marker for trigger horizontal position
                val triHalf = 5.dp.toPx()
                val triHeight = 7.dp.toPx()
                val triPath = Path().apply {
                    moveTo(trigX - triHalf, 0f)
                    lineTo(trigX + triHalf, 0f)
                    lineTo(trigX, triHeight)
                    close()
                }
                drawPath(path = triPath, color = TriggerLineColor)

                // Horizontal trigger level dashed line
                drawLine(
                    color = TriggerLineColor.copy(alpha = 0.85f),
                    start = Offset(0f, trigY),
                    end = Offset(w, trigY),
                    strokeWidth = 1.6.dp.toPx(),
                    pathEffect = triggerDash
                )

                // Crosshair ring at exact trigger intersection when locked
                if (isTriggeredAligned) {
                    drawCircle(
                        color = TriggerLineColor,
                        radius = 4.dp.toPx(),
                        center = Offset(trigX, trigY),
                        style = Stroke(width = 1.8.dp.toPx())
                    )
                }
            }

            // Interactive Time Cursors (X1, X2) + waveform tracking dots
            if (cursorState.showTimeCursors) {
                val x1 = w * cursorState.x1Frac.coerceIn(0f, 1f)
                val x2 = w * cursorState.x2Frac.coerceIn(0f, 1f)

                drawLine(
                    color = CursorX1Color,
                    start = Offset(x1, 0f),
                    end = Offset(x1, h),
                    strokeWidth = 1.5.dp.toPx(),
                    pathEffect = cursorDash
                )
                drawLine(
                    color = CursorX2Color,
                    start = Offset(x2, 0f),
                    end = Offset(x2, h),
                    strokeWidth = 1.5.dp.toPx(),
                    pathEffect = cursorDash
                )

                vAtX1?.let { v ->
                    val dotY = mapY(v)
                    drawCircle(color = ScopeBg, radius = 5.dp.toPx(), center = Offset(x1, dotY))
                    drawCircle(color = CursorX1Color, radius = 3.5.dp.toPx(), center = Offset(x1, dotY))
                }
                vAtX2?.let { v ->
                    val dotY = mapY(v)
                    drawCircle(color = ScopeBg, radius = 5.dp.toPx(), center = Offset(x2, dotY))
                    drawCircle(color = CursorX2Color, radius = 3.5.dp.toPx(), center = Offset(x2, dotY))
                }
            }

            // Interactive Amplitude Cursors (Y1, Y2)
            if (cursorState.showAmplitudeCursors) {
                val y1 = h * cursorState.y1Frac.coerceIn(0f, 1f)
                val y2 = h * cursorState.y2Frac.coerceIn(0f, 1f)

                drawLine(
                    color = CursorY1Color,
                    start = Offset(0f, y1),
                    end = Offset(w, y1),
                    strokeWidth = 1.5.dp.toPx(),
                    pathEffect = cursorDash
                )
                drawLine(
                    color = CursorY2Color,
                    start = Offset(0f, y2),
                    end = Offset(w, y2),
                    strokeWidth = 1.5.dp.toPx(),
                    pathEffect = cursorDash
                )
            }
        }

        // Draggable pill handles for X1 / X2 at top edge
        if (cursorState.showTimeCursors) {
            val x1Px = (padHPx + cursorState.x1Frac.coerceIn(0f, 1f) * plotWpx).roundToInt()
            val x2Px = (padHPx + cursorState.x2Frac.coerceIn(0f, 1f) * plotWpx).roundToInt()
            val halfPillPx = with(density) { 12.dp.roundToPx() }
            CursorHandlePill(
                label = "X1",
                color = CursorX1Color,
                modifier = Modifier.offset {
                    IntOffset((x1Px - halfPillPx).coerceIn(4, (plotWpx + padHPx * 2).toInt() - 48), 6)
                }
            )
            CursorHandlePill(
                label = "X2",
                color = CursorX2Color,
                modifier = Modifier.offset {
                    IntOffset((x2Px - halfPillPx).coerceIn(4, (plotWpx + padHPx * 2).toInt() - 48), 6)
                }
            )
        }

        // Draggable pill handles for Y1 / Y2 on the left-inner edge
        if (cursorState.showAmplitudeCursors) {
            val y1Px = (padVPx + cursorState.y1Frac.coerceIn(0f, 1f) * plotHpx).roundToInt()
            val y2Px = (padVPx + cursorState.y2Frac.coerceIn(0f, 1f) * plotHpx).roundToInt()
            val halfH = with(density) { 9.dp.roundToPx() }
            val maxY = (plotHpx + padVPx * 2).toInt() - halfH * 2 - 4
            CursorHandlePill(
                label = "Y1",
                color = CursorY1Color,
                modifier = Modifier.offset {
                    IntOffset(with(density) { 64.dp.roundToPx() }, (y1Px - halfH).coerceIn(4, maxY))
                }
            )
            CursorHandlePill(
                label = "Y2",
                color = CursorY2Color,
                modifier = Modifier.offset {
                    IntOffset(with(density) { 64.dp.roundToPx() }, (y2Px - halfH).coerceIn(4, maxY))
                }
            )
        }

        // Draggable right-edge Trigger level badge ("T" / "▲T" / "▼T")
        if (triggerActive) {
            val rawNorm = (yMax - triggerConfig.level) / ySpan
            val clampedNorm = rawNorm.coerceIn(0.0, 1.0).toFloat()
            val trigYPx = (padVPx + clampedNorm * plotHpx).roundToInt()
            val halfH = with(density) { 10.dp.roundToPx() }
            val maxY = (plotHpx + padVPx * 2).toInt() - halfH * 2 - 4
            val trigBadgeText = when {
                rawNorm < 0.0 -> "▲T"
                rawNorm > 1.0 -> "▼T"
                else -> "◀T"
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset {
                        IntOffset(-with(density) { 4.dp.roundToPx() }, (trigYPx - halfH).coerceIn(4, maxY))
                    }
                    .clip(RoundedCornerShape(6.dp))
                    .background(TriggerLineColor)
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text(
                    text = trigBadgeText,
                    color = ScopeBg,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // Y-axis numeric labels (top / mid / bottom)
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            AxisBadge(String.format(Locale.US, "%+.2f %s", yMax, unit))
            AxisBadge(String.format(Locale.US, "%+.2f", yMid))
            AxisBadge(String.format(Locale.US, "%+.2f %s", yMin, unit))
        }

        // Legend + Trigger status badge (top-right)
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(10.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xC40F172A))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (triggerActive) {
                val badgeColor = when (triggerStatus) {
                    TriggerStatus.TRIGGERED -> FilteredTraceColor
                    TriggerStatus.AUTO_FREE -> CursorX1Color
                    TriggerStatus.WAITING -> TriggerLineColor
                    TriggerStatus.SINGLE_CAPTURED -> CursorY2Color
                    TriggerStatus.OFF -> AxisTextColor
                }
                Text(
                    text = triggerStatus.badge,
                    color = badgeColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(badgeColor.copy(alpha = 0.16f))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                )
                Spacer(Modifier.width(8.dp))
            }
            if (showRawTrace) {
                LegendDot(color = RawTraceColor, label = "原始")
            }
            if (showRawTrace && showFilteredTrace) {
                Spacer(Modifier.width(8.dp))
            }
            if (showFilteredTrace) {
                LegendDot(color = FilteredTraceColor, label = "滤波")
            }
        }

        // Time window readout (bottom-right)
        Text(
            text = String.format(Locale.US, "%d pts · %.2f s", count, spanSeconds),
            color = AxisTextColor,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xA60F172A))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )

        if (count < 2) {
            Text(
                text = if (triggerActive && triggerStatus == TriggerStatus.WAITING) {
                    "等待满足条件的触发边沿..."
                } else {
                    "等待传感器采样..."
                },
                color = AxisTextColor,
                fontSize = 13.sp,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}

@Composable
private fun CursorHandlePill(
    label: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(5.dp))
            .background(color)
            .padding(horizontal = 4.dp, vertical = 1.dp)
    ) {
        Text(
            text = label,
            color = ScopeBg,
            fontSize = 9.sp,
            fontWeight = FontWeight.ExtraBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun AxisBadge(text: String) {
    Text(
        text = text,
        color = AxisTextColor,
        fontSize = 10.sp,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0x990A101D))
            .padding(horizontal = 4.dp, vertical = 1.dp)
    )
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            color = Color(0xFFE2E8F0),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
