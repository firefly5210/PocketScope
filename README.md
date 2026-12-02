# PocketScope — 随身信号分析仪 & HX32F4 无线示波上位机

PocketScope 是一套面向电子信息工程学习与嵌入式联调的**软硬结合便携式示波器与频谱分析系统**，由 **Android 原生客户端（Kotlin + Jetpack Compose）** 与 **STM32F407VET6 (HX32F4) + ESP8266 + FreeRTOS 嵌入式节点** 组成。

---

## 核心特性

### 1. Android 端（零外设可独立演示，亦可无线连 STM32）
* **实时双曲线示波器 (`ScopeCanvas`)**：同时绘制原始信号（琥珀虚线）与数字滤波后信号（亮绿实线），支持自动量程与暂停冻结。
* **实时数字滤波 (`DigitalFilters`)**：支持直通、O(1) 滑动平均滤波（`N = 2..32`）、一阶低通 IIR 滤波（按截止频率 `fc` 实时重算系数 `α`）。
* **Radix-2 FFT 频谱分析 (`Radix2Fft`)**：支持 `128 / 256 / 512` 点快速傅里叶变换、`Hann / Hamming / Rectangular` 窗函数、去直流偏置与抛物线主频插值识别。
* **数据导出 (`CsvExporter`)**：一键导出 `timestamp_ms, relative_s, raw, filtered` 到手机 `Downloads/PocketScope/`，便于 MATLAB / Python 离线复盘。
* **STM32 Wi-Fi 无线控制面板 (`WifiTcpManager` + `Stm32ControlPanel`)**：
  * 自动绑定 Android Wi-Fi 网卡发起 TCP Socket（无需关闭手机 4G/5G 流量）。
  * 实时接收 STM32 100 Hz 采样波形并直接馈入滤波 / FFT / CSV 管线。
  * 反向无线控制 HX32F4 开发板：**8 路 LED (`PE8~PE15`)**、**无源蜂鸣器 PWM 音调 (`PB4 / TIM3_CH1`)**、**采集信号源切换（双频测试波 / 板载 `PA1` 麦克风 ADC / 2 Hz 方波）**。

### 2. STM32 嵌入式端（HX32F4 / STM32F407VET6 + ESP8266-01S）
* **硬件平台**：STM32F407VET6（168 MHz）、FreeRTOS (CMSIS_V1)、ESP8266-01S（`USART6` PC6/PC7 @ 115200）、DAP-Link 调试串口（`USART1` PA9/PA10）、板载麦克风（`ADC1_IN1` PA1）、8 路 LED（`PE8~PE15`）、无源蜂鸣器（`TIM3_CH1` PB4）、100 Hz 硬件采样定时（`TIM2`）。
* **Wi-Fi SoftAP 模式**：开机自动建立热点 **`PocketScope_AP`**（密码 **`12345678`**）及 TCP 服务器 **`192.168.4.1:8080`**，无需依赖外部路由器，随时随地掏出手机即可演示。
* **抗粘包二进制协议 (`pocket_scope_proto.h/.c` ↔ `FrameCodec.kt`)**：
  * 帧结构：`[0xAA] [0x55] [Cmd:1B] [Len:1B (0..32)] [Payload:Len B] [XOR Checksum:1B]`
  * 上行 `0x01`：小端序 `int16` 通道数组（5 帧批量突发发送，兼顾 100 Hz 真实采样率与 ESP8266 AT 稳定性）
  * 下行 `0x10`：`uint16 paramId + int16 targetValue` 远程调参与硬件控制

---

## 目录结构

```text
d:\antigravity\pocket_scope\
├── app\                                 # Android 原生工程 (Kotlin + Compose)
│   └── src\
│       ├── main\java\com\pocketscope\
│       │   ├── dsp\                     # DigitalFilters.kt, Radix2Fft.kt
│       │   ├── data\                    # RingBuffer.kt, SensorDataSource.kt, CsvExporter.kt
│       │   ├── protocol\                # FrameCodec.kt, WifiTcpManager.kt
│       │   └── ui\                      # ScopeCanvas.kt, SpectrumCanvas.kt, Stm32ControlPanel.kt, MainScreen.kt
│       └── test\java\com\pocketscope\   # DSP、协议状态机、CSV 与回环 TCP 单元测试
├── stm32_firmware\                      # 可复用的 C99 二进制帧协议库
│   ├── pocket_scope_proto.h
│   └── pocket_scope_proto.c
└── HANDOFF.md                           # 开发路线与阶段记录
```

配套 Keil v5 STM32CubeMX 工程路径：`D:\STM32\Workspace\PocketScope_Node`

---

## 构建与测试

```powershell
# 运行全部 JUnit 单元测试（DSP、FFT、协议状态机、CSV、TCP 双向回环）
.\gradlew.bat testDebugUnitTest --no-daemon

# 编译 Android Debug APK
.\gradlew.bat assembleDebug --no-daemon

# 安装到手机（USB 或无线 ADB）
.\.android-sdk\platform-tools\adb.exe install -r .\app\build\outputs\apk\debug\app-debug.apk
```
