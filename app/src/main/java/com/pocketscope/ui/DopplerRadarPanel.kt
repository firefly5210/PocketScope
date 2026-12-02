package com.pocketscope.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pocketscope.dsp.DopplerDetector
import com.pocketscope.dsp.DopplerFrameResult
import com.pocketscope.dsp.DopplerGesture
import com.pocketscope.dsp.MotionDirection
import java.util.Locale
import kotlin.math.abs

private val RadarBg = Color(0xFF0A101D)
private val RadarCardBg = Color(0xFF0F172A)
private val RadarBorder = Color(0xFF1E293B)
private val RadarCyan = Color(0xFF22D3EE)
private val RadarGreen = Color(0xFF10B981)
private val RadarAmber = Color(0xFFF59E0B)
private val RadarMagenta = Color(0xFFF472B6)
private val RadarRed = Color(0xFFEF4444)
private val RadarMuted = Color(0xFF94A3B8)

@Composable
fun DopplerRadarPanel(
    isRadarRunning: Boolean,
    hasMicPermission: Boolean,
    carrierHz: Double,
    sensitivity: Float,
    latestFrame: DopplerFrameResult?,
    waterfallRows: List<FloatArray>,
    recentGestures: List<String>,
    stm32Connected: Boolean,
    stm32GestureControl: Boolean,
    onToggleRadar: () -> Unit,
    onRecalibrateBaseline: () -> Unit,
    onCarrierChange: (Double) -> Unit,
    onSensitivityChange: (Float) -> Unit,
    onStm32GestureControlChange: (Boolean) -> Unit
) {
    val activeGesture = latestFrame?.activeGesture ?: DopplerGesture.IDLE
    val shiftHz = latestFrame?.shiftHz ?: 0.0
    val velocityMps = latestFrame?.velocityMps ?: 0.0
    val direction = latestFrame?.direction ?: MotionDirection.NONE
    val isCalibrating = isRadarRunning && (latestFrame?.isCalibrating == true)

    val gestureAccent = when (activeGesture) {
        DopplerGesture.PUSH -> RadarGreen
        DopplerGesture.PULL -> RadarMagenta
        DopplerGesture.WAVE -> RadarCyan
        DopplerGesture.DOUBLE_TAP -> RadarAmber
        DopplerGesture.IDLE -> RadarMuted
    }

    // 1. Real-time Doppler Spectrogram Waterfall
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(225.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(RadarBg)
            .border(1.dp, RadarBorder, RoundedCornerShape(14.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp, vertical = 8.dp)
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val maxRows = 64
            if (waterfallRows.isNotEmpty()) {
                val rowH = h / maxRows.toFloat()
                val cols = waterfallRows.first().size
                val colW = w / cols.toFloat()

                for (r in waterfallRows.indices) {
                    val row = waterfallRows[r]
                    val y = r * rowH
                    for (c in 0 until minOf(cols, row.size)) {
                        val v = row[c]
                        if (v > 0.04f) {
                            drawRect(
                                color = dopplerHeatColor(v),
                                topLeft = Offset(c * colW, y),
                                size = Size(colW + 0.6f, rowH + 0.6f)
                            )
                        }
                    }
                }
            }

            // Center carrier reference line (0 Hz Doppler shift)
            val centerX = w * 0.5f
            drawLine(
                color = Color.White.copy(alpha = 0.35f),
                start = Offset(centerX, 0f),
                end = Offset(centerX, h),
                strokeWidth = 1.2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)
            )
        }

        // Top-left title badge
        Text(
            text = String.format(Locale.US, "多普勒瀑布图 · f0=%.1fkHz", carrierHz / 1000.0),
            color = RadarCyan,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xB80A101D))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )

        // Top-right live status
        Text(
            text = when {
                !isRadarRunning -> "STANDBY"
                isCalibrating -> "CALIBRATING..."
                else -> "TX/RX ON"
            },
            color = when {
                !isRadarRunning -> RadarMuted
                isCalibrating -> RadarAmber
                else -> RadarGreen
            },
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xB80A101D))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )

        // Bottom frequency axis legend
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            RadarAxisTag("-350Hz (远离)")
            RadarAxisTag("0 Hz (载波)")
            RadarAxisTag("+350Hz (靠近)")
        }

        if (!isRadarRunning) {
            Text(
                text = if (hasMicPermission) {
                    "点击下方「启动声学雷达」\n在手机上方 5~30 cm 挥手测试"
                } else {
                    "启动时将申请麦克风权限以接收超声波回波"
                },
                color = RadarMuted,
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xCC0A101D))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }

    Spacer(Modifier.height(10.dp))

    // 2. Live Gesture & Doppler Velocity HUD
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(RadarCardBg)
            .border(1.dp, gestureAccent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = activeGesture.symbol, fontSize = 24.sp)
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = activeGesture.label,
                        color = if (activeGesture == DopplerGesture.IDLE) Color(0xFFE2E8F0) else gestureAccent,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "瞬时方向: ${direction.label}",
                        color = RadarMuted,
                        fontSize = 11.sp
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = String.format(Locale.US, "%+.0f Hz", shiftHz),
                    color = if (shiftHz >= 0) RadarGreen else RadarMagenta,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = String.format(Locale.US, "%+.2f m/s", velocityMps),
                    color = RadarMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // Bidirectional Doppler shift bar
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(Color(0xFF08101E))
        ) {
            val mid = size.width * 0.5f
            val norm = (shiftHz / 180.0).coerceIn(-1.0, 1.0).toFloat()
            if (abs(norm) > 0.02f) {
                val barW = abs(norm) * mid
                val left = if (norm > 0f) mid else mid - barW
                drawRect(
                    color = if (norm > 0f) RadarGreen else RadarMagenta,
                    topLeft = Offset(left, 0f),
                    size = Size(barW, size.height)
                )
            }
            drawLine(
                color = Color.White.copy(alpha = 0.6f),
                start = Offset(mid, 0f),
                end = Offset(mid, size.height),
                strokeWidth = 2f
            )
        }
    }

    Spacer(Modifier.height(10.dp))

    // 3. Radar Control Card
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(RadarCardBg)
            .border(1.dp, RadarBorder, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Text(
            text = "声学雷达控制台 (18~19 kHz 近超声波)",
            color = Color(0xFFE2E8F0),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onToggleRadar,
                modifier = Modifier
                    .weight(1.3f)
                    .height(42.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRadarRunning) RadarRed else RadarGreen,
                    contentColor = Color(0xFF06101B)
                ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            ) {
                Text(
                    text = if (isRadarRunning) "停止声学雷达" else "启动声学雷达",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }

            OutlinedButton(
                onClick = onRecalibrateBaseline,
                enabled = isRadarRunning,
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Text(
                    text = if (isCalibrating) "校准中..." else "校准底噪",
                    fontSize = 12.sp,
                    color = if (isRadarRunning) RadarAmber else RadarMuted,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        Text("精准整数 Bin 载波（启动或移动手机后保持静止 0.3s 自动校准）", color = RadarMuted, fontSize = 11.sp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                DopplerDetector.CARRIER_18_0_KHZ to "18.0 kHz",
                DopplerDetector.CARRIER_18_5_KHZ to "18.5 kHz",
                DopplerDetector.CARRIER_19_0_KHZ to "19.0 kHz"
            ).forEach { (freq, label) ->
                FilterChip(
                    selected = abs(carrierHz - freq) < 10.0,
                    onClick = { onCarrierChange(freq) },
                    label = { Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = RadarCyan.copy(alpha = 0.22f),
                        selectedLabelColor = RadarCyan
                    )
                )
            }
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("多普勒检测灵敏度", color = RadarMuted, fontSize = 12.sp)
            Text(
                text = String.format(Locale.US, "%.1fx", sensitivity),
                color = RadarCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }
        Slider(
            value = sensitivity,
            onValueChange = onSensitivityChange,
            valueRange = 0.5f..2.2f,
            colors = SliderDefaults.colors(
                thumbColor = RadarCyan,
                activeTrackColor = RadarCyan
            )
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("联动 STM32 隔空控板", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                Text(
                    text = if (stm32Connected) {
                        "已连接 STM32：挥手移位 LED · 靠近全亮 · 远离全灭 · 双击心跳"
                    } else {
                        "请先在「STM32」页连接开发板即可体验隔空控灯"
                    },
                    color = if (stm32Connected) RadarGreen else RadarMuted,
                    fontSize = 10.sp
                )
            }
            Switch(
                checked = stm32GestureControl,
                onCheckedChange = onStm32GestureControlChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = RadarGreen,
                    checkedTrackColor = RadarGreen.copy(alpha = 0.35f)
                )
            )
        }

        if (recentGestures.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("最近识别记录", color = RadarMuted, fontSize = 11.sp)
            Spacer(Modifier.height(4.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF08101E))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                recentGestures.forEach { entry ->
                    Text(
                        text = entry,
                        color = Color(0xFFCBD5E1),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

@Composable
private fun RadarAxisTag(text: String) {
    Text(
        text = text,
        color = RadarMuted,
        fontSize = 9.sp,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xB80A101D))
            .padding(horizontal = 4.dp, vertical = 1.dp)
    )
}

/**
 * Maps normalized spectral energy [0..1] to a dark-navy -> cyan -> green -> amber -> white heatmap color.
 */
private fun dopplerHeatColor(v: Float): Color {
    val t = v.coerceIn(0f, 1f)
    return when {
        t < 0.25f -> {
            val k = t / 0.25f
            Color(red = 0.04f, green = 0.08f + 0.35f * k, blue = 0.14f + 0.45f * k)
        }
        t < 0.55f -> {
            val k = (t - 0.25f) / 0.30f
            Color(red = 0.04f + 0.08f * k, green = 0.43f + 0.42f * k, blue = 0.59f + 0.25f * k)
        }
        t < 0.82f -> {
            val k = (t - 0.55f) / 0.27f
            Color(red = 0.12f + 0.84f * k, green = 0.85f - 0.12f * k, blue = 0.84f - 0.72f * k)
        }
        else -> {
            val k = (t - 0.82f) / 0.18f
            Color(red = 0.96f + 0.04f * k, green = 0.73f + 0.27f * k, blue = 0.12f + 0.88f * k)
        }
    }
}
