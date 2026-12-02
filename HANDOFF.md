# PocketScope 项目启动交接文档

> 本项目已确认采用 **方案 B（Android 原生 Kotlin + Jetpack Compose + Gradle）**，项目根目录为 **`d:\antigravity\pocket_scope`**，Android SDK 本地化安装在 **`d:\antigravity\pocket_scope\.android-sdk`**。

---

## 1. 项目概览与定位

- **项目名称**：`PocketScope`（随身信号分析仪 & HX32F4 无线调参上位机）
- **核心目标**：为电子信息专业打造一份**软硬结合、高求职含金量、可现场掏出手机演示**的个人工程项目。
- **两阶段路线**：
  - **Phase 1（纯手机版）**：零外设独立运行——Android 传感器实时示波器 + 数字滤波对比（滑动平均 / 一阶低通 IIR）+ Radix-2 FFT 频谱分析与主频识别 + CSV 导出（可供 MATLAB/Python 复盘）。
  - **Phase 2（STM32 联调版）**：通过经典蓝牙 SPP（HC-05）或 Wi-Fi（ESP8266）连接 HX32F4 开发板，实现自定义二进制帧协议收发、单片机采样波形可视化与手机端反向调参。

---

## 2. 已确认的软硬件环境基线

### 2.1 开发机环境（Windows）
| 项目 | 状态 / 路径 | 说明 |
| :--- | :--- | :--- |
| **Java JDK** | 已安装 `17.0.12 LTS` | 满足 Android Gradle Plugin 8.x 编译要求，无需重装 |
| **Git** | 已安装 `C:\Program Files\Git\cmd\git.exe` | 用于版本控制 |
| **Node.js** | 已安装 `v24.16.0` | 备用 |
| **STM32 开发工具** | `D:\STM32Cube\Keil_v5` & `STM32CubeMX` | 已有完整嵌入式编译与配置环境 |
| **STM32 文档仓库** | `D:\STM32\Docs\HX32F4-Board-master` | 含原理图、用户手册及 FreeRTOS 示例工程 |
| **Android SDK** | 待本地化安装至 `d:\antigravity\pocket_scope\.android-sdk` | 通过 Android Command-line Tools 安装，不强制安装 Android Studio GUI，不污染 C 盘 |
| **测试手机** | Android 真机 | 需开启“开发者选项 -> USB 调试”（或无线调试） |

### 2.2 目标开发板规格（HX32F4）
- **开发板型号**：**HX32F4 嵌入式口袋学习板**
- **核心 MCU**：**STM32F407VET6 / VGT6**（ARM Cortex-M4）
- **板载调试器**：板载 DAP-Link（单根 Type-C 完成供电、下载、调试与串口通信）
- **可利用板载资源**：
  - **信号源**：板载麦克风 ADC（`EX06_RTOS_MIC_ADC`）、IIC 接口 / MPU6050（`EX08_RTOS_MPU6050`）、单总线（DS18B20/DHT11）
  - **控制执行**：8 个 LED、无源蜂鸣器 PWM（`EX14_RTOS_TIM_PWM`）、4 位数码管
  - **无线接口**：板载预留 **HC-05 经典蓝牙接口** 与 **ESP8266 Wi-Fi 接口**（参考 `EX10_RTOS_USART`、`EX11_RTOS_USART_DMA`）

---

## 3. 技术栈与目标目录结构

- **技术栈**：Android 原生 **Kotlin + Jetpack Compose (Material3) + Gradle (KTS)**，`minSdk = 26`，`compileSdk = 34`，`targetSdk = 34`（配置阿里云 Maven 镜像加速国内依赖拉取）。

```text
d:\antigravity\pocket_scope\
├── HANDOFF.md                 # 本启动交接文档
├── .android-sdk\              # 本地化 Android SDK（cmdline-tools / platform-tools / android-34 / build-tools）
├── local.properties           # sdk.dir=D\:\\antigravity\\pocket_scope\\.android-sdk（加入 .gitignore）
├── settings.gradle.kts
├── build.gradle.kts
├── app\
│   ├── build.gradle.kts
│   └── src\
│       ├── main\
│       │   ├── AndroidManifest.xml
│       │   └── java\com\pocketscope\
│       │       ├── MainActivity.kt
│       │       ├── dsp\               # DigitalFilters.kt / Radix2Fft.kt
│       │       ├── data\              # RingBuffer.kt / SensorDataSource.kt / CsvExporter.kt
│       │       ├── protocol\          # FrameCodec.kt / BluetoothSppManager.kt
│       │       └── ui\                # ScopeCanvas.kt / SpectrumCanvas.kt / MainScreen.kt
│       └── test\
│           └── java\com\pocketscope\  # DSP 与协议状态机 JUnit 单元测试
└── stm32_firmware\                    # Phase 2: 可直接拷入 HX32F4 Keil 工程的 C 协议库
    ├── pocket_scope_proto.h
    └── pocket_scope_proto.c
```

---

## 4. Phase 2 通信协议约定（STM32 <-> Android）

定界二进制帧协议（抗粘包、断包与误码）：

| 字段 | 字节数 | 说明 |
| :--- | :--- | :--- |
| `Header` | 2B | 固定帧头 `0xAA 0x55` |
| `Cmd` | 1B | `0x01`: STM32 上报通道波形数据；`0x10`: 手机下发控制/调参指令 |
| `Len` | 1B | `Payload` 字节长度（`0 ~ 32`） |
| `Payload` | `Len` B | 小端序 `int16` 数组（如 3 路通道 = 6 字节；调参帧 = 2B 参数 ID + 2B 目标值） |
| `Checksum` | 1B | 对 `Cmd + Len + Payload` 逐字节异或（XOR）校验 |

> Phase 2 联调前需核对 `D:\STM32\Docs\HX32F4-Board-master\01 学习板说明手册.pdf` 中 HC-05 接口对应的具体 USART 编号与默认波特率。

---

## 5. 分阶段执行清单（新会话按序推进）

### Step 0：环境初始化（本地化下载）
- [x] 在 `d:\antigravity\pocket_scope\.android-sdk` 下载并解压 Android `commandlinetools-win` 至 `cmdline-tools\latest`
- [x] 使用 `sdkmanager` 安装 `platform-tools`、`platforms;android-34`、`build-tools;34.0.0`
- [x] 配置 `local.properties` 与 `.gitignore`，验证 `adb version` 可用

### Step 1：Phase 1 工程骨架 + DSP 算法与单元测试
- [x] 初始化 Gradle + Kotlin + Jetpack Compose 工程（配国内 Maven 镜像）
- [x] 实现 `DigitalFilters.kt`、`Radix2Fft.kt`、`FrameCodec.kt`
- [x] 编写 JUnit 单元测试并运行 `.\gradlew.bat testDebugUnitTest` 全部通过

### Step 2：Phase 1 真机示波器与频谱仪验收
- [x] 实现 `RingBuffer.kt`、`SensorDataSource.kt`、`CsvExporter.kt`
- [x] 实现 Compose 实时示波器 UI（原始 vs 滤波双曲线）与 FFT 频谱页
- [x] 编译 `.\gradlew.bat assembleDebug` 并通过 `adb install` 部署到安卓真机实测

### Step 3：Phase 2 HX32F4 (STM32F407) 无线联调
- [x] 接入 `WifiTcpManager.kt`（ESP8266 SoftAP + TCP Socket `192.168.4.1:8080`）与 `Stm32ControlPanel.kt` 无线控板/调参面板（含回环 TCP 单元测试）
- [x] 编写 `stm32_firmware/pocket_scope_proto.c/.h` 并集成 `esp8266_wifi.c/.h` + `pocket_scope_app.c/.h` 至 `D:\STM32\Workspace\PocketScope_Node`（Keil AC6 0 Errors 编译通过）
- [x] 将固件烧录至 HX32F4 开发板并插上 ESP8266 完成真机实测，并整理项目知识库 [`KNOWLEDGE_BASE.md`](./KNOWLEDGE_BASE.md)
