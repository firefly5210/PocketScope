# PocketScope 项目知识库（Knowledge Base）

> **用途**：供后续新对话快速接手上下文，汇总软硬件基线、协议定义、编译烧录命令、已踩坑记录与 Phase 3 拓展路线。  
> **最后更新**：2026-12-02（Phase 1 & Phase 2 已完成真机三端联调验收）

---

## 1. 项目概览与路径基线

**PocketScope** 是一套软硬结合的 **随身示波器 / 数字滤波实验仪 / FFT 频谱仪 & HX32F4 无线调参上位机**。

### 核心目录
- **Android 原生工程（Kotlin + Jetpack Compose + Material3 + Gradle）**
  - 项目根目录：`d:\antigravity\pocket_scope`
  - 本地 Android SDK：`d:\antigravity\pocket_scope\.android-sdk`（`minSdk=26`, `compileSdk=34`, `targetSdk=34`）
  - 产物 APK：`d:\antigravity\pocket_scope\app\build\outputs\apk\debug\app-debug.apk`
  - ADB 工具：`d:\antigravity\pocket_scope\.android-sdk\platform-tools\adb.exe`
  - 共享协议源码备份：`d:\antigravity\pocket_scope\stm32_firmware\pocket_scope_proto.h/.c`
- **STM32 嵌入式工程（STM32CubeMX + FreeRTOS CMSIS_V1 + Keil MDK ARMCC6）**
  - 工程根目录：`D:\STM32\Workspace\PocketScope_Node`
  - Keil 工程文件：`D:\STM32\Workspace\PocketScope_Node\MDK-ARM\PocketScope_Node.uvprojx`
  - Keil 可执行文件：`D:\STM32Cube\Keil_v5\UV4\UV4.exe`（编译器 `V6.24`）
- **开发板官方资料库**
  - 目录：`D:\STM32\Docs\HX32F4-Board-master`（含原理图、手册及 `EX01`–`EX20` 示例工程）

---

## 2. 硬件平台与引脚映射（HX32F4 / STM32F407VET6）

- **主控 MCU**：`STM32F407VET6`（168 MHz，ARM Cortex-M4 + FPU）
- **板载调试器**：DAP-Link（Type-C 单线负责供电、SWD 烧录调试、虚拟串口 `COM5`）
- **Wi-Fi 模块**：ESP8266-01S（运行 NonOS AT v1.x 固件，SoftAP MAC `4e:11:ae:03:25:c3`，STA MAC `4c:11:ae:03:25:c3`）

### 已验证外设映射
- `USART6`（`PC6` TX / `PC7` RX，115200 8N1，中断接收）：连接 ESP8266 AT 串口
- `USART1`（`PA9` TX / `PA10` RX，115200 8N1）：DAP-Link 调试日志串口（Windows `COM5`）
- `ADC1_IN1`（`PA1`）：板载预放大驻极体麦克风模拟输入
- `GPIOE`（`PE8`–`PE15`）：板载 8 颗 LED（**L1–L8，低电平点亮 Active-LOW**）
  - 自动状态灯：`L8` 闪烁 = ESP8266 初始化失败/重试；`L1` 慢闪 = SoftAP 就绪等待手机连接；`L1` 常亮 + `L2` 快闪 = 手机 TCP 已连接并传输波形
- `TIM3_CH1`（`PB4`，1 MHz 计数时钟）：板载无源蜂鸣器 PWM（范围 `200–4000 Hz`，50% 占空比，`0` 为静音）
- `TIM2`（100 Hz 更新中断）：硬件精准采样定时器，ISR 通过 FreeRTOS Task Notification 唤醒采样任务

---

## 3. 软件架构与关键文件

### 3.1 Android 端（`app/src/main/java/com/pocketscope/`）
- `MainActivity.kt`：Compose 暗色主题入口
- `dsp/DigitalFilters.kt`：数字滤波器（`PassthroughFilter`、`MovingAverageFilter` 滑动平均、`FirstOrderLowPassFilter` 一阶低通 IIR）
- `dsp/Radix2Fft.kt`：纯 Kotlin 基-2 FFT、Hann / Hamming / Rectangular 窗函数、去直流偏置、抛物线插值主频估计
- `data/RingBuffer.kt`：线程安全环形缓存（容量 2048 点，支持示波器 256 点与 FFT 128/256/512 点快照）
- `data/SensorDataSource.kt`：手机内置传感器（加速度计、陀螺仪、模拟双频信号）及 `STM32_WIFI` 信号源枚举
- `data/CsvExporter.kt`：导出时间戳、原始值、滤波值至 CSV（供 MATLAB / Python 复盘）
- `protocol/FrameCodec.kt`：二进制帧编解码与状态机解析器（抗粘包/断包/误码）
- `protocol/WifiTcpManager.kt`：双向 TCP 客户端（默认 `192.168.4.1:8080`），已通过 `ConnectivityManager` 将 Socket 绑定到 Wi-Fi 网卡，避免手机开流量时被路由到 4G/5G
- `ui/MainScreen.kt`：主界面（实时遥测栏、3 个 Tab：`时域示波` / `频域 FFT` / `STM32 无线`、控制面板、CSV 导出）
- `ui/ScopeCanvas.kt`：双曲线实时示波器画布（原始青色 vs 滤波绿色，自适应 Y 轴）
- `ui/SpectrumCanvas.kt`：频谱柱状/折线画布与主频标注
- `ui/Stm32ControlPanel.kt`：STM32 连接配置、信号源切换、8 路 LED 矩阵、蜂鸣器滑块
- `app/src/test/...`：完整的 DSP、RingBuffer、CsvExporter、FrameCodec、WifiTcpManager 回环 JUnit 单元测试

### 3.2 STM32 端（`D:\STM32\Workspace\PocketScope_Node\Core\`）
- `Inc/pocket_scope_proto.h` & `Src/pocket_scope_proto.c`：C99 协议状态机与编码器（与 Android `FrameCodec.kt` 字节级一致）
- `Inc/esp8266_wifi.h` & `Src/esp8266_wifi.c`：
  - 1024 B 无锁 ISR 环形接收缓冲 + 双模解析器（AT 文本行 + `+IPD,<id>,<len>:` 原始二进制流，不破坏含 `0x00/0x0D/0x0A` 的二进制帧）
  - 已开启 AP+STA 共存模式（`ESP8266_STA_ENABLE 1`，当前配置自动连接小米 14 的 2.4 GHz 个人热点 `敬-不完美的明天` / 密码 `y20060824`，UTF-8 十六进制字面量写入以防编码错乱），同时保留 `PocketScope_AP`（`192.168.4.1:8080`）兜底
  - 全部使用 `_CUR` 指令（RAM 生效，断电零 Flash 残留）
  - `AT+RST` 干净启动 + `AT+SLEEP=0` + `AT+RFPOWER=52` + `AT+CWDHCP_CUR=0,1` + 信道 6 + 最大 4 设备
  - 手机省电友好超时：等待 `>` 350 ms、等待 `SEND OK` 800 ms、`busy` 自动退避、异常重启自动检测恢复
- `Inc/pocket_scope_app.h` & `Src/pocket_scope_app.c`：
  - `vSampleTask`（高优先级）：由 `TIM2` 100 Hz 唤醒，按 `s_signal_mode` 采样（0=PA1 麦克风去直流 AC、1=3.5Hz+22Hz 双音测试波、2=2Hz 方波）写入 64 点无锁环形缓冲
  - `pocket_scope_comm_task_run`（`defaultTask`）：初始化 ESP8266、轮询 AT/+IPD 控制指令、驱动 LED 心跳、每 10 点打一包（90 B，10 包/秒 = 900 B/s）通过 TCP 推流
- `Src/freertos.c`、`Src/main.c`、`Src/stm32f4xx_it.c`：仅在 `/* USER CODE BEGIN ... */` 保护区内挂载回调（`pocket_scope_on_tim2_elapsed`、`esp8266_on_uart_rx_cplt`、`esp8266_on_uart_error`）

---

## 4. 通信协议规范（STM32 <-> Android）

定界二进制帧格式（小端序）：

```text
[0xAA] [0x55] [Cmd: 1B] [Len: 1B] [Payload: Len B (0..32)] [XOR Checksum: 1B]
```

- **Checksum**：`Cmd ^ Len ^ Payload[0] ^ ... ^ Payload[Len-1]`
- **命令字 `Cmd`**：
  - `0x01`（`CMD_WAVEFORM_DATA`，STM32 -> 手机）：Payload 为 `int16` 通道数组，当前固定 2 通道（4 字节，`ch0` = 当前模式波形，`ch1` = 原始 ADC 值），单帧总长 **9 字节**。
  - `0x10`（`CMD_CONTROL_PARAM`，手机 -> STM32）：Payload 固定 4 字节（`uint16 param_id` + `int16 target_value`），单帧总长 **9 字节**。
- **已定义参数 ID（`param_id`）**：
  - `0x0001`（`PARAM_LED_MASK`）：`0x00..0xFF` 手动控制 L1–L8；`-1` 恢复自动心跳灯
  - `0x0002`（`PARAM_BUZZER_FREQ`）：`0` 静音，`200..4000` 设置蜂鸣器频率（Hz）
  - `0x0003`（`PARAM_SIGNAL_MODE`）：`0` = PA1 麦克风 ADC，`1` = 3.5 Hz + 22 Hz 双音测试波，`2` = 2 Hz 方波
  - `0x0004`（`PARAM_SAMPLE_DIV`）：`1..10` 采样分频（`100 / div` Hz）
  - `0x0005`（`PARAM_STREAM_EN`）：`0` 暂停推送，`1` 开启推送

---

## 5. 常用开发、编译与联调命令（Windows PowerShell）

### 5.1 Android 单元测试 & 打包安装
```powershell
cd d:\antigravity\pocket_scope
# 跑全套 JUnit 单元测试
.\gradlew.bat testDebugUnitTest

# 编译 Debug APK
.\gradlew.bat assembleDebug

# 查看已连接手机并覆盖安装
.\.android-sdk\platform-tools\adb.exe devices -l
.\.android-sdk\platform-tools\adb.exe install -r app\build\outputs\apk\debug\app-debug.apk
.\.android-sdk\platform-tools\adb.exe shell am start -n com.pocketscope/.MainActivity

# 抓 App 日志
.\.android-sdk\platform-tools\adb.exe logcat -s PocketScope WifiTcpManager AndroidRuntime:E
```

### 5.2 STM32 Keil 命令行编译与一键烧录
> **注意**：`UV4.exe` 是 GUI 程序，PowerShell 中必须使用 `Start-Process ... -Wait`，否则命令会未等编译/烧录完就提前返回。

```powershell
$uv4  = "D:\STM32Cube\Keil_v5\UV4\UV4.exe"
$proj = "D:\STM32\Workspace\PocketScope_Node\MDK-ARM\PocketScope_Node.uvprojx"

# 编译（ExitCode 0=无错无警告, 1=仅警告）
Start-Process -FilePath $uv4 -ArgumentList "-b", $proj, "-j0", "-o", "D:\STM32\Workspace\PocketScope_Node\MDK-ARM\build.log" -Wait -PassThru

# 通过板载 DAP-Link 烧录并自动运行
Start-Process -FilePath $uv4 -ArgumentList "-f", $proj, "-j0", "-o", "D:\STM32\Workspace\PocketScope_Node\MDK-ARM\flash.log" -Wait -PassThru
```

### 5.3 三端网络拓扑（当前已验证最佳方案：手机 2.4 GHz 热点 + AP/STA 共存）
- **小米 14 手机**：保持校园 Wi-Fi（`wlan0: 10.150.91.101`）+ 5G 上网，同时开启 **2.4 GHz 便携式热点 `敬-不完美的明天`**（`wlan2: 192.168.213.25`）。
- **HX32F4 + ESP8266**：开机自动加入手机热点（当前分配 IP **`192.168.213.246:8080`**），同时仍保留 `PocketScope_AP`（`192.168.4.1:8080`）兜底。
- **电脑**：有线网走校园网，无线网卡连手机热点（`192.168.213.247`），**无线 ADB 全程在线**，可随时 `adb install` 推送 APK、通过 `COM5` 看串口日志。
- **Android 路由关键设计**：`WifiTcpManager.kt` 采用**同网段判定绑定**——仅当手机 `TRANSPORT_WIFI` 接口自身网段包含目标 IP 时（如直连 `192.168.4.1`）才绑定 `wifiNetwork.socketFactory`；当目标 IP 位于手机自开热点网段（如 `192.168.213.246`）时自动使用原生 `Socket()` 直走热点网卡 `wlan2`，确保手机上网、无线 ADB、连板子三不误。

---

## 6. 已踩坑与避坑清单（Critical Lessons Learned）

1. **Keil MDK Lite 32 KB 链接限制（`L6047U`）**
   - 已在 `PocketScope_Node.uvprojx` 开启 **MicroLIB**（`<useUlib>1</useUlib>`）和 **`-Os`**（`<Optim>6</Optim>`）。当前代码体积约 **27.1 KB**（`Code=25472 + RO=1584 + RW=80`），距离 32 KB 上限还有约 **5 KB** 裕量。
   - 后续在 STM32 端新增大量 `printf` 浮点格式化或重型库时需留意体积，优先使用定点数运算。
2. **ESP8266 断连与掉压排查经验**
   - 必须开机先发 `AT+RST` 清空跨复位残留状态，再设 `AT+SLEEP=0` 和 `AT+RFPOWER=52`（降发射电流峰值防 USB 3.3 V 掉压）。
   - 必须显式发 `AT+CWDHCP_CUR=0,1` 和 `AT+CWSAP_CUR="PocketScope_AP","12345678",6,3,4,0`（避开宿舍拥堵的 1/10/11 信道，且允许电脑+手机多设备同时接入）。
   - 始终使用 `_CUR` 指令，不要用不带 `_CUR` 的旧指令写死 ESP8266 Flash。
3. **手机 Wi-Fi 省电（DTIM）导致 `AT+CIPSEND` 误判断开**
   - 手机进入轻度省电时 TCP ACK 延迟可能达到 150–400 ms；原先 150 ms `SEND OK` 超时会导致 STM32 误判掉线并停发波形。现已改为 **10 点/包（10 包/秒）**、**350 ms prompt / 800 ms SEND OK** 超时与 `busy` 退避，实测稳定 896–900 B/s。
4. **宿舍 5 GHz Wi-Fi 与 Windows 热点兼容性**
   - 宿舍 `HDU_28_632` 为纯 5 GHz（Channel 149），ESP8266 仅支持 2.4 GHz，物理上无法直连。
   - 本机 Realtek 8852BE Wi-Fi 6 网卡开启 Windows 11 移动热点时，与旧版 ESP8266 NonOS AT 固件存在 WPA2 四次握手超时（`0x48005`）兼容性问题；因此直接让电脑和手机共连 `PocketScope_AP` 是最稳定的联调方案。
5. **Android 无网 Wi-Fi 路由机制**
   - `WifiTcpManager.kt` 已将 Socket 绑定至 `TRANSPORT_WIFI`，避免开 5G 时连不上 `192.168.4.1`。
   - 若小米 HyperOS 弹窗选了“保持连接”，系统会把所有其他 App 也锁在无网 Wi-Fi 上；如需边连板子边上网，需看系统 WLAN 助理“双网加速”或调试完切回校园 Wi-Fi。
6. **CubeMX 重新生成代码保护**
   - 若后续用 STM32CubeMX 增配外设（如 I2C 接 MPU6050、SPI 接 OLED、GPIO 接按键/数码管），自定义代码已全部放在 `/* USER CODE BEGIN ... */` 中，重新生成不会覆盖。

---

## 7. Phase 3 可拓展功能路线图（按求职含金量与可玩性分级）

### A. 嵌入式硬件进阶（充分利用 HX32F4 板载资源）
1. **MPU6050 6 轴姿态解算 + 滤波对比**（参考 `EX08_RTOS_MPU6050`）
   - 在 STM32 端跑 **互补滤波 / 一维卡尔曼滤波**，通过现有多通道协议把 `加速度倾角 / 陀螺仪积分角 / 融合姿态角` 三路波形同屏推送到手机示波器，简历含金量极高。
2. **板载 4 位数码管 / OLED 联动显示**（参考 `EX03_RTOS_SEG`、`EX12_RTOS_OLED`）
   - 脱离电脑串口也能直观看到板子状态：数码管实时轮显当前信号模式、蜂鸣器频率或采样率，手机调参时数码管同步变化。
3. **实体按键外部中断 + 单次触发采样（Single Trigger）**（参考 `EX05_RTOS_BTN_EXIT`）
   - 按开发板实体按键切换信号源，或在手机示波器开启“单次触发”模式捕捉拍手/瞬态脉冲波形。
4. **温湿度监测曲线（DS18B20 / DHT11）**（参考 `EX07_RTOS_18B20_DHT11`）
   - 作为慢变信号通道接入，演示低频趋势监控与 CSV 导出分析。
5. **高采样率 DMA 模式（ADC + DMA + 批量上传）**（参考 `EX11_RTOS_USART_DMA`）
   - 当前为 100 Hz，升级为 `TIM2 + ADC1 DMA`（例如 1 kHz 采集语音/音频信号），在手机 FFT 页真正识别人声/哨声/蜂鸣器基频（200–500 Hz）。

### B. 示波器 & DSP 算法进阶（纯 Android 端即可先做）
1. **边沿触发（Rising / Falling Edge Trigger）与触发电平线**
   - 类似真实数字示波器：波形不再左右漂移，而是稳稳“锁”在屏幕上，支持自动（Auto）/ 正常（Normal）/ 单次（Single）触发。
2. **多通道同屏显示 + 手势缩放（时基 / 幅度档位）**
   - STM32 目前每帧已经上传了 `ch0` 和 `ch1` 两路数据，可以在示波器里开启 CH1/CH2 双通道叠加，并支持双指捏合缩放时间轴与光标测差（Δt、ΔV、频率）。
3. **高阶数字滤波器对比（二阶 Butterworth / 陷波器 Notch / 带通滤波器）**
   - 增加 50 Hz 工频陷波或二阶巴特沃斯低通，展示幅频响应曲线或一键对比滤波前后 SNR 提升。
4. **频谱瀑布图（Spectrogram / STFT）**
   - 配合 PA1 麦克风实时绘制时频热力图，吹口哨或滑音时视觉效果非常震撼，现场演示极加分。

### C. 联调与工程化加分项
1. **Wi-Fi 自动重连 + 心跳保活 + 协议 ACK 回执**
   - 手机端显示实时丢包率、RTT 延迟、断线自动重连；STM32 端收到控制指令后回发 ACK 帧确认参数生效。
2. **离线波形回放 & Python/MATLAB 分析脚本**
   - 在项目里配一份 `scripts/analyze_csv.py`，一键读取手机导出的 CSV 自动画时域图、Bode/FFT 频谱图，可直接放进项目报告与 GitHub README。

---

## 8. 新对话快速启动模板

开新对话时，你可以直接发送类似下面这样一句话：

> 请先阅读 `d:\antigravity\pocket_scope\KNOWLEDGE_BASE.md` 了解当前项目状态，接下来我想做 **【选上面的某一项，比如：示波器上升沿触发 + 双通道同屏显示 / 接入 HX32F4 板载 MPU6050 姿态滤波】**。
