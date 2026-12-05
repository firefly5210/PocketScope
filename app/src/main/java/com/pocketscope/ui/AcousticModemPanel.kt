package com.pocketscope.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pocketscope.dsp.DecodedPacket
import com.pocketscope.dsp.ModemConfig
import com.pocketscope.dsp.ModemSpeed
import com.pocketscope.dsp.ModemTelemetry
import com.pocketscope.dsp.RxState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ModemCardBg = Color(0xFF0F172A)
private val ModemCardBorder = Color(0xFF1E293B)
private val ModemInnerBg = Color(0xFF091020)
private val ModemCyan = Color(0xFF22D3EE)
private val ModemGreen = Color(0xFF10B981)
private val ModemAmber = Color(0xFFF59E0B)
private val ModemRed = Color(0xFFEF4444)
private val ModemMuted = Color(0xFF94A3B8)

private val QUICK_PRESETS = listOf(
    "Hello STM32",
    "WIFI:PocketScope,12345678",
    "LED:ON",
    "你好世界"
)

@Composable
fun AcousticModemPanel(
    telemetry: ModemTelemetry,
    speed: ModemSpeed,
    onSpeedChange: (ModemSpeed) -> Unit,
    inputText: String,
    onInputTextChange: (String) -> Unit,
    isListening: Boolean,
    isTransmitting: Boolean,
    txWaveformPreview: FloatArray,
    messages: List<DecodedPacket>,
    onToggleListen: () -> Unit,
    onTransmit: () -> Unit,
    onClearMessages: () -> Unit,
    modifier: Modifier = Modifier
) {
    val totalFrames = messages.size
    val okFrames = messages.count { it.crcOk }
    val badFrames = totalFrames - okFrames
    val passRateText = if (totalFrames == 0) {
        "--"
    } else {
        String.format(Locale.US, "%.0f%%", okFrames * 100.0 / totalFrames)
    }

    val payloadBytes = inputText.trim().toByteArray(Charsets.UTF_8).size
    val estDurationSec = if (payloadBytes == 0) {
        0.0
    } else {
        ((payloadBytes.coerceAtMost(ModemConfig.MAX_PAYLOAD_BYTES) + 5) * 8.0) / speed.bps
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Channel Monitor Dashboard Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ModemCardBg)
                .border(1.dp, ModemCardBorder, RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "声波信道监控",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "BFSK 1.8 / 2.6 kHz · 8x Goertzel · CRC-8",
                        color = ModemMuted,
                        fontSize = 11.sp
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    RxStatePill(state = telemetry.rxState)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(ModemInnerBg)
                            .border(1.dp, ModemCardBorder, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = if (isListening) {
                                String.format(Locale.US, "SNR %+.1f dB", telemetry.snrDb)
                            } else {
                                "SNR -- dB"
                            },
                            color = if (isListening && telemetry.snrDb >= 8f) ModemGreen else ModemMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Dual-frequency Goertzel energy bars
            FrequencyEnergyBar(
                label = "F0 = 1800 Hz (Bit 0)",
                level = if (isListening) telemetry.e0Norm else 0f,
                accentColor = ModemCyan
            )
            Spacer(Modifier.height(6.dp))
            FrequencyEnergyBar(
                label = "F1 = 2600 Hz (Bit 1)",
                level = if (isListening) telemetry.e1Norm else 0f,
                accentColor = ModemGreen
            )

            Spacer(Modifier.height(10.dp))

            // Live decoded bitstream strip
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(ModemInnerBg)
                    .border(1.dp, ModemCardBorder, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "BITS",
                        color = ModemMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (telemetry.liveBits.isNotEmpty()) {
                            telemetry.liveBits
                        } else {
                            "等待前导码 0xAAAA D3 锁定..."
                        },
                        color = if (telemetry.liveBits.isNotEmpty()) ModemCyan else ModemMuted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (txWaveformPreview.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "最近发射 CPFSK 载波切片预览",
                    color = ModemMuted,
                    fontSize = 10.sp
                )
                Spacer(Modifier.height(4.dp))
                ModemWaveformStrip(
                    samples = txWaveformPreview,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                )
            }
        }

        // 2. Transmit Console Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ModemCardBg)
                .border(1.dp, ModemCardBorder, RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "发送控制台",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "%d / %d B · 约 %.1f s",
                        payloadBytes.coerceAtMost(ModemConfig.MAX_PAYLOAD_BYTES),
                        ModemConfig.MAX_PAYLOAD_BYTES,
                        estDurationSec
                    ),
                    color = if (payloadBytes > ModemConfig.MAX_PAYLOAD_BYTES) ModemAmber else ModemMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = inputText,
                onValueChange = onInputTextChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = {
                    Text(
                        text = "输入要隔空发送的文本/指令（支持中英文）",
                        color = ModemMuted,
                        fontSize = 12.sp
                    )
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color(0xFFE2E8F0),
                    focusedBorderColor = ModemCyan,
                    unfocusedBorderColor = ModemCardBorder,
                    focusedContainerColor = ModemInnerBg,
                    unfocusedContainerColor = ModemInnerBg,
                    cursorColor = ModemCyan
                ),
                shape = RoundedCornerShape(8.dp)
            )

            Spacer(Modifier.height(8.dp))

            // Quick preset chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                QUICK_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = inputText == preset,
                        onClick = { onInputTextChange(preset) },
                        label = {
                            Text(
                                text = preset,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = ModemInnerBg,
                            labelColor = Color(0xFFCBD5E1),
                            selectedContainerColor = ModemCyan.copy(alpha = 0.2f),
                            selectedLabelColor = ModemCyan
                        )
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            // Speed selection + Transmit button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ModemSpeed.entries.forEach { presetSpeed ->
                    FilterChip(
                        selected = speed == presetSpeed,
                        onClick = { onSpeedChange(presetSpeed) },
                        label = {
                            Text(
                                text = presetSpeed.label,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = ModemInnerBg,
                            labelColor = ModemMuted,
                            selectedContainerColor = ModemGreen.copy(alpha = 0.2f),
                            selectedLabelColor = ModemGreen
                        )
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Button(
                onClick = onTransmit,
                enabled = inputText.trim().isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isTransmitting) ModemAmber else ModemCyan,
                    contentColor = Color(0xFF06101D),
                    disabledContainerColor = ModemCardBorder,
                    disabledContentColor = ModemMuted
                ),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    text = if (isTransmitting) "正在发射声波… (点击停止)" else "发送声波",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // 3. Receive Inbox & Statistics Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ModemCardBg)
                .border(1.dp, ModemCardBorder, RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "接收记录与校验统计",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = onToggleListen,
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isListening) ModemRed else ModemGreen,
                            contentColor = Color(0xFF06101D)
                        ),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = if (isListening) "停止监听" else "开启监听",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    OutlinedButton(
                        onClick = onClearMessages,
                        enabled = messages.isNotEmpty(),
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = "清空",
                            fontSize = 12.sp,
                            color = if (messages.isNotEmpty()) Color(0xFFE2E8F0) else ModemMuted
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Statistics strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(ModemInnerBg)
                    .border(1.dp, ModemCardBorder, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                StatChip(label = "已收帧", value = totalFrames.toString(), accent = Color.White)
                StatChip(label = "CRC 通过率", value = passRateText, accent = ModemGreen)
                StatChip(label = "错帧数", value = badFrames.toString(), accent = if (badFrames > 0) ModemRed else ModemMuted)
            }

            Spacer(Modifier.height(10.dp))

            if (messages.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(ModemInnerBg)
                        .padding(vertical = 18.dp, horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isListening) {
                            "正在监听 1.8 / 2.6 kHz 声波信道…\n可直接点击上方「发送声波」进行本机环回自测"
                        } else {
                            "点击右上角「开启监听」即可接收本机或另一台手机发出的声波数据"
                        },
                        color = ModemMuted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    messages.forEachIndexed { idx, pkt ->
                        DecodedPacketRow(packet = pkt)
                        if (idx < messages.lastIndex) {
                            HorizontalDivider(color = ModemCardBorder, thickness = 1.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RxStatePill(state: RxState) {
    val color = when (state) {
        RxState.IDLE -> ModemMuted
        RxState.LISTENING -> ModemCyan
        RxState.SYNC_LOCKED -> ModemAmber
        RxState.RECEIVING -> ModemAmber
        RxState.CRC_OK -> ModemGreen
        RxState.CRC_FAIL -> ModemRed
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = state.label,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun FrequencyEnergyBar(
    label: String,
    level: Float,
    accentColor: Color
) {
    val clamped = level.coerceIn(0f, 1f)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                color = Color(0xFFCBD5E1),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = String.format(Locale.US, "%3d%%", (clamped * 100f).toInt()),
                color = accentColor,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(ModemInnerBg)
                .border(1.dp, ModemCardBorder, RoundedCornerShape(5.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped.coerceAtLeast(0.01f))
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(accentColor)
            )
        }
    }
}

@Composable
private fun ModemWaveformStrip(
    samples: FloatArray,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(ModemInnerBg)
            .border(1.dp, ModemCardBorder, RoundedCornerShape(8.dp))
    ) {
        val midY = size.height / 2f
        drawLine(
            color = ModemCardBorder,
            start = Offset(0f, midY),
            end = Offset(size.width, midY),
            strokeWidth = 1f
        )
        if (samples.size < 2) return@Canvas
        val path = Path()
        val dx = size.width / (samples.size - 1).coerceAtLeast(1)
        val scaleY = size.height * 0.42f
        for (i in samples.indices) {
            val x = i * dx
            val y = midY - samples[i].coerceIn(-1f, 1f) * scaleY
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = ModemCyan,
            style = Stroke(width = 2f, cap = StrokeCap.Round)
        )
    }
}

@Composable
private fun StatChip(label: String, value: String, accent: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = label, color = ModemMuted, fontSize = 10.sp)
        Text(
            text = value,
            color = accent,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun DecodedPacketRow(packet: DecodedPacket) {
    val timeStr = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(packet.timestampMs))
    val badgeColor = if (packet.crcOk) ModemGreen else ModemRed
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(ModemInnerBg)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "$timeStr · ${packet.payload.size}B · SNR ${String.format(Locale.US, "%+.1f dB", packet.snrDb)}",
                color = ModemMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(badgeColor.copy(alpha = 0.18f))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (packet.crcOk) "CRC OK" else "CRC ERR",
                    color = badgeColor,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (packet.crcOk) packet.text else "[校验失败] ${packet.text}",
            color = if (packet.crcOk) Color.White else ModemRed,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
