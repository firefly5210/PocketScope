package com.pocketscope.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pocketscope.protocol.WifiConnectionState
import com.pocketscope.protocol.WifiLinkStats
import java.util.Locale
import kotlin.math.roundToInt

private val PanelCardBg = Color(0xFF0F172A)
private val PanelCardBorder = Color(0xFF1E293B)
private val PanelCyan = Color(0xFF22D3EE)
private val PanelGreen = Color(0xFF10B981)
private val PanelAmber = Color(0xFFF59E0B)
private val PanelRed = Color(0xFFEF4444)
private val PanelMuted = Color(0xFF94A3B8)

@Composable
fun Stm32ControlPanel(
    host: String,
    onHostChange: (String) -> Unit,
    portText: String,
    onPortChange: (String) -> Unit,
    defaultHost: String,
    defaultPortText: String,
    onSaveDefaultEndpoint: () -> Unit,
    onResetDefaultEndpoint: () -> Unit,
    connectionState: WifiConnectionState,
    connectionMessage: String?,
    linkStats: WifiLinkStats,
    stm32SignalMode: Int,
    ledMask: Int,
    ledAutoMode: Boolean,
    buzzerFreqHz: Int,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onJumpToScope: () -> Unit,
    onSelectSignalMode: (Int) -> Unit,
    onToggleLedBit: (Int) -> Unit,
    onSetLedMask: (Int) -> Unit,
    onRestoreAutoLed: () -> Unit,
    onSetBuzzerFreq: (Int) -> Unit
) {
    val isConnected = connectionState == WifiConnectionState.CONNECTED
    val isConnecting = connectionState == WifiConnectionState.CONNECTING

    // 1. Wi-Fi TCP Connection Card
    PanelCard(title = "ESP8266 Wi-Fi 无线连接 (TCP Socket)") {
        Text(
            text = "1) 手机先连开发板热点：PocketScope_AP（密码 12345678）\n2) 当前默认地址：$defaultHost : $defaultPortText（修改后可点下方按钮保存）",
            color = PanelMuted,
            fontSize = 11.sp,
            lineHeight = 16.sp
        )

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = host,
                onValueChange = onHostChange,
                label = { Text("STM32 IP", fontSize = 11.sp) },
                singleLine = true,
                enabled = !isConnected && !isConnecting,
                textStyle = TextStyle(
                    color = Color.White,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = PanelCyan,
                    unfocusedBorderColor = PanelCardBorder,
                    focusedLabelColor = PanelCyan,
                    unfocusedLabelColor = PanelMuted
                ),
                modifier = Modifier.weight(2f)
            )
            OutlinedTextField(
                value = portText,
                onValueChange = onPortChange,
                label = { Text("端口", fontSize = 11.sp) },
                singleLine = true,
                enabled = !isConnected && !isConnecting,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = TextStyle(
                    color = Color.White,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = PanelCyan,
                    unfocusedBorderColor = PanelCardBorder,
                    focusedLabelColor = PanelCyan,
                    unfocusedLabelColor = PanelMuted
                ),
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onSaveDefaultEndpoint,
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Text(
                    text = "设为默认 IP",
                    fontSize = 12.sp,
                    color = PanelCyan,
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = onResetDefaultEndpoint,
                enabled = !isConnected && !isConnecting,
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Text(
                    text = "恢复 192.168.4.1",
                    fontSize = 12.sp,
                    color = if (!isConnected && !isConnecting) Color(0xFFE2E8F0) else PanelMuted,
                    maxLines = 1
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = if (isConnected || isConnecting) onDisconnectClick else onConnectClick,
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = when {
                        isConnected -> PanelRed
                        isConnecting -> PanelAmber
                        else -> PanelGreen
                    },
                    contentColor = Color(0xFF06101B)
                ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            ) {
                Text(
                    text = when {
                        isConnected -> "断开 STM32"
                        isConnecting -> "正在连接..."
                        else -> "连接 STM32"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }

            if (isConnected) {
                OutlinedButton(
                    onClick = onJumpToScope,
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                ) {
                    Text(
                        text = "查看实时波形",
                        fontSize = 13.sp,
                        color = PanelCyan,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Link Telemetry Strip
        val statusColor = when (connectionState) {
            WifiConnectionState.CONNECTED -> PanelGreen
            WifiConnectionState.CONNECTING -> PanelAmber
            WifiConnectionState.ERROR -> PanelRed
            WifiConnectionState.DISCONNECTED -> PanelMuted
        }
        val statusText = when (connectionState) {
            WifiConnectionState.CONNECTED -> "已连接"
            WifiConnectionState.CONNECTING -> "连接中"
            WifiConnectionState.ERROR -> "连接失败"
            WifiConnectionState.DISCONNECTED -> "未连接"
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF08101E))
                .border(1.dp, PanelCardBorder, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            LinkStatItem("状态", statusText, statusColor)
            LinkStatItem("收帧", "${linkStats.framesReceived}", PanelCyan)
            LinkStatItem("校验错", "${linkStats.checksumErrors}", if (linkStats.checksumErrors == 0) PanelGreen else PanelAmber)
            LinkStatItem(
                "速率",
                if (isConnected) String.format(Locale.US, "%.0fHz", linkStats.estimatedSampleRateHz) else "--",
                Color.White
            )
        }

        if (!connectionMessage.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = connectionMessage,
                color = if (connectionState == WifiConnectionState.ERROR) PanelRed else PanelAmber,
                fontSize = 11.sp
            )
        }
    }

    Spacer(Modifier.height(10.dp))

    // 2. STM32 On-board Signal Source Selector
    PanelCard(title = "STM32 采集信号源切换 (CMD 0x10)") {
        Text(
            text = "可随时在硬件测试波与 HX32F4 板载 PA1 麦克风之间一键切换",
            color = PanelMuted,
            fontSize = 11.sp
        )
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val modes = listOf(
                1 to "双频测试波",
                0 to "PA1 麦克风",
                2 to "2Hz 方波"
            )
            modes.forEach { (modeId, label) ->
                FilterChip(
                    selected = stm32SignalMode == modeId,
                    enabled = isConnected,
                    onClick = { onSelectSignalMode(modeId) },
                    label = { Text(label, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = PanelCyan.copy(alpha = 0.22f),
                        selectedLabelColor = PanelCyan
                    )
                )
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    // 3. Remote 8-LED Control (PE8 ~ PE15)
    PanelCard(title = "板载 8 路 LED 无线开关 (PE8 ~ PE15)") {
        Text(
            text = if (ledAutoMode) {
                "当前：自动心跳状态灯（点击任意灯珠即可接管手动控制）"
            } else {
                String.format(Locale.US, "当前：手动控制（掩码 0x%02X）", ledMask)
            },
            color = PanelMuted,
            fontSize = 11.sp
        )

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            for (bit in 0..7) {
                val isOn = !ledAutoMode && ((ledMask and (1 shl bit)) != 0)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    !isConnected -> Color(0xFF1E293B)
                                    isOn -> PanelGreen.copy(alpha = 0.28f)
                                    else -> Color(0xFF0A1222)
                                }
                            )
                            .border(
                                width = 1.5.dp,
                                color = when {
                                    !isConnected -> PanelCardBorder
                                    isOn -> PanelGreen
                                    else -> PanelMuted.copy(alpha = 0.4f)
                                },
                                shape = CircleShape
                            )
                            .clickable(enabled = isConnected) { onToggleLedBit(bit) }
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isOn && isConnected) PanelGreen else Color(0xFF334155)
                                )
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = "E${8 + bit}",
                        color = if (isOn && isConnected) PanelGreen else PanelMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { onSetLedMask(0xFF) },
                enabled = isConnected,
                modifier = Modifier.weight(1f).height(34.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Text("全亮", fontSize = 12.sp, color = if (isConnected) PanelGreen else PanelMuted)
            }
            OutlinedButton(
                onClick = { onSetLedMask(0x00) },
                enabled = isConnected,
                modifier = Modifier.weight(1f).height(34.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Text("全灭", fontSize = 12.sp, color = if (isConnected) Color(0xFFE2E8F0) else PanelMuted)
            }
            OutlinedButton(
                onClick = onRestoreAutoLed,
                enabled = isConnected,
                modifier = Modifier.weight(1f).height(34.dp),
                contentPadding = PaddingValues(0.dp)
            ) {
                Text("心跳灯", fontSize = 12.sp, color = if (isConnected) PanelCyan else PanelMuted)
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    // 4. Remote Passive Buzzer PWM Control (PB4 / TIM3_CH1)
    PanelCard(title = "无源蜂鸣器 PWM 无线调音 (PB4 · TIM3)") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("当前发声频率", color = PanelMuted, fontSize = 12.sp)
            Text(
                text = if (buzzerFreqHz == 0) "静音 (OFF)" else "$buzzerFreqHz Hz",
                color = if (buzzerFreqHz == 0) PanelMuted else PanelAmber,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }

        Slider(
            value = buzzerFreqHz.toFloat(),
            enabled = isConnected,
            onValueChange = { raw ->
                val snapped = if (raw < 150f) 0 else ((raw / 50f).roundToInt() * 50).coerceIn(200, 3000)
                onSetBuzzerFreq(snapped)
            },
            valueRange = 0f..3000f,
            colors = SliderDefaults.colors(
                thumbColor = PanelAmber,
                activeTrackColor = PanelAmber
            )
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val presets = listOf(
                0 to "静音",
                523 to "Do",
                659 to "Mi",
                784 to "Sol",
                1000 to "1kHz"
            )
            presets.forEach { (freq, label) ->
                OutlinedButton(
                    onClick = { onSetBuzzerFreq(freq) },
                    enabled = isConnected,
                    modifier = Modifier.weight(1f).height(34.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text(
                        text = label,
                        fontSize = 11.sp,
                        color = when {
                            !isConnected -> PanelMuted
                            buzzerFreqHz == freq -> PanelAmber
                            else -> Color(0xFFE2E8F0)
                        },
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun LinkStatItem(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = label, color = PanelMuted, fontSize = 10.sp)
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            color = color,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun PanelCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(PanelCardBg)
            .border(1.dp, PanelCardBorder, RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Text(
            text = title,
            color = Color(0xFFE2E8F0),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(6.dp))
        content()
    }
}
