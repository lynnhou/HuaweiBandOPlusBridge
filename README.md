# O2O · 华为穿戴 → OPPO 健康（1.0.1 正式版）

> **O2O** = O 到 O 的桥接：一端 HarmonyOS 穿戴（华为手环 / 手表），一端 OPPO 健康。

把华为手环 / 手表（重点适配 **华为手环 9 / Band 9**）的健康数据通过 BLE 私有协议直接读到本机，再借助 LSPosed 模块写入 OPPO 健康。**不需要华为运动健康在后台运行**，也**不需要系统蓝牙配对**：手环由 O2O 独占直连，通知、天气、运动记录、压力与音乐控制全部由本机桥接完成。

本版为 **1.0.1 正式版**，使用仓库内置的固定签名密钥构建（`assembleRelease`）。与 3.4.0 / 1.0.0 共用同一证书，**直接覆盖安装即可，不会掉配对**。

---

## 1.0.1 解决了什么（3 项反馈）

| 反馈 | 根因 | 本版处理 |
|---|---|---|
| 总是自动断开连接，不能持久连接 | `BandSession` 同步循环每轮 `kick.poll(1, MINUTES)` 让 FE01/FE02 **整整 60 秒没有任何华为私有协议包往返**；部分华为手环固件把它判为「手机不再管我」而主动断连省电，于是每分钟掉线重连一次。叠加 ColorOS 后台冻结 / 回收前台服务进程、`autoConnect` 挂起 10 分钟才回收 | 同步空档压到 **30 秒**（私有协议层持续有往返）；新增 **20 秒 BLE 链路保活**（`readRemoteRssi`，标准 GATT 调用、不依赖私有协议）；连接建立改用 `CONNECTION_PRIORITY_BALANCED`；断连后 **2 秒**重连（原 5 秒）、挂起 autoConnect **90 秒**回收（原 10 分钟）、giveup 后 **90 秒**重试（原 5 分钟）；**15 分钟低频看门狗**兜底服务被杀；`HealthBridge` 加 45 秒写库节流，避免轮询变快而翻倍耗电。诊断新增「持久连接」行显示持续时长与累计重连次数 |
| 手环支持压力数据，没传到手机上 | `bandcore` 一直在采集压力到 `session.stress()`（`DictStore`），但 `HealthBridge` 从未读它；且 `syncLoop` 把压力下载门控在 `loadCalib() != null` 上——重置过 / 首次接入的手环没有本地校准，**永远读不到压力** | 新增 `HealthBridge.syncStress()`：把 `rrisqi_data.bin` 的压力区间按整分钟对齐成 OPPO 要求的「精确 60000 ms continuous 窗口」，写入本地队列（表 1017）。`BandSession` 改为**无条件每 30 分钟尝试下载**（`download()` 会自动把最新读数的特征存成校准，从而让 `enableAuto()` 开启手环自动压力测量）。新增「Root 增强 → 压力校准（静坐 60 秒）」手动校准入口；诊断新增「压力数据」行 |
| 音乐控制功能没有 | `BandSession` 早已实现华为 0x25 音乐协议（`sendMusicInfo` / `onMusicPacket` + `Hooks.nowPlaying()` / `musicButton()`），但主路径 `BandSyncService` **从没覆盖这两个 Hook**，也没人调用 `nowPlayingChanged()` | 新建 `PhoneMediaBridge`：以已启用的通知监听器身份读 `MediaSessionManager.getActiveSessions()`，把歌名 / 歌手 / 播放态推到手环音乐页；手环按键（1播放/2暂停/3上一曲/4下一曲/5音量+/6音量-）翻译成 `TransportControls` / `AudioManager` 媒体键；ROM 拒绝媒体会话时用媒体类通知标题兜底。诊断新增「音乐控制」行 |

> 这三项都属于「底层能力已经存在、主路径没接线」或「空闲策略触发固件断连」，不是协议缺失，因此不需要真机反复试错即可定位。

---

## 1.0.0 解决的 11 项反馈（历史）

| 反馈 | 本版处理 |
|---|---|
| OPPO 健康「设备偏好设置」提示「已断开」、微信运动「无可用设备」 | 连接状态 Hook + 误导 Toast 拦截 + 20 秒 `band-state` 心跳 + Root「重启 OPPO 健康」 |
| 天气只有当前、没有未来几天 | 新增 `OpenMeteoWeather`（当前 / 24h / 7 天，独立缓存），合并进 `HuaweiWeatherSource`，强制 `WeatherSync` 能力位 |
| 室内步行没同步 | `WorkoutDetector`（分钟步数 + 心率）→ `sport_session` → 表 1004 |
| 「系统蓝牙设置」按钮无用 | 删除；独占 BLE 不经系统配对 |
| 「已配对华为穿戴」诊断无意义 | 删除，换成真实状态行 |
| 同步概况看不懂 | 加总类型提示行 + 四个磁贴子文案 |
| Root 环境可用来解决上述问题 | 「Root 增强」一键授权 / 停用 / 卸载 / 恢复华为健康 / 重启 OPPO 健康 |
| 使用说明应直接卸载华为运动健康 | App 教程与文档统一为唯一路径 |
| 教程与 README 过时 | 重写为正式版文档 |
| 构建正式版、签名一致 | release 构建 + debug/release 共用固定 `o2o` signingConfig |

---

## 环境要求

- **Root**（KernelSU / Magisk）+ **LSPosed 2.2+（libxposed API 102）或 Vector**。
- **ColorOS 15+ / Android 12+**，`com.heytap.health`（OPPO 健康）已安装。
- 华为手环 / 手表；已适配 Band 9（`Kimi-B29FB`）等 BLE 设备。
- **直接卸载「华为运动健康」**：手环同一时间只允许一个 App 连接，卸载后蓝牙不再被抢占。
- Android 8.0+（`minSdk 26`），构建用 `compileSdk 35` / JDK 17。

> Root 是可选的：没有 Root 也能正常桥接，只是无法使用「Root 增强」里的一键授权、卸载华为健康、重启 OPPO 健康等快捷操作。

---

## 安装与升级

1. 从 GitHub Actions 最新构建下载工件 **`o2o-1.0.1-release`** 中的 `app-release.apk`。
2. 安装。**从 3.4.0 / 1.0.0 覆盖安装即可**——共用同一固定签名，配对密钥、OPPO 绑定 ID、历史数据全部保留，`BootReceiver` 会自动恢复桥接，无需重新点「开始连接手环」。
   - 若你来自 **3.3.0 或更早**（那时每次 CI 生成的 debug 签名都不同），安装时可能提示「签名冲突 / 应用未安装」，**仅需卸载一次旧版再装**。卸载后 App 会从系统蓝牙配对记录找回手环地址自动重连，首次可能需在手环上确认一次。
   - 从 3.4.0 起签名固定，之后所有版本直接覆盖安装。
3. 在 LSPosed 启用「O2O」，作用域勾选 `com.heytap.health`、`com.heytap.mydevices`、`com.coloros.alarmclock`，**重启手机**，并打开一次 OPPO 健康让账户被采纳。
4. 打开 O2O，授予「附近的设备」权限，点「开始连接手环」。首次连接按手环屏幕提示确认一次。
5. 建议点「Root 增强 → 一键授权并优化」：自动授予运行时权限、开启通知使用权、允许自启动 / 关联启动、加入电池白名单。
6. 点「通知使用权」授权后，手机通知才会推送到手环，**音乐控制也依赖它读歌名**；点「电池优化白名单」保持后台持续同步。

> **为什么不需要系统蓝牙设置？** 本 App 走 BLE 私有通道（`FE86/FE01/FE02`）+ HiChain 认证独占直连，不经过系统蓝牙配对。因此系统蓝牙设置里看不到这台手环是正常的，App 也不再提供该入口。

---

## 功能说明

### 数据同步（手环 → OPPO 健康）

| 数据 | 链路 |
|---|---|
| 步数 / 心率 / 血氧 | bandcore 分钟级解析 → `HealthBridge` 生成 `Measurement` → 本地队列 → LSPosed 反射写入 OPPO 健康表 1001 / 1002 / 1008 / 1014 |
| **压力** | `rrisqi_data.bin` → `StressSync.download()` → `session.stress()` → `HealthBridge.syncStress()` 按分钟对齐 → 表 **1017** |
| 睡眠 | TruSleep 分期拼接后写入睡眠表（**待真机产生一晚记录后最终确认**） |
| 运动记录 | `WorkoutDetector` 由分钟步数 + 心率推断运动段 → `sport_session` → `OHealthSportWriter` 写入表 1004 |

> 压力数据的两个前提：手环里已有自测压力记录（之前在华为运动健康测过），或做一次 60 秒校准。若手环刚重置且从未测过压力，点「Root 增强 → 压力校准」静坐 60 秒；校准后手环会开启自动压力测量，之后每 30 分钟自动下载。

> 华为原生 workout 文件协议未移植：运动段是**推断**的。步数、心率、时长来自真实手环数据，距离与卡路里为估算值；室内步行显示为「室内健走」。

### 持久连接（1.0.1 重点）

| 层 | 机制 | 周期 |
|---|---|---|
| 华为私有协议层 | `BandSession` 同步循环拉取分钟数据，FE01/FE02 持续有包往返 | 30 秒 |
| BLE 链路层 | `HuaweiLink` `readRemoteRssi()` 重置链路监督计时器 | 20 秒 |
| 连接参数 | `CONNECTION_PRIORITY_BALANCED`（更短连接间隔） | 建链时 |
| 断连恢复 | `retryLater` 2 秒 / autoConnect 挂起 90 秒回收 / giveup 90 秒重试 | — |
| 进程兜底 | `AlarmManager` 低频看门狗重发 `ACTION_START`；服务存活时无副作用 | 15 分钟 |
| 写库节流 | `HealthBridge` 最小间隔，避免 30 秒轮询翻倍耗电 | 45 秒 |

「环境诊断 → 持久连接」显示当前持续时长与累计重连次数。若保活时间戳超过 90 秒未刷新，会提示服务可能被系统冻结。

### 音乐控制（手机 ↔ 手环，1.0.1 新增）

- **手机 → 手环**：`PhoneMediaBridge` 通过通知使用权读系统 active media sessions，把歌名 / 歌手 / 播放态推到手环音乐页（华为 0x25 `MusicInfo`）。
- **手环 → 手机**：播放 / 暂停 / 上一曲 / 下一曲 → `MediaController.TransportControls`；音量 + / - → `AudioManager`（绝对值由 bandcore 依手环下发的 `volume` 标签设置）。
- **ROM 兼容**：拒绝 `getActiveSessions` 时，用媒体类 ongoing 通知的标题兜底歌名；无媒体会话时用系统媒体键派发。
- 不依赖 LSPosed、不依赖 OPPO 健康进程，也不需要额外插件。

### 天气（手机 → 手环）

- 当前天气 + 24 小时逐时 + 未来 7 天预报。
- 两路数据源：OPPO 健康天气快照 + 内置独立天气源 `OpenMeteoWeather`（Open-Meteo，联网后自动缓存，城市名取自健康快照）。
- 服务启动预热、每 30 分钟刷新，并强制 `WeatherSync` 关键能力位。

### 通知（手机 → 手环）

`BridgeNotificationListener` 监听通知 → `BandSession.sendNotification()` 下发；同一监听器同时承载媒体会话读取。需开启「通知使用权」。

### OPPO 健康里的设备显示

设备名显示中文零售名「华为手环 9」等，设备图使用内置 PNG（`android.resource://` URI，离线生效）。图为内置绘制的形态示意图，非华为官方产品照。

### Root 增强（可选）

| 操作 | 作用 |
|---|---|
| 一键授权并优化 | `pm grant` 蓝牙/通知权限、`cmd notification allow_listener`、`cmd deviceidle whitelist`、后台运行、`app_process` 开启 ColorOS 自启动 / 关联启动 |
| 停用华为运动健康（可逆） | `pm disable-user --user 0 com.huawei.health`，可用「恢复」还原 |
| 卸载华为运动健康（保留数据） | `pm uninstall -k`，**需二次确认**；卸载后手环蓝牙由 O2O 独占 |
| 恢复华为运动健康 | `pm enable com.huawei.health` |
| 重启 OPPO 健康并刷新设备卡 | `am force-stop com.heytap.health` + 通知 `bandDisplay` 变更 |
| **压力校准（静坐 60 秒）** | `BandSession.calibrateStress()`，进度写入状态栏；校准后开启手环自动压力测量 |

所有命令均由固定常量拼装，不接受用户输入；无 Root 或 `su` 被拒时全部 best-effort，不影响正常桥接。

---

## 常见问题

**Q：还是会自动断开？**
看「环境诊断 → 持久连接」。若持续时长很短、重连次数持续增长，说明链路仍在掉：请确认已卸载华为运动健康（另一个 App 抢连）、已点「电池优化白名单」与「Root 增强 → 一键授权并优化」。1.0.1 已把空闲窗口压到 30 秒并加了双层保活，但个别固件的私有断连阈值可能更短，需要按真机日志再调。

**Q：OPPO 健康里没有压力数据？**
看「环境诊断 → 压力数据」。若显示「暂无压力读数」，说明手环里还没有自测压力记录：点「Root 增强 → 压力校准」静坐 60 秒，之后手环会自动测量，30 分钟内会下载并写入。若手环之前在华为运动健康里测过，本版会直接下载已有记录，无需校准。

**Q：手环音乐页没反应 / 不显示歌名？**
确认「通知使用权」已开启（音乐控制与通知共用这一个监听器）。部分 ROM 会拒绝 `getActiveSessions`，此时会用媒体通知标题兜底；若播放器不发通知，则只能显示「暂无播放」。

**Q：设备偏好设置 / 微信运动仍提示「已断开」或「无可用设备」？**
这些页面读的是 OPPO 健康自己的连接管理器缓存。请点「Root 增强 → 重启 OPPO 健康并刷新设备卡」，再重新打开一次 OPPO 健康。

**Q：更新后会不会又要重新配对？**
不会。1.0.1 与 3.4.0 起使用固定签名，覆盖安装不卸载，配对密钥与绑定 ID 保留；`BootReceiver` + 看门狗 + `onResume` 会自动恢复服务。

---

## 数据流

```
华为手环 9 ──BLE 私有协议(HiChain 认证)──> bandcore
      ↓ 分钟级 步数 / 心率 / 血氧 / 压力 / 静息心率 / TruSleep / 运动段推断
HealthBridge ──> 本地测量队列(SQLite, 含 stress/sport_session) ──HealthQueueProvider──>
LSPosed Hook(com.heytap.health) ──反射──> OPPO 健康数据库 + 首页缓存

OPPO 健康天气快照 + OpenMeteoWeather ──> HuaweiWeatherSource ──> WeatherSync ──> 手环
手机通知 ──> BridgeNotificationListener ──> BandSession.sendNotification() ──> 手环
手机媒体会话 ──> PhoneMediaBridge ──> Hooks.nowPlaying() ──> 手环音乐页(0x25)
手环音乐按键 ──> Hooks.musicButton() ──> PhoneMediaBridge ──> TransportControls / AudioManager
```

---

## 构建与自测

```bash
bash ./selftest.sh                    # 协议层离线自测，298 项，不需要手环 / Android SDK
./gradlew :app:assembleRelease        # APK: app/build/outputs/apk/release/app-release.apk
./gradlew :app:assembleDebug          # 调试版，与 release 共用同一签名证书
```

GitHub Actions（`push` / `PR` / 手动触发）先跑离线自测，再编译 release APK，校验包内 Xposed 元数据、内置设备图与固定签名证书，最后上传工件 `o2o-1.0.1-release`。

> `app/o2o-debug.keystore` 是仓库内提交的自分发密钥，仅用于本项目自用构建，**切勿用于应用商店正式发布**。正因为 debug 与 release 共用它，用户才能从 3.4.0 / 1.0.0 无缝覆盖升级。

---

## 验证边界（不夸大）

已验证：

- 协议核心 298 项离线自测全部通过（TLV、帧、CRC、分片、时间换算、RRI、睡眠拼接）。
- 真机（HUAWEI Band 9 / `Kimi-B29FB`，ColorOS）：HiChain 认证并独占 BLE 建链；步数 / 心率 / 血氧写入 OPPO 健康；手机通知推送到手环、天气在手环显示；LSPosed Hook 锚点在该机版本下命中。
- 编译期检查：模块注册文件、Provider 声明、反射写入链均参与构建。
- 固定签名证书指纹一致性（下载产物后校验）。

仍待真机确认：

- 睡眠数据（手环重置后本地暂无记录，需产生一晚睡眠后确认 TruSleep 拉取与阶段映射）。
- 多日天气在手环端的实际展示条数、运动段识别准确性与 `sport_session` 写入表 1004 的最终结果。
- **1.0.1 新增项**：30 秒轮询 + 20 秒保活后连接是否真的不再周期性断开；压力记录下载与表 1017 写入；媒体会话在不同播放器 / ROM 下的歌名与按键有效性。
- 新增连接状态 Hook 在不同 ColorOS / OPPO 健康版本下的锚点命中情况。
- 更多华为手表（GT / WATCH 依赖 RFCOMM 链路，BLE 建链可能不适用）。

App 里「同步概览」磁贴、环境诊断行，以及 LSPosed 日志中的 `OHEALTH_HOOKS_READY`、`OHEALTH_IMPORT_HOOK_INSTALLED` 等标记，可用来定位卡在哪一环。

---

## 已知限制

- 手环需卸载 / 停用华为运动健康；一次只能被一个 App 连接。
- 运动段为推断结果，非华为原生 workout 数据；距离与卡路里是估算值。
- 压力读数依赖手环端自测；校准需静坐 60 秒，且部分固件可能不支持。
- 音乐控制依赖「通知使用权」与系统媒体会话；不发媒体通知、不注册媒体会话的播放器无法取得歌名。
- 天气图标使用 OPPO 天气码 → WMO 的近似映射，非逐码精确对应。
- 手环记录粒度约 1 分钟，不是逐拍实时；逐拍流需按需开启。
- 手环本地保留：分钟数据约 10 天、科学睡眠约 60 晚、压力 / 情绪约 30 天。
- 固件升级可能改变私有协议，导致桥接失效。
- 设备图为内置绘制示意图；如需官方渲染图，替换 `app/src/main/assets/` 与 `app/src/main/res/drawable-nodpi/` 下同名 PNG。
- 本项目为非官方逆向实现，健康数据仅供参考，不作医疗诊断依据。

---

## 许可与致谢

AGPL-3.0-or-later。协议层移植自
[Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) / `huawei-band-bridge`，
OPPO 写入层移植自 [Miband-OPlusBridge-fly](https://github.com/zhushao233/Miband-OPlusBridge-fly)；
参考实现研究包括 [MiaM1ku/Miband-OPlusBridge](https://github.com/MiaM1ku/Miband-OPlusBridge) 与 H2O 分支。
来源与版权声明见 `NOTICE.md`。与华为、OPPO 无关，非官方项目。
