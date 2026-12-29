# O2O 项目交接说明（HANDOFF）

> **阅读对象**：接手本仓库开发 / 维护的工程师（或下一次接手的 AI）。
> **文档目的**：不依赖口述、不翻聊天记录，读完本文即可知道「这个项目是什么、为什么存在、怎么跑起来、代码在哪、已经做到哪一步、下一步该干什么」，以及**哪些路已经走过并被证明是死路（§5.5，务必先读）**。
> **版本基线**：`v1.3.6` / `versionCode 18`（2026-12-13：免打扰醒来恢复修复 + 表盘切换已装表盘 + 本地表盘安装 0x27/0x28 + 版本检测；上一版 `v1.3.4` / `versionCode 16`（包名迁移）；上一版 `v1.3.3` / `versionCode 15`（闹钟耗电优化 + 工作日闹钟修复）；上一版 `v1.3.2` / `versionCode 14`（设备空间三层防消失 + 心律失常激活 + 呼吸暂停筛查 + RDI 同步 + 永久 latest 直链）。
> **正式版下载**：永久最新版 `https://github.com/lynnhou/HuaweiBandOPlusBridge/releases/latest/download/O2O-latest-release.apk`（固定名资产，每次发新版自动指向最新，镜像 `https://gh-proxy.com/https://github.com/lynnhou/HuaweiBandOPlusBridge/releases/latest/download/O2O-latest-release.apk`）；固定版本页 [Releases · v1.3.4](https://github.com/lynnhou/HuaweiBandOPlusBridge/releases/tag/v1.3.4)。`n> **LSPosed 官方模块库**：已提交注册（仓库 `Xposed-Modules-Repo/io.github.lynnhou.bridge`，release `16-1.3.4` 带 APK，机器人自动登记）；**仓库 description 待补**（组织仓库 API 改不了，需浏览器 Settings 页或联系官方），补上后约 3 个工作日出现在 LSPosed 管理器。
> **配套文档**：面向使用者的安装与功能说明见 [`README.md`](README.md)；本文面向开发者，两篇内容不重复。
> **开源协议**：AGPL-3.0-or-later，第三方来源见 `NOTICE.md`。本项目由 AI 辅助开发，非华为 / OPPO 官方产品，未获任何厂商授权。

---

## 0. 五分钟速览

| 问题 | 答案 |
|---|---|
| **这是什么** | 一个 **Android App + LSPosed 模块**（同一个 APK，两种身份）。App 名 `O2O`，包名 `io.github.lynnhou.bridge`。 |
| **要解决什么** | 让 **华为手环 / 手表**在 **OPPO / ColorOS 手机**上摆脱「华为运动健康」独立工作：由 O2O 独占 BLE 直连手环，把健康数据写进 **OPPO 健康**，并补齐通知、天气、音乐、闹钟等互联能力，减少后台常驻与耗电。 |
| **怎么实现（三句话）** | ① `bandcore` 实现华为私有 BLE 协议 + HiChain 认证，独占连接手环；② App 内前台服务 `BandSyncService` 把数据落到本地队列 `HealthQueueProvider`；③ LSPosed 在 `com.heytap.health` 等宿主进程注入 hook，把队列写入 OPPO 健康的数据库 / 设备卡 / 天气 / 通知通道。 |
| **最关键的前提** | **BLE 单连接**：华为运动健康与 O2O 不能同时占有手环。部署时必须**卸载或停用华为运动健康**；系统蓝牙设置里看不到手环是正常的（走私有通道 `FE86/FE01/FE02`，不经过系统配对）。 |
| **现在达成什么** | 华为手环 9（KIM-B19/B29）真机已验证：建链、步数 / 心率 / 血氧 / 压力 / 睡眠 / 运动写入 OPPO 健康，通知、音乐、天气、闹钟镜像、找手机、持久连接、固定签名覆盖升级。其余型号为协议兼容扩展，**尚未逐台真机确认**。详见 §5。 |
| **接手第一天** | 读 §1–§3 → **§5.5 弯路记录（防止重走已证实的死路，必读）** → `bash ./selftest.sh`（298 项离线自测）→ 看 §6 坑位表 → 按 §7.4 抓一次日志 → 再动代码。**不要先改 `oppo/protocol/`、`oppo/voice/`、`oppo/service/` 里的类，它们是死代码**（见 §3.4）。 |

---

## 1. 项目定位与目标

### 1.1 背景与痛点

OPPO / ColorOS 手机没有官方途径接入华为手环。常规做法是让「华为运动健康」常驻后台，再由第三方桥接把数据搬到 OPPO 健康，代价是：

- 两个 App 同时抢 BLE 连接，连接不稳定、耗电高；
- 华为运动健康必须保活，权限多、后台重；
- 通知 / 天气 / 闹钟等互联能力受宿主版本牵制。

O2O 选择了更激进但更干净的路线：**自己当那个「华为运动健康」**——直接实现华为私有 BLE 协议，独占连接手环，再把数据通过 LSPosed 注入 OPPO 健康。因此 **不需要华为运动健康在后台运行，也不需要系统蓝牙配对**。

### 1.2 明确的目标

| 编号 | 目标 | 状态 |
|---|---|---|
| G1 | LSPosed 中能看到模块、能在目标宿主生效 | ✅ 达成 |
| G2 | 脱离华为运动健康，独占 BLE 建链并长期保活 | ✅ 达成（手环 9） |
| G3 | 健康数据（步数 / 心率 / 血氧 / 压力 / 睡眠 / 运动）写入 OPPO 健康 | ✅ 达成（手环 9 已验证） |
| G4 | 手机 → 手环：通知、天气、闹钟、音乐、电量、健康检测开关 | ✅ 基本达成，部分待复验 |
| G5 | 手环 → 手机：找手机、低电提醒、音乐反控、入睡联动 | ✅ 基本达成 |
| G6 | OPPO 健康设备卡 / 设备空间正确显示「华为手环 9」等中文名与内置图 | ✅ 达成 |
| G7 | 固定签名、覆盖安装不掉配对，可由 GitHub Actions 自动出包 | ✅ 达成 |
| G8 | 覆盖 Band 6–11 与 WATCH GT / FIT / Ultimate / WATCH 系列 | ⚠️ 目录与代号已扩，逐台真机未验证 |
| G9 | 界面达到 ColorOS 观感、暗色 / 亮色、可交接维护 | ✅ 达成（1.3.x） |

### 1.3 明确的非目标（避免接手者走弯路）

- **不做「与华为运动健康共存」**：BLE 单连接是硬约束，不做双宿主兼容。
- **不做系统蓝牙配对 / RFCOMM 全端口方案**：早期研究过 H2OBridge 的 RFCOMM 路线，已放弃，保留自研 BLE 协议栈。
- **不迁移 WatchLink 的全部宿主 Hook**：WatchLink 依赖华为运动健康宿主进程，O2O 已卸载它，宿主 Hook 无从挂靠。能力对照见 README「与 WatchLink 的能力对照」。
- **不做应用商店正式发布**：仓库内 `app/o2o-debug.keystore` 是自分发固定密钥，**切勿用于商店上架**。
- **不是医疗产品**：健康数据仅供参考。

### 1.4 运行前提（部署清单）

| 项 | 要求 |
|---|---|
| 系统 | ColorOS 15+ / Android 12+（编译 `compileSdk 35`，运行 `minSdk 26`，`targetSdk 35`） |
| 必需 App | `com.heytap.health`（OPPO 健康） |
| 必需框架 | LSPosed 2.2+ / Vector（**libxposed API 102**） |
| 模块作用域 | `com.heytap.health`、`com.heytap.mydevices`、`com.coloros.alarmclock`（见 `scope.list`），启用后**重启手机** |
| 必须移除 | 「华为运动健康」卸载或停用 |
| 权限 | 附近的设备（蓝牙）、通知使用权、电池优化白名单；Root 为**可选**（Root 增强页是快捷操作，不是桥接前提） |
| 网络 | Open-Meteo 天气兜底需要 `INTERNET`，无 API Key、无账号 |

---

## 2. 系统架构

### 2.1 全景图

```
┌──────────────────────────── 华为手环 / 手表 (KIM-B19 等) ────────────────────────────┐
│  BLE 私有通道：Service FE86 / Write FE01 / Notify FE02，HiChain 认证，不经过系统配对   │
└───────────────────────────────────────┬─────────────────────────────────────────────┘
                                        │ 独占连接（同一时刻仅允许一个 App）
┌───────────────────────────────────────▼─────────────────────────────────────────────┐
│ 进程 A：O2O App 本体（io.github.lynnhou.bridge）                            │
│                                                                                      │
│  MainActivity (UI/设置/诊断/日志)  ──  BridgeApplication / BridgePrefs / SyncLog      │
│            │                                                                        │
│            ▼  start/stop                                                             │
│  BandSyncService（前台服务，connectedDevice）                                        │
│     ├─ bandcore: BandSession ─ HuaweiLink / PacketAssembler / RequestRunner          │
│     │      ├─ 认证: AuthFlow / HiChainPakeUtils                                     │
│     │      ├─ 采集: StepSync / SleepSync / TruSleepSync / StressSync / HrLiveSession │
│     │      └─ 下发: WeatherSync / Alarms / Notifications / MusicControl / FindPhone  │
│     ├─ HealthBridge ─► HealthRecordStore ─► HealthQueueProvider (ContentProvider)   │
│     ├─ AlarmBridge / OpenMeteoWeather / HuaweiWeatherSource / WorkoutDetector / WorkoutSync（17/07+17/08 真实运动记录）/ SportTypeMapping                     │
│     ├─ BridgeNotificationListener（通知使用权）→ NotificationRelay → 手环            │
│     └─ BootReceiver / SleepAutomation / FindPhoneBridge / BatteryBridge             │
└───────────────────────────────────────┬─────────────────────────────────────────────┘
                                        │ ContentProvider 跨进程队列（CE 存储）
                                        │ content://io.github.lynnhou.bridge.oppo.*
┌───────────────────────────────────────▼─────────────────────────────────────────────┐
│ 进程 B/C/D：LSPosed 注入的宿主（模块代码由 java_init.list 指定 EntryPoint）           │
│                                                                                      │
│  com.heytap.health 主进程 ─ OHealthHealthImportHook（消费队列 → 健康表 1001/1002/…） │
│                          ├─ OHealthDeviceHook（设备卡 / 连接状态 / 绑定 ID）         │
│                          ├─ OHealthWeatherHook / OHealthMusicHook / Sleep / Step …   │
│  com.heytap.mydevices   ─ 独立分支 nudgeDeviceCards() → 设备空间卡片                 │
│  com.coloros.alarmclock ─ ClockAlarmHook                                             │
│  com.android.systemui   ─ SystemUiNoticeHook（可选）                                 │
└───────────────────────────────────────┬─────────────────────────────────────────────┘
                                        ▼
                          OPPO 健康 / 设备空间 / 系统通知与媒体会话
```

**设计要点**：App 与宿主之间**不直接 IPC 调用方法**，而是通过一个 exported 的 `ContentProvider` 队列解耦。这样 LSPosed hook 只需在宿主进程内监听 URI 变化即可拉取待写记录，避免跨进程持有宿主对象、也便于 hook 热重载后继续工作。

### 2.2 三条数据链路

| 方向 | 链路 | 关键实现 |
|---|---|---|
| **手环 → OPPO 健康** | BLE 报文 → `BandSession` 分发 → `StepSync`/`SleepSync`/`StressSync` 等解析 → `HealthBridge.sync()` → `HealthRecordStore.enqueueMeasurement()` → `HealthQueueProvider` → `OHealthHealthImportHook` → OPPO 健康表 1001/1002/1008/1014（步数/HR/SpO₂）、1017（压力）、1004（运动）、睡眠表 | `HealthBridge.java`、`OHealthHealthImportHook.java`、`OHealthHealthModels.java`、`OHealthSportWriter.java` |
| **手机 → 手环** | `BridgeNotificationListener` / `AlarmBridge` / `OpenMeteoWeather`+`WeatherSnapshotProvider` / `PhoneMediaBridge` → `WeatherSync`、`Alarms`、`Notifications`、`MusicControl` 等协议包 → BLE 写入 | `BandSyncService` 内各 Bridge、`bandcore/.../data/WeatherSync.java`、`packets/*` |
| **手环 → 手机** | `FindPhone`(0x0b) / 低电 (0x01/0x27) / 音乐按键 / 入睡联动 → 本地通知、媒体控制、免打扰切换 | `FindPhoneBridge`、`BatteryBridge`、`SleepAutomation`、`PhoneMediaBridge` |

### 2.3 进程模型（容易误解）

- 模块代码**不是**在 O2O App 进程里 hook 宿主；LSPosed 会把 `EntryPoint` 加载进**每个被勾选的宿主进程**。
- `EntryPoint.dispatch()` 按包名分流：`HEALTH_PACKAGE` → `installHealth()`（按主进程 / transport / sportDaemon 分别装不同 hook）；`DEVICES_PACKAGE` → 独立的 `nudgeDeviceCards()`；`CLOCK_PACKAGE` → `ClockAlarmHook`；SystemUI → 可选的通知保活。
- `ModuleStatusProvider` 把「模块是否在某宿主进程加载成功」暴露成 ContentProvider，App 的诊断页据此显示 LSPosed 状态。
- 模块支持 **hot reload**（`onHotReloading` / `onHotReloaded` 保存 target 与 hook 状态），`module.prop` 中 `autoHotReload=true`。

---

## 3. 代码地图

### 3.1 Gradle 模块

| 模块 | 类型 | 职责 | 文件数 |
|---|---|---|---|
| `:app` | `com.android.application` | Android 层：UI、前台服务、桥接、LSPosed hook、ContentProvider、资源 | 185 个 Java |
| `:bandcore` | `com.android.library` | 纯华为协议栈：BLE 传输、认证、TLV、报文、历史数据解析、天气/闹钟/压力包 | 65 个 Java |
| `tools/selftest` | 非 Gradle 模块 | 纯 JVM 离线自测的 stub 与 Runner（被 `selftest.sh` 直接 javac 编译） | 7 个 Java |

根 `settings.gradle`：`include ':app'` + `include ':bandcore'`。AGP 8.7.3 / JDK 17 / Java 17 / viewBinding / protobuf-javalite（用于部分历史报文解析）。

### 3.2 关键目录与包职责

| 路径 | 职责 | 活跃？ |
|---|---|---|
| `bandcore/src/main/java/io/github/bandbridge/core/transport/` | `HuaweiLink`（GATT）、`PacketAssembler`（分片重组）、`RequestRunner`（请求/应答） | ✅ 核心 |
| `bandcore/.../core/auth/` | HiChain PAKE 认证、密钥协商 | ✅ 核心 |
| `bandcore/.../core/proto/` | `HuaweiPacket` / `HuaweiTLV` / `HuaweiCrypto` / 常量 / 校验 | ✅ 核心 |
| `bandcore/.../core/proto/packets/` | 各 service 报文：`Alarms`、`Weather`、`FitnessData`、`Stress`、`Notifications`、`MusicControl`、`FindPhone`、`DeviceConfig`… | ✅ 核心 |
| `bandcore/.../core/data/` | `DeviceInit`、`StepSync`、`SleepSync`、`TruSleepSync`、`StressSync`、`WeatherSync`、`FeatureUpload` | ✅ 核心 |
| `bandcore/.../core/BandSession.java` | 会话总控：状态机、同步循环、能力下发、闹钟与健康开关 | ✅ 核心 |
| `app/.../bridge/`（根包） | `MainActivity`、`BandSyncService`、`HealthBridge`、`AlarmBridge`、`BridgePrefs`、`SyncLog`、`WorkoutDetector`、`OpenMeteoWeather`… | ✅ 核心 |
| `app/.../bridge/oppo/hook/` | LSPosed 宿主 hook：`EntryPoint`、`OHealth*Hook`、`ClockAlarmHook`、`ModuleStatusReporter` | ✅ 核心 |
| `app/.../bridge/oppo/hook/xposed/` | libxposed API 102 的轻量适配层（`XposedHelpers` 等） | ✅ 核心 |
| `app/.../bridge/oppo/integration/` | 6 个 exported ContentProvider（队列 / 设备卡 / 模块状态 / 凭据 / 通知 / 天气快照） | ✅ 核心 |
| `app/.../bridge/oppo/data/` | `HealthRecordStore`、`BandCatalog`、`DeviceImageStore`、`BetaPolicy`、各类 Store | ✅ 部分活跃 |
| `app/.../bridge/oppo/protocol/`、`oppo/voice/`、`oppo/service/`（多数）、`oppo/notify/`（多数） | **早期「小米手环桥接」方案移植遗留**：SppV1/V2、Xiaomi 会话、语音助手、`BandLiveService` 等 | ❌ **死代码，勿改** |
| `app/src/main/resources/META-INF/xposed/` | LSPosed 元数据（**必须在 `resources` 下，不是 `res`**） | ✅ 核心 |
| `app/src/main/assets/` + `res/drawable-nodpi/` | 7 张设备模拟图、2 张打赏收款码 | ✅ 核心 |

> ⚠️ **最容易踩的坑**：`AndroidManifest.xml` 只注册了 `.BandSyncService`；`oppo/service/BandLiveService.java` 等历史服务**没有注册、不会被启动**。判断某类是否生效，先查 Manifest 与 `BandSyncService` 的 import，不要凭类名猜。活跃链路只依赖 `io.github.bandbridge.core.*`（bandcore），不依赖 `oppo/protocol/BleGattClient`。

### 3.3 关键类速查

| 我想改… | 去哪里 |
|---|---|
| 连接流程 / 重连 / 保活 | `BandSyncService.java`（`ACTION_START`/`ACTION_STOP`、20s 心跳、15min 看门狗）、`BandSession.java`、`transport/HuaweiLink.java` |
| 新增一种华为报文 | `bandcore/.../proto/packets/`，并在 `BandSession` 注册分发；参考 `Stress.java` / `Alarms.java` |
| 健康数据写入 OPPO 健康 | `HealthBridge.java` → `oppo/data/HealthRecordStore.java` → `oppo/integration/HealthQueueProvider.java` → `oppo/hook/OHealthHealthImportHook.java` / `OHealthHealthModels.java` |
| OPPO 健康设备卡 / 连接状态 / 设备空间 | `OHealthDeviceHook.java`、`DeviceCardProvider.java`、`EntryPoint#nudgeDeviceCards()`、`oppo/data/BandCatalog.java` |
| 天气（当前 / 逐时 / 7 天） | `OpenMeteoWeather.java`、`HuaweiWeatherSource.java`、`bandcore/.../data/WeatherSync.java`、`WeatherSnapshotProvider.java` |
| 闹钟实时映射 | `AlarmBridge.java`（`ACTION_NEXT_ALARM_CLOCK_CHANGED`）、`bandcore/.../packets/Alarms.java` |
| 通知推送 | `BridgeNotificationListener.java`、`oppo/notify/NotificationRelay.java`、`bandcore/.../packets/Notifications.java` |
| 压力 / 脉搏波 / 健康开关 | `BandSession#enableHealthFeatures()`、`DeviceInit#enableMonitoring()`、`FeatureUpload.java`、`packets/Stress.java`、`packets/FitnessData.java` |
| 心律失常 / 睡眠呼吸暂停开关 | `BandSession#setArrhythmiaEnabled()` / `#setSleepApneaEnabled()`（开关排队 → 同步循环 ③b/③c 块在能力清单之后发）→ `sendArrhythmiaConfigs()` / `sendApneaConfigs()`（DataSync 配置命令，见 §3.4 模板）；硬件能力位读数 `#bandSupportsArrhythmia()`（113/168/255）/ `#bandSupportsSleepApnea()`（107） |
| 睡眠呼吸暂停数据链 | TruSleep 文件 → `TruSleepSync#nightJson()`（`rdi`/`snore` 字段）→ `HealthBridge#syncSleep()`（入队 `sleep_apnea`）→ `OHealthSleepWriter#writeDerived()`（取队列记录）→ `OHealthSleepDerivedWriter#discoverApneaSetters()`（运行时扫描 OPPO SleepIndex 的呼吸暂停字段，有则写，日志 `OHEALTH_APNEA_WRITTEN`）；字典类 500002 走 `BandSession` 的 `apnea` DictStore |
| UI / 主题 / 弹窗 / 导航 | `MainActivity.java`（约 86KB 单类）、`res/layout/activity_main.xml`、`res/values/themes.xml` + `values-night/`、`res/drawable/dialog_bg.xml` |
| 日志与诊断 | `SyncLog.java`、`Probe.java`（协议日志 sink）、`ModuleStatusProvider.java`、`RootEnhancer.java` |
| 偏好持久化 | `BridgePrefs.java`（主题、顶栏色、日志保留、健康开关、绑定 ID）、`bandbridge_link` SharedPreferences（配对地址） |

### 3.4 关键协议常量（已确认，改协议前先核对）

| 能力 | Service / Command | 说明 |
|---|---|---|
| BLE 通道 | `FE86` / `FE01`(write) / `FE02`(notify) | 不经过系统蓝牙配对 |
| 自动压力检测 | `0x20 / 0x09` | status=1 开启，须带 `score` + **12 个 float features** + 校准时间；status=2 关闭；每次连接重发 |
| 连续心率 / 自动血氧 / TruSleep | `0x07 / 0x17`、`0x24`、`0x16` | 重置后的手环默认关闭，华为运动健康每次连接会重发，O2O 模拟该行为 |
| 能力清单 | `FeatureUpload` → `feature_CN_device.txt` | 含 `com.huawei.health.pwvdetection`、`com.huawei.watch.health.arrhythmia` 等；不是普通 on/off 命令 |
| 闹钟 | `0x08` | 事件闹钟 `0x01/0x03`、智能闹钟 `0x02/0x04`；5 个事件槽，repeat bitmask 1–127 |
| 天气 | `0x0f`：`0x01` 当前、`0x08` 预报、`0x02`/`0x06`/`0x0a` support/capability | **必须 exactly 24 条 hourly + 8 条 daily**；daily 时间戳 `obsSec + 24h*i`；sunrise/sunset 越界发 0 |
| 找手机 | `0x0b` | 手环发起 start/stop，手机侧响铃 + 震动 |
| 电池 | `0x01 / 0x27` | 双向电量 |
| 音乐 | `0x25` | 歌名 / 播放态，手环按键反控 |

### 3.4b DataSync 配置命令模板（开关类功能的通用模式，1.3.2 攻克）

手环端「功能性开关」（心律失常、呼吸暂停、情绪等）不走普通 FitnessData 命令，而是走 **DataSync 0x37/0x01 ConfigCommand**：

```
TLV{ 01: srcPackage, 02: dstPackage, 83[ 84{ 05: configId(int), 06: configAction(1=设置/2=查询), 07: configData(TLV{01: bool}) } ] }
```

已验证 / 已移植的 src→dst 与 configId（全部照抄 Gadgetbridge `service/devices/huawei/datasync/`，2025 年新贡献 `HuaweiDataSyncArrhythmia` / `HuaweiDataSyncSleepApnea` / `HuaweiDataSyncEmotion` / `HuaweiDataSyncFeatureManager`）：

| 功能 | src → dst | configId | 备注 |
|---|---|---|---|
| 心律失常·激活 | `hw.health.ppgjsmodule` → `hw.watch.health.arrhythmia` | 900300004 | `measure` 单次测量是 900300003 |
| 心律失常·自动检测 | 同上 | 900300002 | 静止状态约 10 分钟测一次 |
| 心律失常·异常提醒 | 同上 | 900300009 | |
| 睡眠呼吸暂停·筛查 | `hw.health.apneajsmodule` → `hw.watch.health.osa` | 900300007 | |
| 睡眠呼吸暂停·呼吸监测 | 同上 | 900300008 | |
| 情绪开关 | `hw.health.emotion` → `hw.watch.health.emotion` | 900500028 | 1.1.x 已有（`DeviceInit#enableEmotion`） |
| 能力清单 | `hw.unitedevice.configManager` → `featureManager` | 900100007 | 0x28 文件上传 + action1 通知（`FeatureUpload`） |

**关键教训**：光传能力清单（feature_CN_device.txt）**不会**开启这些功能——清单只让手环「知道手机支持」，激活还需要上面这组开关命令（华为运动健康在 App 内点「激活」时发的就是它们）。手环一般不回包，按 no-reply 容忍处理即可。新开关功能的实现样板见 `BandSession#sendArrhythmiaConfigs()`。

### 3.5 数据存储

| 存储 | 内容 | 注意 |
|---|---|---|
| `BridgePrefs`（SharedPreferences） | 主题模式、顶栏色、日志保留、健康开关、OPPO 绑定 ID（`o2o_hw_` 前缀，兼容旧 `miband11_`） | **绑定 ID 必须稳定**，否则 OPPO 健康会认为是新设备 |
| `bandbridge_link` | 手环 MAC / 配对密钥 | 覆盖安装必须保留；`BootReceiver` + `BondRecovery` 负责恢复 |
| `HealthRecordStore` | 待写入 OPPO 健康的 Measurement 队列（CE 存储） | `sourceFingerprint` 必须是 **64 位小写 SHA-256 hex**，写入后必须 `notifyChange()` |
| `SyncLog` | 本机时间线日志（最多 400 条，按保留时长裁剪） | 不上传；同步成功后可按设置精简到最近 30 分钟 |
| `app/o2o-debug.keystore` | 固定签名密钥 | debug/release 共用；v2 证书 SHA-256 `fe9078f2d4c588a5ecb4107be9cbaa3478d40f8ae0a0615fe627a531c97af5be` |

---

## 4. 构建、签名与发布

### 4.1 本地构建

```bash
bash ./selftest.sh                    # 纯 JVM 离线协议自测，298 项，无需 Android SDK / 手环
./gradlew :app:assembleRelease        # 产物 app/build/outputs/apk/release/app-release.apk
```

- 需要 **JDK 17+**（脚本注释按 JDK 21 写）、Android SDK platform 35；Gradle wrapper 已入库。
- **本机（Windows 工作区）没有 JDK**，因此本项目一贯做法是：**本地只做离线校验 + 提交，编译与出包交给 GitHub Actions**。
- 本地离线预检脚本 `work/validate.py`（在工作区 `work/` 下，不在仓库内）检查 XML well-formedness、`R.*` 引用、Java 括号/字符串状态机、`MainActivity` 的 `findViewById` id 是否存在。改完 UI 建议先跑一次。
- 签名与资源校验脚本 `work/verify_apk.py`：解析 APK Signing Block v2 的 signer public key，比对新旧 APK 是否同证书。

### 4.2 固定签名（历史事故，务必保留）

GitHub Actions 默认每次生成新的 `~/.android/debug.keystore`，曾导致 **v3.4.0 覆盖安装后手环配对丢失**。修复方式是把 `app/o2o-debug.keystore` 提交进仓库，并在 `app/build.gradle` 的 `signingConfigs.o2o` 中让 **debug 与 release 共用**：

```gradle
storeFile file('o2o-debug.keystore')
storePassword 'android'; keyAlias 'androiddebugkey'; keyPassword 'android'
```

> 结论：**不要删除或轮换这个 keystore，不要给它加 minify**。从 1.0.0 起所有版本签名一致，可覆盖安装且不掉配对；3.3.0 及更早版本需先卸载一次。

### 4.3 CI：`.github/workflows/build.yml`

`on: push(main/master) / pull_request / workflow_dispatch`，两个 job：

1. `selftest` — `bash ./selftest.sh`（298 项）。
2. `build` — `./gradlew :app:assembleRelease`，随后**大量断言式校验**：Xposed 三件套、dex、7 张设备图、2 张打赏码、`nav_glass`/`settings_row`/`log_row` 等资源、暗色变体、`Theme.AppCompat.DayNight`、1.3.1 的 `ColorOSDialog` 与「无 `setDefaultNightMode`」约束、`versionCode 13` / `versionName '1.3.1'` / `module.prop` 版本一致、预测性返回、相册权限、两个 Receiver、固定 keystore 与 `apksigner` 证书；最后上传工件 `o2o-1.3.1-release`。

构建失败时 workflow 会把 `error:` / `FAILURE:` / `Caused by:` / `AAPT:` 通过 `::error::` 注解打到页面，方便未登录也能看到原因。

### 4.4 Release：`.github/workflows/release.yml`（1.3.1 交接时新增）

**目的**：把签名 APK 发布到 GitHub Releases，让用户直接从 Release 页面下载，而不是去 Actions 工件里翻。

- 触发方式三选一：
  1. `git push origin v1.3.1`（推 tag）→ 版本从 tag 推导；
  2. Actions → Release → Run workflow，填 `version`（如 `1.3.1`）；
  3. **push 到 master 且 commit message 含 `[release]`**（本机无法推 tag / 无 token 时的兜底，也是本次使用的方式）。
- workflow 自带 `permissions: contents: write`，用 `secrets.GITHUB_TOKEN` 调 `gh release create/upload`：
  - 若 tag 不存在，`gh release create --target <sha>` 会在 GitHub 侧**自动创建 tag**；
  - 若 Release 已存在，用 `gh release upload --clobber` 覆盖附件，幂等可重跑。
- 附件：`O2O-v<版本>-release.apk` + `SHA256SUMS.txt` + `MD5SUMS.txt`。
- **APK 由 CI 用仓库内固定 keystore 重新构建**，因此签名与既有版本一致；MD5 可能因构建时间戳变化，**以 v2 证书一致为准**。

> 本机没有 `gh` CLI、没有 `GITHUB_TOKEN`、curl 匿名访问 `/user` 返回 401，所以**不要尝试在本机直接调 GitHub 写 API**；统一走 CI。

### 4.5 版本号同步清单（发新版时逐项改，漏一处 CI 会红）

| # | 文件 | 字段 |
|---|---|---|
| 1 | `app/build.gradle` | `versionCode`、`versionName` |
| 2 | `app/src/main/resources/META-INF/xposed/module.prop` | `version`、`versionCode`、`description` |
| 3 | `app/src/main/res/values/strings.xml` | `about_version` |
| 4 | `.github/workflows/build.yml` | 工件名 `o2o-<版本>-release` + `grep` 版本断言（含 `versionCode` / `versionName` / `module.prop`） |
| 5 | `README.md` | 标题、新增章节、工件名、界面导览 |
| 6 | `HANDOFF.md`（本文） | §0 版本基线、§8 版本历史 |
| 7 | Release | tag `v<版本>` 与 `release.yml` 的 `version` 输入 |

### 4.6 产物获取

| 渠道 | 地址 / 方式 |
|---|---|
| **永久最新版直链（推荐给所有用户）** | `https://github.com/lynnhou/HuaweiBandOPlusBridge/releases/latest/download/O2O-latest-release.apk` —— 固定名资产，发新版自动指向最新；镜像 `https://gh-proxy.com/…`（同路径前缀替换） |
| **LSPosed 官方模块库** | Xposed-Modules-Repo/io.github.lynnhou.bridge（发新版后在此建带 APK 的 release，tag 版本号-版本名，机器人自动登记进模块库；主仓库 latest 直链不受影响） |
| GitHub Release（固定版本） | `https://github.com/lynnhou/HuaweiBandOPlusBridge/releases/tag/v1.3.2` → 下载 `O2O-v1.3.2-release.apk` + `SHA256SUMS.txt` / `MD5SUMS.txt` |
| CI 工件 | Actions → 对应 run → `o2o-1.3.2-release` |
| nightly.link（免登录） | `https://nightly.link/lynnhou/HuaweiBandOPlusBridge/workflows/build/master/o2o-1.3.2-release.zip` |
| 本地归档 | `work/target/release/`（已被 `.gitignore` 忽略，**APK 不入库**） |

> **latest 直链机制**：`release.yml` 的 Stage 步骤把 APK 同时复制为 `O2O-latest-release.apk` 上传；GitHub 的 `/releases/latest/download/<固定名>` 语义保证该 URL 永远指向最新非 prerelease 的同名资产。发新版**不需要**改这个链接。

v1.3.1 参考值（**GitHub Release 线上版**）：大小 `11,314,210` 字节、MD5 `6e11691f562378067a76bee8c3199d9e`、SHA-256 `537424832a83e1740df79d4d172ab7a3dac978eb4f92622e09ed458a23ca9c23`、v2 证书 `fe9078f2…`；Release workflow run `48501926395` 全绿，tag `v1.3.1` 指向 `b06e13b`，非 draft / 非 prerelease。

> 另有一个由 `build.yml` run `48495326190`（#22）产出的同版本 APK（MD5 `1001257a5d93d8acfd396021c908ed87`）。两者**大小相同、v2 证书相同**（可互相覆盖安装、不掉配对），但内容因 CI 重建时的时间戳差异而不同，故 MD5 不同。**以 Release 页面附件及其 `SHA256SUMS.txt` 为准**。

---

## 5. 目前达成情况

### 5.1 已真机验证（华为手环 9 / KIM-B19、KIM-B29）

| 能力 | 说明 |
|---|---|
| HiChain 认证 + BLE 独占建链 | 卸载华为运动健康后，App 内「开始连接」一次配对即可 |
| 步数 / 心率 / 血氧 / 压力 / 睡眠 / 运动 | 已确认写入 OPPO 健康；**睡眠数据由用户隔夜实测确认正常** |
| 通知 / 音乐控制 / 天气 | 手环端显示与反控正常 |
| 闹钟镜像 | 手机下一闹钟映射到手环 1 号槽 |
| 持久连接 | 20s RSSI 保活 + 30s 轮询 + 快速重连 + 看门狗 |
| 固定签名覆盖升级 | 1.0.0 → … → 1.3.1 覆盖安装不掉配对 |
| 离线协议自测 | 298 项全通过 |

### 5.2 已实现、但待逐场景 / 逐型号真机复验

| 项 | 引入版本 | 待确认点 |
|---|---|---|
| 手机闹钟实时广播 | 1.2.0 | ColorOS 上 `ACTION_NEXT_ALARM_CLOCK_CHANGED` 实际触发与 1 号槽写入 |
| 压力 / 脉搏波能力清单下发 | 1.2.0 | 手环端是否出现对应入口 |
| 严格 24 + 8 天气包 | 1.2.0 | 手环「未来几天」页面是否显示完整 |
| **设备空间卡片三层防御** | 1.3.2 | 打开 OPPO 健康后返回设备空间，卡片是否保持（拦截按 deviceId 的移除 + 拦截具体观察者 `onDeviceRemoved` 通知 + 10 秒兜底重发 `onDeviceAdd` 复活） |
| **设备空间手环原图** | 1.3.2 | 卡片图标是否显示华为手环外形（经 MyDevices 自身 FileProvider + `DeviceIconConverter` hook） |
| **心律失常激活开关** | 1.3.2 | 手环端「脉搏波心律失常分析」能否测量（900300004/002/009 三条下发后） |
| **闹钟自动同步频率互斥** | 1.3.3 | 「手机闹钟实时映射」开启时同步频率行锁定（置灰不可调，实时事件驱动）；关闭实时映射后可设置频率（5/15/30/60 分钟）或「关闭·仅手动」；边界修复：实时映射开启时即便频率为 0，事件接收器仍注册（事件驱动同步不依赖频率） |
| **睡眠呼吸暂停筛查** | 1.3.2 | 开关 900300007/008 下发后，隔夜 TruSleep 文件的 `rdi`/`snore` 是否有值；`OHEALTH_APNEA_WRITTEN` 日志（OPPO 睡眠索引是否有呼吸暂停字段） |
| 手表目录扩展 | 1.2.0 | WATCH GT / FIT / Ultimate 各系列代号识别与专属图 |
| 暗色 / 亮色、8 种顶栏底色 | 1.3.0 | 各 ColorOS 版本配色与状态栏对比度 |
| ColorOS 圆角弹窗、应用内夜间模式 | 1.3.1 | 切换显示模式确认**不再弹系统权限页**；弹窗观感 |
| 首页宽度、流水导航 | 1.3.1 | 与另外三页是否完全一致、滑动手感 |
| 日志保留 / 同步成功后精简 | 1.3.0 | 裁剪行为是否符合预期 |
| 打赏深链 | 1.3.0/1.3.1 | 支付宝直达付款页；微信 `wxp://` 定向直达 / 降级「扫一扫 → 相册」 |

### 5.3 明确未实现 / 不可迁移

表端止闹与延后反控、倒计时、实况窗、日历强提醒、游戏闪回、Wi-Fi 同步、运动健康后台净化、停止短视频 / 直播、微信个人收款码的第三方 App 一键转账（微信官方限制，详见 README）。

### 5.4 版本历史（简表）

| 版本 | versionCode | 关键变化 |
|---|---|---|
| v3.x | — | 从零重建模块注册、BLE 协议栈、图标与 UI、数据面、固定签名 |
| 1.0.0 / 1.0.1 | 8 / 9 | 设备偏好与微信运动、持久连接、压力写入、音乐控制、正式签名 |
| 1.1.0 | 10 | 0x08 闹钟协议、WatchLink 可迁移能力、真实压力开关、Open-Meteo、液态玻璃导航、Band 9–11 |
| 1.2.0 | 11 | 闹钟实时映射、健康检测能力、24/8 天气、设备空间、时间线日志、顶栏折叠、手势切页、手表支持 |
| 1.3.0 | 12 | 设置页、暗色/亮色、8 种顶栏色、日志保留、二级页、GitHub 超链接、打赏、流水导航 |
| 1.3.1 | 13 | 顶栏色块恒填满、纯应用内夜间模式、ColorOS 圆角弹窗、首页宽度对齐、打赏文案与微信直达尝试、日志页 NPE 修复 |
| **1.3.2** | **14** | 设备空间卡片三层防消失（含按 deviceId 移除拦截 + 具体观察者 `onDeviceRemoved` 拦截 + `onDeviceAdd` 复活）；内置手环原图经 MyDevices FileProvider；**脉搏波心律失常激活 / 自动检测 / 提醒开关**（900300004/002/009）；**睡眠呼吸暂停筛查开关**（900300007/008）+ RDI / 打鼾频率同步 + OPPO 睡眠索引写入尝试；诊断页硬件能力位读数；Release 永久 latest 下载直链 |
| **1.4.6** | **32** | **天气 read() 诊断日志**：`HuaweiWeatherSource.read()` 分别记录 OPPO 健康快照年龄（ok/dead/过期小时数）与 Open-Meteo 缓存状态（ok/null/年龄），精确定位天气卡在哪个数据源 |
| **1.4.5** | **31** | **夜间血氧写入修复（第三处也是最后一处校验关卡）**：睡眠血氧记录 `complete=true` 而 kind 是 `spo2`（非 `sleep_interval`），被 `complete && !sleepInterval` 判 `INVALID_MEASUREMENT_MODE` 拒绝（写入=0 的直接原因）。修复：放行 `oxygen+sleep` 的 complete 标记。加上前两处（单位毫秒/秒 + `INVALID_MEASUREMENT_INTERVAL` 区间校验），血氧写入链路三关全通，OPPO 健康睡眠血氧确认有数据 |
| **1.4.4** | **30** | **夜间血氧写入修复（两处根因）**：① `HealthBridge.enqueueNightMinuteSpo2` 把 `SampleStore.query()` 返回的「毫秒」与睡眠窗口的「秒」直接比较 → 整夜血氧一条都写不出去（`t / 1000L` 转回秒）；② 睡眠血氧是 `mode=sleep`+每分钟 60000ms，而 `HealthRecord` 只允许血氧 continuous+60000ms 或 1ms → 47 条全部 `INVALID_MEASUREMENT_INTERVAL` 被拒（放行 `oxygen+sleep+60000ms`，睡眠写入器按窗口聚合血氧）。留痕行「夜间分钟血氧 窗内样本=N 写入=M」。另：液态玻璃导航栏增强（分层玻璃：渐变底+顶部边缘高光+内部柔和高光，安全实现不引入重度折射）+「液态玻璃导航栏」开关（关闭回退纯色半透明条 nav_plain） |
| **1.4.3** | **29** | **入睡免打扰逻辑修复**：SleepAutomation.onNights 此前每次同步发现新一晚就立即开免打扰——午睡醒来后才同步（14:05 发现 13:00–14:00 的午睡）就在醒来后 retroactively 开免打扰（「醒来反而开了免打扰」）。加门控：只在仍在睡眠窗口内（入睡→醒来+10min）才开，检测时已结束直接跳过；newestWake 改为取最新一晚自己的醒来时间（此前取所有晚最大值，配对错误） |
| **1.4.2** | **28** | **睡眠血氧加固**：BandSyncService.spo2Window 未学到窗口时用固定夜间窗 21:00→08:00（第一晚就有效，修「窗口空→0x24 整晚不开」）；HealthBridge.enqueueNightMinuteSpo2 加分钟级夜间血氧第二数据源（入睡→醒来窗口内的分钟级 spo，TruSleep 摘要缺血氧时仍可写） |
| **1.4.1** | **27** | **早晨设置页风暴修复**：BandNotificationListener.ensureEnabled 此前每次服务重启都无条件 rebind——夜里 ColorOS 杀应用、早晨看门狗拉起服务，每重启一次就弹一次通知使用权设置页。改为只在授权开着且 rebind 额度（REBIND_MAX=5）内 rebind；MainActivity 加启动诊断日志（时间线「启动开关状态」），定位「开关自动关闭」是颜色OS清数据还是显示问题 |
| **1.4.0** | **26** | **睡眠血氧「随睡眠监测」**：模式 1 由软件端按时段调度手环 0x24（BandSession.applySpo2Schedule，每轮同步检查）——只在学到的睡眠窗口（入睡-30min → 醒来+30min）内开、窗外关，白天不测不耗电；窗口由 HealthBridge.syncSleep 用 TruSleep 数据学习（HealthBridge 新增 lastFallSec，TruSleepStore 新增 lastFallSec，BridgePrefs.spo2WinStart/End；无历史用默认 22:30–07:30，早晨同步投影到今晚）；通知使用权 rebind 加上限（BandNotificationListener REBIND_MAX=5，连上重置） |
| **1.3.13** | **25** | **锻炼时长修复**：OPPO 锻炼图表的 workout 标记分钟此前「有步数即算锻炼分钟」——坐一天零星走动虚增锻炼时长（实测 59 分钟）。OHealthStepWriter.MinuteBar 改只认华为手环锻炼记录时间窗（新增 workoutWindows 查 sport_session）：窗内分钟标 workout=1（含暂停的真实跨度），窗外有步数的分钟标 0；步数 / 卡路里图表不受影响 |
| **1.3.12** | **24** | **诊断页三处提示修复**：压力 / 运动计数改累计（HealthBridge.setStress/setWorkouts 此前每轮重置为「本轮新增」，写完归零后诊断回退「暂无读数」）；呼吸暂停行改为如实「不支持」（移除探测逻辑，OPPO 不认第三方数据）；天气行认 OPPO 快照来源（新增 HuaweiWeatherSource.snapshotFresh，Open-Meteo 缓存或 OPPO 快照任一就绪即「正常」，不再误报「等待联网」） |
| **1.3.11** | **23** | **睡眠血氧软件端实现**：HealthBridge.syncSleep 此前从未把 TruSleep 摘要血氧入队（数据解析了但没写入 OPPO）——现在按入睡→醒来窗口入队夜间 "spo2" 记录，OPPO 睡眠索引有数据；血氧监测设置改三选项（关闭默认 / 睡眠自动监测 / 全天连续监测），BridgePrefs.spo2Mode（0/1/2）替代 spo2AllDay 布尔，0x24 只在 mode 2 下发；括号内说明全部取消 |
| **1.3.10** | **22** | **运动记录改用华为手环真实记录**：bandcore 新增 Workout 协议类（17/07 WorkoutCount + 17/08 WorkoutTotals，TLV tag 照 GB Workout.java）与 WorkoutSync；app 新增 SportTypeMapping（华为类型 byte → OPPO sportMode：徒步→506、室内跑→10、健走→1、骑行→3、泳池游泳→7、跳绳→908）；HealthBridge.syncWorkouts 优先用手环真实摘要（真实类型/时长/卡路里/距离/步数），步数窗口推导降级为 fallback；OPPO 无对应类型的运动如实跳过；新增 WorkoutSelfTest 离线自测 |
| **1.3.9** | **21** | 检查更新下载 404 修复（取 release assets 真实地址）；首页同步概览恢复 4 磁贴；血氧拆独立「血氧监测设置」（默认关闭=华为默认，睡眠血氧不受影响）；连接/诊断/设置页空白修复（XML 结构：区块掉出 pages 容器）；闹钟互联对话框重写（ColorOS 三行式，修 R.string int 拼接乱码）；入睡联动文案按真实逻辑；首页设备图加大 + 支持开发者卡片；页面切换回退到 v1.3.6 验证过的整容器动画（fix2 的分 section 推挤真机整页空白，弃用）；打赏改「支持开发者」 |
| **1.3.8** | **20** | 免打扰醒来恢复修复；表盘切换 + 本地表盘安装（0x27/0x28）；版本检测（主动弹窗 + 关于页手动检查）；**移除睡眠呼吸暂停开关**（OPPO 健康呼吸暂停模块不展示第三方手环数据，无法桥接） |
| **1.3.8** | **20** | **本地表盘安装**：选 .hwt → 解包 watchface.bin → 0x27/0x28 握手上传（joyofit 流程移植）；签名校验由手环能力位决定（27/01 探测），校验开时未签名表盘被删——如实回报 |
| **1.3.4** | **16** | **包名迁移** `io.github.lynnhou.bridge`（LSPosed 模块库要求 `io.github.{github 用户名}.*`；旧用户需卸载重装一次，配对会丢，之后恢复覆盖升级）；其余同 1.3.3 |
| **1.3.3** | **15** | 闹钟自动同步频率可设置（5/15/30/60 分钟/**关闭仅手动**，默认 60 分钟），未变化时零 BLE 流量（旧版每 60 秒全量读写，见 D12）；周期闹钟按 ColorOS 时钟表重复规则映射手环位图，修「工作日闹钟变每天响」（repeat=0=每天，见 D11）；时钟进程 hook 新增闹钟快照推送 |

### 5.5 弯路记录（已证实的死路，接手必读——别再走一遍）

> 这一节是本项目最有价值的沉淀：以下每一条都实际走过、付出过完整的构建-实测-失败周期。**先读这里再动手，能省掉数天**。

**D1. 「华为运动健康双模式」架构 —— 彻底放弃，别复活**

曾按「检测华为运动健康是否安装，提供 hook 数据的兼容模式」实现过完整双模式（`HuaweiHealthDataHook`、模式选择器、连接分流），构建通过、真机否决：**华为运动健康模式下没有 BLE 连接**，通知推送 / 音乐控制 / 闹钟下发 / 天气全部无源可用，只剩「抄健康数据库」一种价值，而独占直连模式已经全覆盖该价值且更省电。相关代码已全部删除（详见提交历史 fix/device-card-and-notify-dismiss 分支）。**结论：BLE 单连接是物理层约束，任何「共存 / 双宿主」设计都必然折在这里。**

**D2. 闹钟双向关闭（表端止闹反控手机）—— 协议上不可达，别等**

WatchLink 的闹钟双向同步依赖华为运动健康的原生闹钟通道；O2O 独占直连模式下，表端止闹 / 延后事件**没有公开协议命令**可达手机侧。当前方案：手机侧关闹钟 → `BandSession#clearAlarms()` 清空手环槽位停止响铃（已实现）；表端按键止闹**不支持**，README 已如实声明。别再为它做轮询兜底之类的假实现。

**D3. 设备空间卡片：ContentProvider 路线在 ColorOS 17 不被查询**

最早给 `com.heytap.mydevices` 做 exported ContentProvider（`DeviceCardProvider`）+ intent-filter 刷新广播，结论：**ColorOS 17 的设备空间根本不主动 query 第三方设备卡 Provider**（启动时缓存空列表）。正确路线是 WatchLink 验证过的：LSPosed 注入设备空间进程直接 hook 内部类（`DeviceAppConfigManager` / `ConfigurationManager` / `AppAgentManager` / provider query 类）。`DeviceCardProvider` 保留的用处只剩：App↔hook 之间的快照/图标字节通道（`bandDisplay` call）。

**D4. 设备空间卡片消失：两轮不彻底的修复（1.3.1 → 1.3.2 初版 → 1.3.2 终版）**

真机现象：打开 OPPO 健康 → 返回设备空间 → 卡片消失。三次根因层层递进，最终形态是**三层防御**（`MyDevicesSpaceHook`）：

1. 1.3.1 根因一：`capturedConfigManager` 字段声明了却**从未赋值**——配置表 map 注入一直是死代码；且缺少 `isSupport()` / `getDeviceApp()` / `getOrParseCardXmlConfig()` / `queryAppConfig()` 四个查询路径 hook，OPPO 健康触发的重查直接把虚拟设备丢掉。
2. 1.3.2 初版仍失败，根因二：移除调用有两类 key——按**包名**的（已拦）与按**设备 id** 的（没拦）；OPPO 健康启动触发的移除走的是设备 id。→ 修复：`isOurKey()` 包名 / 设备 id 双匹配拦截。
3. 根因三：周期性兜底重注入只发 `onDeviceUpdated`——**已移除的设备靠 Updated 无法复活**，复活必须重发 `onDeviceAdd`。→ 修复：hook 具体观察者实现类的 `onDeviceRemoved`，通知被掐断 + `observerAddedDevice` 复位，10 秒轮询自动走 `onDeviceAdd` 分支复活。

**教训：对宿主内部行为做假设（“拦截了移除调用就够”“Updated 等于存在”）都不算数，必须把「通知层」也拦住，并保留「能复活」的兜底。**

**D5. 心律失常只传能力清单不够 —— 清单 ≠ 开关**

1.3.1 传了含 `com.huawei.watch.health.arrhythmia` 的 feature_CN_device.txt，手环端始终「未开启」。结论（来自 GB `HuaweiDataSyncArrhythmia`）：**清单只是告知支持，激活还需要 900300004/002/009 三条 DataSync 配置命令**（见 §3.4b 模板）。同理睡眠呼吸暂停是 900300007/008。这类「功能性开关」今后新加，直接抄 `sendArrhythmiaConfigs()` 样板。

**D6. 设备卡图标的三次迭代**

① 私有文件 `content://` URI——依赖异步拷贝、跨进程权限竞态，OPPO 健康常显示自家默认图；② `android.resource://` 指向**本包** drawable——设备空间进程不可加载他包资源；③ 终版：App 把内置 PNG 经 `bandDisplay` call（`needIcon`）递给设备空间进程内 hook，写进 MyDevices **自己的 cache 目录**（`device_image/`），URI 用它的 FileProvider（`content://com.oplus.mydevices.fileprovider/deviceIcon/…`），`DeviceIconConverter` 三个方法 hook 兜底。**结论：跨进程图标一律「送字节过去、用宿主自己的 FileProvider 提供」，别再试本包资源 URI。**

**D7. 资料检索的弯路（工具侧）**

- Codeberg（Gadgetbridge 主仓）对抓取反爬（返回垃圾内容），**别用 webfetch 直抓**；
- GitHub code search 对已归档仓库（Gadgetbridge 2026-02 归档）返回 0 结果，**别依赖**；
- 有效路径：GitHub 搜索**活跃 fork**（如 `Kuberwastaken/Huawhoop` 内含 GB 全量镜像 `gadgetbridge-src/`、`dzulfikar08/joyofit` 的协议文档、`miitang16-dot/huawei-band-bridge`——后者正是本项目 bandcore 的源头）；华为官方支持文档（consumer.huawei.com）可确认功能是否存在但不含协议。
- GB 的 `HuaweiState.supportsXxx` ↔ 扩展能力位对照（113/168/255 心律失常、107 呼吸暂停、83 DataSync 配置命令、143 字典睡眠、206 情绪）是判断「硬件是否支持」的权威索引，`bandcore/.../data/DeviceInit#expandBit()` 已有实现。

**D8. 本机环境限制（工作流约束）**

开发机（Windows 云电脑）**没有 JDK / Android SDK / git**：构建、签名校验、发版全部只能走 GitHub Actions（`build.yml` + `release.yml`）；本地自查手段是土办法——括号/圆括号平衡计数、XML 解析、CI 断言 grep 预演、新符号引用核对。两次编译失败（`throws InterruptedException` 声明遗漏、`cardCfgCtor` 变量笔误）都是 CI 抓出来的，说明**这类机械自查要每轮都做**。git 操作全部经 GitHub REST API（Contents API 逐文件 PUT，需带每个文件的 blob sha）。

**D9. 左右滑动翻页被取消**

1.2.0 做过手势左右滑动切页，用户明确否决（滑动与列表滚动冲突），1.3.x 已移除，仅保留底部导航点击切换。**别再加回来。**

**D10. 微信运动绑定 —— 未解决**

OPPO 健康侧「微信运动」绑定对第三方设备存在宿主校验（读取宿主缓存的绑定设备表），O2O 的注入未通过其校验（已尝试主进程 transport extras 注入，未果）。当前状态：明确不支持，README 已声明。若要重启，从 `OHealthDeviceHook` 微信运动查询路径入手，但预期收益低。

**D11. 手环闹钟 repeat=0 是「每天」不是「单次」——周期闹钟修复（1.3.3）**

旧版把手机「下一个闹钟」镜像到手环 1 号槽时写 `repeat=0`（以为 0=单次），真机结果：**工作日闹钟在手环上每天都响**——华为固件把 0 当作「无重复过滤=每天」。修复范式：

- 手环位图语义 Mon=1…Sun=64（工作日=31）；**单次闹钟的近似写法是只设触发日当天的位**（当天响，之后随下一次闹钟变化被重写/禁用）。
- 重复规则来源：`AlarmManager.getNextAlarmClock()` **不含重复信息**；正确源是时钟进程内 hook **读自家 ContentProvider**（`content://com.coloros.alarmclock.alarmclock/schedules`，同进程同 UID 无需导出）——`ClockAlarmHook#pushAlarmSnapshot()` 防御式解析（列名启发式 + 首行 schema 打进 LSPosed 日志 `CLOCK_ALARMS_SCHEMA`，真机跑一次即可校准列名）。
- 位序不确定时的自校准技巧：同时携带原始整数 `daysRaw`，App 侧用「触发日的星期必须在闹钟重复集合里」这一事实做双解释歧义消除（bit0=Mon vs bit0=Sun），见 `AlarmBridge#bandRepeatFor()`。

**教训：把系统语义猜测写入硬件设备前，先用最小代价真机验证；「下一个闹钟」这种系统 API 拿不到的信息，去它的提供方进程里读。**

**D12. 闹钟周期核对的耗电真相（1.3.3）**

旧版每 60 秒「心跳去重」一次，但每次都先 `session.readAlarms()`（BLE 0x08 全量读）再本地比对签名——**去重发生在一轮真实 BLE 读写之后**，1440 次/天的 BLE 往返才是真耗电。修复：①先本地算签名，未变化直接返回（零 BLE）；②间隔用户可设（默认 60 分钟，可关闭仅手动）；③系统闹钟变化的事件驱动同步保留（广播零成本）。**教训：所谓「去重」若发生在昂贵操作之后，等于没去重。**
**D13. 包名迁移进 LSPosed 模块库 —— 已完成（1.3.4）**

LSPosed 官方模块库（Xposed-Modules-Repo）要求 Application ID 为 io.github.{github 用户名}.应用名（反向域名须为作者所有）。原包名 io.github.huaweiband2oplus.bridge 被机器人拒（submission issue #3100 已关闭）。1.3.4 迁移到 io.github.lynnhou.bridge：全局目录重命名 + 181 个文件字符串替换（包名贯穿 applicationId/namespace/Java 包/Provider authority/proguard keep/java_init.list）。**代价：Android 视为全新应用，旧用户必须卸载重装一次（配对丢失）**——发版说明与 README 顶部均有醒目警示。提交流程（已完成 2026-12-12）：submission issue #3101 → 机器人建仓 Xposed-Modules-Repo/io.github.lynnhou.bridge → 传 SUMMARY + README → release 16-1.3.4 带 APK（机器人自动登记进 LSPosed 模块库，约 3 个工作日内在 LSPosed 管理器可见）。注意：机器人给作者发 maintainer 邀请，需作者接受后才能写入仓库。**教训：进官方模块库的门槛是包名规范，不是代码质量；迁移包名是一次性大版本动作，提前规划。**
**D14. 表盘安装 —— 协议已逆向，但签名是华为的门槛（1.3.5）**

joyofit 完整逆向了 0x27/0x28 表盘协议（27/01 能力位、27/03 声明、28/02 文件信息、手环驱动的 28/04/05/06/07 分块握手、27/05 确认、27/03 激活），bandcore 的 FileUpload 报文早已就绪，1.3.5 补了 Watchface 报文 + 安装编排 + UI。**硬门槛：部分固件校验华为主题服务的签名**（能力位 bit3/0x08）——未签名表盘装进去约 3 秒后被手环删除（joyofit 在 Fit 4 Pro 实测）。签名要华为开发者账号调主题服务，脱离华为运动健康拿不到；手环能力位探测（27/01 tag 0x11）决定该固件是否校验——不校验的固件本地表盘直接可用。**教训：协议逆向完成 ≠ 功能可用，签名/授权类门槛要先探测再承诺。**
**D15. 免打扰醒来不恢复 —— 固定时长调度错了（1.3.6）**

SleepAutomation 用固定 9 小时闹钟恢复免打扰——睡得短/长都错位，醒来时若没到点就一直免打扰。修复：① 恢复按睡眠数据的实际醒来时间调度（醒来 +10 分钟）；② HealthBridge.sync 每次同步调用 checkRestore：已过醒来时间且仍在免打扰 → 立即恢复（闹钟仅兜底）；③ 只在我们设过免打扰且当前仍是免打扰时才恢复，不动用户手动档位。**教训：状态自动恢复要按事件数据的时间点调度，不要拍固定时长。**
**D17. 睡眠呼吸暂停开关移除 —— OPPO 健康不认第三方手环数据（1.3.5）**

用户实测 OPPO 健康的呼吸暂停模块无数据。调查：OPPO 该模块服务自家手表的数据管线（血氧/心率整夜序列 + 自家计算），我们写入器虽探测 SleepIndex 的呼吸暂停字段（OHEALTH_APNEA_FIELDS 日志），但实测无字段命中或 OPPO 不为第三方数据跑筛查算法。**结论：无法可靠桥接 → 按用户要求移除「睡眠呼吸暂停筛查」开关与连接时自动下发（900300007/008 不再发送）；手环自测 RDI 仍在 O2O 诊断页如实显示（标注 OPPO 不展示）。**教训：功能承诺前先验证宿主是否真的消费我们写的数据；「写进去了」不等于「显示出来了」。**

**D16. GitHub API 大面积不稳定 + master 文件丢失 —— 事故与恢复（2026-12-13）**

会话中段 master 丢失了 selftest.sh、tools/selftest/* 等文件（GitHub API 返回自相矛盾的数据：树查询截断、raw 404、PUT 404、响应截断）。恢复过程：① 恢复 selftest.sh；② 发现 contents PUT 端点持续 404 → 改用 git 数据库 API（blob/tree/commit/ref）强制重建 master；③ 重建基于旧树导致旧包路径残留 → 改为全新树（仅本地文件）重建。最终 master ≈ 本地工作区，但 GitHub 不稳定导致部分 blob 创建失败（build.yml 等仍缺），构建 dispatch 报 422。**教训：API 大规模故障时不要反复硬撞——先固化本地状态、记录差异，等稳定后幂等重跑同步脚本（.temp/force_resync2.py 模式：全新树 + blob 失败自动重试）。**





---

## 6. 已知坑位与排查手册（接手必读）

| 现象 | 根因 | 定位 / 处理 |
|---|---|---|
| LSPosed 里看不到模块 | Xposed 元数据放错目录或 API 版本不对 | 必须在 `app/src/main/resources/META-INF/xposed/` 下，含 `module.prop` + `java_init.list` + `scope.list`，`minApiVersion=102`；AGP 会打进 `classes.jar`，无需改 zip |
| 手环连不上 / 反复掉线 | 华为运动健康仍占着 BLE | 单连接硬约束：卸载或停用；不要试图做共存 |
| OPPO 健康里数据一直是 0 | `sourceFingerprint` 非法 + 没通知 URI | 必须是 64 位小写 SHA-256 hex；写入后 `notifyChange(HealthQueueProvider.URI / RECORDS_URI)`。见 `HealthBridge.java` |
| 覆盖安装后要重新配对 | CI 每次随机 debug keystore | 已修复：固定 `app/o2o-debug.keystore`，debug/release 共用；**别删别换** |
| OPPO 健康显示 `Kimi-B29FB` / `miband11_18` | 早期小米方案遗留的设备名与绑定 ID | 已改中文名 + `o2o_hw_` 中性前缀并兼容 legacy；`BridgePrefs` 保证 ID 稳定 |
| 设备空间没有手环卡 | `DeviceCardProvider.spaceYielded()` 过早让位 + 设备空间进程没被刷新 | 1.2.0 已加「仅 2 分钟内真实 SDK 卡才让位」与 `EntryPoint` 独立 `nudgeDeviceCards()` 分支 |
| 设备空间没有手环卡 / 打开 OPPO 健康后卡片消失 | 1.3.2 前多层不彻底：①ContentProvider 不被 ColorOS 17 查询（D3）②hook 覆盖不全（D4 根因一）③按设备 id 的移除没拦（D4 根因二）④`onDeviceUpdated` 不能复活已移除设备（D4 根因三） | 现为三层防御：`MyDevicesSpaceHook` 拦截两类 key 的移除调用 + 拦具体观察者 `onDeviceRemoved` + 10s 兜底重发 `onDeviceAdd`；若再现，抓 LSPosed 日志里 `MYDEVICES_*` 行定位是哪条路径 |
| 设备空间卡片图标显示灰色默认手环 | 本包 `android.resource://` URI 跨进程不可加载（D6） | 图标字节经 `bandDisplay(needIcon)` 送进设备空间进程，写入其 cache `device_image/`，URI 用 MyDevices 自己的 FileProvider；`DeviceIconConverter` 三个方法 hook 兜底 |
| 手环端「脉搏波心律失常分析」一直未开启 | 只传能力清单不够，激活还需 DataSync 开关命令（D5） | 三条 900300004/002/009 已随连接下发；若诊断页显示「硬件未报告能力」则是扩展能力位 113/168/255 未置位——该型号不支持，不是 bug |
| CI 编译失败但本地看着没问题 | 本机无 JDK 无法预编译；常见两类：受检异常未声明（`rr.call` 抛 `Exception`，包一层要 `throws InterruptedException` 或 catch 掉）；变量名笔误（声明 `cardCtor` 用成 `cardCfgCtor`） | 每轮改完先做机械自查（括号计数 / 新符号引用核对）；CI 的 `::error::` 注解会直接给出文件:行号 |
| 手环端天气 / 7 天为空 | 包格式硬约束 | exactly 24 hourly + 8 daily；daily 时间戳 `obsSec + 24h*i`；日出日落越界发 0。见 `bandcore/.../data/WeatherSync.java` |
| 调显示模式弹出「模式访问权限」系统页 | `AppCompatDelegate.setDefaultNightMode()` 在 API 31+ 会写 `UiModeManager#setApplicationNightMode`，被 ColorOS 拦成系统页 | 1.3.1 起**只用 `getDelegate().setLocalNightMode()`**（`MainActivity`），`BridgeApplication` 里不得再出现 `setDefaultNightMode`（CI 有断言） |
| 弹窗是默认矩形 | 系统 `AlertDialog` 默认样式 | 1.3.1 通过 `AppTheme` 的 `alertDialogTheme` → `ColorOSDialog` 统一继承圆角卡片；新增弹窗不要再直接 `new AlertDialog.Builder(context, 系统主题)` |
| 顶栏上滑后两侧露白 | 折叠动画给 `header_view` 加左右 margin | 1.3.1 已移除 margin 收窄，色块恒 `match_parent`；**别再把收窄效果加回来** |
| 模块整体「突然失效」 | `BetaPolicy.expired()` | `app/build.gradle` 的 `buildConfigField 'long','BETA_EXPIRES_AT_MS','0L'` 必须为 `0L`；改成非 0 且过期会让 `EntryPoint.dispatch()` 直接 return |
| 权限明明给了还提示没给 | `BLUETOOTH_SCAN` 缺 `neverForLocation`，定位被当硬门槛 | Manifest 已加；运行时只检查 BLE 权限并提供「仍然连接」fallback |
| 微信打赏不能一键转账 | 微信官方不允许第三方 App 拉起个人收款码收银台 | `wxp://` 定向 `setPackage("com.tencent.mm")` 尝试直达；失败降级「扫一扫 → 相册」。商户 `weixin://wxpay/bizpayurl` 需要预支付订单与白名单，个人码用不了 |
| 周期闹钟（如工作日）在手环上每天响 | 手环 repeat 位图 0 =「每天」（D11），旧版恰好写 0 | 1.3.3：时钟进程 hook 读自家闹钟表推快照，`AlarmBridge#bandRepeatFor()` 映射重复规则；若仍不对，看 LSPosed 日志 `CLOCK_ALARMS_SCHEMA` 行确认列名后校准 `ClockAlarmHook` 的解析 |
| 改了代码但没生效 | 改到了死代码 | 见 §3.2：先确认类是否在 Manifest / `BandSyncService` 引用链上 |

---

## 7. 接手后的工作流程

### 7.1 环境准备

1. `git clone https://github.com/lynnhou/HuaweiBandOPlusBridge.git`（主分支 `master`）。
2. 装 JDK 17+ 与 Android Studio（SDK platform 35）；Windows 若缺 protoc，Gradle 会从 Maven 解析（`tools/protoc/` 为本地缓存，被忽略）。
3. 真机：ColorOS 15+ / LSPosed 2.2+（API 102）/ 华为手环 9 / OPPO 健康；**卸载华为运动健康**。
4. 先跑 `bash ./selftest.sh`，确认基线 298 项通过，再开始改代码。

### 7.2 改一个功能的标准路径

1. 在 §3.3 找到对应类；判断属于 **bandcore（协议）** / **App（服务/UI）** / **hook（宿主）** 哪一层。
2. 协议改动：优先在 `bandcore` 加报文类 + `BandSession` 分发，并补一条 `selftest` 用例。
3. 数据写入改动：注意 §6 的 `sourceFingerprint` 与 `notifyChange()` 约束。
4. UI 改动：改完跑 `work/validate.py`（离线资源引用检查）。
5. 提交前确认 §4.5 的版本号清单（如果只是修 bug 不升版本，也要确认 CI 断言仍成立）。
6. `git push` → 看 Actions 的 `selftest` + `build` 是否全绿 → 从工件下载 APK 覆盖安装。

### 7.3 发一个新版本（例如 1.3.2）

1. 按 §4.5 把 7 处版本号全部改掉，更新 `README.md` 新增章节与本文 §0/§8。
2. `git add -A && git commit -m "feat: O2O v1.3.2 - ..."` → `git push origin master`（会触发 `build.yml` 出工件）。
3. 确认 `build.yml` 全绿后发布 Release，任选其一：
   - `git tag v1.3.2 && git push origin v1.3.2`；或
   - Actions → **Release** → Run workflow，version 填 `1.3.2`；或
   - 提交信息里带 `[release]` 再 push 一次（兜底）。
4. 到 `https://github.com/lynnhou/HuaweiBandOPlusBridge/releases/tag/v1.3.2` 确认 3 个附件可见、APK 可下载。
5. 用 `work/verify_apk.py` 比对新旧 APK 的 v2 证书 SHA-256，确认 `fe9078f2…` 一致（覆盖安装不掉配对）。
6. 真机覆盖安装，按 §5.2 清单复验。

### 7.4 调试手段

| 手段 | 位置 / 命令 |
|---|---|
| App 内「诊断」页 | 模块加载、OPPO 健康、蓝牙、权限、Root、天气、闹钟、健康开关、电量、运动、压力、持久连接等 |
| 时间线日志 | 概览 →「查看完整日志」；`SyncLog` 环形缓冲，最多 400 条，按设置裁剪；`Probe` 协议日志也进这里 |
| 协议日志 | `bandcore/.../Probe.java` 的 sink 由 `BridgeApplication` 接到 `SyncLog` |
| logcat | `adb logcat -s HuaweiOplusBridge`（`BandSyncService` TAG）；LSPosed 宿主日志看 LSPosed 自身日志 |
| 版本确认 | `adb shell dumpsys package io.github.lynnhou.bridge \| grep -E 'versionName\|versionCode'` |
| Root 增强页 | 8 个可执行操作（授权、停用/恢复华为运动健康、重启 OPPO 健康、刷新设备空间卡片、压力校准、立即同步闹钟等），每项回显结果 |
| LSPosed 状态 | `ModuleStatusProvider`（`content://…oppo.module-status/`）暴露宿主进程加载状态，诊断页读取 |

### 7.5 不建议做的事

- 不要为「兼容华为运动健康共存」加双宿主逻辑（BLE 单连接，架构前提不成立了）。
- 不要把 `oppo/protocol/` 的历史小米协议栈接回活跃链路（会引入两套 BLE 实现）。
- 不要轮换签名密钥、不要开 `minifyEnabled`（未配 keep 规则，hook 类名会被改）。
- 不要在 `BridgeApplication` 里恢复 `setDefaultNightMode()`（ColorOS 会弹系统权限页，CI 有断言拦着）。

---

## 8. 交接检查清单（交付前自检）

- [ ] `git status` 干净；`build.yml` 与 `release.yml` 最近一次运行全绿。
- [ ] `bash ./selftest.sh` 298 项通过；`build.yml` 全绿。
- [ ] `app/build.gradle` / `module.prop` / `strings.xml` / `build.yml` / `README.md` / `HANDOFF.md` 版本号一致（v1.3.3 / versionCode 15 / `o2o-1.3.3-release`）。
- [ ] GitHub Release `v1.3.2` 存在，4 个附件齐全（`O2O-v1.3.2-release.apk` + `O2O-latest-release.apk` + `SHA256SUMS.txt` + `MD5SUMS.txt`）；**latest 直链**实测可下载且与版本资产同哈希。
- [ ] 新旧 APK v2 证书 SHA-256 一致（`fe9078f2…`）。
- [ ] 真机复验 §5.2 清单（重点：1.3.2 的设备空间卡片 / 手环原图 / 心律失常 / 呼吸暂停 RDI 四项），并把结果回填到 README 与本文。
- [ ] LSPosed 模块库仓库 `Xposed-Modules-Repo/io.github.lynnhou.bridge`：description 非空 + release 带 APK（发新版后同步建 release，tag `版本号-版本名`）；约 3 个工作日在 LSPosed 管理器可见。
- [ ] 新接手人已读 §1、§3.2（死代码警告）、**§5.5（弯路记录）**、§6（坑位表）。

---

## 9. 参考与致谢

- 协议层移植自 [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)（2026-02 已归档，只读镜像见 `Kuberwastaken/Huawhoop` 的 `gadgetbridge-src/`，含 2025 年新贡献的 `service/devices/huawei/datasync/` 全家：`HuaweiDataSyncArrhythmia` / `HuaweiDataSyncSleepApnea` / `HuaweiDataSyncEmotion` / `HuaweiDataSyncFeatureManager`）与 `miitang16-dot/huawei-band-bridge`（bandcore 的直接源头）。
- 协议行为注记参考 `dzulfikar08/joyofit` 的 `protocol/README.md`（华为手表协议逆向的详尽笔记，含扩展能力位对照）。
- OPPO 写入层参考 [Miband-OPlusBridge-fly](https://github.com/zhushao233/Miband-OPlusBridge-fly)。
- 设备空间 hook 参考 [WatchLink](https://github.com/maimaiguanfan/WatchLink)（`MyDevicesBridge` 是设备空间注入的验证过样板）；另参考 [MiaM1ku/Miband-OPlusBridge](https://github.com/MiaM1ku/Miband-OPlusBridge)、H2O 分支、joyofit 的 HuaweiWeather / StressSwitch / HealthSensors。
- 完整来源与版权声明见 `NOTICE.md`；协议 AGPL-3.0-or-later（`LICENSE`）。
- 与华为、OPPO 无关，非官方项目；健康数据不作医疗诊断依据。

---

> **一句话交接**：这是一个「自己实现华为手环 BLE 协议、再用 LSPosed 把数据灌进 OPPO 健康」的项目；核心只在 `bandcore` + `app/bridge` 根包 + `app/oppo/hook` + `app/oppo/integration` 四处，其它 `oppo/protocol|voice|service` 多为历史遗留；出包靠 GitHub Actions（本机无 JDK），签名密钥必须保持不动，发版靠 `release.yml` 推 Release（永久 latest 直链自动更新）；**动手前先读 §5.5 弯路记录——十条死路，每一条都付过完整成本。**

> AI生成
