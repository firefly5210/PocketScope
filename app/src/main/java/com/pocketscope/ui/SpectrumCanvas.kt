package com.pocketscope.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pocketscope.dsp.SpectrumResult
import java.util.Locale
import kotlin.math.max

private val SpectrumStrokeColor = Color(0xFF22D3EE)
private val SpectrumPeakColor = Color(0xFFF59E0B)

/**
 * Real-time Radix-2 FFT single-sided amplitude spectrum canvas with peak crosshair.
 */
@Composable
fun SpectrumCanvas(
    spectrum: SpectrumResult?,
    fftSize: Int,
    sampleRateHz: Double,
    unit: String,
    modifier: Modifier = Modifier
) {
    val maxFreqHz = spectrum?.frequenciesHz?.lastOrNull() ?: (sampleRateHz * 0.5)
    val maxMag = max(
        spectrum?.magnitudes?.maxOrNull() ?: 0.0,
        0.1
    ) * 1.15

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(ScopeBg)
            .border(1.dp, ScopeBorder, RoundedCornerShape(14.dp))
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)
                ) {
                    val w = size.width
                    val h = size.height
                    if (w <= 0f || h <= 0f) return@Canvas

                    val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)

                    // Grid lines
                    for (i in 1..3) {
                        val y = h * i / 4f
                        drawLine(
                            color = ScopeGrid,
                            start = Offset(0f, y),
                            end = Offset(w, y),
                            strokeWidth = 1f,
                            pathEffect = dash
                        )
                    }
                    for (i in 1..3) {
                        val x = w * i / 4f
                        drawLine(
                            color = ScopeGrid,
                            start = Offset(x, 0f),
                            end = Offset(x, h),
                            strokeWidth = 1f,
                            pathEffect = dash
                        )
                    }

                    val spec = spectrum ?: return@Canvas
                    val mags = spec.magnitudes
                    if (mags.size < 2) return@Canvas

                    val xStep = w / (mags.size - 1).toFloat()
                    val strokePath = Path()
                    val fillPath = Path()

                    fun magToY(m: Double): Float {
                        val norm = (m / maxMag).coerceIn(0.0, 1.0)
                        return (h * (1.0 - norm)).toFloat()
                    }

                    val y0 = magToY(mags[0])
                    strokePath.moveTo(0f, y0)
                    fillPath.moveTo(0f, h)
                    fillPath.lineTo(0f, y0)

                    for (i in 1 until mags.size) {
                        val x = i * xStep
                        val y = magToY(mags[i])
                        strokePath.lineTo(x, y)
                        fillPath.lineTo(x, y)
                    }
                    fillPath.lineTo(w, h)
                    fillPath.close()

                    drawPath(
                        path = fillPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                SpectrumStrokeColor.copy(alpha = 0.36f),
                                SpectrumStrokeColor.copy(alpha = 0.02f)
                            )
                        )
                    )
                    drawPath(
                        path = strokePath,
                        color = SpectrumStrokeColor,
                        style = Stroke(
                            width = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )

                    // Peak marker
                    if (spec.dominantMagnitude > 0.0 && spec.dominantBinIndex in mags.indices) {
                        val peakX = spec.dominantBinIndex * xStep
                        val peakY = magToY(spec.dominantMagnitude)
                        drawLine(
                            color = SpectrumPeakColor.copy(alpha = 0.7f),
                            start = Offset(peakX, 0f),
                            end = Offset(peakX, h),
                            strokeWidth = 1.5f,
                            pathEffect = dash
                        )
                        drawCircle(
                            color = SpectrumPeakColor.copy(alpha = 0.25f),
                            radius = 9.dp.toPx(),
                            center = Offset(peakX, peakY)
                        )
                        drawCircle(
                            color = SpectrumPeakColor,
                            radius = 4.dp.toPx(),
                            center = Offset(peakX, peakY)
                        )
                    }
                }

                // Top-left scale & resolution
                val df = if (fftSize > 0) sampleRateHz / fftSize else 0.0
                Text(
                    text = String.format(Locale.US, "N=%d · Δf=%.2f Hz", fftSize, df),
                    color = AxisTextColor,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xA60F172A))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )

                // Top-right dominant frequency readout
                if (spectrum != null && spectrum.dominantMagnitude > 0.0) {
                    Column(
                        horizontalAlignment = Alignment.End,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xCC1E1B18))
                            .border(1.dp, SpectrumPeakColor.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = String.format(
                                Locale.US,
                                "主频 %.2f Hz",
                                spectrum.interpolatedPeakFrequencyHz
                            ),
                            color = SpectrumPeakColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "幅值 %.3f %s",
                                spectrum.dominantMagnitude,
                                unit
                            ),
                            color = Color(0xFFFDE68A),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                } else {
                    Text(
                        text = "等待凑齐 $fftSize 个采样点...",
                        color = AxisTextColor,
                        fontSize = 13.sp,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
            }

            // Bottom X-axis frequency scale ticks
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0F172A))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val ticks = listOf(0.0, 0.25, 0.5, 0.75, 1.0)
                for (ratio in ticks) {
                    Text(
                        text = String.format(Locale.US, "%.1fHz", maxFreqHz * ratio),
                        color = AxisTextColor,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}
