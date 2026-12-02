package com.pocketscope.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.pocketscope.data.CsvExporter
import com.pocketscope.data.DopplerRadarEngine
import com.pocketscope.data.SampleRingBuffer
import com.pocketscope.data.SampleSnapshot
import com.pocketscope.data.SensorDataSource
import com.pocketscope.data.SignalSource
import com.pocketscope.dsp.CursorMeasurement
import com.pocketscope.dsp.CursorMode
import com.pocketscope.dsp.CursorState
import com.pocketscope.dsp.DopplerDetector
import com.pocketscope.dsp.DopplerFrameResult
import com.pocketscope.dsp.DopplerGesture
import com.pocketscope.dsp.EdgeTrigger
import com.pocketscope.dsp.FilterType
import com.pocketscope.dsp.FirstOrderLowPassFilter
import com.pocketscope.dsp.MovingAverageFilter
import com.pocketscope.dsp.PassthroughFilter
import com.pocketscope.dsp.Radix2Fft
import com.pocketscope.dsp.ScopeCursorCalculator
import com.pocketscope.dsp.SignalFilter
import com.pocketscope.dsp.SpectrumResult
import com.pocketscope.dsp.TriggerConfig
import com.pocketscope.dsp.TriggerMode
import com.pocketscope.dsp.TriggerSlope
import com.pocketscope.dsp.TriggerSource
import com.pocketscope.dsp.TriggerStatus
import com.pocketscope.dsp.WindowType
import com.pocketscope.protocol.FrameCodec
import com.pocketscope.protocol.WifiConnectionState
import com.pocketscope.protocol.WifiLinkStats
import com.pocketscope.protocol.WifiTcpManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val AppBg = Color(0xFF060B14)
private val CardBg = Color(0xFF0F172A)
private val CardBorder = Color(0xFF1E293B)
private val AccentCyan = Color(0xFF22D3EE)
private val AccentGreen = Color(0xFF10B981)
private val AccentAmber = Color(0xFFF59E0B)
private val MutedText = Color(0xFF94A3B8)

private const val SCOPE_BUFFER_CAPACITY = 2048
private const val SCOPE_DISPLAY_POINTS = 256
private const val TRIGGER_SEARCH_POINTS = 768
private const val UI_REFRESH_INTERVAL_MS = 33L // ~30 FPS

@Composable
fun MainScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val dataSource = remember { SensorDataSource(context) }
    val wifiManager = remember { WifiTcpManager(context) }
    val radarEngine = remember { DopplerRadarEngine() }
    val ringBuffer = remember { SampleRingBuffer(SCOPE_BUFFER_CAPACITY) }

    // User controls
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Scope, 1 = FFT, 2 = STM32 Wi-Fi, 3 = Doppler Radar
    var isRunning by remember { mutableStateOf(true) }
    var selectedSource by remember {
        val defaultSrc = if (dataSource.isSensorAvailable(SignalSource.ACCEL_Z)) {
            SignalSource.ACCEL_Z
        } else {
            SignalSource.SIMULATED
        }
        mutableStateOf(defaultSrc)
    }

    // STM32 Wi-Fi TCP state & remote hardware controls (with persisted default IP/Port)
    val prefs = remember { context.getSharedPreferences("pocketscope_prefs", Context.MODE_PRIVATE) }
    var defaultWifiHost by remember {
        mutableStateOf(prefs.getString("stm32_default_host", WifiTcpManager.DEFAULT_HOST) ?: WifiTcpManager.DEFAULT_HOST)
    }
    var defaultWifiPortText by remember {
        mutableStateOf(
            prefs.getString("stm32_default_port", WifiTcpManager.DEFAULT_PORT.toString())
                ?: WifiTcpManager.DEFAULT_PORT.toString()
        )
    }
    var wifiHost by remember { mutableStateOf(defaultWifiHost) }
    var wifiPortText by remember { mutableStateOf(defaultWifiPortText) }
    var wifiState by remember { mutableStateOf(WifiConnectionState.DISCONNECTED) }
    var wifiMessage by remember { mutableStateOf<String?>(null) }
    var wifiStats by remember { mutableStateOf(WifiLinkStats()) }
    var stm32SignalMode by remember { mutableIntStateOf(1) } // 1=Dual-tone, 0=Mic ADC, 2=Square
    var stm32LedMask by remember { mutableIntStateOf(0x00) }
    var stm32LedAuto by remember { mutableStateOf(true) }
    var stm32BuzzerFreq by remember { mutableIntStateOf(0) }

    // Filter configuration
    var filterType by remember { mutableStateOf(FilterType.LOW_PASS_IIR) }
    var movingAverageWindow by remember { mutableIntStateOf(8) }
    var lowPassCutoffHz by remember { mutableFloatStateOf(6.0f) }
    var showRawTrace by remember { mutableStateOf(true) }

    // Oscilloscope Edge Trigger & Cursor configuration
    var triggerConfig by remember { mutableStateOf(TriggerConfig(mode = TriggerMode.AUTO)) }
    var triggerStatus by remember { mutableStateOf(TriggerStatus.AUTO_FREE) }
    var triggerDisplayIndex by remember { mutableIntStateOf(63) }
    var triggerFractionalOffset by remember { mutableDoubleStateOf(0.0) }
    var isTriggeredAligned by remember { mutableStateOf(false) }
    var singleArmedSequence by remember { mutableStateOf(0L) }
    var needsAutoTriggerLevel by remember { mutableStateOf(true) }
    var cursorState by remember { mutableStateOf(CursorState()) }

    // Acoustic Doppler Gesture Radar state
    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var isRadarRunning by remember { mutableStateOf(false) }
    var radarCarrierHz by remember { mutableDoubleStateOf(DopplerDetector.DEFAULT_CARRIER_HZ) }
    var radarSensitivity by remember { mutableFloatStateOf(1.0f) }
    var latestRadarFrame by remember { mutableStateOf<DopplerFrameResult?>(null) }
    var radarWaterfall by remember { mutableStateOf<List<FloatArray>>(emptyList()) }
    var recentRadarGestures by remember { mutableStateOf<List<String>>(emptyList()) }
    var stm32GestureControl by remember { mutableStateOf(false) }
    var radarLedBit by remember { mutableIntStateOf(0) }

    // FFT configuration
    var fftSize by remember { mutableIntStateOf(256) }
    var windowType by remember { mutableStateOf(WindowType.HANN) }
    var fftUseFiltered by remember { mutableStateOf(false) }
    var removeDcOffset by remember { mutableStateOf(true) }

    // Active filter instance shared with background sensor thread
    val filterLock = remember { Any() }
    var activeFilter: SignalFilter by remember {
        mutableStateOf(FirstOrderLowPassFilter.fromCutoff(6.0, 100.0))
    }

    // Live UI snapshot state (updated at ~30 FPS)
    var estimatedFs by remember { mutableDoubleStateOf(100.0) }
    var scopeSnapshot by remember { mutableStateOf(SampleSnapshot.EMPTY) }
    var spectrumResult by remember { mutableStateOf<SpectrumResult?>(null) }

    fun rebuildFilter(fs: Double) {
        val safeFs = fs.coerceIn(10.0, 1000.0)
        val newFilter: SignalFilter = when (filterType) {
            FilterType.NONE -> PassthroughFilter()
            FilterType.MOVING_AVERAGE -> MovingAverageFilter(movingAverageWindow)
            FilterType.LOW_PASS_IIR -> {
                val maxCutoff = (safeFs * 0.45).coerceAtLeast(1.0)
                FirstOrderLowPassFilter.fromCutoff(
                    cutoffHz = lowPassCutoffHz.toDouble().coerceIn(0.5, maxCutoff),
                    sampleRateHz = safeFs
                )
            }
        }
        synchronized(filterLock) {
            activeFilter = newFilter
        }
    }

    LaunchedEffect(filterType, movingAverageWindow, lowPassCutoffHz) {
        rebuildFilter(estimatedFs)
    }

    // Manage sensor acquisition tied to (isRunning, selectedSource) + Activity lifecycle
    var isLifecycleStarted by remember { mutableStateOf(true) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> isLifecycleStarted = true
                Lifecycle.Event.ON_STOP -> isLifecycleStarted = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            dataSource.stop()
            radarEngine.stop()
            wifiManager.release()
        }
    }

    // Stop ultrasonic radar automatically when leaving the Radar tab or backgrounding
    LaunchedEffect(selectedTab, isLifecycleStarted) {
        if ((selectedTab != 3 || !isLifecycleStarted) && isRadarRunning) {
            radarEngine.stop()
            isRadarRunning = false
        }
    }

    // Helper: send a CMD_CONTROL_PARAM (0x10) frame to STM32
    fun sendStm32Param(paramId: Int, value: Int) {
        if (wifiState != WifiConnectionState.CONNECTED) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("请先连接 STM32 Wi-Fi")
            }
            return
        }
        wifiManager.sendParamCommand(paramId, value.toShort()) { ok ->
            if (!ok) {
                coroutineScope.launch(Dispatchers.Main) {
                    snackbarHostState.showSnackbar("指令发送失败，请检查 Wi-Fi 连接")
                }
            }
        }
    }

    fun startRadar() {
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val ok = radarEngine.start(
            carrierHz = radarCarrierHz,
            sensitivity = radarSensitivity,
            onFrame = { frame ->
                coroutineScope.launch(Dispatchers.Main) {
                    latestRadarFrame = frame
                    radarWaterfall = (listOf(frame.bandNormalized) + radarWaterfall).take(64)
                    if (frame.detectedGesture != DopplerGesture.IDLE) {
                        val stamp = timeFmt.format(Date())
                        val logLine = String.format(
                            Locale.US,
                            "[%s] %s %s (%+.0fHz)",
                            stamp,
                            frame.detectedGesture.symbol,
                            frame.detectedGesture.label,
                            frame.shiftHz
                        )
                        recentRadarGestures = (listOf(logLine) + recentRadarGestures).take(5)

                        // Optional touchless STM32 LED control via Wi-Fi
                        if (stm32GestureControl && wifiState == WifiConnectionState.CONNECTED) {
                            when (frame.detectedGesture) {
                                DopplerGesture.WAVE -> {
                                    radarLedBit = (radarLedBit + 1) % 8
                                    val mask = 1 shl radarLedBit
                                    stm32LedAuto = false
                                    stm32LedMask = mask
                                    sendStm32Param(FrameCodec.PARAM_LED_MASK, mask)
                                }
                                DopplerGesture.PUSH -> {
                                    stm32LedAuto = false
                                    stm32LedMask = 0xFF
                                    sendStm32Param(FrameCodec.PARAM_LED_MASK, 0xFF)
                                }
                                DopplerGesture.PULL -> {
                                    stm32LedAuto = false
                                    stm32LedMask = 0x00
                                    sendStm32Param(FrameCodec.PARAM_LED_MASK, 0x00)
                                }
                                DopplerGesture.DOUBLE_TAP -> {
                                    stm32LedAuto = true
                                    sendStm32Param(FrameCodec.PARAM_LED_MASK, -1)
                                }
                                DopplerGesture.IDLE -> Unit
                            }
                        }
                    }
                }
            },
            onError = { errMsg ->
                coroutineScope.launch(Dispatchers.Main) {
                    isRadarRunning = false
                    snackbarHostState.showSnackbar(errMsg)
                }
            }
        )
        isRadarRunning = ok
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
        if (granted) {
            startRadar()
        } else {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("需要麦克风权限才能接收超声波多普勒回波")
            }
        }
    }

    fun connectStm32Wifi() {
        val port = wifiPortText.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            wifiState = WifiConnectionState.ERROR
            wifiMessage = "端口号必须是 1 ~ 65535 之间的整数"
            return
        }
        wifiMessage = null
        wifiManager.connect(
            host = wifiHost,
            port = port,
            onStateChanged = { newState, msg ->
                coroutineScope.launch(Dispatchers.Main) {
                    wifiState = newState
                    wifiMessage = msg
                    if (newState == WifiConnectionState.CONNECTED) {
                        ringBuffer.clear()
                        synchronized(filterLock) { activeFilter.reset() }
                        selectedSource = SignalSource.STM32_WIFI
                        needsAutoTriggerLevel = true
                        isRunning = true
                        snackbarHostState.showSnackbar("已连接 STM32 ($wifiHost:$port)，已切换至无线波形源")
                    }
                }
            },
            onWaveformSample = { tsMs, ch0, _, fs ->
                if (selectedSource == SignalSource.STM32_WIFI && isRunning) {
                    val filteredVal = synchronized(filterLock) {
                        activeFilter.process(ch0)
                    }
                    ringBuffer.push(tsMs, ch0, filteredVal)
                    estimatedFs = fs
                }
            },
            onStatsUpdated = { stats ->
                coroutineScope.launch(Dispatchers.Main) {
                    wifiStats = stats
                }
            }
        )
    }

    DisposableEffect(selectedSource, isRunning, isLifecycleStarted) {
        if (isRunning && isLifecycleStarted) {
            val started = dataSource.start(selectedSource) { tsMs, rawVal, fs ->
                val filteredVal = synchronized(filterLock) {
                    activeFilter.process(rawVal)
                }
                ringBuffer.push(tsMs, rawVal, filteredVal)
                estimatedFs = fs
            }
            if (!started) {
                coroutineScope.launch {
                    snackbarHostState.showSnackbar("该设备不支持 ${selectedSource.label}，已切换至模拟双频信号")
                }
                selectedSource = SignalSource.SIMULATED
            }
        } else {
            dataSource.stop()
        }
        onDispose {
            dataSource.stop()
        }
    }

    // Periodic ~30 FPS UI snapshot + Edge Trigger + FFT update loop
    LaunchedEffect(fftSize, windowType, fftUseFiltered, removeDcOffset, isRunning) {
        while (true) {
            if (isRunning) {
                val searchSnap = ringBuffer.snapshot(TRIGGER_SEARCH_POINTS)
                if (needsAutoTriggerLevel && searchSnap.size >= 32) {
                    val autoSrc = if (triggerConfig.source == TriggerSource.FILTERED) {
                        searchSnap.filtered
                    } else {
                        searchSnap.raw
                    }
                    triggerConfig = triggerConfig.copy(level = EdgeTrigger.computeAutoLevel(autoSrc))
                    needsAutoTriggerLevel = false
                }

                val minSeq = if (triggerConfig.mode == TriggerMode.SINGLE) {
                    singleArmedSequence
                } else {
                    0L
                }
                val trigRes = EdgeTrigger.apply(
                    searchSnapshot = searchSnap,
                    config = triggerConfig,
                    displayPoints = SCOPE_DISPLAY_POINTS,
                    minTriggerSequence = minSeq
                )
                triggerStatus = trigRes.status
                if (trigRes.snapshot.size > 0) {
                    scopeSnapshot = trigRes.snapshot
                    triggerDisplayIndex = trigRes.triggerDisplayIndex
                    triggerFractionalOffset = trigRes.fractionalOffset
                    isTriggeredAligned = trigRes.triggered
                }
                if (triggerConfig.mode == TriggerMode.SINGLE && trigRes.triggered) {
                    isRunning = false
                }

                val fftSnap = ringBuffer.snapshot(fftSize)
                spectrumResult = if (fftSnap.size == fftSize) {
                    val input = if (fftUseFiltered) fftSnap.filtered else fftSnap.raw
                    Radix2Fft.computeSpectrum(
                        samples = input,
                        sampleRateHz = estimatedFs.coerceAtLeast(1.0),
                        window = windowType,
                        removeDcOffset = removeDcOffset
                    )
                } else {
                    null
                }
            }

            delay(UI_REFRESH_INTERVAL_MS)
        }
    }

    // Derived live metrics
    val latestRaw = scopeSnapshot.raw.lastOrNull() ?: 0.0
    val latestFiltered = scopeSnapshot.filtered.lastOrNull() ?: 0.0
    val vpp = if (scopeSnapshot.size >= 2) {
        val arr = scopeSnapshot.filtered
        (arr.maxOrNull() ?: 0.0) - (arr.minOrNull() ?: 0.0)
    } else {
        0.0
    }
    val peakFreqHz = spectrumResult?.interpolatedPeakFrequencyHz ?: 0.0

    Scaffold(
        containerColor = AppBg,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AppBg)
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "PocketScope",
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (wifiState == WifiConnectionState.CONNECTED) {
                                "随身信号分析仪 · STM32 Wi-Fi 已连接"
                            } else {
                                "随身信号分析仪 · 支持 STM32 Wi-Fi"
                            },
                            color = if (wifiState == WifiConnectionState.CONNECTED) AccentGreen else MutedText,
                            fontSize = 11.sp
                        )
                    }
                    StatusPill(isRunning = isRunning, sampleRateHz = estimatedFs)
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { isRunning = !isRunning },
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRunning) AccentAmber else AccentGreen,
                            contentColor = Color(0xFF0A101D)
                        ),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = if (isRunning) "暂停采样" else "继续运行",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            ringBuffer.clear()
                            synchronized(filterLock) { activeFilter.reset() }
                            scopeSnapshot = SampleSnapshot.EMPTY
                            spectrumResult = null
                            needsAutoTriggerLevel = true
                            isTriggeredAligned = false
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "清空波形",
                            fontSize = 12.sp,
                            color = Color(0xFFE2E8F0),
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            val fullSnap = ringBuffer.snapshot(SCOPE_BUFFER_CAPACITY)
                            val res = CsvExporter.export(
                                context = context,
                                snapshot = fullSnap,
                                sourceTag = selectedSource.name
                            )
                            coroutineScope.launch {
                                res.onSuccess { exported ->
                                    snackbarHostState.showSnackbar(
                                        "已导出 ${exported.rowCount} 行 → ${exported.locationLabel}"
                                    )
                                }.onFailure { err ->
                                    snackbarHostState.showSnackbar(
                                        "导出失败: ${err.message ?: "未知错误"}"
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "导出 CSV",
                            fontSize = 12.sp,
                            color = AccentCyan,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = CardBorder, thickness = 1.dp)
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState())
        ) {
            // 1. Live Telemetry Readout Strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricTile(
                    label = "原始",
                    value = String.format(Locale.US, "%+.2f", latestRaw),
                    accent = RawTraceColor,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "滤波",
                    value = String.format(Locale.US, "%+.2f", latestFiltered),
                    accent = AccentGreen,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "峰峰值",
                    value = String.format(Locale.US, "%.2f", vpp),
                    accent = Color(0xFFE2E8F0),
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "主频",
                    value = String.format(Locale.US, "%.1fHz", peakFreqHz),
                    accent = AccentAmber,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(Modifier.height(10.dp))

            // 3. Mode Tabs: Scope vs FFT vs STM32 Wireless
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = CardBg,
                contentColor = AccentCyan,
                indicator = { tabPositions ->
                    TabRowDefaults.SecondaryIndicator(
                        modifier = Modifier.tabIndicatorOffset(tabPositions[selectedTab]),
                        color = AccentCyan
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = {
                        Text(
                            "示波",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = {
                        Text(
                            "FFT",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = {
                        Text(
                            if (wifiState == WifiConnectionState.CONNECTED) "STM32 ●" else "STM32",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (wifiState == WifiConnectionState.CONNECTED) AccentGreen else Color.Unspecified,
                            maxLines = 1
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    text = {
                        Text(
                            if (isRadarRunning) "雷达 ●" else "声学雷达",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isRadarRunning) AccentCyan else Color.Unspecified,
                            maxLines = 1
                        )
                    }
                )
            }

            Spacer(Modifier.height(10.dp))

            // 4. Primary Content per Tab
            if (selectedTab == 3) {
                DopplerRadarPanel(
                    isRadarRunning = isRadarRunning,
                    hasMicPermission = hasMicPermission,
                    carrierHz = radarCarrierHz,
                    sensitivity = radarSensitivity,
                    latestFrame = latestRadarFrame,
                    waterfallRows = radarWaterfall,
                    recentGestures = recentRadarGestures,
                    stm32Connected = wifiState == WifiConnectionState.CONNECTED,
                    stm32GestureControl = stm32GestureControl,
                    onToggleRadar = {
                        if (isRadarRunning) {
                            radarEngine.stop()
                            isRadarRunning = false
                        } else if (hasMicPermission) {
                            startRadar()
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    onRecalibrateBaseline = {
                        radarEngine.recalibrateBaseline()
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar("正在重新校准环境底噪（请保持静止 0.3 秒）")
                        }
                    },
                    onCarrierChange = { newHz ->
                        radarCarrierHz = newHz
                        radarEngine.setCarrierHz(newHz)
                    },
                    onSensitivityChange = { newSens ->
                        radarSensitivity = newSens
                        radarEngine.setSensitivity(newSens)
                    },
                    onStm32GestureControlChange = { stm32GestureControl = it }
                )
            } else if (selectedTab == 2) {
                Stm32ControlPanel(
                    host = wifiHost,
                    onHostChange = { wifiHost = it },
                    portText = wifiPortText,
                    onPortChange = { wifiPortText = it.filter { ch -> ch.isDigit() } },
                    defaultHost = defaultWifiHost,
                    defaultPortText = defaultWifiPortText,
                    onSaveDefaultEndpoint = {
                        val trimmedHost = wifiHost.trim()
                        val port = wifiPortText.trim().toIntOrNull()
                        if (trimmedHost.isEmpty()) {
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("IP 地址不能为空")
                            }
                        } else if (port == null || port !in 1..65535) {
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("端口号必须是 1 ~ 65535 之间的整数")
                            }
                        } else {
                            defaultWifiHost = trimmedHost
                            defaultWifiPortText = port.toString()
                            wifiHost = trimmedHost
                            wifiPortText = port.toString()
                            prefs.edit()
                                .putString("stm32_default_host", trimmedHost)
                                .putString("stm32_default_port", port.toString())
                                .apply()
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("已将 $trimmedHost:$port 设为默认 STM32 地址")
                            }
                        }
                    },
                    onResetDefaultEndpoint = {
                        val factoryHost = WifiTcpManager.DEFAULT_HOST
                        val factoryPort = WifiTcpManager.DEFAULT_PORT.toString()
                        defaultWifiHost = factoryHost
                        defaultWifiPortText = factoryPort
                        wifiHost = factoryHost
                        wifiPortText = factoryPort
                        prefs.edit()
                            .putString("stm32_default_host", factoryHost)
                            .putString("stm32_default_port", factoryPort)
                            .apply()
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar("已恢复默认地址 $factoryHost:$factoryPort")
                        }
                    },
                    connectionState = wifiState,
                    connectionMessage = wifiMessage,
                    linkStats = wifiStats,
                    stm32SignalMode = stm32SignalMode,
                    ledMask = stm32LedMask,
                    ledAutoMode = stm32LedAuto,
                    buzzerFreqHz = stm32BuzzerFreq,
                    onConnectClick = { connectStm32Wifi() },
                    onDisconnectClick = {
                        wifiManager.disconnect()
                        wifiState = WifiConnectionState.DISCONNECTED
                        wifiMessage = "已手动断开连接"
                    },
                    onJumpToScope = {
                        selectedSource = SignalSource.STM32_WIFI
                        selectedTab = 0
                    },
                    onSelectSignalMode = { mode ->
                        stm32SignalMode = mode
                        sendStm32Param(FrameCodec.PARAM_SIGNAL_MODE, mode)
                    },
                    onToggleLedBit = { bit ->
                        val base = if (stm32LedAuto) 0 else stm32LedMask
                        val nextMask = base xor (1 shl bit)
                        stm32LedAuto = false
                        stm32LedMask = nextMask
                        sendStm32Param(FrameCodec.PARAM_LED_MASK, nextMask)
                    },
                    onSetLedMask = { mask ->
                        stm32LedAuto = false
                        stm32LedMask = mask and 0xFF
                        sendStm32Param(FrameCodec.PARAM_LED_MASK, stm32LedMask)
                    },
                    onRestoreAutoLed = {
                        stm32LedAuto = true
                        sendStm32Param(FrameCodec.PARAM_LED_MASK, -1)
                    },
                    onSetBuzzerFreq = { freq ->
                        stm32BuzzerFreq = freq
                        sendStm32Param(FrameCodec.PARAM_BUZZER_FREQ, freq)
                    }
                )
            } else {
                // Instrument Viewport (Scope or FFT)
                if (selectedTab == 0) {
                    val scopeYRange = ScopeCursorCalculator.computeYRange(
                        rawSamples = scopeSnapshot.raw,
                        filteredSamples = scopeSnapshot.filtered,
                        showRawTrace = showRawTrace,
                        showFilteredTrace = true
                    )
                    val triggerRefXFrac = if (triggerConfig.mode != TriggerMode.OFF) {
                        if (isTriggeredAligned && scopeSnapshot.size >= 3) {
                            (triggerDisplayIndex.toFloat() / (scopeSnapshot.size - 2).toFloat()).coerceIn(0f, 1f)
                        } else {
                            triggerConfig.preTriggerRatio
                        }
                    } else {
                        0f
                    }
                    val cursorMeasurement = ScopeCursorCalculator.compute(
                        trackSamples = scopeSnapshot.filtered,
                        sampleRateHz = estimatedFs,
                        yRange = scopeYRange,
                        cursorState = cursorState,
                        referenceXFrac = triggerRefXFrac,
                        subSampleShift = triggerFractionalOffset,
                        isTriggeredAligned = isTriggeredAligned
                    )

                    ScopeCanvas(
                        rawSamples = scopeSnapshot.raw,
                        filteredSamples = scopeSnapshot.filtered,
                        unit = selectedSource.unit,
                        sampleRateHz = estimatedFs,
                        showRawTrace = showRawTrace,
                        showFilteredTrace = true,
                        yRange = scopeYRange,
                        triggerConfig = triggerConfig,
                        triggerStatus = triggerStatus,
                        triggerDisplayIndex = triggerDisplayIndex,
                        triggerFractionalOffset = triggerFractionalOffset,
                        isTriggeredAligned = isTriggeredAligned,
                        onTriggerLevelChange = { newLevel ->
                            triggerConfig = triggerConfig.copy(level = newLevel)
                            needsAutoTriggerLevel = false
                        },
                        cursorState = cursorState,
                        onCursorStateChange = { cursorState = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(270.dp)
                    )

                    if (cursorState.mode != CursorMode.OFF) {
                        Spacer(Modifier.height(8.dp))
                        CursorReadoutCard(
                            cursorState = cursorState,
                            measurement = cursorMeasurement,
                            unit = selectedSource.unit
                        )
                    }
                } else {
                    SpectrumCanvas(
                        spectrum = spectrumResult,
                        fftSize = fftSize,
                        sampleRateHz = estimatedFs,
                        unit = selectedSource.unit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(270.dp)
                    )
                }

                Spacer(Modifier.height(12.dp))

                // 5. Signal Source Selector
                ControlCard(title = "信号源 (${selectedSource.label} · ${selectedSource.unit})") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SignalSource.entries.forEach { source ->
                            val selected = source == selectedSource
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    if (source != selectedSource) {
                                        ringBuffer.clear()
                                        synchronized(filterLock) { activeFilter.reset() }
                                        selectedSource = source
                                        needsAutoTriggerLevel = true
                                        isTriggeredAligned = false
                                    }
                                    if (source == SignalSource.STM32_WIFI && wifiState != WifiConnectionState.CONNECTED) {
                                        selectedTab = 2
                                    }
                                },
                                label = { Text(source.label, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = AccentCyan.copy(alpha = 0.22f),
                                    selectedLabelColor = AccentCyan
                                )
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // 6. DSP & Analysis Control Panel
                if (selectedTab == 0) {
                    val scopeYRangeForControls = ScopeCursorCalculator.computeYRange(
                        rawSamples = scopeSnapshot.raw,
                        filteredSamples = scopeSnapshot.filtered,
                        showRawTrace = showRawTrace,
                        showFilteredTrace = true
                    )

                    // 6a. Edge Trigger Control Card
                    ControlCard(title = "边沿触发 (Edge Trigger)") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TriggerMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = triggerConfig.mode == mode,
                                    onClick = {
                                        triggerConfig = triggerConfig.copy(mode = mode)
                                        if (mode == TriggerMode.OFF) {
                                            triggerStatus = TriggerStatus.OFF
                                            isTriggeredAligned = false
                                        } else if (mode == TriggerMode.SINGLE) {
                                            singleArmedSequence = ringBuffer.totalPushedCount
                                            triggerStatus = TriggerStatus.WAITING
                                            isRunning = true
                                        }
                                    },
                                    label = { Text(mode.label, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = AccentAmber.copy(alpha = 0.22f),
                                        selectedLabelColor = AccentAmber
                                    )
                                )
                            }
                        }

                        if (triggerConfig.mode != TriggerMode.OFF) {
                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TriggerSlope.entries.forEach { slope ->
                                    FilterChip(
                                        selected = triggerConfig.slope == slope,
                                        onClick = { triggerConfig = triggerConfig.copy(slope = slope) },
                                        label = { Text(slope.label, fontSize = 11.sp) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = AccentAmber.copy(alpha = 0.22f),
                                            selectedLabelColor = AccentAmber
                                        )
                                    )
                                }
                                TriggerSource.entries.forEach { src ->
                                    FilterChip(
                                        selected = triggerConfig.source == src,
                                        onClick = { triggerConfig = triggerConfig.copy(source = src) },
                                        label = { Text("源:${src.label}", fontSize = 11.sp) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = AccentCyan.copy(alpha = 0.22f),
                                            selectedLabelColor = AccentCyan
                                        )
                                    )
                                }
                            }

                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("触发电平 (也可在画布右侧拖 ◀T)", color = MutedText, fontSize = 11.sp)
                                Text(
                                    String.format(Locale.US, "%+.2f %s", triggerConfig.level, selectedSource.unit),
                                    color = AccentAmber,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            val sliderMin = scopeYRangeForControls.yMin.toFloat()
                            val sliderMax = scopeYRangeForControls.yMax.toFloat().coerceAtLeast(sliderMin + 0.1f)
                            Slider(
                                value = triggerConfig.level.toFloat().coerceIn(sliderMin, sliderMax),
                                onValueChange = { newVal ->
                                    triggerConfig = triggerConfig.copy(level = newVal.toDouble())
                                    needsAutoTriggerLevel = false
                                },
                                valueRange = sliderMin..sliderMax,
                                colors = SliderDefaults.colors(
                                    thumbColor = AccentAmber,
                                    activeTrackColor = AccentAmber
                                )
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        val arr = if (triggerConfig.source == TriggerSource.FILTERED) {
                                            scopeSnapshot.filtered
                                        } else {
                                            scopeSnapshot.raw
                                        }
                                        val mid = EdgeTrigger.computeAutoLevel(arr)
                                        triggerConfig = triggerConfig.copy(level = mid)
                                        needsAutoTriggerLevel = false
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(34.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("50% 自动居中", fontSize = 12.sp, color = AccentAmber)
                                }

                                if (triggerConfig.mode == TriggerMode.SINGLE) {
                                    Button(
                                        onClick = {
                                            singleArmedSequence = ringBuffer.totalPushedCount
                                            triggerStatus = TriggerStatus.WAITING
                                            isRunning = true
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(34.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = AccentAmber,
                                            contentColor = Color(0xFF0A101D)
                                        ),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Text("单次武装 (Arm)", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // 6b. Cursor Measurement Control Card
                    ControlCard(title = "光标测量 (Cursors)") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CursorMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = cursorState.mode == mode,
                                    onClick = { cursorState = cursorState.copy(mode = mode) },
                                    label = { Text(mode.label, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = AccentCyan.copy(alpha = 0.22f),
                                        selectedLabelColor = AccentCyan
                                    )
                                )
                            }
                            if (cursorState.mode != CursorMode.OFF) {
                                OutlinedButton(
                                    onClick = {
                                        cursorState = CursorState(mode = cursorState.mode)
                                    },
                                    modifier = Modifier.height(32.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                ) {
                                    Text("复位", fontSize = 11.sp, color = Color(0xFFE2E8F0))
                                }
                            }
                        }
                        if (cursorState.mode != CursorMode.OFF) {
                            Text(
                                text = "提示：直接在示波器画布上拖动 X1/X2 或 Y1/Y2 光标线；暂停采样后测量更稳定。",
                                color = MutedText,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    ControlCard(title = "数字滤波配置 (DSP Filter)") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val options = listOf(
                                FilterType.NONE to "直通",
                                FilterType.MOVING_AVERAGE to "滑动平均",
                                FilterType.LOW_PASS_IIR to "一阶低通 IIR"
                            )
                            options.forEach { (type, label) ->
                                FilterChip(
                                    selected = filterType == type,
                                    onClick = { filterType = type },
                                    label = { Text(label, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = AccentGreen.copy(alpha = 0.22f),
                                        selectedLabelColor = AccentGreen
                                    )
                                )
                            }
                        }

                        when (filterType) {
                            FilterType.MOVING_AVERAGE -> {
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("滑动窗口长度 N", color = MutedText, fontSize = 12.sp)
                                    Text(
                                        "$movingAverageWindow 点",
                                        color = AccentGreen,
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Slider(
                                    value = movingAverageWindow.toFloat(),
                                    onValueChange = { movingAverageWindow = it.roundToInt().coerceIn(2, 32) },
                                    valueRange = 2f..32f,
                                    steps = 29,
                                    colors = SliderDefaults.colors(
                                        thumbColor = AccentGreen,
                                        activeTrackColor = AccentGreen
                                    )
                                )
                            }

                            FilterType.LOW_PASS_IIR -> {
                                Spacer(Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("低通截止频率 fc", color = MutedText, fontSize = 12.sp)
                                    Text(
                                        String.format(Locale.US, "%.1f Hz", lowPassCutoffHz),
                                        color = AccentGreen,
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Slider(
                                    value = lowPassCutoffHz,
                                    onValueChange = { lowPassCutoffHz = (it * 2f).roundToInt() / 2f },
                                    valueRange = 0.5f..25f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = AccentGreen,
                                        activeTrackColor = AccentGreen
                                    )
                                )
                            }

                            FilterType.NONE -> Unit
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("叠加显示原始波形（双曲线对比）", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                            Switch(
                                checked = showRawTrace,
                                onCheckedChange = { showRawTrace = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = RawTraceColor,
                                    checkedTrackColor = RawTraceColor.copy(alpha = 0.35f)
                                )
                            )
                        }
                    }
                } else {
                    ControlCard(title = "Radix-2 FFT 频谱参数") {
                        Text("FFT 点数", color = MutedText, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(128, 256, 512).forEach { n ->
                                FilterChip(
                                    selected = fftSize == n,
                                    onClick = { fftSize = n },
                                    label = { Text("$n", fontSize = 12.sp, fontFamily = FontFamily.Monospace) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = AccentCyan.copy(alpha = 0.22f),
                                        selectedLabelColor = AccentCyan
                                    )
                                )
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        Text("窗函数", color = MutedText, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                WindowType.HANN to "Hann",
                                WindowType.HAMMING to "Hamming",
                                WindowType.RECTANGULAR to "Rect"
                            ).forEach { (w, name) ->
                                FilterChip(
                                    selected = windowType == w,
                                    onClick = { windowType = w },
                                    label = { Text(name, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = AccentCyan.copy(alpha = 0.22f),
                                        selectedLabelColor = AccentCyan
                                    )
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("分析滤波后信号（对比滤除高频效果）", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                            Switch(
                                checked = fftUseFiltered,
                                onCheckedChange = { fftUseFiltered = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = AccentGreen,
                                    checkedTrackColor = AccentGreen.copy(alpha = 0.35f)
                                )
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("去除直流偏置（如重力 9.8 m/s²）", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                            Switch(
                                checked = removeDcOffset,
                                onCheckedChange = { removeDcOffset = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = AccentCyan,
                                    checkedTrackColor = AccentCyan.copy(alpha = 0.35f)
                                )
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun StatusPill(isRunning: Boolean, sampleRateHz: Double) {
    val dotColor = if (isRunning) AccentGreen else AccentAmber
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(dotColor.copy(alpha = 0.16f))
            .border(1.dp, dotColor.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = if (isRunning) {
                String.format(Locale.US, "RUN %.0fHz", sampleRateHz)
            } else {
                "HOLD"
            },
            color = dotColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(CardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 7.dp)
    ) {
        Text(text = label, color = MutedText, fontSize = 10.sp)
        Text(
            text = value,
            color = accent,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun CursorReadoutCard(
    cursorState: CursorState,
    measurement: CursorMeasurement,
    unit: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (cursorState.showTimeCursors) {
            val t1Str = ScopeCursorCalculator.formatTime(measurement.t1Sec, signed = true)
            val t2Str = ScopeCursorCalculator.formatTime(measurement.t2Sec, signed = true)
            val dtStr = ScopeCursorCalculator.formatTime(measurement.deltaTSec, signed = false)
            val freqStr = measurement.freqHz?.let { f ->
                if (f >= 1000.0) String.format(Locale.US, "%.2f kHz", f / 1000.0)
                else String.format(Locale.US, "%.2f Hz", f)
            } ?: "--"

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "X1 $t1Str",
                    color = CursorX1Color,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "X2 $t2Str",
                    color = CursorX2Color,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "ΔT = $dtStr",
                    color = Color(0xFFE2E8F0),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "1/ΔT = $freqStr",
                    color = AccentAmber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (measurement.vAtX1 != null && measurement.vAtX2 != null && measurement.deltaVTrack != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "V(X1)%+.2f  V(X2)%+.2f",
                            measurement.vAtX1,
                            measurement.vAtX2
                        ),
                        color = MutedText,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = String.format(Locale.US, "ΔV %+.2f %s", measurement.deltaVTrack, unit),
                        color = AccentGreen,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        if (cursorState.showTimeCursors && cursorState.showAmplitudeCursors) {
            HorizontalDivider(color = CardBorder, thickness = 1.dp)
        }

        if (cursorState.showAmplitudeCursors) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = String.format(Locale.US, "Y1 %+.2f %s", measurement.y1Val, unit),
                    color = CursorY1Color,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = String.format(Locale.US, "Y2 %+.2f %s", measurement.y2Val, unit),
                    color = CursorY2Color,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(
                text = String.format(Locale.US, "ΔY = %+.2f %s  (|ΔY| = %.2f %s)", measurement.deltaY, unit, kotlin.math.abs(measurement.deltaY), unit),
                color = Color(0xFFE2E8F0),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun ControlCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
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
